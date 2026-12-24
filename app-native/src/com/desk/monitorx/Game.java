package com.desk.monitorx;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.util.Log;

/**
 * 游戏页（规格 §7-C，7 项）。海报做沉浸背景，信息压在下半屏。
 *
 * 帧率波浪用中点二次贝塞尔平滑 + 60 槽横向滚动：
 * 前端是「1 Hz 跳一格」，这里改成每秒插值，看起来是连续流动的（规格 §6.2 #9）。
 */
public final class Game {
    private static final float HDR_X = 52.8f, HDR_Y = 20.52f, HDR_W = 854.4f;
    private static final float FPS_Y = 56.69f, FPS_H = 162;
    private static final float HIST_X = 52.8f, HIST_Y = 229.5f, HIST_W = 854.4f, HIST_H = 64.8f;
    private static final float GRID_X = 52.8f, GRID_Y = 305.09f, GRID_W = 854.4f;
    private static final float BIG_W = 412.67f, BIG_H = 92, SM_W = 265.38f, SM_H = 40, CELL_GAP = 29.05f;
    private static final float NET_Y = 502.11f;

    private static final String MISS = "--";
    /** 缺测帧率（dashboard.html:2954 / :2418）。整页只有这一处用灰，gpCell 的 -- 仍走白。 */
    private static final int COL_MISS = 0xFF8A93AD;

    private final float[] hist = new float[60];
    private int histN = 0;
    private long histAt = 0;
    private float histShift = 0;      // 0..1，两帧之间把整条曲线左移一点，视觉上连续
    private long pktVer = -1;         // 已入槽的整包版本，保证一包只推一格（基线 :2957）

    private static float[] WXS = new float[60], WYS = new float[60], WVS = new float[60];

    private volatile Bitmap wall = null;
    private volatile String wallExe = "";
    private volatile boolean wallDone = false;
    private long wallAt = 0;

    private boolean animating = false;
    public boolean animating() { return animating; }

    /**
     * 轨道宽度走 800ms、告警色阶走 400ms（页面族的 transition:color .4s，dashboard.html:253）。
     * 色阶补间量化成 9 档：文字每档只栅格化一次，不这么钳就会在过渡期间把文字位图缓存刷穿。
     */
    private final An[] cellAn = {new An(0), new An(0), new An(0), new An(0),
                                 new An(0), new An(0), new An(0), new An(0)};
    private final An[] lvAn = {new An(0), new An(0), new An(0), new An(0),
                               new An(0), new An(0), new An(0), new An(0)};

    // 文本只在整包/整秒到达时重建：60fps 下每帧拼 18 个字符串纯属白扔对象
    private static final int T_FPS = 0, T_LOW = 1, T_FT = 2, T_PID = 3, T_DUR = 4,
            T_CT = 5, T_GT = 6, T_CL = 7, T_GL = 8, T_RAM = 9, T_CP = 10, T_GM = 11,
            T_V = 12, T_DN = 13, T_UP = 14, T_CLK = 15, T_NAME = 16;
    private final String[] txt = new String[17];
    private long txtVer = -1, txtSec = -1;
    private double durKey = -1;

    private float tagR = HDR_X + 60;

    public Game() {
        for (int i = 0; i < txt.length; i++) txt[i] = MISS;
        clearHist();
    }

    public void tick(Data d, long now) {
        String exe = d.gameExe == null ? "" : d.gameExe;
        if (!exe.equals(wallExe)) {                        // 基线 :2931-2935，换 exe 才重置，PID 抖动不清
            wallExe = exe;
            wallDone = false;
            wallAt = 0;
            clearHist();
            if (exe.isEmpty()) wall = null;                // 退出游戏模式：立刻回纯色底
            for (An a : cellAn) a.snap(0);
            for (An a : lvAn) a.snap(0);
        }
        // 壁纸允许周期性重拉：服务端换了搜图源、抓到更准的图之后，手机不用重装也能跟上
        long gap = wallDone ? 30000 : 1000;
        if (!exe.isEmpty() && now - wallAt >= gap) {
            wallAt = now;
            fetchWall(exe);
        }
        tickHist(d, now);
    }

