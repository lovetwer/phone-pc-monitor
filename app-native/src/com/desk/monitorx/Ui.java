package com.desk.monitorx;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;

/**
 * 主题、调色板、绘制基元。
 *
 * 所有数值都来自对 dashboard.html 的实测（960×540 逻辑坐标 = CSS 像素 ×1），
 * 不是估的：见 _tools/geom4.json 的元素树导出。
 */
public final class Ui {
    public static final float W = 960f, H = 540f;

    public static boolean dark = autoDark();

    /**
     * 初值就按设置/时段定色：写死 true 会让浅色用户首帧闪一次深色。
     * 这是主题判定的唯一真值源 —— Renderer 的 30 秒时段检查、设置页的主题三键、
     * 面板时钟的单击切换都必须走这里，否则改了 Cfg.themeForce 却没人调
     * setTheme()，调色板要等到下一次时段检查才翻（实测能拖满 30 秒）。
     */
    public static boolean autoDark() {
        int f = Cfg.get().themeForce;
        if (f == 1) return true;
        if (f == 2) return false;
        int h = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY);
        return h >= 19 || h < 7;
    }

    /** 物理像素 / 逻辑像素（Renderer.layout 写入），铬层位图按这个分辨率烘焙。 */
    public static float pxScale = 2f;
    /** 主题代数：setTheme 真正切换时 +1，铬层据此重烘。 */
    public static int themeVer = 0;

    // ── 语义色（TVALS，来自页面 themeRead()）──
    public static int ink, mut, unitC, face, dialLine, tickMaj, tickMin, track, win, line2, acc, clay, crit;
    public static int bezelBg, bezelBorder, cardBg, cardBorder;
    public static int pillBg, pillBorder, pillText, dotColor;
    public static int pillOffBg, pillOffBorder, pillOffText, dotOff, ringOn, ringOff;
    public static int hotU, dkTot, satA, satB;          // .val.hot u / .dk .n .tot / .sat 渐变
    public static int subC, dkNameC, lblC;              // .sub/.cn/.netvals u、.dk .m、.lbl/.spec .k
    public static int pageA, pageB, pageC;          // 页面渐变三段
    public static int glow1, glow2;                  // 两处径向柔光
    public static int dotColorPage;                  // 点阵纹理
    public static int alertA, alertB, alertText;
    public static int shadowNear, shadowFar;         // 卡片两层投影（.bezel/.rail-bar box-shadow）

    // 色阶：绿 → 黄 → 橙 → 红（LV_LIGHT / LV_DARK）
    public static final int[][] LV_L = {
            {0xFF4AA877, 0xFF0F7444}, {0xFFE8C766, 0xFFC19A1F},
            {0xFFEFA856, 0xFFD0720F}, {0xFFE8796C, 0xFFC92F22}};
    public static final int[][] LV_D = {
            {0xFF57C48C, 0xFF1E9A5F}, {0xFFE8C766, 0xFFCFA42A},
            {0xFFEFA856, 0xFFE07D16}, {0xFFE8796C, 0xFFD63B2F}};
    /** 弧线外发光（GLOW，深浅共用）：rgba(74,168,119,.20) / (224,192,90,.20) / (239,168,86,.20) / (232,121,108,.22)。 */
    public static final int[] GLOW = {0x334AA877, 0x33E0C05A, 0x33EFA856, 0x38E8796C};
    /** body.alarm #stage 的 alarmpulse 描边色：rgba(236,65,65,0.92)。 */
    public static final int ALARM_RING = 0xEBEC4141;

    // 音乐页 / 游戏页固定配色
    public static final int MUSIC_RED = 0xFFEC4141;
    public static final int MUSIC_GRAY = 0xFF9A9A9A;
    public static final int MUSIC_TEXT = 0xFF2B2B2B;
    public static final int MUSIC_SUB = 0xFF9A9A9A;
    public static final int GAME_FPS_GOOD = 0xFF4DFF88;
    public static final int GAME_FPS_WARN = 0xFFFFC94D;
    public static final int GAME_FPS_BAD = 0xFFFF5A5A;

    public static final Typeface SANS = Typeface.create("sans-serif", Typeface.NORMAL);
    public static final Typeface SANS_B = Typeface.create("sans-serif", Typeface.BOLD);
    public static final Typeface SANS_M = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    public static final Typeface MONO = Typeface.create("monospace", Typeface.NORMAL);
    public static final Typeface MONO_B = Typeface.create("monospace", Typeface.BOLD);

    // 绘制用对象全部常驻，绘制循环里不 new
    // FILTER：封面/底图全是高分辨率位图，缩放采样必须开双线性，否则缩到位会闪烁锯齿
    public static final Paint P = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    public static final Paint PS = new Paint(Paint.ANTI_ALIAS_FLAG);
    public static final Paint PT = new Paint(Paint.ANTI_ALIAS_FLAG);
    public static final RectF R = new RectF();
    public static final Path PATH = new Path();
    public static final float[] PTS = new float[256];

    private static Bitmap bg;
    private static int bgPx;
    private static boolean inited;

    // 着色器缓存：绘制循环里严禁 new（一帧 40+ 个 LinearGradient 会把堆吃穿）
    // 上限要容得下色阶过渡期的中间色（每档量化到 1/5，同时最多约 60 个组合）。
    // 原来是 HashMap + 拼位段 key，颜色只留了红色字节，仅绿/蓝不同的两档会共用同一条渐变；
    // 改成和 dshader 一样的定长数组精确比对，顺带省掉每次 get 的 Long 装箱。
    private static final int SH_MAX = 128;
    private static final int[] HK = new int[SH_MAX * 4], VK = new int[SH_MAX * 4];
    private static final LinearGradient[] HG = new LinearGradient[SH_MAX], VG = new LinearGradient[SH_MAX];
    private static int hgN, vgN;

    /**
     * 上渐变前把画笔 alpha 归位。
     *
     * Ui.P 是全 app 共用的一支画笔，而画笔 alpha 会乘进渐变里：Music.circleBtn 这类
     * 「半透明填充」把它留在 0x14（8%）上，下一次 setShader 画整屏背景时就只剩 8% 的
     * 浓度 —— 音乐页烘出来是一张黑底，标题（#2b2b2b）直接看不见。渐变自己带 alpha，
     * 所以走渐变的绘制必须从 255 开始。
     */
    public static void shader(Shader s) {
        P.setAlpha(255);
        P.setShader(s);
    }

    /** 水平双色渐变（轨道用），按 (起点, 宽度, 色对) 缓存。 */
    public static LinearGradient hshader(float l, float w, int c0, int c1) {
        int a = Math.round(l * 4), b = Math.round(w * 4);
        for (int i = 0; i < hgN; i++) {
            int o = i * 4;
            if (HK[o] == a && HK[o + 1] == b && HK[o + 2] == c0 && HK[o + 3] == c1) return HG[i];
        }
        if (hgN == SH_MAX) hgN = 0;
        int o = hgN * 4;
        HK[o] = a; HK[o + 1] = b; HK[o + 2] = c0; HK[o + 3] = c1;
        HG[hgN] = new LinearGradient(l, 0, l + w, 0, c0, c1, Shader.TileMode.CLAMP);
        return HG[hgN++];
    }

    /** 垂直双色渐变（内存格/表盘弧用）。 */
    public static LinearGradient vshader(float t, float h, int c0, int c1) {
        int a = Math.round(t * 4), b = Math.round(h * 4);
        for (int i = 0; i < vgN; i++) {
            int o = i * 4;
            if (VK[o] == a && VK[o + 1] == b && VK[o + 2] == c0 && VK[o + 3] == c1) return VG[i];
        }
        if (vgN == SH_MAX) vgN = 0;
        int o = vgN * 4;
        VK[o] = a; VK[o + 1] = b; VK[o + 2] = c0; VK[o + 3] = c1;
        VG[vgN] = new LinearGradient(0, t, 0, t + h, c0, c1, Shader.TileMode.CLAMP);
        return VG[vgN++];
    }

    // 表盘数值弧只有两个几何、四档色，用定长数组精确比对（HashMap 每次 get 都要装箱一个 Long）
    private static final int DSH_MAX = 24;
    private static final int[] DSK = new int[DSH_MAX * 6];
    private static final LinearGradient[] DSH = new LinearGradient[DSH_MAX];
    private static int dshN;

    /** 斜向双色渐变（表盘数值弧：CSS 是 (cx-rr,cy+rr)→(cx+rr,cy-rr)）。 */
    public static LinearGradient dshader(float l, float b, float w, float h, int c0, int c1) {
        int a = Math.round(l * 4), t = Math.round(b * 4), dw = Math.round(w * 4), dh = Math.round(h * 4);
        for (int i = 0; i < dshN; i++) {
            int o = i * 6;
            if (DSK[o] == a && DSK[o + 1] == t && DSK[o + 2] == dw && DSK[o + 3] == dh
                    && DSK[o + 4] == c0 && DSK[o + 5] == c1) return DSH[i];
        }
        if (dshN == DSH_MAX) dshN = 0;
        int o = dshN * 6;
        DSK[o] = a; DSK[o + 1] = t; DSK[o + 2] = dw; DSK[o + 3] = dh; DSK[o + 4] = c0; DSK[o + 5] = c1;
        DSH[dshN] = new LinearGradient(l, b, l + w, b - h, c0, c1, Shader.TileMode.CLAMP);
        return DSH[dshN++];
    }

    // ── 颜色过渡槽（等价 CSS 的 background .4s/.5s、color .4s）──────
    // 每帧只查表不分配；量化到 1/5 步，避免过渡期把文字位图缓存刷穿。
    private static final int TSLOT = 64, TMASK = TSLOT - 1;
    private static final int[] cFrom = new int[TSLOT], cTo = new int[TSLOT], cDur = new int[TSLOT];
    private static final long[] cT0 = new long[TSLOT];
    private static final int[] MIX = new int[2];
    /** 本帧是否还有颜色在过渡（Panel.animBusy 用它决定是否继续排帧）。 */
    public static boolean tweening;

    private static float tStep(int slot, long now) {
        long e = now - cT0[slot];
        if (e >= cDur[slot]) return 1f;
        tweening = true;
        if (e <= 0) return 0f;
        float p = (float) e / cDur[slot];
        p = p * p * (3f - 2f * p);              // ease-in-out
        return Math.round(p * 5f) / 5f;
    }

    private static int tBlend(int slot, long now) {
        return mix(cFrom[slot], cTo[slot], tStep(slot, now));
    }

    /** slot 上缓存的色值向 target 过渡，返回这一帧该用的颜色。 */
    public static int colTween(int slot, int target, long now, int durMs) {
        slot &= TMASK;
        if (now == 0L) now = 1L;
        if (cT0[slot] == 0L) { cFrom[slot] = target; cTo[slot] = target; cDur[slot] = 1; cT0[slot] = now; }
        else if (cTo[slot] != target) {
            cFrom[slot] = tBlend(slot, now);
            cTo[slot] = target;
            cDur[slot] = Math.max(1, durMs);
            cT0[slot] = now;
        }
        if (cTo[slot] == cFrom[slot]) return cTo[slot];
        return tBlend(slot, now);
    }

    /** 两色线性插值（含 alpha 通道）。 */
    public static int mix(int a, int b, float t) {
        if (t <= 0f) return a;
        if (t >= 1f) return b;
        int ia = (int) (t * 255f);
        return Color.argb(
                (int) (((a >>> 24) & 0xFF) + ((((b >>> 24) & 0xFF) - ((a >>> 24) & 0xFF)) * (long) ia) / 255),
                (int) (((a >>> 16) & 0xFF) + ((((b >>> 16) & 0xFF) - ((a >>> 16) & 0xFF)) * (long) ia) / 255),
                (int) (((a >>> 8) & 0xFF) + ((((b >>> 8) & 0xFF) - ((a >>> 8) & 0xFF)) * (long) ia) / 255),
                (int) ((a & 0xFF) + (((b & 0xFF) - (a & 0xFF)) * (long) ia) / 255));
    }

    /** 过渡槽不复用于跨主题：主题切换时全部归零，避免旧色拖尾。 */
    private static void resetTweens() {
        for (int i = 0; i < TSLOT; i++) { cT0[i] = 0L; cFrom[i] = 0; cTo[i] = 0; }
    }

    private Ui() { }

    public static void init() {
        if (inited) return;
        inited = true;
        PS.setStyle(Paint.Style.STROKE);
        PT.setStyle(Paint.Style.FILL);
        PT.setSubpixelText(true);
        applyPalette();
    }

    public static void setTheme(boolean isDark) {
        if (dark == isDark && bg != null) return;
        dark = isDark;
        themeVer++;
        resetTweens();
        applyPalette();
        bg = null;
    }

    private static void applyPalette() {
        if (dark) {
            face = 0xFF161C19; dialLine = 0xFF2B332E; tickMaj = 0xFF8B948C; tickMin = 0xFF4A534C;
            track = 0xFF242B27; ink = 0xFFE9EEEA; mut = 0xFF8B948C; unitC = 0xFF8D968F;
            win = 0xFF111614; line2 = 0xFF1C221F; acc = 0xFF45B47F; clay = 0xFF9BA49D; crit = 0xFFE2564A;
            bezelBg = 0xFF161C19; bezelBorder = 0xFF242B27;
            cardBg = 0xFF161C19; cardBorder = 0xFF242B27;
            pillBg = 0x2245B47F; pillBorder = 0x4245B47F; pillText = 0xFF5CC38C; dotColor = 0xFF45B47F;
            pillOffBg = 0x24E2564A; pillOffBorder = 0x4DE2564A; pillOffText = 0xFFE8786D; dotOff = 0xFFE2564A;
            ringOn = 0x2612804A; ringOff = 0x26C1543F;   // 两档光晕环同色（:127/:135 固定 rgba）
            hotU = 0xC7E2564A; dkTot = 0xFF8B948C; satA = 0xFF131816; satB = 0xFF111614;
            subC = 0xFF6B746D; dkNameC = 0xFFB8C1BA; lblC = 0xFF97A09A;
            shadowNear = 0x8C000000; shadowFar = 0xFF000000;
            pageA = 0xFF161C19; pageB = 0xFF0F1311; pageC = 0xFF0B0F0D;
            glow1 = 0x38267850; glow2 = 0x2E3C5046;
            dotColorPage = 0x0BFFFFFF;
            alertA = 0xFFA91D13; alertB = 0xFFE2564A; alertText = 0xFFFFF2F0;
        } else {
            face = 0xFFFFFFFF; dialLine = 0xFFDFE1DC; tickMaj = 0xFF5F665F; tickMin = 0xFFC4C9C4;
            track = 0xFFECEDE9; ink = 0xFF101312; mut = 0xFF8F968F; unitC = 0xFF7F877F;
            win = 0xFFFBFBFA; line2 = 0xFFF0F1EE; acc = 0xFF12804A; clay = 0xFF4A514B; crit = 0xFFD63B2F;
            bezelBg = 0xFFFFFFFF; bezelBorder = 0xFFE7E8E4;
            cardBg = 0xFFFFFFFF; cardBorder = 0xFFE7E8E4;
            // 在线点浅色档是 #12804a（:126），深色档才是 #45b47f；原来两套都写了深色值
            pillBg = 0xFFEAF5EE; pillBorder = 0xFFCFE8DA; pillText = 0xFF0F7444; dotColor = 0xFF12804A;
            pillOffBg = 0xFFFBEEEC; pillOffBorder = 0xFFF2D8D4; pillOffText = 0xFFB8322A; dotOff = 0xFFD63B2F;
            ringOn = 0x2612804A; ringOff = 0x26C1543F;
            hotU = 0x8CC1543F; dkTot = 0xFF6B726B; satA = 0xFFFCFCFB; satB = 0xFFF6F7F5;
            subC = 0xFFB9BEB9; dkNameC = 0xFF3C4541; lblC = 0xFF79807A;
            shadowNear = 0x091C2420; shadowFar = 0x8C1C2420;
            pageA = 0xFFFFFFFF; pageB = 0xFFFAFAF9; pageC = 0xFFF5F5F3;
            glow1 = 0x52D6F0E0; glow2 = 0x4CF0EEE8;
            dotColorPage = 0x0D1B1E1D;
            alertA = 0xFFC92F22; alertB = 0xFFEC4141; alertText = 0xFFFFFFFF;
        }
    }

    public static int[][] lv() { return dark ? LV_D : LV_L; }

    /** 负载分档（loadLv）：<50 绿 / <70 黄 / <88 橙 / 其余红。 */
    public static int loadLv(double v) {
        return v < 50 ? 0 : (v < 70 ? 1 : (v < 88 ? 2 : 3));
    }

    // ── 值 → 连续色阶：40 绿 → 60 黄 → 75 橙 → 88 红，全程平滑插值 ──
    // 比四档瞬切（基线 tempLv：70/80/88）更活：值一动颜色就动（40 以下恒绿、88 以上恒红）。
    // 表盘（温度）和全部轨道（负载/交换/核心/磁盘）共用这一套锚点。
    private static final float[] T_ANCHOR = {40f, 60f, 75f, 88f};

    /** 值 → 连续渐变色对（[亮端, 暗端]），写进共享 MIX 缓冲，取用后即失效。 */
    public static int[] rampMix(float t) {
        MIX[0] = rampEnd(t, 0);
        MIX[1] = rampEnd(t, 1);
        return MIX;
    }

    static int rampEnd(float t, int end) {
        int[][] lvv = lv();
        if (t <= T_ANCHOR[0]) return lvv[0][end];
        for (int i = 1; i < T_ANCHOR.length; i++) {
            if (t < T_ANCHOR[i]) {
                float f = (t - T_ANCHOR[i - 1]) / (T_ANCHOR[i] - T_ANCHOR[i - 1]);
                return mix(lvv[i - 1][end], lvv[i][end], f);
            }
        }
        return lvv[3][end];
    }

    /** 发光色（GLOW）随值连续走，同一组锚点插值。 */
    public static int rampGlow(float t) {
        if (t <= T_ANCHOR[0]) return GLOW[0];
        for (int i = 1; i < T_ANCHOR.length; i++) {
            if (t < T_ANCHOR[i]) {
                float f = (t - T_ANCHOR[i - 1]) / (T_ANCHOR[i] - T_ANCHOR[i - 1]);
                return mix(GLOW[i - 1], GLOW[i], f);
            }
        }
        return GLOW[3];
    }

    // ── 基元 ─────────────────────────────────────────

    public static void rect(Canvas c, float l, float t, float r, float b, int color) {
        P.setStyle(Paint.Style.FILL);
        P.setShader(null);
        P.setColor(color);
        c.drawRect(l, t, r, b, P);
    }

    public static void rr(Canvas c, float l, float t, float r, float b, float rad, int color) {
        P.setStyle(Paint.Style.FILL);
        P.setShader(null);
        P.setColor(color);
        R.set(l, t, r, b);
        c.drawRoundRect(R, rad, rad, P);
    }

    public static void rrs(Canvas c, float l, float t, float r, float b, float rad, int color, float strokeW) {
        PS.setShader(null);
        PS.setStyle(Paint.Style.STROKE);     // 共享 PS 可能被别处设成 FILL，必须自设样式，否则描边变整块填充
        PS.setColor(color);
        PS.setStrokeWidth(strokeW);
        R.set(l, t, r, b);
        c.drawRoundRect(R, rad, rad, PS);
    }

    public static void line(Canvas c, float x1, float y1, float x2, float y2, int color, float w) {
        PS.setShader(null);
        PS.setStyle(Paint.Style.STROKE);
        PS.setColor(color);
        PS.setStrokeWidth(w);
        PS.setStrokeCap(Paint.Cap.ROUND);
        c.drawLine(x1, y1, x2, y2, PS);
    }

    /** 水平发丝线（1px，无圆头）。 */
    public static void hline(Canvas c, float x1, float x2, float y, int color, float w) {
        PS.setShader(null);
        PS.setColor(color);
        PS.setStrokeWidth(w);
        PS.setStrokeCap(Paint.Cap.BUTT);
        c.drawLine(x1, y, x2, y, PS);
    }

    /** 垂直发丝线：hero 右边 / sat 左边 / 列间 / seg 之间都用它。 */
    public static void vline(Canvas c, float x, float t, float b, int color, float w) {
        PS.setShader(null);
        PS.setColor(color);
        PS.setStrokeWidth(w);
        PS.setStrokeCap(Paint.Cap.BUTT);
        c.drawLine(x, t, x, b, PS);
    }

    /**
     * 圆角卡片投影。HWUI 下 setShadowLayer 只对文字生效，画形状会被静默忽略，
     * 所以按 CSS 的 (blur, dy, spread) 逐环描边模拟高斯：环带互不重叠，叠加后
     * 边缘约 0.5×色 alpha、向外到 blur/2 处归零。只在铬层烘焙时调用。
     */
    public static void shadow(Canvas c, float l, float t, float r, float b, float rad,
                              int color, float blur, float dy, float spread) {
        int a0 = (color >>> 24) & 0xFF;
        float half = blur * 0.5f;
        int steps = 14;
        float band = half / steps;
        // CSS：阴影盒 = 元素盒平移 dy 后四边各扩 spread（负值内缩），圆角同步加减并夹到非负。
        // 原来 bl/bt 写成 +spread，等于把内缩当成外扩：卡片左、上、右各漏出一条比卡还宽的
        // 硬边暗带，底部又只剩 8px，看上去就是「阴影是个方框」。
        float sl = l - spread, st = t + dy - spread, sr = r + spread, sb = b + dy + spread;
        float srad = Math.max(0f, rad + spread);
        PS.setStyle(Paint.Style.STROKE);
        PS.setShader(null);
        PS.setStrokeJoin(Paint.Join.ROUND);
        PS.setStrokeWidth(band);
        for (int i = steps; i >= 1; i--) {
            float k = (i - 0.5f) / steps;
            float e = half * k;
            float f = 1f - k;
            PS.setColor((((int) (a0 * 0.5f * f * f)) << 24) | (color & 0xFFFFFF));
            R.set(sl - e, st - e, sr + e, sb + e);
            c.drawRoundRect(R, srad + e, srad + e, PS);
        }
        PS.setStyle(Paint.Style.STROKE);
    }

    /** 表盘弧线外发光：5 层递减 bloom，外扩更宽（画质优先，不设性能上限）。 */
    public static void glowArc(Canvas c, RectF oval, float start, float sweep, float lw, int glow) {
        if (Cfg.get().oldMode) return;          // 老安卓档：canvas 发光最贵，旧版同样跳过
        int a = (glow >>> 24) & 0xFF;
        PS.setStyle(Paint.Style.STROKE);
        PS.setShader(null);
        PS.setStrokeCap(Paint.Cap.ROUND);
        for (int i = 5; i >= 1; i--) {
            PS.setColor((((int) (a * (6 - i) / 4f)) << 24) | (glow & 0xFFFFFF));
            PS.setStrokeWidth(lw + i * 4.5f);
            c.drawArc(oval, start, sweep, false, PS);
        }
    }

    /** 报警脉冲：alarmpulse .85s ease-in-out ×3，inset 0 0 0 3px rgba(236,65,65,.92)。 */
    public static boolean alarmPulseLive(long atMs, long now) { return atMs != 0 && now - atMs < 2550; }

    public static void alarmPulse(Canvas c, long atMs, long now) {
        if (!alarmPulseLive(atMs, now)) return;
        float p = (now - atMs) / 850f;
        p -= (int) p;
        float k = p < 0.5f ? p * 2f : (1f - p) * 2f;
        k = k * k * (3f - 2f * k);
        if (k <= 0.02f) return;
        int a = (int) (((ALARM_RING >>> 24) & 0xFF) * k);
        PS.setStyle(Paint.Style.STROKE);
        PS.setShader(null);
        // 内圈实线 + 两圈外扩柔光，脉冲时整屏泛红
        int ga = (int) (a * 0.34f);
        PS.setColor((ga << 24) | (ALARM_RING & 0xFFFFFF));
        PS.setStrokeWidth(11);
        c.drawRect(5.5f, 5.5f, W - 5.5f, H - 5.5f, PS);
        PS.setColor(((ga / 2) << 24) | (ALARM_RING & 0xFFFFFF));
        PS.setStrokeWidth(26);
        c.drawRect(13f, 13f, W - 13f, H - 13f, PS);
        PS.setColor((a << 24) | (ALARM_RING & 0xFFFFFF));
        PS.setStrokeWidth(3);
        c.drawRect(1.5f, 1.5f, W - 1.5f, H - 1.5f, PS);
        PS.setStyle(Paint.Style.STROKE);
    }

    /** 水平双色渐变填充（轨道用），圆角。 */
    /** 轨道底：与数值无关，烘进铬层后每帧不用再画。 */
    public static void railTrack(Canvas c, float l, float t, float w, float h) {
        rr(c, l, t, l + w, t + h, h / 2f, track);
    }

    /** 动态填充（整条渐变胶囊）；slot>=0 时色阶按 background .5s 过渡。 */
    public static void railFill(Canvas c, float l, float t, float w, float h, float pct, double value,
                                int slot, long now) {
        railFill(c, l, t, w, h, pct, value, slot, now, 500);
    }

    /** durMs 对应 CSS 的 background 过渡：实心轨 .5s，核心细轨 .4s。 */
    public static void railFill(Canvas c, float l, float t, float w, float h, float pct, double value,
                                int slot, long now, int durMs) {
        if (pct <= 0) return;
        float rad = h / 2f;
        float fw = w * (float) Math.max(0, Math.min(100, pct)) / 100f;
        // 1% 这种极小值也要看得见：不足 1.6px 的补一个最小头（不超过整条），
        // 否则窄轨在 1% 时被早退吞掉，数字写着 1% 条上却是空的。
        fw = Math.min(w, Math.max(1.6f, fw));
        int[] col = lvColor(slot, value, now, durMs);
        shader(hshader(l, w, col[0], col[1]));
        P.setStyle(Paint.Style.FILL);
        float r = Math.min(rad, fw / 2f);              // CSS 对 border-radius 的同款收缩：窄了就变小圆角
        // 裁进轨道胶囊：极窄填充的方角不会戳出轨道圆头，左端严格贴着轨道的弧走
        int sv = c.save();
        PATH.reset();
        PATH.addRoundRect(l - 1, t - 1, l + w + 1, t + h + 1, rad + 1, rad + 1, Path.Direction.CW);
        c.clipPath(PATH);
        R.set(l, t, l + fw, t + h);
        c.drawRoundRect(R, r, r, P);
        c.restoreToCount(sv);
        P.setShader(null);
    }

    public static void railFill(Canvas c, float l, float t, float w, float h, float pct, double value) {
        railFill(c, l, t, w, h, pct, value, -1, 0);
    }

    public static void rail(Canvas c, float l, float t, float w, float h, float pct, double value) {
        railTrack(c, l, t, w, h);
        railFill(c, l, t, w, h, pct, value);
    }

    /** 该档色的两端；slot<0 直接取连续色（无过渡），否则走 colTween 双槽平滑数据抖动。返回共享缓冲，取用后即失效。 */
    public static int[] lvColor(int slot, double value, long now, int durMs) {
        int c0 = rampEnd((float) value, 0), c1 = rampEnd((float) value, 1);
        if (slot < 0) {
            MIX[0] = c0;
            MIX[1] = c1;
            return MIX;
        }
        MIX[0] = colTween(slot, c0, now, durMs);
        MIX[1] = colTween(slot + 1, c1, now, durMs);
        return MIX;
    }

    // ── 文字 ─────────────────────────────────────────
    // Flyme 把 logcat 默认级别压到 E，埋点只能借 error 通道；打开会每 20 帧
    // 写一条日志，实测多耗 1~2ms/帧，所以只在量帧率时临时置 true。
    public static final boolean TRACE = false;

    // 文字位图缓存：一次栅格化（物理分辨率），之后每帧只 blit。
    // 静态文本已在铬层里烘好，每帧真正走到这里的只有十余个动态数值。
    // 淘汰必须逐条做：原来攒到 160 条一次 clear()，等于每 5 秒把 160 张
    // ARGB_8888 位图同时扔成垃圾，实测就是帧间隔里 185~203ms 的尖刺。
    private static final int TCACHE_MAX = 120;
    /** 缓存项把原始参数一起存：命中后逐字段核对，绝不把别的字号/颜色的位图当同一张贴上去。 */
    private static final class TC {
        final String s; final float size; final int color; final float px;
        final int tfId; final float letter; final Bitmap bmp;
        TC(String s, float size, int color, float px, int tfId, float letter, Bitmap bmp) {
            this.s = s; this.size = size; this.color = color; this.px = px;
            this.tfId = tfId; this.letter = letter; this.bmp = bmp;
        }
    }
    private static final java.util.LinkedHashMap<Long, TC> TCACHE =
            new java.util.LinkedHashMap<Long, TC>(TCACHE_MAX * 2, 0.75f) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<Long, TC> eldest) {
                    if (size() <= TCACHE_MAX) return false;
                    TC old = eldest.getValue();
                    if (old != null && old.bmp != null && !old.bmp.isRecycled()) old.bmp.recycle();
                    return true;
                }
            };
    public static final Paint PBLIT = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private static final int TPAD = 3;
    private static final Paint.FontMetrics FM = new Paint.FontMetrics();
    private static final Paint.FontMetrics FMP = new Paint.FontMetrics();

    /** FNV-1a：只负责把参数混到桶里，正确性靠命中后的逐字段比对。 */
    private static long tk(long h, long v) { return (h ^ v) * 1099511628211L; }

    private static boolean same(String a, String b) { return a == b || (a != null && b != null && a.equals(b)); }

    private static Bitmap textBmp(String s, float size, int color, Typeface tf, float letterPx) {
        final int tfId = tf == null ? 0 : System.identityHashCode(tf);
        final float px = pxScale;
        long k = 1469598103934665603L;
        k = tk(k, s == null ? 0 : s.hashCode());
        k = tk(k, Float.floatToRawIntBits(size));
        k = tk(k, color & 0xFFFFFFFFL);
        k = tk(k, Float.floatToRawIntBits(px));
        k = tk(k, tfId);
        k = tk(k, Float.floatToRawIntBits(letterPx));
        TC hit = TCACHE.get(k);
        // 键是哈希不是身份：早先用 XOR 拼位段，15px 的 "54" 命中过表盘 48px 的 "54"，
        // 内存格上就糊了一个巨型数字。同键不同参必须重画，不能复用。
        if (hit != null && same(hit.s, s) && hit.size == size && hit.color == color
                && hit.px == px && hit.tfId == tfId && hit.letter == letterPx) return hit.bmp;
        try {
            PT.setShader(null);
            PT.setTypeface(tf);
            PT.setTextSize(size * px);
            PT.setColor(color);
            PT.setTextAlign(Paint.Align.LEFT);
            PT.setLetterSpacing(letterPx / size);
            float w = PT.measureText(s);
            PT.getFontMetrics(FMP);
            int bw = Math.max(1, (int) Math.ceil(w + TPAD * 2 * px));
            int bh = Math.max(1, (int) Math.ceil(-FMP.ascent + FMP.descent + TPAD * 2 * px));
            Bitmap nb = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
            Canvas nc = new Canvas(nb);
            nc.setDensity(Bitmap.DENSITY_NONE);
            nc.drawText(s, TPAD * px, TPAD * px - FMP.ascent, PT);
            PT.setLetterSpacing(0f);
            TCACHE.put(k, new TC(s, size, color, px, tfId, letterPx, nb));
            return nb;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 内部：算基线并 blit 缓存位图（失败退回 drawText）。 */
    private static void drawTxt(Canvas c, String s, float x, float cy, float size, int color,
                                Typeface tf, float letterPx, Paint.Align align) {
        // 字体度量复用静态对象：面板一帧约 55 次文字绘制，原来每次 new 两个
        // FontMetrics，就是 110 个临时对象/帧（满帧 60fps ≈ 4000/s 只花在这一行）。
        PT.setTypeface(tf);
        PT.setTextSize(size);
        PT.setLetterSpacing(letterPx / size);
        float w = PT.measureText(s);
        PT.getFontMetrics(FM);
        PT.setLetterSpacing(0f);
        float baseY = cy - (FM.ascent + FM.descent) / 2f;
        Bitmap b = textBmp(s, size, color, tf, letterPx);
        if (b == null) {   // 内存不足等：退回直接画
            PT.setShader(null);
            PT.setTypeface(tf);
            PT.setTextSize(size);
            PT.setColor(color);
            PT.setTextAlign(align);
            PT.setLetterSpacing(letterPx / size);
            c.drawText(s, x, baseY, PT);
            PT.setLetterSpacing(0f);
            return;
        }
        float padL = TPAD;
        float bx = align == Paint.Align.RIGHT ? x - w - padL
                : align == Paint.Align.CENTER ? x - w / 2f - padL
                : x - padL;
        float px = pxScale;
        PT.setTextSize(size * px);
        PT.getFontMetrics(FMP);
        float innerBase = TPAD * px - FMP.ascent;         // 位图内物理基线
        // 贴图位置必须吸附到物理像素网格：半格偏移 + FILTER = 双线性重采样，
        // 字缘被抹糊（居中排版几乎每行都是半格）。量化误差 ≤0.5 物理像素，肉眼不可见。
        float ox0 = Math.round(bx * px);
        float oy0 = Math.round(baseY * px - innerBase);
        int sv = c.save();
        c.scale(1f / px, 1f / px);
        c.drawBitmap(b, ox0, oy0, PBLIT);
        c.restoreToCount(sv);
    }

    public static void txt(Canvas c, String s, float x, float cy, float size, int color,
                           Typeface tf, Paint.Align align) {
        if (s == null) return;
        drawTxt(c, s, x, cy, size, color, tf, 0f, align);
    }

    public static void txtL(Canvas c, String s, float x, float cy, float size, int color, Typeface tf) {
        txt(c, s, x, cy, size, color, tf, Paint.Align.LEFT);
    }

    public static void txtR(Canvas c, String s, float x, float cy, float size, int color, Typeface tf) {
        txt(c, s, x, cy, size, color, tf, Paint.Align.RIGHT);
    }

    public static void txtC(Canvas c, String s, float x, float cy, float size, int color, Typeface tf) {
        txt(c, s, x, cy, size, color, tf, Paint.Align.CENTER);
    }

    public static void txtLS(Canvas c, String s, float x, float cy, float size, int color,
                             Typeface tf, float letterPx) {
        if (s == null) return;
        drawTxt(c, s, x, cy, size, color, tf, letterPx, Paint.Align.LEFT);
    }

    public static float width(String s, float size, Typeface tf, float letterPx) {
        PT.setTypeface(tf);
        PT.setTextSize(size);
        PT.setLetterSpacing(letterPx / size);
        float w = PT.measureText(s == null ? "" : s);
        PT.setLetterSpacing(0f);
        return w;
    }

    /** 超宽截断（游戏名 / 歌名用）。 */
    public static String ellipsize(String s, float maxW, float size, Typeface tf) {
        if (s == null) return "";
        if (width(s, size, tf, 0) <= maxW) return s;
        int n = s.length();
        while (n > 1) {
            n--;
            String t = s.substring(0, n) + "…";
            if (width(t, size, tf, 0) <= maxW) return t;
        }
        return "…";
    }

    // ── 页面底色（渐变 + 柔光 + 点阵，预烘焙成一张位图）────────────

    public static Bitmap background() {
        int px = Math.max(1, Math.round(pxScale));
        if (bg != null && bgPx == px) return bg;
        if (bg != null) bg.recycle();
        bgPx = px;
        int bw = (int) (W * px), bh = (int) (H * px);
        // 画质优先：ARGB_8888 + 物理像素烘焙（老手机专职副屏，内存不设限，要的是零色带）
        bg = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bg);
        c.setDensity(Bitmap.DENSITY_NONE);
        c.scale(px, px);

        LinearGradient base = new LinearGradient(0, 0, W * 0.45f, H, pageA, pageC, Shader.TileMode.CLAMP);
        // CSS 是三段：0 / 56% / 100%，用三停渐变
        int[] cols = {pageA, pageB, pageC};
        float[] pos = {0f, 0.56f, 1f};
        base = new LinearGradient(0, 0, W * 0.42f, H, cols, pos, Shader.TileMode.CLAMP);
        shader(base);
        P.setStyle(Paint.Style.FILL);
        c.drawRect(0, 0, W, H, P);
        P.setShader(null);

        // 左上 + 右下柔光
        RadialGradient g1 = new RadialGradient(W * 0.10f, -H * 0.12f, W * 0.62f,
                new int[]{glow1, 0x00FFFFFF & glow1}, new float[]{0f, 1f}, Shader.TileMode.CLAMP);
        shader(g1);
        c.drawRect(0, 0, W, H, P);
        RadialGradient g2 = new RadialGradient(W * 1.02f, H * 1.12f, W * 0.55f,
                new int[]{glow2, 0x00FFFFFF & glow2}, new float[]{0f, 1f}, Shader.TileMode.CLAMP);
        shader(g2);
        c.drawRect(0, 0, W, H, P);
        P.setShader(null);

        // 点阵：24px 网格、1px 点，中心亮四周淡（CSS 里是 mask-image 径向遮罩）
        P.setStyle(Paint.Style.FILL);
        P.setColor(dotColorPage);
        float cx = W * 0.5f, cy = H * 0.4f, rmax = W * 0.62f;
        for (float y = 12f; y < H; y += 24f) {
            for (float x = 12f; x < W; x += 24f) {
                float d = (float) Math.hypot(x - cx, y - cy) / rmax;
                if (d >= 0.72f) continue;
                int a = (int) ((dark ? 11 : 13) * (1f - d / 0.72f));
                if (a <= 0) continue;
                P.setColor((a << 24) | (dotColorPage & 0xFFFFFF));
                c.drawCircle(x, y, 1f, P);
            }
        }
        return bg;
    }

    public static void drawBackground(Canvas c) {
        Bitmap b = background();
        if (b == null) return;
        int s = c.save();
        c.scale(1f / pxScale, 1f / pxScale);   // 回到物理像素 1:1 blit，缩到逻辑尺寸仍保清晰
        c.drawBitmap(b, 0, 0, null);
        c.restoreToCount(s);
    }

    // ── 天气小图标（待机钟与面板顶栏共用）：太阳 / 云 / 阴 / 雾 / 雨 / 雪 / 雷 ──
    // 颜色跟天气走：晴=琥珀、雨=蓝、雪=冰蓝、雷=琥珀电、多云=黄日露头；
    // 云体沿用调用方传入的 color（主题灰），深浅底都压得住。
    public static void weatherIcon(Canvas c, String icon, float cx, float cy, float r, int color) {
        final int sun = 0xFFF2B84B, rainC = 0xFF4C9BD6, snowC = 0xFF88C4E8;
        P.setShader(null);
        if ("sun".equals(icon)) {
            P.setColor(sun);
            P.setStyle(Paint.Style.FILL);
            c.drawCircle(cx, cy, r * 0.52f, P);
            P.setStyle(Paint.Style.STROKE);
            P.setStrokeWidth(r * 0.17f);
            for (int i = 0; i < 8; i++) {
                double a = Math.toRadians(i * 45);
                float ca = (float) Math.cos(a), sa = (float) Math.sin(a);
                c.drawLine(cx + ca * r * 0.72f, cy + sa * r * 0.72f,
                        cx + ca * r, cy + sa * r, P);
            }
            return;
        }
        if ("fog".equals(icon)) {
            P.setColor(color);
            P.setStyle(Paint.Style.STROKE);
            P.setStrokeWidth(r * 0.2f);
            for (int i = -1; i <= 1; i++) {
                float y = cy + i * r * 0.5f;
                float len = i == 0 ? r : r * 0.7f;
                c.drawLine(cx - len, y, cx + len, y, P);
            }
            return;
        }
        if ("cloud".equals(icon) || "overcast".equals(icon)) {
            P.setStyle(Paint.Style.FILL);
            float sr = r * 0.34f, ox = "cloud".equals(icon) ? r * 0.55f : r * 0.45f;
            P.setColor("cloud".equals(icon)
                    ? (sun & 0x00FFFFFF) | (0x88 << 24)     // 多云：云后露黄日
                    : (color & 0x00FFFFFF) | (0x55 << 24));
            c.drawCircle(cx + ox, cy - r * 0.55f, sr, P);
            P.setColor(color);
        }
        weatherCloud(c, cx, cy - r * 0.1f, r * 0.92f, color);
        if ("rain".equals(icon)) {
            P.setColor(rainC);
            P.setStyle(Paint.Style.STROKE);
            P.setStrokeWidth(r * 0.17f);
            for (int i = -1; i <= 1; i++) {
                float x = cx + i * r * 0.48f;
                c.drawLine(x, cy + r * 0.52f, x - r * 0.2f, cy + r * 0.98f, P);
            }
        } else if ("snow".equals(icon)) {
            P.setColor(snowC);
            P.setStyle(Paint.Style.STROKE);
            P.setStrokeWidth(r * 0.15f);
            for (int i = -1; i <= 1; i++) {
                float x = cx + i * r * 0.52f, y = cy + r * 0.76f, s = r * 0.22f;
                c.drawLine(x - s, y, x + s, y, P);
                c.drawLine(x, y - s, x, y + s, P);
            }
        } else if ("storm".equals(icon)) {
            P.setColor(sun);
            P.setStyle(Paint.Style.STROKE);
            P.setStrokeWidth(r * 0.18f);
            PATH.reset();
            PATH.moveTo(cx + r * 0.22f, cy + r * 0.42f);
            PATH.lineTo(cx - r * 0.16f, cy + r * 1.0f);
            PATH.lineTo(cx + r * 0.12f, cy + r * 1.02f);
            PATH.lineTo(cx - r * 0.12f, cy + r * 1.52f);
            c.drawPath(PATH, P);
        }
    }

    private static void weatherCloud(Canvas c, float cx, float cy, float r, int color) {
        P.setStyle(Paint.Style.FILL);
        P.setColor(color);
        c.drawCircle(cx - r * 0.5f, cy + r * 0.14f, r * 0.36f, P);
        c.drawCircle(cx + r * 0.02f, cy - r * 0.16f, r * 0.46f, P);
        c.drawCircle(cx + r * 0.52f, cy + r * 0.16f, r * 0.32f, P);
        R.set(cx - r * 0.52f, cy + r * 0.12f, cx + r * 0.58f, cy + r * 0.5f);
        c.drawRoundRect(R, r * 0.2f, r * 0.2f, P);
    }
}
