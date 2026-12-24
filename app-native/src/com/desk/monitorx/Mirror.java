package com.desk.monitorx;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.MotionEvent;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 窗口镜像页（监控页左滑进入）：把电脑某个窗口的画面实时「钉」到副屏。
 * 两态：窗口列表 → 点一行进全屏镜像（服务端 /api/winshot 轮询拉 JPEG）。
 * 左滑：镜像→列表，列表→关闭。全程不依赖拖动态，事件流丢 MOVE 也顺。
 */
public final class Mirror {
    public static volatile boolean want = false;

    /** 列表 0 / 镜像 1。 */
    private static volatile int mode = 0;

    private static volatile String fresh = null;          // 窗口列表 JSON
    private static Bitmap frame = null;                   // 当前镜像帧（只在 LOCK 内读写）
    private static volatile long viewH = 0;               // 正在镜像的 hwnd
    private static volatile long lastFrameAt = 0;         // 最近一次解出有效帧的时间

    // 旧帧不在网络线程立刻 recycle：HWUI 的显示列表 / RenderThread 还可能拿着它画，提前 recycle
    // 会让 drawBitmap 抛 "trying to use a recycled bitmap" 或画出一块纯灰。统一退役到主线程延迟回收。
    private static final Object LOCK = new Object();
    private static final Paint BM_P = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private static final java.util.ArrayList<Bitmap> retired = new java.util.ArrayList<>();
    private static final java.util.ArrayList<Long> retiredAt = new java.util.ArrayList<>();

    private static void retire(Bitmap b, long now) {
        if (b == null) return;
        retired.add(b);
        retiredAt.add(now);
    }

    /** 只在主线程调用：回收已退役超过 800ms 的位图。 */
    private static void collectRetired(long now) {
        synchronized (LOCK) {
            for (int i = retired.size() - 1; i >= 0; i--) {
                if (now - retiredAt.get(i) >= 800) {
                    Bitmap b = retired.get(i);
                    retired.remove(i);
                    retiredAt.remove(i);
                    try { if (!b.isRecycled()) b.recycle(); } catch (Exception ignored) { }
                }
            }
        }
    }

    private static void clearFrameLocked(long now) {
        retire(frame, now);
        frame = null;
    }

    private static final class Win {
        long h;
        String t;

        Win(long h, String t) {
            this.h = h;
            this.t = t;
        }
    }

    private static Win[] wins = new Win[0];
    private static String viewTitle = "";

    private static float slide = 0, sFrom = 0, sTo = 0;
    private static long sT0 = -1;
    private static final float DUR = 260;

    private static float scroll = 0;
    private static float dnX, dnY, lastX, lastY;
    private static boolean dragging = false, panned = false;

    // 镜像放大查看：倍率 1 / 1.6 / 2.4 / 3.2，放大后可单指平移，双击画面放大或还原
    private static final float[] ZOOM_STEPS = { 1f, 1.6f, 2.4f, 3.2f };
    private static float zoom = 1f, panX = 0, panY = 0;
    private static long lastTapAt = 0;
    private static float lastTapX, lastTapY;
    private static volatile long ctrlUntil = 0;   // 悬浮控制条显示截止时间（不碰 3 秒自动隐藏）

    // 近全屏画面视口 (4..956, 4..536)，中心 (480, 270)
    private static final float VL = 4, VT = 4, VR = 956, VB = 536;
    private static final float VW = VR - VL, VH = VB - VT, VCX = (VL + VR) / 2f, VCY = (VT + VB) / 2f;
    private static int failN = 0;                 // 镜像连续拉图失败计数（窗口关了/断连）

    private static final int ROW_H = 36, ROW_Y0 = 118, VISIBLE = 11;

    private Mirror() { }

    public static void open() {
        if (want) return;
        want = true;
        mode = 0;
        scroll = 0;
        ctrlUntil = System.currentTimeMillis() + 3500;
        resetZoom();
        sFrom = slide;
        sTo = 1;
        sT0 = System.currentTimeMillis();
    }

    public static void close() {
        if (!want) return;
        want = false;
        synchronized (LOCK) { clearFrameLocked(System.currentTimeMillis()); }
        mode = 0;
        sFrom = slide;
        sTo = 0;
        sT0 = System.currentTimeMillis();
    }