    /** 面板页也推进帧率历史，让左下角游戏卡的波浪图跟游戏页是同一条曲线。 */
    public void tickHist(Data d, long now) {
        String exe = d.gameExe == null ? "" : d.gameExe;
        if (exe.isEmpty()) {                 // 不在游戏里：清掉上一局曲线，回面板不残留
            if (histN > 0) clearHist();
            return;
        }
        if (d.rxVer != pktVer) {
            pktVer = d.rxVer;
            histAt = now;
            pushHist(d.hasFps ? (float) d.fps : Float.NaN);  // 缺测也占一格，波浪在那里断口
        }
        histShift = histAt == 0 ? 0 : Math.min(1f, (now - histAt) / 1000f);
    }

    /** 拷贝最近 60 秒帧率历史与亚秒平移量（供左下角游戏卡波浪图绘制）。 */
    public int histCopy(float[] dst, float[] shiftOut) {
        int n = histN < dst.length ? histN : dst.length;
        for (int i = 0; i < n; i++) dst[i] = hist[i];
        if (shiftOut.length > 0) shiftOut[0] = histShift;
        return n;
    }

    private void clearHist() {
        for (int i = 0; i < hist.length; i++) hist[i] = Float.NaN;
        histN = 0;
        histShift = 0;
        histAt = 0;
    }

    private void pushHist(float v) {
        if (histN == hist.length) {
            System.arraycopy(hist, 1, hist, 0, hist.length - 1);
            histN--;
        }
        hist[histN] = v;
        histN++;
    }

    /** 旧海报留到新图就位再换（基线 :2929 的「避免加载空窗」），拉不到就退回纯色底，不贴别人家的图。 */
    private void fetchWall(final String exe) {
        new Thread(() -> {
            Bitmap bm = null;
            int n = 0;
            String err = null;
            try {
                byte[] b = Net.httpBytes("/api/game/wall?k=" + Net.enc(exe), 8000);
                n = b == null ? 0 : b.length;
                if (n >= 512) {
                    // 画质优先：ARGB_8888 原尺寸解码，海报渐变不再有色带
                    BitmapFactory.Options op = new BitmapFactory.Options();
                    op.inPreferredConfig = Bitmap.Config.ARGB_8888;
                    bm = BitmapFactory.decodeByteArray(b, 0, b.length, op);
                }
            } catch (Exception e) {
                err = e.getClass().getSimpleName() + ": " + e.getMessage();
            }
            // 海报拉不到只剩一块纯色底，用户看不出是没图还是没连上，这里必须留痕
            if (bm == null) Log.w("MonitorX", "游戏海报没有就位（" + exe + "）："
                    + (err != null ? err : n + "B" + (n == 0 ? " 空响应/非 200" : " 解码失败")));
            if (!exe.equals(wallExe)) return;              // 期间换游戏了，这张作废
            wall = bm;
            wallDone = true;
        }, "wall").start();
    }

    public void draw(Canvas c, Data d, long now) {
        animating = false;
        texts(d, now);
        bg(c);
        poster(c);
        shade(c);
        header(c);
        fpsBlock(c, d);
        wave(c);
        cells(c, d, now);
        net(c);
        boolean busy = false;
        for (int i = 0; i < cellAn.length; i++) if (cellAn[i].busy() || lvAn[i].busy()) busy = true;
        // 有 fps 数据时历史曲线在持续左移，本来就该每帧重画
        animating = (histN > 0 && histShift < 1f) || busy;
    }

