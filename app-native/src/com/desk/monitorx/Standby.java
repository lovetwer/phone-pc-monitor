package com.desk.monitorx;

import android.graphics.Bitmap;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Shader;

import java.util.Calendar;

/**
 * 待机屏，对齐 dashboard.html 的 #sb（舞台 960×540，几何取 _tools/geom.json 实测值）。
 *
 * 底 = 168° 单向渐变 + 两团椭圆柔光（CSS :460-474）；卡 = 62×92 实色底 + 1px 描边 + 双层
 * box-shadow（:484-491）；翻页只折上半片 46px，300ms ease-in 折到 rotateX(-90°) 停住
 * （:508-527、JS :1735-1743）。着色器与投影位图按主题各烘一次，每帧只画不建。
 */
public final class Standby {
    private static final int N = 6;
    private static final float CW = 62, CH = 92, CM = 2;    // 卡片 + 左右外边距
    private static final float SEP_W = 20;
    private static final float ROW_Y = 209.5f, DATE_Y = 327.5f;
    private static final float DATE_FS = 15, DATE_LS = 3;
    private static final float NUM_FS = 50, SEP_FS = 44;
    private static final float X0 = (Ui.W - (N * (CW + CM * 2) + 2 * SEP_W)) / 2f + CM;
    private static final float B = 1;            // .sbdigit 的 1px 边框（box-sizing:border-box）
    private static final float FLAP_H = 46;      // .sbflip 高度：只有上半片
    private static final float NUM_Y = 47;       // .sbnum 行盒中心 = 边框内缩 1px + 半片高
    private static final float SEAM_Y = 46.5f;   // .sbdigit:after：top:45px 处的 1px 线
    private static final String[] DIG = {"0", "1", "2", "3", "4", "5", "6", "7", "8", "9"};
    private static final String[] WK = {"", "日", "一", "二", "三", "四", "五", "六"};
    private static final float[] FLAP_RADII = {11, 11, 11, 11, 0, 0, 0, 0};

    private static final int BG_A_D = 0xFF161C19, BG_B_D = 0xFF0B0F0D;
    private static final int BG_A_L = 0xFFFFFFFF, BG_B_L = 0xFFF2F4F1;
    private static final int FLAP_A_D = 0xFF161C19, FLAP_B_D = 0xFF131816;
    private static final int FLAP_A_L = 0xFFFFFFFF, FLAP_B_L = 0xFFFCFCFB;
    private static final int SEAM_D = 0xFF0B0F0D, SEAM_L = 0xFFF0F1EE;
    private static final int SH1_D = 0x80000000, SH2_D = 0xFF000000;       // 0 2/3 与 0 16/30/-22
    private static final int SH1_L = 0x0A1C2420, SH2_L = 0x801C2420;

    // linear-gradient(168deg)：渐变线过中心，长度 = |W·sin a| + |H·cos a|
    private static final float LNX = (float) Math.sin(Math.toRadians(168));
    private static final float LNY = (float) -Math.cos(Math.toRadians(168));
    private static final float LNL = Math.abs(Ui.W * LNX) + Math.abs(Ui.H * LNY);
    private static final float LX0 = Ui.W / 2 - LNX * LNL / 2, LY0 = Ui.H / 2 - LNY * LNL / 2;
    private static final float LX1 = Ui.W / 2 + LNX * LNL / 2, LY1 = Ui.H / 2 + LNY * LNL / 2;
    // radial-gradient(ellipse at 12% -8% / at 96% 108%, farthest-corner)
    // ELL：Chrome 实际用的椭圆半径是 √2·(dx,dy)（对 960×540 逐像素拟合，RMSE 0.65 vs 直接取 dx/dy 的 2.28）
    private static final float ELL = 1.4142136f;
    private static final float GTR = 100f;
    private static final float GCX1 = Ui.W * 0.12f, GCY1 = -Ui.H * 0.08f;
    private static final float GRX1 = Ui.W * 0.88f * ELL, GRY1 = Ui.H * 1.08f * ELL, GSTOP1 = 0.56f;
    private static final float GCX2 = Ui.W * 0.96f, GCY2 = Ui.H * 1.08f;
    private static final float GRX2 = Ui.W * 0.96f * ELL, GRY2 = Ui.H * 1.08f * ELL, GSTOP2 = 0.52f;
    // Skia 的三轮 box-blur 作用域到 1.5×radius：30px 那层最低要留 45-16+22 的余量
    private static final float SH_PAD = 40, SH_SPREAD = 22;