    public static boolean busy() { return want || slide > 0.002f; }

    /** 当前是否镜像态（拉图线程据此选接口）。 */
    public static boolean viewMode() { return mode == 1; }

    /** 正在镜像的窗口句柄。 */
    public static long viewH() { return viewH; }

    public static void setWins(String json) { fresh = json; }

    public static long lastFrameAt() { return lastFrameAt; }

    public static void setFrame(byte[] jpeg) {
        long now = System.currentTimeMillis();
        if (jpeg == null) {
            // 连续 3 次拉不到 ＝ 窗口已关或断连，自动退回窗口列表
            synchronized (LOCK) {
                if (++failN >= 3 && mode == 1) {
                    mode = 0;
                    resetZoomLocked();
                    clearFrameLocked(now);
                }
            }
            return;
        }
        Bitmap bm = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
        if (bm == null) return;
        synchronized (LOCK) {
            failN = 0;
            Bitmap old = frame;
            frame = bm;
            lastFrameAt = now;
            retire(old, now);       // 不在这里 recycle，交给主线程延迟回收
        }
    }

    // ══ 触摸 ══

    public static void touch(int act, float x, float y) {
        if (act == MotionEvent.ACTION_DOWN) {
            dnX = x;
            dnY = y;
            lastX = x;
            lastY = y;
            dragging = false;
            panned = false;
            if (mode == 1) ctrlUntil = System.currentTimeMillis() + 3000;
            return;
        }
        if (act == MotionEvent.ACTION_MOVE) {
            if (mode == 1) {
                if (!dragging && (Math.abs(x - dnX) > 8 || Math.abs(y - dnY) > 8)) dragging = true;
                if (dragging && zoom > 1.01f) {
                    synchronized (LOCK) {
                        panX += (x - lastX);
                        panY += (y - lastY);
                        clampPanLocked();
                    }
                    panned = true;
                }
                lastX = x;
                lastY = y;
                return;
            }
            if (!dragging && Math.abs(y - dnY) > 8) dragging = true;
            if (dragging) scroll = clampScroll(scroll - (y - lastY));
            lastY = y;
            return;
        }
        if (act == MotionEvent.ACTION_CANCEL) return;

        // UP
        float dx = x - dnX, dy = y - dnY;
        if (mode == 1) {
            boolean wasCtrl = System.currentTimeMillis() < ctrlUntil;
            ctrlUntil = System.currentTimeMillis() + 3000;
            // 放大态的拖动平移：吃掉这次手势，不触发左滑返回或点击
            if (panned || (dragging && zoom > 1.01f)) { lastTapAt = 0; return; }

            // 1× 下左滑退回窗口列表
            if (zoom <= 1.01f && dx < -60 && Math.abs(dx) > Math.abs(dy) * 1.5f) {
                lastTapAt = 0;
                synchronized (LOCK) {
                    mode = 0;
                    resetZoomLocked();
                    clearFrameLocked(System.currentTimeMillis());
                }
                return;
            }
            if (dragging) return;

            // 控制条隐藏时点顶部区域只唤出控制条，防止想点画面却误关/误缩放
            if (!wasCtrl && y < 60) { lastTapAt = 0; return; }

            // 点按：右上角悬浮缩放按钮 / 双击放大还原 / 关闭
            if ((x - 916) * (x - 916) + (y - 28) * (y - 28) <= 22 * 22) {
                close();
                return;
            }
            if ((x - 772) * (x - 772) + (y - 28) * (y - 28) <= 22 * 22) {
                stepZoom(false);
                lastTapAt = 0;
                return;
            }
            if ((x - 808) * (x - 808) + (y - 28) * (y - 28) <= 20 * 20) {
                resetZoom();
                lastTapAt = 0;
                return;
            }
            if ((x - 844) * (x - 844) + (y - 28) * (y - 28) <= 22 * 22) {
                stepZoom(true);
                lastTapAt = 0;
                return;
            }

            long now = System.currentTimeMillis();
            if (now - lastTapAt < 350 && Math.hypot(x - lastTapX, y - lastTapY) < 60) {
                lastTapAt = 0;
                if (zoom > 1.01f) resetZoom();
                else zoomTo(2.2f, x, y);
                return;
            }
            lastTapAt = now;
            lastTapX = x;
            lastTapY = y;
            return;
        }

        // 列表态（保持原手势）
        if (dragging) return;
        if (Math.abs(dy) > 8 && Math.abs(dy) > Math.abs(dx) * 0.8f) {
            scroll = clampScroll(scroll - dy);          // 无 MOVE 事件流的补位滚动
            return;
        }
        if (dx < -60 && Math.abs(dx) > Math.abs(dy) * 1.5f) {
            close();                                    // 列表 → 关闭
            return;
        }
        if ((x - 912) * (x - 912) + (y - 44) * (y - 44) <= 30 * 30) {
            close();
            return;
        }
        int row = (int) Math.floor((y - ROW_Y0 + scroll) / ROW_H);
        if (row >= 0 && row < wins.length && y > 106 && y < 524) {
            synchronized (LOCK) {
                viewH = wins[row].h;
                viewTitle = wins[row].t;
                failN = 0;
                lastFrameAt = 0;
                lastTapAt = 0;
                ctrlUntil = System.currentTimeMillis() + 3500;
                resetZoomLocked();
                clearFrameLocked(System.currentTimeMillis());   // 切窗口先清旧画面
                mode = 1;
            }
        }
    }