    private void texts(Data d, long now) {
        long sec = now / 1000L;
        if (sec == txtSec && d.rxVer == txtVer) return;
        boolean slow = sec != txtSec;                       // 时长/时钟按秒走，其余跟整包
        txtVer = d.rxVer;
        txtSec = sec;
        txt[T_FPS] = d.hasFps ? String.valueOf(Math.round(d.fps)) : MISS;
        txt[T_LOW] = valid(d.fps1low) ? String.valueOf(Math.round(d.fps1low)) : MISS;
        txt[T_FT] = valid(d.frameMs) ? Panel.f1(d.frameMs) + "ms" : MISS;
        txt[T_PID] = valid(d.gamePid) ? String.valueOf(d.gamePid) : MISS;
        if (slow || durKey != d.gameStart) {                  // 开新局要立刻换文本，不等整秒
            durKey = d.gameStart;
            txt[T_DUR] = d.gameStart > 0 ? dur(nowSec() - d.gameStart) : MISS;
        }
        txt[T_CT] = valid(d.cpuTemp) ? Math.round(d.cpuTemp) + "°C" : MISS;
        txt[T_GT] = valid(d.gpuTemp) ? Math.round(d.gpuTemp) + "°C" : MISS;
        txt[T_CL] = valid(d.cpu) ? Math.round(d.cpu) + "%" : MISS;
        txt[T_GL] = valid(d.gpuLoad) ? Math.round(d.gpuLoad) + "%" : MISS;
        txt[T_RAM] = valid(d.ramPct) ? Math.round(d.ramPct) + "%" : MISS;
        txt[T_CP] = valid(d.cpuPower) ? Panel.f1(d.cpuPower) + "W" : MISS;
        txt[T_GM] = valid(d.gpuMemUsed) ? Panel.f1(d.gpuMemUsed) + "G" : MISS;
        txt[T_V] = valid(d.cpuVolt) ? Panel.f3(d.cpuVolt) + "V" : MISS;
        txt[T_DN] = "↓ " + (valid(d.netDown) ? Panel.f2(d.netDown) : MISS) + " Mbps";
        txt[T_UP] = "↑ " + (valid(d.netUp) ? Panel.f2(d.netUp) : MISS) + " Mbps";
        if (slow || txt[T_CLK] == null) {
            java.util.Calendar cal = java.util.Calendar.getInstance();
            txt[T_CLK] = Panel.p2(cal.get(java.util.Calendar.HOUR_OF_DAY)) + ":"
                    + Panel.p2(cal.get(java.util.Calendar.MINUTE));
        }
        String nm = d.gameName == null || d.gameName.isEmpty() ? MISS : d.gameName;
        txt[T_NAME] = Ui.ellipsize(nm, 427.2f, 19, Ui.SANS);   // .gpname max-width:50%
    }

    /** 基线口径是 val == null（gpCell，dashboard.html:2639）；这里用「非负有限数」，顺带兜住 -1 哨兵。 */
    private static boolean valid(double v) { return v >= 0 && !Double.isInfinite(v); }
    private static boolean valid(int v) { return v > 0; }

    private Bitmap bgCache;
    private LinearGradient shadeG;
    private static final android.graphics.RectF WALL_DST = new android.graphics.RectF();
    private static final Paint.FontMetrics GFM = new Paint.FontMetrics();
    private static final Paint PW = new Paint(Paint.FILTER_BITMAP_FLAG);

    private void bg(Canvas c) {
        if (bgCache == null) {
            float px = Math.max(1f, Ui.pxScale);
            bgCache = Bitmap.createBitmap(Math.round(960 * px), Math.round(540 * px), Bitmap.Config.ARGB_8888);
            Canvas bc = new Canvas(bgCache);
            bc.setDensity(Bitmap.DENSITY_NONE);
            bc.scale(px, px);
            float rad = (float) Math.toRadians(160);
            float dx = (float) Math.sin(rad), dy = (float) -Math.cos(rad);
            float len = Math.abs(dx) * 960 + Math.abs(dy) * 540;
            LinearGradient g = new LinearGradient(480 - dx * len / 2, 270 - dy * len / 2,
                    480 + dx * len / 2, 270 + dy * len / 2,
                    new int[]{0xFF151D31, 0xFF1F2B4A, 0xFF121A2B}, new float[]{0f, 0.52f, 1f}, Shader.TileMode.CLAMP);
            Ui.shader(g);
            Ui.P.setStyle(Paint.Style.FILL);
            bc.drawRect(0, 0, 960, 540, Ui.P);
            Ui.shader(new RadialGradient(192, 0, 520,
                    new int[]{0x386096FF, 0x00000000}, new float[]{0f, 1f}, Shader.TileMode.CLAMP));
            bc.drawRect(0, 0, 960, 540, Ui.P);
            Ui.P.setShader(null);
        }
        int bgSave = c.save();
        c.scale(1f / Ui.pxScale, 1f / Ui.pxScale);   // 底图按物理像素烘焙，1:1 blit
        c.drawBitmap(bgCache, 0, 0, null);
        c.restoreToCount(bgSave);
    }

