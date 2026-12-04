package com.desk.monitorx;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;

/**
 * 悬浮唱片（基线 #fdisc）：音乐页左滑收起后落在仪表盘右上角的 58×58 小黑胶。
 * 只负责画自己与记落点，触摸一律由宿主驱动：ACTION_MOVE 调 dragTo()，
 * ACTION_UP 用 hitTest() 判轻点（→ Renderer.openMusic()），拖动结束调 commitPos()。
 */
public final class FloatDisc {
    private static final float S = 58, R = S / 2;
    private static final float ART_R = S * 0.31f;     // .fd img / .fdfb：inset 19%，直径 62%
    private static final float HOLE_R = S * 0.04f;    // .fd:after 宽高 8%
    private static final float EDGE = 4, MAX_X = Ui.W - 62, MAX_Y = Ui.H - 62;

    private static final Paint BLIT = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);

    private boolean vis = false;
    private float x = 888, y = 46;                    // 基线 fdPos() 的默认落点
    private float rot = 0;
    private long lastMs = 0;
    private boolean anim = false;
    private boolean posDirty = false;

    private String fdKey = "";                        // 基线 fdKey：出现/收起都清零，强制重配封面
    private volatile Bitmap art;
    private volatile String artKey = "";
    private volatile boolean artBusy = false;

    private Bitmap face;
    private float faceScale;
    private Shader artShade;
    private Bitmap artShadeBmp;
    private LinearGradient fbGrad;
    private RadialGradient shadowG;

    public boolean showing() { return vis; }
    public boolean shown() { return vis; }
    public float x() { return x; }
    public float y() { return y; }
    public boolean animating() { return anim; }

    /** 落点是圆盘左上角，钳进基线的可拖范围 [4, 960-62] × [4, 540-62]。 */
    public void setPos(float left, float top) {
        x = left < EDGE ? EDGE : Math.min(left, MAX_X);
        y = top < EDGE ? EDGE : Math.min(top, MAX_Y);
    }

    /** 拖动：传触摸点的舞台坐标，基线用 stX-29 把手指落在圆心上。 */
    public void dragTo(float stX, float stY) {
        setPos(stX - 29, stY - 29);
        posDirty = true;
    }

    public boolean posDirty() { return posDirty; }

    /** 落点写盘（基线 touchend 里的 localStorage ppm-fd）。 */
    public void commitPos() {
        if (!posDirty) return;
        posDirty = false;
        Cfg.get().discPos(x, y);
    }

    /** #fdisc 的命中区是 58×58 方框，不是圆。 */
    public boolean hitTest(float lx, float ly) {
        return vis && lx >= x && lx <= x + S && ly >= y && ly <= y + S;
    }

    public void show() {
        if (vis) return;
        Cfg c = Cfg.get();
        setPos(c.fdX, c.fdY);                 // 基线 fdShow() 每次出现都重读落点
        rot = 0;                              // display:none→block 会让 CSS 动画从头开始
        lastMs = 0;
        fdKey = "";                           // 强制下一帧重配封面（图还在手上则不会重复下载）
        vis = true;
    }

    public void hide() {
        if (!vis) return;
        commitPos();
        fdKey = "";
        vis = false;
        anim = false;
    }

    // ══ 绘制 ═══════════════════════════════════════════

    public void draw(Canvas c, Data d, long now) {
        anim = false;
        if (!vis) return;
        // 基线 fdSync()：没在放就自己收（Renderer 的 show/hide 只覆盖有音乐快照的分支）
        if (!d.mHas || !d.mPlaying) { hide(); return; }

        String key = (d.mTitle == null ? "" : d.mTitle) + "|" + (d.mArtist == null ? "" : d.mArtist);
        if (!key.equals(fdKey)) { fdKey = key; configCover(key); }
        float dt = lastMs == 0 ? 0 : (now - lastMs) / 1000f;
        if (dt > 1f) dt = 1f;               // 静止跳帧后的空档不能折算成一整圈
        rot += dt * 20f;                    // mdisc 18s/圈
        if (rot >= 360) rot -= 360;
        lastMs = now;
        anim = true;

        float cx = x + R, cy = y + R;
        initShaders();

        // box-shadow:0 6px 16px rgba(60,10,15,.35)——圆盘是正的，影子不跟着转
        int sd = c.save();
        c.translate(cx, cy);
        Ui.shader(shadowG);
        Ui.P.setStyle(Paint.Style.FILL);
        c.drawCircle(0, 6, R + 26, Ui.P);
        c.restoreToCount(sd);

        int sv = c.save();
        c.translate(cx, cy);
        if (rot != 0) c.rotate(rot);

        Bitmap f = face(Math.max(1, (int) Ui.pxScale));
        if (f != null) {
            float fs = faceScale;               // 缩放一律按烘图时的倍率，否则盘面尺寸会跟 pxScale 脱节
            int s2 = c.save();
            c.scale(1f / fs, 1f / fs);          // 回到物理像素，1:1 blit 保纹路清晰
            c.drawBitmap(f, -R * fs, -R * fs, BLIT);
            c.restoreToCount(s2);
        } else {
            Ui.shader(Ui.vshader(-R, S, 0xFF232326, 0xFF2A1114));
            Ui.P.setStyle(Paint.Style.FILL);
            c.drawCircle(0, 0, R, Ui.P);
            Ui.P.setShader(null);
        }

        Bitmap a = art;
        if (a != null && !a.isRecycled()) {
            Shader sh = artShader(a);
            if (sh != null) {
                Ui.shader(sh);
                Ui.P.setStyle(Paint.Style.FILL);
                c.drawCircle(0, 0, ART_R, Ui.P);
                Ui.P.setShader(null);
            }
            // border:2px solid rgba(255,255,255,.96)
            Ui.PS.setShader(null);
            Ui.PS.setStyle(Paint.Style.STROKE);
            Ui.PS.setStrokeWidth(2);
            Ui.PS.setColor(0xF5FFFFFF);
            c.drawCircle(0, 0, ART_R + 1, Ui.PS);
        } else {
            Music.noArt(c, ART_R, 20, fbGrad, null, 0x99EC4141);
        }

        // 中心孔：白点 + 2px 红环
        Ui.P.setShader(null);
        Ui.P.setStyle(Paint.Style.FILL);
        Ui.P.setColor(0xFFFFFFFF);
        c.drawCircle(0, 0, HOLE_R, Ui.P);
        Ui.PS.setShader(null);
        Ui.PS.setStyle(Paint.Style.STROKE);
        Ui.PS.setStrokeWidth(2);
        Ui.PS.setColor(0x80EC4141);
        c.drawCircle(0, 0, HOLE_R + 1, Ui.PS);
        c.restoreToCount(sv);
    }

    /** 基线 fdSync() 的换歌分支：先捡音乐页已经拿到的同一张图，没有才自己请求一次。 */
    private void configCover(final String key) {
        if (key.isEmpty()) { art = null; return; }
        Bitmap shared = Music.sharedArt;
        if (shared != null && key.equals(Music.sharedArtKey)) {
            art = shared; artKey = key; artBusy = false;
            return;
        }
        if (art != null && key.equals(artKey)) return;    // 上一首的图还在手上，别重复下载
        if (artBusy) return;
        art = null;
        artKey = key;
        artBusy = true;
        final String want = key;
        new Thread(() -> {
            Bitmap bm = null;
            try {
                byte[] b = Net.httpBytes("/api/music/art?k=" + Net.enc(want), 6000);
                if (b != null && b.length >= 256) {
                    // 画质优先：ARGB_8888 原尺寸解码，悬浮小图也不缩采样
                    BitmapFactory.Options op = new BitmapFactory.Options();
                    op.inPreferredConfig = Bitmap.Config.ARGB_8888;
                    bm = BitmapFactory.decodeByteArray(b, 0, b.length, op);
                }
            } catch (Exception ignored) { }
            synchronized (FloatDisc.this) {
                artBusy = false;
                if (!want.equals(artKey)) return;
                if (bm != null) { art = bm; return; }
                Bitmap sh = Music.sharedArt;      // 请求期间音乐页可能已经补上了
                if (sh != null && want.equals(Music.sharedArtKey)) art = sh;
            }
        }, "fd-art").start();
    }

    private void initShaders() {
        if (shadowG != null) return;
        // box-shadow:0 6px 16px rgba(60,10,15,.35)：Chrome 先把阴影盒外扩 blur/2=8，再按
        // sigma=8 高斯衰减。原来用「边缘 0.29 → 16px 处线性归零」两档近似，中段密度偏高，
        // 看上去是一团棕雾而不是投影；改成按 erfc 采 9 档，尾巴能拖到 26px 才没。
        float or = R + 26;
        int[] al = {75, 75, 65, 51, 37, 24, 14, 7, 3, 1};
        float[] ps = {0f, (R) / or, (R + 3.25f) / or, (R + 6.5f) / or, (R + 9.75f) / or,
                (R + 13f) / or, (R + 16.25f) / or, (R + 19.5f) / or, (R + 22.75f) / or, 1f};
        int[] cols = new int[al.length];
        for (int i = 0; i < al.length; i++) cols[i] = (al[i] << 24) | 0x003C0A0F;
        shadowG = new RadialGradient(0, 6, or, cols, ps, Shader.TileMode.CLAMP);
        fbGrad = new LinearGradient(-ART_R, -ART_R, ART_R, ART_R,
                new int[]{0xEBFFFFFF, 0xF2FFE8E8}, new float[]{0f, 1f}, Shader.TileMode.CLAMP);
    }

    /** object-fit:cover 的圆形封面，用 BitmapShader 直接画圆，省掉一次 clipPath。 */
    private Shader artShader(Bitmap a) {
        if (artShade != null && artShadeBmp == a) return artShade;
        float sx = 2 * ART_R / a.getWidth(), sy = 2 * ART_R / a.getHeight();
        float k = Math.max(sx, sy);
        BitmapShader sh = new BitmapShader(a, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        Matrix m = new Matrix();
        m.setScale(k, k);
        m.postTranslate(-a.getWidth() * k / 2f, -a.getHeight() * k / 2f);
        sh.setLocalMatrix(m);
        artShade = sh;
        artShadeBmp = a;
        return sh;
    }

    /** 盘面：135° 底色 + 4px 周期的纹路 + 1px 内描边，烘成位图后整张转。 */
    private Bitmap face(int p) {
        if (face != null && faceScale == p) return face;
        int s = Math.max(8, (int) (S * p));
        Bitmap bm;
        try {
            bm = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
        } catch (OutOfMemoryError e) {
            return null;
        }
        Canvas bc = new Canvas(bm);
        bc.setDensity(Bitmap.DENSITY_NONE);
        float c0 = s / 2f, rr = s / 2f;
        LinearGradient g = new LinearGradient(0, 0, s, s,
                new int[]{0xFF232326, 0xFF0B0B0C, 0xFF2A1114}, new float[]{0f, 0.55f, 1f},
                Shader.TileMode.CLAMP);
        Ui.shader(g);
        Ui.P.setStyle(Paint.Style.FILL);
        bc.drawCircle(c0, c0, rr, Ui.P);
        Ui.P.setShader(null);
        float step = 4f * p;
        Ui.PS.setStyle(Paint.Style.STROKE);
        Ui.PS.setStrokeWidth(p);
        Ui.PS.setColor(0x0EFFFFFF);
        for (float r = 0.5f * p; r < rr; r += step) bc.drawCircle(c0, c0, r, Ui.PS);
        Ui.PS.setStrokeWidth(2f * p);
        Ui.PS.setColor(0x42000000);
        for (float r = 2.5f * p; r < rr; r += step) bc.drawCircle(c0, c0, r, Ui.PS);
        Ui.PS.setStrokeWidth(p);
        Ui.PS.setColor(0x1FFFFFFF);
        bc.drawCircle(c0, c0, rr - 0.5f * p, Ui.PS);
        if (face != null && face != bm && !face.isRecycled()) face.recycle();
        face = bm;
        faceScale = p;
        return bm;
    }
}