    private static void resetZoom() {
        synchronized (LOCK) { resetZoomLocked(); }
    }

    private static void resetZoomLocked() {
        zoom = 1f;
        panX = 0;
        panY = 0;
    }

    /** 按档位步进缩放（围绕画面中心缩放）。 */
    private static void stepZoom(boolean in) {
        synchronized (LOCK) {
            float nz = zoom;
            if (in) {
                nz = ZOOM_STEPS[ZOOM_STEPS.length - 1];
                for (int i = 0; i < ZOOM_STEPS.length; i++) {
                    if (ZOOM_STEPS[i] > zoom + 0.05f) { nz = ZOOM_STEPS[i]; break; }
                }
            } else {
                nz = ZOOM_STEPS[0];
                for (int i = ZOOM_STEPS.length - 1; i >= 0; i--) {
                    if (ZOOM_STEPS[i] < zoom - 0.05f) { nz = ZOOM_STEPS[i]; break; }
                }
            }
            applyZoomLocked(nz, false, 0, 0);
        }
    }

    /** 缩放到指定倍率，并让 (tx,ty) 附近的内容朝视野中心靠拢。 */
    private static void zoomTo(float targetZ, float tx, float ty) {
        synchronized (LOCK) { applyZoomLocked(targetZ, true, tx, ty); }
    }

    private static void applyZoomLocked(float nz, boolean anchor, float tx, float ty) {
        float oldZ = zoom;
        if (anchor && oldZ > 0) {
            float r = nz / oldZ;
            panX = panX - (tx - 480f - panX) * (r - 1f) * 0.45f;
            panY = panY - (ty - VCY - panY) * (r - 1f) * 0.45f;
        }
        zoom = nz;
        if (nz <= 1.01f) { resetZoomLocked(); return; }
        clampPanLocked();
    }

    private static void clampPanLocked() {
        float limX = VW / 2f * (zoom - 1f), limY = VH / 2f * (zoom - 1f);
        if (frame != null) {
            float s0 = Math.min(VW / frame.getWidth(), VH / frame.getHeight());
            limX = Math.max(0, (frame.getWidth() * s0 * zoom - VW) / 2f);
            limY = Math.max(0, (frame.getHeight() * s0 * zoom - VH) / 2f);
        }
        panX = Math.max(-limX, Math.min(limX, panX));
        panY = Math.max(-limY, Math.min(limY, panY));
    }

    private static float clampScroll(float v) {
        return Math.max(0, Math.min(v, Math.max(0, wins.length - VISIBLE) * ROW_H));
    }

    // ══ 绘制 ══