    private void poster(Canvas c) {
        Bitmap w = wall;
        if (w == null) return;
        float sw = w.getWidth(), sh = w.getHeight();
        float k = Math.max(960f / sw, 540f / sh);
        float dw = sw * k, dh = sh * k;
        float left = (960 - dw) / 2f;
        // background-position: center 22%
        float top = -(dh - 540) * 0.22f;
        // 单张图叠透明度直接给画笔就行：saveLayerAlpha 每帧多开一块全屏离屏面
        PW.setAlpha((int) (0.72f * 255));
        WALL_DST.set(left, top, left + dw, top + dh);
        c.drawBitmap(w, null, WALL_DST, PW);
    }

    private void shade(Canvas c) {
        // 原来把这条半透明渐变烘进一张 RGB_565 位图：565 没有 alpha 通道，烘完等于
        // 一整张不透明黑幕，海报被它盖得一点不剩。渐变本身很便宜，直接逐帧画就行。
        if (shadeG == null) {
            shadeG = new LinearGradient(0, 0, 0, 540, new int[]{
                    0x4D080C18, 0x0A080C18, 0x14080C18, 0x57080C18, 0x9E060912, 0xEB04060E},
                    new float[]{0f, 0.26f, 0.46f, 0.56f, 0.70f, 1f}, Shader.TileMode.CLAMP);
        }
        Ui.shader(shadeG);
        Ui.P.setStyle(Paint.Style.FILL);
        c.drawRect(0, 0, 960, 540, Ui.P);
        Ui.P.setShader(null);
    }

    private void header(Canvas c) {
        float cy = HDR_Y + 13;
        // GAME 标签
        String tag = "GAME";
        float tw = Ui.width(tag, 13, Ui.SANS_B, 2.5f) + 20;
        tagR = HDR_X + tw;
        Ui.shader(Ui.hshader(HDR_X, tw, 0xFFFF3D6E, 0xFFB3123F));
        Ui.P.setStyle(Paint.Style.FILL);
        Ui.R.set(HDR_X, HDR_Y, tagR, HDR_Y + 23);
        c.drawRoundRect(Ui.R, 3, 3, Ui.P);
        Ui.P.setShader(null);
        Ui.txtLS(c, tag, HDR_X + 10, cy, 13, 0xFFFFFFFF, Ui.SANS_B, 2.5f);
        Ui.txtL(c, txt[T_NAME], tagR + 12, cy, 19, 0xFFFFFFFF, Ui.SANS);
        Ui.txtR(c, txt[T_CLK], HDR_X + HDR_W, cy, 18, 0xFFE2EBFF, Ui.MONO_B);
    }

    private void fpsBlock(Canvas c, Data d) {
        float midY = FPS_Y + FPS_H / 2f;
        int col = !d.hasFps ? COL_MISS
                : (d.fps < 35 ? Ui.GAME_FPS_BAD : (d.fps < 60 ? Ui.GAME_FPS_WARN : Ui.GAME_FPS_GOOD));
        String f = txt[T_FPS];
        float fs = 84;
        Ui.PT.setShader(null);
        Ui.PT.setTypeface(Ui.MONO_B);
        Ui.PT.setTextSize(fs);
        Ui.PT.setTextAlign(Paint.Align.LEFT);
        Ui.PT.setLetterSpacing(-2f / fs);   // .gpfpsbig b { letter-spacing:-2px }
        Ui.PT.getFontMetrics(GFM);   // 复用度量对象，别每帧 new
        float baseline = midY - (GFM.ascent + GFM.descent) / 2f;
        Ui.PT.setColor(col);
        c.drawText(f, HDR_X + 5, baseline, Ui.PT);
        float fw = Ui.PT.measureText(f);
        Ui.txtLS(c, "FPS", HDR_X + 5 + fw + 8, midY, 16, 0xFFC2D1F5, Ui.SANS_B, 3f);

        // 右侧四项：基线 .gpmrow b 恒定 #ffffff（:2960-2964 不改色），缺值只换文本
        float rx = HDR_X + HDR_W;
        float ry = midY - 62;
        metaRow(c, rx, ry, "1% Low", txt[T_LOW]);
        metaRow(c, rx, ry + 27, "帧时间", txt[T_FT]);
        metaRow(c, rx, ry + 54, "PID", txt[T_PID]);
        metaRow(c, rx, ry + 81, "本局", txt[T_DUR]);
    }