    private static final Matrix MX = new Matrix();
    private static final Paint BLIT = new Paint(Paint.FILTER_BITMAP_FLAG);
    private static final Paint BAKE = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final Flip[] digs = new Flip[N];
    private final int[] want = new int[N];
    private final int[] shown = new int[N];
    private final Calendar cal = Calendar.getInstance();
    private String dateText = "";
    private float dateX;
    private int dateDay = -1;

    private LinearGradient bgLin, flapLin;
    private RadialGradient glowT, glowB;
    private Bitmap shadow;
    private boolean baked;
    private int bakedVer;

    private boolean animating = false;
    public boolean animating() { return animating; }

    public Standby() {
        for (int i = 0; i < N; i++) { digs[i] = new Flip(); shown[i] = -1; }
    }

    public void tick(long now) {
        cal.setTimeInMillis(now);
        int h = cal.get(Calendar.HOUR_OF_DAY), m = cal.get(Calendar.MINUTE), s = cal.get(Calendar.SECOND);
        want[0] = h / 10; want[1] = h % 10; want[2] = m / 10; want[3] = m % 10; want[4] = s / 10; want[5] = s % 10;
        for (int i = 0; i < N; i++) {
            if (shown[i] != want[i]) {
                digs[i].set(want[i], now);
                shown[i] = want[i];
            }
        }
        int day = cal.get(Calendar.DAY_OF_YEAR);
        if (day != dateDay) {
            dateDay = day;
            dateText = cal.get(Calendar.YEAR) + "年" + (cal.get(Calendar.MONTH) + 1) + "月"
                    + cal.get(Calendar.DAY_OF_MONTH) + "日  星期" + WK[cal.get(Calendar.DAY_OF_WEEK)];
            dateX = (Ui.W - Ui.width(dateText, DATE_FS, Ui.SANS, DATE_LS)) / 2f;
        }
    }

    public void draw(Canvas c, long now, Data d) {
        animating = false;
        theme();
        background(c);
        if (shadow != null) {
            for (int i = 0; i < N; i++) {
                c.drawBitmap(shadow, cardX(i) - SH_PAD, ROW_Y - SH_PAD, BLIT);
            }
        }
        for (int i = 0; i < N; i++) {
            float x = cardX(i);
            if (i > 0 && (i & 1) == 0) {
                Ui.txtC(c, ":", x - CM - SEP_W / 2f, ROW_Y + CH / 2f, SEP_FS,
                        Ui.subC, Ui.SANS_B);
            }
            digs[i].draw(c, x, ROW_Y, now);
            if (digs[i].flipping) animating = true;
        }
        Ui.txtLS(c, dateText, dateX, DATE_Y + 10, DATE_FS, Ui.mut, Ui.SANS, DATE_LS);
        if (d != null) weather(c, d);
    }

    // ── 天气（时钟左侧）：图标 + 温度 + 天气·城市，右缘对齐在时钟左缘外 ──
    private static final float WX_GAP = 34, W_TEMP_FS = 34, W_SUB_FS = 13;

    private void weather(Canvas c, Data d) {
        boolean hasTemp = !Float.isNaN(d.wTemp);
        if (!hasTemp && d.wText.isEmpty()) return;
        float right = X0 - WX_GAP;
        float cy = ROW_Y + CH / 2f;
        if (hasTemp) {
            String temp = Math.round(d.wTemp) + "°";
            float w = Ui.width(temp, W_TEMP_FS, Ui.SANS_B, 0);
            Ui.txtC(c, temp, right - w / 2f, cy - 8, W_TEMP_FS, Ui.ink, Ui.SANS_B);
            Ui.weatherIcon(c, d.wIcon, right - w - 27, cy - 14, 13, Ui.subC);
        }
        String sub = d.wText + (d.wCity == null || d.wCity.isEmpty() ? "" : " · " + d.wCity);
        if (!sub.isEmpty()) {
            float w = Ui.width(sub, W_SUB_FS, Ui.SANS, 1);
            Ui.txtLS(c, sub, right - w, cy + 26, W_SUB_FS, Ui.mut, Ui.SANS, 1);
        }
    }