    public static void draw(Canvas c, long now) {
        collectRetired(now);
        parse();
        if (sT0 >= 0) {
            float t = (now - sT0) / DUR;
            if (t >= 1) {
                slide = sTo;
                sT0 = -1;
            } else {
                t = 1 - (1 - t) * (1 - t) * (1 - t);
                slide = sFrom + (sTo - sFrom) * t;
            }
        }
        if (slide <= 0.002f) return;

        int save = c.save();
        try {
            c.translate(0, (1 - slide) * Ui.H);
            Ui.drawBackground(c);

            if (mode == 1) {
                drawView(c, now);
            } else {
                drawList(c);
            }
        } finally {
            c.restoreToCount(save);     // 任何绘制异常都不污染画布栈
        }
    }

    /** 窗口列表态。 */
    private static void drawList(Canvas c) {
        Ui.txtL(c, "窗口镜像", 36, 46, 24, Ui.ink, Ui.SANS_B);
        Ui.txtC(c, "×", 912, 44, 26, Ui.dkNameC, Ui.SANS);

        Ui.txtL(c, "电脑窗口", 36, 88, 14, Ui.dkNameC, Ui.SANS);
        Ui.hline(c, 36, 916, 104, Ui.dark ? 0x1FFFFFFF : 0x14000000, 1);

        int sc = c.save();
        c.clipRect(20, 106, 940, 524);
        int first = (int) (scroll / ROW_H);
        for (int i = first; i < wins.length && i < first + VISIBLE + 2; i++) {
            float yc = ROW_Y0 + i * ROW_H + ROW_H / 2f - scroll;
            if (yc < 80 || yc > 560) continue;
            Win w = wins[i];
            Ui.txtL(c, ellipsize(w.t, 620), 56, yc, 18, Ui.ink, Ui.SANS);
            Ui.txtC(c, "›", 880, yc, 22, Ui.dkNameC, Ui.SANS);
            Ui.hline(c, 36, 916, yc + ROW_H / 2f, Ui.dark ? 0x14FFFFFF : 0x0F000000, 1);
        }
        c.restoreToCount(sc);

        if (wins.length == 0) {
            String e = "没有可镜像的窗口";
            float w = Ui.width(e, 15, Ui.SANS, 0);
            Ui.txtL(c, e, 480 - w / 2f, 300, 15, Ui.dkNameC, Ui.SANS);
        }

        String hint = "点窗口开始镜像   ·   左滑或点 × 返回";
        float hw = Ui.width(hint, 12, Ui.SANS, 1);
        Ui.txtLS(c, hint, 480 - hw / 2f, 533, 12, Ui.lblC, Ui.SANS, 1);
    }