    private void metaRow(Canvas c, float right, float cy, String k, String v) {
        Ui.txtR(c, k, right - 100, cy, 15, 0xFFC6D4F6, Ui.SANS);
        Ui.txtR(c, v, right, cy, 18, 0xFFFFFFFF, Ui.MONO_B);
    }

    private void wave(Canvas c) {
        // canvas 内部是 608×40，再被拉伸到 854.4×64.8（与前端一致）
        int save = c.save();
        c.translate(HIST_X, HIST_Y);
        c.scale(HIST_W / 608f, HIST_H / 40f);
        float W = 608, H = 40, STEP = W / 59f;

        float mx = 0;
        for (int i = 0; i < histN; i++) if (hist[i] > mx) mx = hist[i];
        float range = Math.max(90, (float) Math.ceil(mx * 1.08 / 60) * 60);

        // 基线 + 两条刻度线
        Ui.hline(c, 0, W, H - 1, 0x4DAAC0E6, 1);
        Ui.PT.setShader(null);
        Ui.PT.setTypeface(Ui.MONO_B);
        Ui.PT.setTextSize(8);
        Ui.PT.setTextAlign(Paint.Align.LEFT);
        Ui.PT.setLetterSpacing(0f);
        Ui.PT.getFontMetrics(GFM);
        float mid = -(GFM.ascent + GFM.descent) / 2f;   // 对齐 canvas 的 textBaseline:'middle'
        for (int gi = 0; gi < 2; gi++) {
            float gv = gi == 0 ? Math.round(range / 2) : range;
            float gy = H - 2 - (gv / range) * (H - 6);
            Ui.hline(c, 0, W, gy, 0x21AAC0E6, 1);
            Ui.PT.setColor(0x999DB1E6);
            c.drawText(String.valueOf((int) gv), 3, (gi == 0 ? gy - 6 : Math.max(2, gy - 6)) + mid, Ui.PT);
        }
        Ui.PT.setColor(0x999DB1E6);
        c.drawText("0", 3, H - 7 + mid, Ui.PT);

        if (histN < 1) { c.restoreToCount(save); return; }

        // 收集有效点：最新在右，按 histShift 做亚秒平移；缺测格不入库，段间距随之拉开
        int n = histN;
        if (WXS.length < n) { WXS = new float[n]; WYS = new float[n]; WVS = new float[n]; }
        float[] xs = WXS, ys = WYS, vs = WVS;
        int m = 0;
        for (int i = 0; i < n; i++) {
            float v = hist[i];
            if (!(v > 0)) continue;
            float x = (59 - (n - 1 - i)) * STEP - histShift * STEP;
            xs[m] = x;
            ys[m] = H - 2 - Math.min(1, v / range) * (H - 6);
            vs[m] = v;
            m++;
        }
        if (m == 0) { c.restoreToCount(save); return; }

        // 分段（断口 > 1.6 格就断开）
        int start = 0;
        for (int i = 1; i <= m; i++) {
            if (i == m || xs[i] - xs[i - 1] > STEP * 1.6f) {
                seg(c, xs, ys, vs, start, i, H, STEP);
                start = i;
            }
        }
        c.restoreToCount(save);
    }