    /** .sbdigit 左边界：66px 步距，每进入新的一对再让出 20px 冒号。 */
    private static float cardX(int i) {
        return X0 + (CW + CM * 2) * i + SEP_W * (i >> 1);
    }

    /** 主题/调色板一变就在下一帧的第一次 draw 里重烘：底渐变、两团椭圆、片底渐变、投影位图。 */
    private void theme() {
        if (baked && bakedVer == Ui.themeVer) return;
        baked = true;
        bakedVer = Ui.themeVer;
        boolean dk = Ui.dark;
        bgLin = new LinearGradient(LX0, LY0, LX1, LY1,
                dk ? BG_A_D : BG_A_L, dk ? BG_B_D : BG_B_L, Shader.TileMode.CLAMP);
        glowT = glow(Ui.glow1, GSTOP1, GCX1, GCY1, GRX1, GRY1);
        glowB = glow(Ui.glow2, GSTOP2, GCX2, GCY2, GRX2, GRY2);
        flapLin = new LinearGradient(0, ROW_Y + B, 0, ROW_Y + B + FLAP_H,
                dk ? FLAP_A_D : FLAP_A_L, dk ? FLAP_B_D : FLAP_B_L, Shader.TileMode.CLAMP);
        shadow = bakeShadow(dk);
    }

    /** 椭圆径向：单位圆着色器 + 局部矩阵拉伸，stop 按 farthest-corner 的百分比取。 */
    private static RadialGradient glow(int color, float stop, float cx, float cy, float rx, float ry) {
        RadialGradient g = new RadialGradient(0, 0, GTR,
                new int[]{color, color & 0x00FFFFFF}, new float[]{0f, stop}, Shader.TileMode.CLAMP);
        MX.reset();
        MX.setTranslate(cx, cy);
        MX.postScale(rx / GTR, ry / GTR);
        g.setLocalMatrix(MX);
        return g;
    }

    private void background(Canvas c) {
        Ui.P.setStyle(Paint.Style.FILL);
        Ui.P.setColor(0xFFFFFFFF);
        Ui.shader(bgLin);
        c.drawRect(0, 0, Ui.W, Ui.H, Ui.P);
        Ui.shader(glowB);
        c.drawRect(0, 0, Ui.W, Ui.H, Ui.P);
        Ui.shader(glowT);
        c.drawRect(0, 0, Ui.W, Ui.H, Ui.P);
        Ui.P.setShader(null);
    }

    /** 两层 box-shadow 烘成一张共享位图：HWUI 不认形状的 shadowLayer/BlurMaskFilter，只能离屏软件画。 */
    private Bitmap bakeShadow(boolean dk) {
        Bitmap nb = null;
        try {
            nb = Bitmap.createBitmap((int) (CW + SH_PAD * 2), (int) (CH + SH_PAD * 2), Bitmap.Config.ARGB_8888);
            Canvas cc = new Canvas(nb);
            cc.setDensity(Bitmap.DENSITY_NONE);
            BAKE.setStyle(Paint.Style.FILL);
            BAKE.setShader(null);
            BAKE.setColor(dk ? SH1_D : SH1_L);
            BAKE.setMaskFilter(new BlurMaskFilter(3, BlurMaskFilter.Blur.NORMAL));
            cc.drawRoundRect(SH_PAD, SH_PAD + 2, SH_PAD + CW, SH_PAD + 2 + CH, 12, 12, BAKE);
            // spread -22 把 12px 圆角吃成直角（CSS r+spread<0 取 0）
            BAKE.setColor(dk ? SH2_D : SH2_L);
            BAKE.setMaskFilter(new BlurMaskFilter(30, BlurMaskFilter.Blur.NORMAL));
            cc.drawRoundRect(SH_PAD + SH_SPREAD, SH_PAD + SH_SPREAD + 16,
                    SH_PAD + CW - SH_SPREAD, SH_PAD + CH - SH_SPREAD + 16, 0, 0, BAKE);
            BAKE.setMaskFilter(null);
        } catch (Throwable t) {
            if (nb != null && !nb.isRecycled()) nb.recycle();
            nb = null;
        }
        if (shadow != null && !shadow.isRecycled()) shadow.recycle();
        return nb;
    }