    /** 全屏镜像态。 */
    private static void drawView(Canvas c, long now) {
        float z, ox, oy;
        Bitmap bm;
        synchronized (LOCK) {
            bm = frame;
            z = zoom; ox = panX; oy = panY;
        }

        boolean ctrlShown = now < ctrlUntil;
        boolean stalled = lastFrameAt > 0 && now - lastFrameAt > 5000;

        if (bm != null && !bm.isRecycled()) {
            // 近全屏视口 (4..956, 4..536)，再按倍率围绕 (480+panX, 270+panY) 放大
            float s = Math.min(VW / bm.getWidth(), VH / bm.getHeight()) * z;
            float w = bm.getWidth() * s, h = bm.getHeight() * s;
            float l = VCX + ox - w / 2f, t = VCY + oy - h / 2f;
            int sv = c.save();
            c.clipRect(VL, VT, VR, VB);         // 放大后裁在视口内
            Ui.R.set(l, t, l + w, t + h);
            c.drawBitmap(bm, null, Ui.R, BM_P);
            c.restoreToCount(sv);
            Ui.rrs(c, Math.max(VL, l), Math.max(VT, t), Math.min(VR, l + w), Math.min(VB, t + h), 6, Ui.cardBorder, 1.2f);
        } else {
            String e = "正在连接…";
            float w = Ui.width(e, 15, Ui.SANS, 0);
            Ui.txtL(c, e, VCX - w / 2f, 270, 15, Ui.dkNameC, Ui.SANS);
        }

        if (ctrlShown) {
            // 半透明悬浮胶囊底（右上控制条 / 左上标题 / 底部提示），不长期遮挡镜像内容
            Ui.P.setShader(null);
            Ui.P.setStyle(Paint.Style.FILL);
            Ui.P.setColor(Ui.cardBg);
            Ui.P.setAlpha(228);
            Ui.R.set(748, 8, 948, 48);
            c.drawRoundRect(Ui.R, 20, 20, Ui.P);

            String ts = ellipsize(viewTitle, 600);
            float tw = Ui.width(ts, 17, Ui.SANS_B, 0);
            Ui.R.set(10, 8, Math.min(730, 10 + tw + 26), 48);
            c.drawRoundRect(Ui.R, 20, 20, Ui.P);

            String hint = z > 1.01f
                    ? "单指拖动   ·   双击或点倍率还原   ·   轻点屏幕出控制条"
                    : "左滑换窗口   ·   双击或点 ＋ 放大   ·   轻点屏幕出控制条";
            float hw = Ui.width(hint, 12, Ui.SANS, 1);
            Ui.R.set(480 - hw / 2f - 14, 498, 480 + hw / 2f + 14, 530);
            c.drawRoundRect(Ui.R, 16, 16, Ui.P);
            Ui.P.setAlpha(255);

            // 右上控制条按钮：－ ｜ 倍率 ｜ ＋ ｜ ×
            Ui.P.setColor(Ui.track);
            c.drawCircle(772, 28, 13, Ui.P);
            Ui.line(c, 767, 28, 777, 28, z > 1.01f ? Ui.ink : Ui.dkNameC, 2f);
            Ui.txtC(c, formatZoom(z), 808, 28, 13.5f, z > 1.01f ? Ui.acc : Ui.ink, Ui.SANS_B);

            Ui.P.setColor(z < 3.15f ? Ui.pillBg : Ui.track);
            c.drawCircle(844, 28, 13, Ui.P);
            Ui.line(c, 839, 28, 849, 28, z < 3.15f ? Ui.acc : Ui.dkNameC, 2f);
            Ui.line(c, 844, 23, 844, 33, z < 3.15f ? Ui.acc : Ui.dkNameC, 2f);

            Ui.txtC(c, "×", 916, 28, 22, Ui.ink, Ui.SANS);
            Ui.txtL(c, ts, 23, 28, 17, Ui.ink, Ui.SANS_B);
            Ui.txtLS(c, hint, 480 - hw / 2f, 515, 12, Ui.lblC, Ui.SANS, 1);
        } else if (stalled) {
            String hint = "画面停滞，正在重连…";
            float hw = Ui.width(hint, 12, Ui.SANS, 1);
            Ui.P.setShader(null);
            Ui.P.setStyle(Paint.Style.FILL);
            Ui.P.setColor(Ui.cardBg);
            Ui.P.setAlpha(228);
            Ui.R.set(480 - hw / 2f - 14, 498, 480 + hw / 2f + 14, 530);
            c.drawRoundRect(Ui.R, 16, 16, Ui.P);
            Ui.P.setAlpha(255);
            Ui.txtLS(c, hint, 480 - hw / 2f, 515, 12, Ui.lblC, Ui.SANS, 1);
        }
    }

    private static String formatZoom(float z) {
        if (z < 1.05f) return "1×";
        String s = String.format(java.util.Locale.US, "%.1f", z);
        if (s.endsWith(".0")) s = s.substring(0, s.length() - 2);
        return s + "×";
    }

    private static void parse() {
        String j = fresh;
        if (j == null) return;
        fresh = null;
        try {
            JSONArray a = new JSONObject(j).optJSONArray("wins");
            int n = a == null ? 0 : a.length();
            Win[] nw = new Win[n];
            for (int i = 0; i < n; i++) {
                JSONObject o = a.getJSONObject(i);
                nw[i] = new Win(o.optLong("h", 0), o.optString("t", "?"));
            }
            wins = nw;
        } catch (Exception ignored) { }
    }

    private static String ellipsize(String s, float maxW) {
        if (Ui.width(s, 18, Ui.SANS, 0) <= maxW) return s;
        String tail = "…";
        int lo = 0, hi = s.length();
        while (lo < hi) {
            int mid = (lo + hi + 1) >> 1;
            if (Ui.width(s.substring(0, mid) + tail, 18, Ui.SANS, 0) <= maxW) lo = mid;
            else hi = mid - 1;
        }
        return s.substring(0, lo) + tail;
    }
}