    private void seg(Canvas c, float[] xs, float[] ys, float[] vs, int from, int to, float H, float STEP) {
        int len = to - from;
        if (len <= 0) return;
        float sum = 0;
        for (int i = from; i < to; i++) sum += vs[i];
        float avg = sum / len;
        int col = avg < 35 ? Ui.GAME_FPS_BAD : (avg < 60 ? Ui.GAME_FPS_WARN : Ui.GAME_FPS_GOOD);
        int fill = avg < 35 ? 0x24FF5A5A : (avg < 60 ? 0x24FFC94D : 0x244DFF88);

        if (len < 2) {
            Ui.P.setShader(null);
            Ui.P.setColor(col);
            c.drawCircle(xs[from], ys[from], 2, Ui.P);
            return;
        }
        // 面积
        Ui.PATH.reset();
        Ui.PATH.moveTo(xs[from], H - 1);
        for (int i = from; i < to; i++) Ui.PATH.lineTo(xs[i], ys[i]);
        Ui.PATH.lineTo(xs[to - 1], H - 1);
        Ui.PATH.close();
        Ui.P.setShader(null);
        Ui.P.setStyle(Paint.Style.FILL);
        Ui.P.setColor(fill);
        c.drawPath(Ui.PATH, Ui.P);

        // 平滑曲线（中点二次贝塞尔）
        Ui.PATH.reset();
        Ui.PATH.moveTo(xs[from], ys[from]);
        for (int i = from + 1; i < to - 1; i++) {
            float xc = (xs[i] + xs[i + 1]) / 2f, yc = (ys[i] + ys[i + 1]) / 2f;
            Ui.PATH.quadTo(xs[i], ys[i], xc, yc);
        }
        Ui.PATH.lineTo(xs[to - 1], ys[to - 1]);
        Ui.PS.setShader(null);
        Ui.PS.setStyle(Paint.Style.STROKE);
        Ui.PS.setColor(col);
        Ui.PS.setStrokeWidth(2);
        Ui.PS.setStrokeJoin(Paint.Join.ROUND);
        c.drawPath(Ui.PATH, Ui.PS);

        Ui.P.setColor(col);
        c.drawCircle(xs[to - 1], ys[to - 1], 2.5f, Ui.P);
    }

    // ══ 数据卡 ═════════════════════════════════════════
    private void cells(Canvas c, Data d, long now) {
        double gmTot = d.gpuMemTotal > 0 ? d.gpuMemTotal : 8;
        // 两个大卡
        bigCell(c, GRID_X, GRID_Y, "CPU 温度", txt[T_CT], d.cpuTemp, cellAn[0], lvAn[0],
                0, 100, 85, 95, 0, 0, now);
        bigCell(c, GRID_X + BIG_W + CELL_GAP, GRID_Y, "GPU 温度", txt[T_GT], d.gpuTemp, cellAn[1], lvAn[1],
                0, 100, 85, 95, 1, 1, now);

        float y2 = GRID_Y + BIG_H + 7;
        smCell(c, GRID_X, y2, "CPU 负载", txt[T_CL], d.cpu, cellAn[2], lvAn[2],
                0, 100, 90, 98, 0, 2, now);
        smCell(c, GRID_X + SM_W + CELL_GAP, y2, "GPU 负载", txt[T_GL], d.gpuLoad, cellAn[3], lvAn[3],
                0, 100, 90, 98, 1, 3, now);
        smCell(c, GRID_X + (SM_W + CELL_GAP) * 2, y2, "内存占用", txt[T_RAM], d.ramPct, cellAn[4], lvAn[4],
                0, 100, 88, 95, 2, 4, now);
        float y3 = y2 + SM_H + 7;
        // 功耗/电压是绝对量：warn 传负数表示不参与配色（基线 gpCell 的 warn/hot = null）
        smCell(c, GRID_X, y3, "CPU 功耗", txt[T_CP], d.cpuPower, cellAn[5], lvAn[5],
                0, 150, -1, -1, 0, 2, now);
        smCell(c, GRID_X + SM_W + CELL_GAP, y3, "显存占用", txt[T_GM], d.gpuMemUsed, cellAn[6], lvAn[6],
                0, gmTot, gmTot * 0.85, gmTot * 0.95, 1, 3, now);
        smCell(c, GRID_X + (SM_W + CELL_GAP) * 2, y3, "CPU 电压", txt[T_V], d.cpuVolt, cellAn[7], lvAn[7],
                0.8, 1.5, -1, -1, 2, 4, now);
    }

    /** 轨道目标值：缺测钳到 0（基线 gpCell 在 val==null 时把 width 写成 0%）。 */
    private static float rail(An a, double v, long now) {
        a.set(valid(v) ? (float) v : 0f, 800, now);
        return a.value(now);
    }