    /** 单片翻页卡：sbnum 已是新值，上半片装旧值往下折，结束停在 -90°（CSS forwards）。 */
    private final class Flip {
        int cur = 0, next = 0;            // sbBuild 的 data-v 就是 "0"：首次进待机也从 0 翻页
        boolean flipping = false;
        long t0 = 0;
        private static final int DUR = 300;

        void set(int v, long now) {
            // 值没变就不能重新起翻页：否则每帧都把 flipping 置回 true，
            // 待机页会永远按 60fps 空转（实测 CPU 66% 单核）。
            if (v == cur && !flipping) return;
            next = v;
            if (flipping) return;
            flipping = true;
            t0 = now;
        }

        void draw(Canvas c, float x, float y, long now) {
            float t = 1f;
            if (flipping) {
                t = (now - t0) / (float) DUR;
                if (t >= 1f) { cur = next; flipping = false; }
            }
            float l = x + B, r = x + CW - B, tp = y + B, bp = y + CH - B, fold = tp + FLAP_H;

            Ui.P.setStyle(Paint.Style.FILL);
            Ui.P.setShader(null);
            Ui.P.setColor(Ui.cardBg);
            Ui.R.set(l, tp, r, bp);
            c.drawRoundRect(Ui.R, 11, 11, Ui.P);
            Ui.txtC(c, DIG[flipping ? next : cur], x + CW / 2f, y + NUM_Y, NUM_FS, Ui.ink, Ui.SANS_B);

            if (flipping) {
                float k = (float) Math.cos(Math.toRadians(90 * easeIn(t)));
                if (k < 0.002f) k = 0.002f;
                int sv = c.save();
                c.translate(0, fold);
                c.scale(1, k);
                c.translate(0, -fold);
                Ui.shader(flapLin);
                Ui.R.set(l, tp, r, fold);
                Ui.PATH.reset();
                Ui.PATH.addRoundRect(Ui.R, FLAP_RADII, Path.Direction.CW);
                c.drawPath(Ui.PATH, Ui.P);
                Ui.P.setShader(null);
                int sc = c.save();
                c.clipRect(l, tp, r, fold);
                Ui.txtC(c, DIG[cur], x + CW / 2f, y + NUM_Y, NUM_FS, Ui.ink, Ui.SANS_B);
                c.restoreToCount(sc);
                c.restoreToCount(sv);

                // 折片压下来的阴影：折线以下渐暗，折得越低影子越重
                float sh = (1f - k) * 0.42f;
                int sa = (int) (255 * sh);
                Ui.P.setStyle(Paint.Style.FILL);
                Ui.P.setShader(null);
                for (int i = 0; i < 4; i++) {
                    Ui.P.setColor((sa * (4 - i) / 4 << 24));
                    Ui.R.set(l, fold + i * 2.2f, r, fold + (i + 1) * 2.6f);
                    c.drawRect(Ui.R, Ui.P);
                }
                // 折边高光：一道亮带贴着折角，翻起来像反光
                Ui.P.setColor(((int) (110 * k) << 24) | 0x00FFFFFF);
                Ui.R.set(l, fold - 2.2f, r, fold + 0.6f);
                c.drawRect(Ui.R, Ui.P);
            }

            Ui.hline(c, l, r, y + SEAM_Y, Ui.dark ? SEAM_D : SEAM_L, B);
            Ui.rrs(c, x + B / 2, y + B / 2, x + CW - B / 2, y + CH - B / 2, 11.5f, Ui.cardBorder, B);
        }
    }

    // CSS ease-in = cubic-bezier(.42,0,1,1)；An 内置的是 (.2,.8,.2,1)，曲线不同，只能就地解。
    private static final float EIN_X1 = 0.42f, EIN_X2 = 1f, EIN_Y1 = 0f, EIN_Y2 = 1f;

    private static float easeIn(float p) {
        float lo = 0f, hi = 1f, t = p;
        for (int i = 0; i < 12; i++) {
            float x = bez(t, EIN_X1, EIN_X2);
            if (Math.abs(x - p) < 1e-4f) break;
            if (x < p) lo = t; else hi = t;
            t = (lo + hi) * 0.5f;
        }
        return bez(t, EIN_Y1, EIN_Y2);
    }

    private static float bez(float t, float p1, float p2) {
        float u = 1 - t;
        return 3 * u * u * t * p1 + 3 * u * t * t * p2 + t * t * t;
    }
}
