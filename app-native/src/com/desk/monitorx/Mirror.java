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
    private static volatile Bitmap frame = null;          // 当前镜像帧
    private static volatile long viewH = 0;               // 正在镜像的 hwnd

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
    private static float dnX, dnY, lastY;
    private static boolean dragging = false;
    private static int failN = 0;                 // 镜像连续拉图失败计数（窗口关了/断连）

    private static final int ROW_H = 36, ROW_Y0 = 118, VISIBLE = 11;

    private Mirror() { }

    public static void open() {
        if (want) return;
        want = true;
        mode = 0;
        scroll = 0;
        sFrom = slide;
        sTo = 1;
        sT0 = System.currentTimeMillis();
    }

    public static void close() {
        if (!want) return;
        want = false;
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

    public static void setFrame(byte[] jpeg) {
        if (jpeg == null) {
            // 连续 3 帧拉不到（约 1 秒）＝ 窗口已关或断连，自动退回窗口列表
            if (++failN >= 3 && mode == 1) {
                mode = 0;
                Bitmap old = frame;
                frame = null;
                if (old != null) old.recycle();
            }
            return;
        }
        failN = 0;
        Bitmap bm = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
        if (bm == null) return;
        Bitmap old = frame;
        frame = bm;
        if (old != null) old.recycle();
    }

    // ══ 触摸 ══

    public static void touch(int act, float x, float y) {
        if (act == MotionEvent.ACTION_DOWN) {
            dnX = x;
            dnY = y;
            lastY = y;
            dragging = false;
            return;
        }
        if (act == MotionEvent.ACTION_MOVE) {
            if (!dragging && Math.abs(y - dnY) > 8) dragging = true;
            if (dragging && mode == 0) {
                scroll = clampScroll(scroll - (y - lastY));
            }
            lastY = y;
            return;
        }
        if (act == MotionEvent.ACTION_CANCEL) return;

        // UP
        float dx = x - dnX, dy = y - dnY;
        if (dragging) return;
        if (mode == 0 && Math.abs(dy) > 8 && Math.abs(dy) > Math.abs(dx) * 0.8f) {
            scroll = clampScroll(scroll - dy);          // 无 MOVE 事件流的补位滚动
            return;
        }
        if (dx < -60 && Math.abs(dx) > Math.abs(dy) * 1.5f) {
            if (mode == 1) {
                mode = 0;                               // 镜像 → 列表
                Bitmap old = frame;
                frame = null;
                if (old != null) old.recycle();
            } else {
                close();                                // 列表 → 关闭
            }
            return;
        }
        if (x >= 725 && x <= 855 && y >= 24 && y <= 64) {
            // 整屏串流 = 整屏镜像（h=0），复用镜像的 JPEG 拉图管线
            viewH = 0;
            viewTitle = "整屏（电脑桌面）";
            failN = 0;
            mode = 1;
            return;
        }
        if ((x - 912) * (x - 912) + (y - 44) * (y - 44) <= 30 * 30) {
            close();
            return;
        }
        if (mode == 0) {
            int row = (int) Math.floor((y - ROW_Y0 + scroll) / ROW_H);
            if (row >= 0 && row < wins.length && y > 106 && y < 524) {
                viewH = wins[row].h;
                viewTitle = wins[row].t;
                failN = 0;
                mode = 1;
            }
        }
    }

    private static float clampScroll(float v) {
        return Math.max(0, Math.min(v, Math.max(0, wins.length - VISIBLE) * ROW_H));
    }

    // ══ 绘制 ══

    public static void draw(Canvas c, long now) {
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
        c.translate(0, (1 - slide) * Ui.H);
        Ui.drawBackground(c);

        if (mode == 1) {
            drawView(c);
        } else {
            drawList(c);
        }
        c.restoreToCount(save);
    }

    /** 顶栏右侧的「整屏串流」按钮（725..855, 24..64），列表态与镜像态共用。 */
    private static void drawStreamBtn(Canvas c) {
        Ui.rr(c, 725, 24, 855, 64, 10, Ui.dark ? 0x26FFFFFF : 0x14000000);
        Ui.rrs(c, 725, 24, 855, 64, 10, Ui.cardBorder, 1.2f);
        Ui.txtC(c, "整屏串流", 790, 44, 15, Ui.ink, Ui.SANS);
    }

    /** 窗口列表态。 */
    private static void drawList(Canvas c) {
        Ui.txtL(c, "窗口镜像", 36, 46, 24, Ui.ink, Ui.SANS_B);
        drawStreamBtn(c);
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
    private static void drawView(Canvas c) {
        Ui.txtL(c, ellipsize(viewTitle, 700), 36, 46, 20, Ui.ink, Ui.SANS_B);
        drawStreamBtn(c);
        Ui.txtC(c, "×", 912, 44, 26, Ui.dkNameC, Ui.SANS);

        Bitmap bm = frame;
        if (bm != null) {
            // 等比放进 (30..930, 72..516)
            float aw = 900, ah = 444;
            float s = Math.min(aw / bm.getWidth(), ah / bm.getHeight());
            float w = bm.getWidth() * s, h = bm.getHeight() * s;
            float l = 480 - w / 2f, t = 72 + (ah - h) / 2f;
            Ui.R.set(l, t, l + w, t + h);
            Ui.P.setStyle(Paint.Style.FILL);
            Ui.P.setShader(null);
            Ui.P.setAlpha(255);
            c.drawBitmap(bm, null, Ui.R, Ui.P);
            Ui.rrs(c, l, t, l + w, t + h, 6, Ui.cardBorder, 1.2f);
        } else {
            String e = "正在连接…";
            float w = Ui.width(e, 15, Ui.SANS, 0);
            Ui.txtL(c, e, 480 - w / 2f, 300, 15, Ui.dkNameC, Ui.SANS);
        }

        String hint = "左滑选其他窗口   ·   点 × 返回";
        float hw = Ui.width(hint, 12, Ui.SANS, 1);
        Ui.txtLS(c, hint, 480 - hw / 2f, 533, 12, Ui.lblC, Ui.SANS, 1);
    }

    private static void parse() {
        String j = fresh;
        if (j == null) return;
        fresh = null;
        try {
            JSONArray a = new JSONObject(j).optJSONArray("wins");
            int n = a == null ? 0 : a.length();
            Win[] nw = new Win[n + 1];
            nw[0] = new Win(0, "整屏（电脑桌面）");       // h=0 = 服务端整屏串流
            for (int i = 0; i < n; i++) {
                JSONObject o = a.getJSONObject(i);
                nw[i + 1] = new Win(o.optLong("h", 0), o.optString("t", "?"));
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