    /** 色阶梯度走 400ms，返回 0..8 的量化档；warn<0 表示这一格不参与配色。 */
    private static int level(An a, double v, long now, double warn, double hot) {
        float lv = 0;
        if (warn >= 0 && valid(v)) lv = v >= hot ? 2 : (v >= warn ? 1 : 0);
        a.set(lv, 400, now);
        return Math.round(Math.max(0f, Math.min(2f, a.value(now))) * 4f);
    }

    private void bigCell(Canvas c, float x, float y, String lab, String val, double v,
                         An ra, An la, double lo, double hi, double warn, double hot,
                         int grp, int geo, long now) {
        Ui.rr(c, x, y, x + BIG_W, y + BIG_H, 8, 0x94060A14);
        Ui.rrs(c, x, y, x + BIG_W, y + BIG_H, 8, 0x21FFFFFF, 1);
        int st = level(la, v, now, hi > lo ? warn : -1, hot);
        dot(c, x + 13 + 2.5f, y + 10 + 6, grp);
        Ui.txtLS(c, lab, x + 13 + 11, y + 10 + 6, 12, LC[st], Ui.SANS, 1.6f);
        Ui.PT.setShader(null);
        Ui.PT.setTypeface(Ui.MONO_B);
        Ui.PT.setTextSize(40);
        Ui.PT.setTextAlign(Paint.Align.LEFT);
        Ui.PT.setLetterSpacing(0f);
        Ui.PT.setColor(VC[st]);
        c.drawText(val, x + 13, y + 10 + 12 + 34, Ui.PT);
        // 细轨
        float rx = x + 13, rw = BIG_W - 26, ry = y + BIG_H - 8 - 4;
        Ui.rr(c, rx, ry, rx + rw, ry + 4, 2, 0x21FFFFFF);
        railBar(c, rx, ry, rw, 4, 2, rail(ra, v, now), lo, hi, geo, grp, st);
    }

    private void smCell(Canvas c, float x, float y, String lab, String val, double v,
                        An ra, An la, double lo, double hi, double warn, double hot,
                        int grp, int geo, long now) {
        Ui.rr(c, x, y, x + SM_W, y + SM_H, 8, 0x94060A14);
        Ui.rrs(c, x, y, x + SM_W, y + SM_H, 8, 0x21FFFFFF, 1);
        int st = level(la, v, now, hi > lo ? warn : -1, hot);
        dot(c, x + 12 + 2.5f, y + 8 + 7, grp);
        Ui.txtLS(c, lab, x + 12 + 11, y + 8 + 7, 11, LC[st], Ui.SANS, 1.2f);
        Ui.txtR(c, val, x + SM_W - 12, y + 8 + 7, 17, VC[st], Ui.MONO_B);
        float rx = x + 12, rw = SM_W - 24, ry = y + SM_H - 6 - 3;
        Ui.rr(c, rx, ry, rx + rw, ry + 3, 1.5f, 0x21FFFFFF);
        railBar(c, rx, ry, rw, 3, 1.5f, rail(ra, v, now), lo, hi, geo, grp, st);
    }

    private static void railBar(Canvas c, float x, float y, float w, float h, float rad,
                                double rv, double lo, double hi, int geo, int grp, int st) {
        if (!(hi > lo) || Double.isNaN(rv)) return;
        float p = (float) Math.max(0, Math.min(100, (rv - lo) / (hi - lo) * 100));
        if (p <= 0.3f) return;
        Ui.shader(railGrad(geo, grp, x, w, st));
        Ui.P.setStyle(Paint.Style.FILL);
        Ui.R.set(x, y, x + w * p / 100f, y + h);
        c.drawRoundRect(Ui.R, rad, rad, Ui.P);
        Ui.P.setShader(null);
    }

    private void dot(Canvas c, float x, float y, int grp) {
        Ui.P.setShader(null);
        Ui.P.setStyle(Paint.Style.FILL);
        Ui.P.setColor(DOT[grp]);    // 基线 .warn/.hot 只改文本和轨道，不动 .gpdot
        c.drawCircle(x, y, 2.5f, Ui.P);
    }

    // 组色（.gpcell.cpu/.gpu/.sys）与阈值色（.warn/.hot，同特异性靠后者覆盖，dashboard.html:1164-1176）
    private static final int[] DOT = {0xFF6EA8FF, 0xFFB98CFF, 0xFF5FE3C8};
    private static final int[] LC = ramp3(0xFFB9C9EE, 0xFFFFC266, 0xFFFF8A8A);
    private static final int[] VC = ramp3(0xFFFFFFFF, 0xFFFFCC7A, 0xFFFF7B7B);
    private static final int[][] RGA = {
            ramp3(0xFF3F7FD6, 0xFFC9761F, 0xFFC22F4F),
            ramp3(0xFF7B52C9, 0xFFC9761F, 0xFFC22F4F),
            ramp3(0xFF2BA88F, 0xFFC9761F, 0xFFC22F4F)};
    private static final int[][] RGB = {
            ramp3(0xFF7FB4FF, 0xFFFFB454, 0xFFFF6B6B),
            ramp3(0xFFC39BFF, 0xFFFFB454, 0xFFFF6B6B),
            ramp3(0xFF6FF0D6, 0xFFFFB454, 0xFFFF6B6B)};

    /** 正常 → 警戒 → 过热 三级色阶按 1/4 档取样。 */
    private static int[] ramp3(int a, int b, int c) {
        int[] o = new int[9];
        for (int i = 0; i < 9; i++) {
            float t = i / 4f;
            o[i] = t < 1f ? mix(a, b, t) : mix(b, c, t - 1f);
        }
        return o;
    }

    private static int mix(int a, int b, float t) {
        int ar = a >> 16 & 255, ag = a >> 8 & 255, ab = a & 255;
        int br = b >> 16 & 255, bg = b >> 8 & 255, bb = b & 255;
        return (a & 0xFF000000) | ((int) (ar + (br - ar) * t) << 16)
                | ((int) (ag + (bg - ag) * t) << 8) | (int) (ab + (bb - ab) * t);
    }

    /**
     * 轨道渐变表：[几何槽*3+组色][档位]，每个槽首次用到时一次性烘 9 条。
     * 不能走 Ui.hshader —— 它的 key 只取 c0/c1 的红色字节，同几何不同色会撞缓存画出旧配色。
     */
    private static final LinearGradient[][] RGR = new LinearGradient[15][9];

    private static LinearGradient railGrad(int geo, int grp, float l, float w, int st) {
        int idx = geo * 3 + grp;
        LinearGradient[] row = RGR[idx];
        if (row[0] == null) {
            int[] ca = RGA[grp], cb = RGB[grp];
            for (int i = 0; i < row.length; i++)
                row[i] = new LinearGradient(l, 0, l + w, 0, ca[i], cb[i], Shader.TileMode.CLAMP);
        }
        return row[st];
    }

    private void net(Canvas c) {
        Ui.txtL(c, txt[T_DN], HDR_X, NET_Y + 9, 16, 0xFFD2DDF8, Ui.MONO_B);
        Ui.txtR(c, txt[T_UP], HDR_X + HDR_W, NET_Y + 9, 16, 0xFFD2DDF8, Ui.MONO_B);
    }

    // ══ 命中 ═══════════════════════════════════════════
    public static final int A_COLLAPSE = 1;

    /** @return 0 表示没点中控件。GAME 徽标等效基线的左滑收起（dashboard.html:2436-2452）。 */
    public int hit(float x, float y) {
        if (x >= HDR_X - 6 && x <= tagR + 6 && y >= HDR_Y - 6 && y <= HDR_Y + 29) return A_COLLAPSE;
        return 0;
    }

    private static long nowSec() { return System.currentTimeMillis() / 1000L; }

    /** 基线 fmtDur（dashboard.html:3418）：不满一小时永远带 m 段，45 秒是 0m45s。 */
    static String dur(double sec) {
        int v = (int) Math.max(0, sec);
        int h = v / 3600, m = v % 3600 / 60;
        if (h > 0) return h + "h" + Panel.p2(m) + "m";
        return m + "m" + Panel.p2(v % 60) + "s";
    }
}
