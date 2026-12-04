package com.desk.monitorx;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 音乐页（规格 §7-B，7 项）。
 *
 * 逐字卡拉 OK 走 clipRect 两遍绘制（先整行灰、再裁到 x 画红），
 * 而不是前端那种「按 2% 量化重写 background-image」——
 * 规格 §6.2 #3 要求的就是这个：5.5 fps → 60 fps，且亚像素连续。
 */
public final class Music {
    private static final float DISC_X = 76.8f, DISC_Y = 75.59f, DISC_S = 290;
    private static final float ARM_X = 84.55f, ARM_Y = 82.34f, ARM_S = 304.5f;   // 唱针落点在外圈轨道
    // 右列（404~884，中心 644）：标题/歌手 → 短红线 → 歌词 → 进度；无卡片直接铺在底色上
    private static final float RIGHT_X = 404, RIGHT_W = 480;
    private static final float LYR_Y = 148, LYR_H = 250, LYR_ROW = 44;
    // 频谱贴最底通栏（加高，柱子跳得更高）
    private static final float VIZ_L = 48, VIZ_T = 462, VIZ_W = 864, VIZ_H = 72;
    // 深底渐变上的浅色文字体系（背景压深后灰字读不清，歌词/时间统一走浅色）
    private static final int LYR_HOT = 0xFFFFF2F2, LYR_BASE = 0x8CFFFFFF, LYR_DIM = 0xB0FFFFFF;
    // 进度条通栏右列底部；主控三角放唱片正下方（左），音量/麦克风小键组在右下
    private static final float PROG_L = 404, PROG_T = 420, PROG_W = 480, PROG_H = 3.5f;
    private static final float CTRL_CY = 430, PLAY_CX = 222;
    private static final int BARS = 56;                       // 基线 buildViz() 的根数
    private static final float BAR_PITCH = 20, BAR_W = 14;
    private static final float ART_R = DISC_S * 0.33f;        // .disc img 17%~83%
    private static final int MUTED = 0xFF9B9B9B;

    // ── 状态 ──
    private float rot = 0;
    private long lastMs = 0;

    // 歌词
    private String lyrKey = "";
    private final List<double[]> lrc = new ArrayList<>();       // [t]
    private final List<String> lrcText = new ArrayList<>();
    private final List<int[]> lrcW = new ArrayList<>();         // 逐字起始（0.01s）
    private final List<int[]> lrcD = new ArrayList<>();         // 逐字时长（0.01s）
    private long lyrRev = -2;
    private String lyrReqKey = "";
    private long lyrReqAt = 0;
    private volatile long lyrGen = 0;                            // 切歌/重取都进位，慢响应据此丢弃
    private String lyrSrc = "";

    private int curIdx = -2;
    private int fadeIdx = -2;
    private long fadeAt = 0;
    private final Tw lyrScroll = new Tw();
    private float scrollFrom = 0, scrollTo = 0, scrollY = 0;
    private float[] cum = null;                                  // 当前行每个字的累计宽度

    // 进度：基线 showMusic() 的 age 钳制 + 误差按比例收敛（Data.musicPos() 只有线性外推）
    private double posBase = 0, posCur = 0;
    private long posAt = 0, posPack = 0;
    private boolean posInit = false;

    // 逐字提前量（基线 SET.lead，单位 ms；?lead= 与设置面板都能改）
    private int leadMs = 120;

    // 频谱相位：暂停时冻结在最后一帧（基线 vzFrozen）
    private double vizT = 0;

    // 封面
    private volatile Bitmap art = null;
    private String songKey = "";
    private volatile String artKey = "";
    private volatile int artTry = 0;
    private volatile long artNextAt = 0;
    private volatile boolean artFail = false;
    private volatile boolean artBusy = false;
    static volatile Bitmap sharedArt;
    static volatile String sharedArtKey = "";

    // 动效
    private final Tw entTitle = new Tw(), entArtist = new Tw(), entDisc = new Tw();
    private final Tw[] btnTw = {null, new Tw(), new Tw(), new Tw(), new Tw(), new Tw(), new Tw(), new Tw(), new Tw()};
    private final long[] btnAt = new long[10];
    private boolean iconPause = false;

    private final RectF LAYER = new RectF();

    private boolean animating = false;
    public boolean animating() { return animating; }

    // 控制条命中区（绘制时写入，供触摸命中测试用）
    public static final int A_PREV = 1, A_PLAY = 2, A_NEXT = 3, A_MIC = 5, A_DISC = 6;
    /** K 歌话筒：歌词右下角，3D 球头 + 渐变杆身（烘图见 bakeMic）。 */
    private static final float MIC_CX = 854, MIC_CY = 358;
    private final float[] hitX = new float[7];
    private final float[] hitW = new float[7];
    private final float[] hitY = new float[7];
    private final float[] hitH = new float[7];

    /** @return 0 表示没点中控件。命中即回放基线的弹性缩放。 */
    public int hit(float lx, float ly) {
        for (int i = 1; i <= A_MIC; i++) {
            if (hitW[i] > 0 && lx >= hitX[i] && lx <= hitX[i] + hitW[i]
                    && ly >= hitY[i] && ly <= hitY[i] + hitH[i]) { punch(i); return i; }
        }
        if (lx >= DISC_X && lx <= DISC_X + DISC_S && ly >= DISC_Y && ly <= DISC_Y + DISC_S) return A_DISC;
        return 0;
    }

    /** 右侧竖排按钮列的命中区。 */
    private void setHit(int act, float cx, float cy, float dia) {
        hitX[act] = cx - dia / 2;
        hitY[act] = cy - dia / 2;
        hitW[act] = dia;
        hitH[act] = dia;
    }

    /** 基线 gsap fromTo scale .82→1：播放键 back.out(2.5)，其余 back.out(2.2)，400ms。 */
    public void punch(int act) {
        if (act == A_DISC || act < A_PREV || act > A_MIC) return;
        long now = System.currentTimeMillis();
        if (now - btnAt[act] < 220) return;
        btnAt[act] = now;
        btnTw[act].play(now, 400, Tw.BACK, act == A_PLAY ? 2.5f : 2.2f);
    }

    /** 提前量（ms）：宿主从设置里灌，0~300，与基线同量程。 */
    public void setLead(int ms) { leadMs = ms < 0 ? 0 : (ms > 300 ? 300 : ms); }
    public int lead() { return leadMs; }

    /** 平滑后的播放位置（秒），等价基线 mCurPos。 */
    public double position() { return posCur; }

    /** 每帧调用；负责拉歌词/封面这类低频动作。 */
    public void tick(Data d, long now) {
        // Cfg.lead 是设置的落盘值，也是这里的真值源；setLead() 只用于拖动中的即时预览
        int cl = Cfg.get().lead;
        if (cl != leadMs) setLead(cl);
        float dt = lastMs == 0 ? 0 : (now - lastMs) / 1000f;
        lastMs = now;
        if (dt > 1f) dt = 1f;                 // 静止跳帧后的空档不能折算成一整圈
        if (d.mPlaying) { rot += dt * 20f; if (rot >= 360) rot -= 360; animating = true; }

        String key = (d.mTitle == null ? "" : d.mTitle) + "|" + (d.mArtist == null ? "" : d.mArtist);
        if (!key.equals(songKey)) onSongChange(key, now);

        if (d.mLrev >= 0 && (!key.equals(lyrReqKey) || d.mLrev != lyrRev) && now - lyrReqAt > 4000) {
            lyrReqKey = key;
            lyrRev = d.mLrev;
            lyrReqAt = now;
            fetchLyrics(d.mTitle, d.mArtist);
        }
        if (!key.isEmpty() && art == null && !artFail && !artBusy && now >= artNextAt) {
            artBusy = true;
            fetchArt(key, artTry);
        }
    }

    /** 基线 showMusic() 的切歌分支：歌词、封面、入场动画都在这一刻清零。 */
    private void onSongChange(String key, long now) {
        songKey = key;
        synchronized (this) {
            lrc.clear(); lrcText.clear(); lrcW.clear(); lrcD.clear();
            lyrKey = ""; lyrSrc = "";
            cum = null;
        }
        curIdx = -2;
        fadeIdx = -2;
        lyrScroll.snap();
        scrollFrom = scrollTo = scrollY = 0;
        lyrReqKey = "";
        lyrRev = -2;
        lyrReqAt = 0;
        lyrGen++;

        art = null;
        tintFromArt = false;      // 底色跟着封面走：换歌先松手，新封面到了再靠过去
        artFail = false;
        artBusy = false;
        artTry = 0;
        artKey = key;
        artNextAt = now;

        playEntry(now);
    }

    /** gsap.from('#mtitle,#martist,.discwrap',{y:18,autoAlpha:0,.55s,stagger .09,power3.out}) */
    private void playEntry(long now) {
        entTitle.play(now, 550, Tw.QUART, 0);
        entArtist.play(now + 90, 550, Tw.QUART, 0);
        entDisc.play(now + 180, 550, Tw.QUART, 0);
    }

    private void fetchLyrics(final String title, final String artist) {
        final String wantKey = (title == null ? "" : title) + "|" + (artist == null ? "" : artist);
        final long gen = ++lyrGen;
        new Thread(() -> {
            try {
                String s = Net.httpGet("/api/lyrics?title=" + Net.enc(title) + "&artist=" + Net.enc(artist), 6000);
                if (s == null) return;
                JSONObject o = new JSONObject(s);
                if (gen != lyrGen) return;
                String k = o.optString("key", "");
                if (!k.isEmpty() && !k.equals(wantKey)) return;
                JSONArray la = o.optJSONArray("lrc");
                JSONArray wa = o.optJSONArray("w");
                JSONArray da = o.optJSONArray("wd");
                if (da == null) da = o.optJSONArray("d");
                List<double[]> nl = new ArrayList<>();
                List<String> nt = new ArrayList<>();
                List<int[]> nw = new ArrayList<>();
                List<int[]> nd = new ArrayList<>();
                if (la != null) {
                    for (int i = 0; i < la.length(); i++) {
                        JSONArray row = la.optJSONArray(i);
                        if (row == null) continue;
                        nl.add(new double[]{row.optDouble(0, 0)});
                        nt.add(row.optString(1, ""));
                        nw.add(toInts(wa, i));
                        nd.add(toInts(da, i));
                    }
                }
                String src = o.optString("lsrc", "");
                synchronized (Music.this) {
                    if (gen != lyrGen || !wantKey.equals(songKey)) return;
                    lrc.clear(); lrcText.clear(); lrcW.clear(); lrcD.clear();
                    lrc.addAll(nl); lrcText.addAll(nt); lrcW.addAll(nw); lrcD.addAll(nd);
                    lyrKey = wantKey;
                    lyrSrc = src;
                    curIdx = -2;
                    cum = null;
                }
            } catch (Exception ignored) { }
        }, "lyrics").start();
    }

    private static int[] toInts(JSONArray arr, int i) {
        if (arr == null) return null;
        JSONArray row = arr.optJSONArray(i);
        if (row == null) return null;
        int[] r = new int[row.length()];
        for (int j = 0; j < r.length; j++) r[j] = row.optInt(j, 0);
        return r;
    }

    /** 封面拿不到（切歌瞬间服务端 thumbnail 还是 None → 404）：3s、7s 各补一次，之后留 ♫。 */
    private void fetchArt(final String key, final int attempt) {
        new Thread(() -> {
            Bitmap bm = null;
            float hue = -1f;
            try {
                String path = "/api/music/art?k=" + Net.enc(key) + (attempt > 0 ? "&r=" + attempt : "");
                byte[] b = Net.httpBytes(path, 6000);
                if (b != null && b.length >= 256) {
                    // 画质优先：ARGB_8888 原尺寸解码（副屏专职显示，内存不设限），色带糊边一并消掉
                    BitmapFactory.Options op = new BitmapFactory.Options();
                    op.inPreferredConfig = Bitmap.Config.ARGB_8888;
                    bm = BitmapFactory.decodeByteArray(b, 0, b.length, op);
                    if (bm != null) hue = dominantHue(bm);
                }
            } catch (Exception ignored) { }
            synchronized (Music.this) {
                artBusy = false;
                if (!key.equals(artKey)) return;
                if (bm != null) {
                    art = bm;
                    sharedArt = bm;
                    sharedArtKey = key;
                    artFail = false;
                    tintFromArt = hue >= 0;      // 全灰的封面别硬凑一个色相
                    if (hue >= 0) artHue = hue;
                    return;
                }
                if (artTry >= 2) { artFail = true; return; }
                artTry++;
                artNextAt = System.currentTimeMillis() + (artTry == 2 ? 4000 : 3000);
            }
        }, "art").start();
    }

    /** 基线 showMusic() 末段：age 只在 (0,3) 采信，误差超 1s 硬对齐，否则按一半吃掉。 */
    private void updatePos(Data d, long now) {
        boolean playing = d.mPlaying;
        double dur = d.mDur;
        if (d.mAtMs != posPack) {
            posPack = d.mAtMs;
            double age = (d.mAge > 0 && d.mAge < 3) ? d.mAge : 0;
            double sPos = d.mPos + (playing ? age : 0);
            double local = posInit ? (playing ? posBase + (now - posAt) / 1000.0 : posBase) : sPos;
            double err = sPos - local;
            if (!posInit || !playing || Math.abs(err) > 1.0) posBase = sPos;
            else posBase = local + err * 0.5;
            posAt = now;
            posInit = true;
        }
        if (playing) {
            double p = posBase + (now - posAt) / 1000.0;
            if (dur > 0 && p > dur) p = dur;
            posCur = p < 0 ? 0 : p;
        } else {
            double p = posBase;
            if (dur > 0 && p > dur) p = dur;
            posCur = p < 0 ? 0 : p;
        }
    }

    // ══ 绘制 ═══════════════════════════════════════════
    public void draw(Canvas c, Data d, long now) {
        animating = false;
        updatePos(d, now);
        musicBg(c, d, now);

        float pd = entDisc.p(now);
        if (pd >= 1f) {
            drawDisc(c, now);
            drawArm(c);
        } else {
            int sd = c.saveLayerAlpha(DISC_X - 34, DISC_Y - 38,
                    ARM_X + ARM_S + 18, ARM_Y + ARM_S + 26, (int) (255 * pd + 0.5f));
            c.translate(0, 18 * (1 - pd));
            drawDisc(c, now);
            drawArm(c);
            c.restoreToCount(sd);
            animating = true;
        }
        drawRight(c, d, now);
        drawViz(c, d, now);
        drawControls(c, d, now);
        drawProgress(c, d);
        for (int i = A_PREV; i <= A_MIC; i++) if (btnTw[i].busy()) animating = true;
        if (entTitle.busy() || entArtist.busy()) animating = true;
        if (lyrScroll.busy() || fadeIdx >= 0 && now - fadeAt < 320) animating = true;
        if (artBusy) animating = true;              // 封面是异步回来的，得留一帧重画
        if (d.mPlaying) animating = true;
    }

    /**
     * 页面底色：渐变主色取封面主色（有封面锁死不游走），亮角 → 暗角一路铺开色相，
     * 点阵/柔光烘进底图，随主色 15° 一档重烘；再叠一层缓慢游动的柔光。没封面才慢慢转色相。
     */
    private Bitmap bgCache;
    private float bgCacheHue = Float.NaN;
    private final float[] hsv = new float[3];
    private final Matrix glowM = new Matrix();
    private float tintHue = 352f, glowHue = 352f;
    private boolean tintFromArt = false;
    private float artHue = 352f;
    private long bgLastNow = 0;
    private RadialGradient glowG;              // 只在色相变化 >4° 时重建，不是每帧
    private static final float GLOW_R = 360f;

    private void musicBg(Canvas c, Data d, long now) {
        float dt = bgLastNow == 0 ? 16f : Math.min(400f, now - bgLastNow);
        bgLastNow = now;
        float k = 1f - (float) Math.exp(-dt / 1400.0);      // 约 1.4s 走完 63%
        // 背景渐变主色 = 封面主色（锁死不游走）；没封面才每 6 分钟转一圈
        float to = tintFromArt ? artHue : (now % 360000f) / 360000f * 360f;
        tintHue = hueStep(tintHue, to, k);

        // 底图渐变随主色 15° 一档重烘（和彩胶同一套锚点）
        float q = (float) (Math.floor(tintHue / 15.0) * 15.0);
        if (bgCache == null || q != bgCacheHue) {
            if (bgCache != null) bgCache.recycle();
            bgCacheHue = q;
            bgCache = bakeNeutralBg(q);
        }
        int bgSave = c.save();
        c.scale(1f / Ui.pxScale, 1f / Ui.pxScale);   // 底图按物理像素烘焙，1:1 blit
        c.drawBitmap(bgCache, 0, 0, null);
        c.restoreToCount(bgSave);

        // 低频呼吸：游动柔光的半径随鼓点微微涨缩
        float bass = 0f;
        if (d.specN > 4 && now - d.specAtMs < 1500) {
            for (int i = 0; i < 4; i++) bass += Math.max(0f, Math.min(100f, d.spec[i]));
            bass /= 4f * 100f;
        }

        // 只在色相真的挪了才重建渐变：hueStep(...,1f) 返回的是绝对色相不是差值，
        // 拿它跟 4 比等于每帧都新建一个 RadialGradient。
        float gdh = Math.abs(glowHue - tintHue);
        if (gdh > 180f) gdh = 360f - gdh;
        if (glowG == null || gdh > 4f) {
            glowHue = tintHue;
            hsv[0] = glowHue; hsv[1] = 0.22f; hsv[2] = 1f;
            int hot = Color.HSVToColor(0x22, hsv), cold = Color.HSVToColor(0x00, hsv);
            glowG = new RadialGradient(0, 0, GLOW_R,
                    new int[]{hot, cold}, new float[]{0f, 1f}, Shader.TileMode.CLAMP);
        }
        // 圆心走一条慢李萨如（一圈 ~70s），半径随鼓点涨缩 12%
        float t = now / 1000f;
        float gx = 480 + 300f * (float) Math.sin(t * 0.09);
        float gy = 270 + 150f * (float) Math.sin(t * 0.061 + 1.1);
        glowM.setScale(1f + 0.12f * bass, 1f + 0.12f * bass);
        glowM.postTranslate(gx, gy);
        glowG.setLocalMatrix(glowM);
        Ui.shader(glowG);
        c.drawRect(0, 0, 960, 540, Ui.P);
        Ui.P.setShader(null);
        if (d.mPlaying) animating = true;       // 播着才维持游动；暂停就停成静帧，不白占 30fps
    }

    /** 色相沿最短弧走（350°→10° 该加 20°，不是减 340°）。 */
    private static float hueStep(float from, float to, float k) {
        float dh = to - from;
        while (dh > 180f) dh -= 360f;
        while (dh < -180f) dh += 360f;
        float v = from + dh * k;
        v %= 360f;
        return v < 0 ? v + 360f : v;
    }

    private static Bitmap bakeNeutralBg(float hue) {
        float px = Math.max(1f, Ui.pxScale);
        Bitmap bm = Bitmap.createBitmap(Math.round(960 * px), Math.round(540 * px), Bitmap.Config.ARGB_8888);
        Canvas bc = new Canvas(bm);
        bc.setDensity(Bitmap.DENSITY_NONE);
        bc.scale(px, px);
        // 渐变主色 = 封面主色：上浅下深（两端拉开，渐变要一眼看得出）
        int c0 = android.graphics.Color.HSVToColor(new float[]{hue, 0.24f, 1.00f});
        int c1 = android.graphics.Color.HSVToColor(new float[]{hue, 0.55f, 0.62f});
        int c2 = android.graphics.Color.HSVToColor(new float[]{hue, 0.75f, 0.26f});
        LinearGradient g = new LinearGradient(0, 0, 0, 540,
                new int[]{c0, c1, c2}, new float[]{0f, 0.46f, 1f},
                Shader.TileMode.CLAMP);
        Ui.shader(g);
        Ui.P.setStyle(Paint.Style.FILL);
        bc.drawRect(0, 0, 960, 540, Ui.P);
        Ui.P.setShader(null);
        // 原来三团红色柔光改成中性：亮的地方提白、右下角压一点灰，色相全交给上面的 tint
        glow(bc, 96, 21.6f, 520, 0x2FFFFFFF);
        glow(bc, 250, 248, 420, 0x1AFFFFFF);
        glow(bc, 883, 518, 500, 0x14000000);
        return bm;
    }

    /**
     * 封面主色相：按「饱和 × 亮度」做色相向量的加权平均，比取出现最多的颜色稳
     * （大片黑底 + 一小块亮色时，众数是黑的）。只采 ~250 个点，在取图线程里跑。
     *
     * @return -1 表示这张基本无彩色，交给时间漂移去换色
     */
    private static float dominantHue(Bitmap bm) {
        float sx = 0f, sy = 0f, wsum = 0f;
        int w = bm.getWidth(), h = bm.getHeight();
        int stepX = Math.max(1, w / 18), stepY = Math.max(1, h / 14);
        float[] hsv = new float[3];
        for (int y = 0; y < h; y += stepY) {
            for (int x = 0; x < w; x += stepX) {
                Color.colorToHSV(bm.getPixel(x, y), hsv);
                float wt = hsv[1] * (0.25f + hsv[2] * 0.75f);
                sx += (float) Math.cos(Math.toRadians(hsv[0])) * wt;
                sy += (float) Math.sin(Math.toRadians(hsv[0])) * wt;
                wsum += wt;
            }
        }
        if (wsum < 0.35f) return -1f;
        float hue = (float) Math.toDegrees(Math.atan2(sy, sx));
        return hue < 0 ? hue + 360f : hue;
    }

    private static void glow(Canvas c, float x, float y, float r, int color) {
        int a = (color >>> 24) & 0xFF;
        RadialGradient g = new RadialGradient(x, y, r, new int[]{(a << 24) | (color & 0xFFFFFF), color & 0x00FFFFFF},
                new float[]{0f, 1f}, Shader.TileMode.CLAMP);
        Ui.shader(g);
        c.drawRect(0, 0, 960, 540, Ui.P);
        Ui.P.setShader(null);
    }

    private Bitmap discCache;
    private float discCacheHue = Float.NaN;

    // 几何固定的渐变只建一次：每帧 new RadialGradient 是这页唯一的常驻分配
    private static final RectF ART_DST = new RectF(-ART_R, -ART_R, ART_R, ART_R);
    private RadialGradient noArtRimG;
    private LinearGradient noArtG, armGrad, headGrad;

    private void initShaders() {
        if (noArtG != null) return;
        noArtG = new LinearGradient(-ART_R, -ART_R, ART_R, ART_R,
                new int[]{0xE6FFFFFF, 0xF2FFE8E8}, new float[]{0f, 1f}, Shader.TileMode.CLAMP);
        noArtRimG = new RadialGradient(0, 0, ART_R,
                new int[]{0x00FFFFFF, 0x00FFFFFF, 0x66FFFFFF}, new float[]{0f, 0.62f, 1f},
                Shader.TileMode.CLAMP);
        float k = ARM_S / 200f;
        armGrad = new LinearGradient(ARM_X + 20 * k, ARM_Y, ARM_X + 180 * k, ARM_Y + 200 * k,
                new int[]{0xFFFF9A9A, 0xFFEE4A4A, 0xFFC20C0C}, new float[]{0f, 0.5f, 1f},
                Shader.TileMode.CLAMP);
        headGrad = new LinearGradient(ARM_X + 137 * k, ARM_Y + 147.6f * k,
                ARM_X + 163 * k, ARM_Y + 156.4f * k, 0xFFF25555, 0xFFA80C0C, Shader.TileMode.CLAMP);
    }

    private void drawDisc(Canvas c, long now) {
        // 彩胶：盘面底色跟封面主色走，色相每 15° 一档换一次烘图
        float wantHue = tintFromArt ? artHue : tintHue;
        float qHue = (float) (Math.floor(wantHue / 15.0) * 15.0);
        if (discCache == null || qHue != discCacheHue) {
            if (discCache != null) discCache.recycle();
            discCacheHue = qHue;
            discCache = buildDisc(qHue);
        }
        int save = c.save();
        c.translate(DISC_X + DISC_S / 2, DISC_Y + DISC_S / 2);
        if (rot != 0) c.rotate(rot);
        int ds = c.save();
        c.scale(1f / Ui.pxScale, 1f / Ui.pxScale);   // 盘面按物理像素烘焙，1:1 blit
        c.drawBitmap(discCache, -discCache.getWidth() / 2f, -discCache.getHeight() / 2f, null);
        c.restoreToCount(ds);
        initShaders();
        Ui.PATH.reset();
        Ui.PATH.addCircle(0, 0, ART_R, Path.Direction.CW);
        int s2 = c.save();
        c.clipPath(Ui.PATH);
        Bitmap a = art;
        if (a != null) {
            c.drawBitmap(a, null, ART_DST, Ui.PBLIT);
        } else {
            noArt(c, ART_R, 38, noArtG, noArtRimG, 0x8CEC4141);
        }
        c.restoreToCount(s2);
        if (a != null) {
            // .disc img{ border:3px solid rgba(255,255,255,0.98) }
            Ui.PS.setShader(null);
            Ui.PS.setStyle(Paint.Style.STROKE);
            Ui.PS.setStrokeWidth(3);
            Ui.PS.setColor(0xFAFFFFFF);
            c.drawCircle(0, 0, ART_R + 1.5f, Ui.PS);
        }
        // 中心孔：白孔 + 2px 红环（.disc:after）
        Ui.P.setShader(null);
        Ui.P.setStyle(Paint.Style.FILL);
        Ui.P.setColor(0xFFFFFFFF);
        c.drawCircle(0, 0, DISC_S * 0.03f, Ui.P);
        Ui.PS.setShader(null);
        Ui.PS.setStyle(Paint.Style.STROKE);
        Ui.PS.setStrokeWidth(2);
        Ui.PS.setColor(0x80EC4141);
        c.drawCircle(0, 0, DISC_S * 0.03f + 1, Ui.PS);
        c.restoreToCount(save);

        // 玻璃高光扫动：屏幕坐标系的高光弧不跟盘面转（像光打在胶面上），
        // 相位取自 rot —— 转盘停、光就停。
        int hs = c.save();
        c.translate(DISC_X + DISC_S / 2, DISC_Y + DISC_S / 2);
        Ui.P.setStyle(Paint.Style.STROKE);
        Ui.P.setShader(null);
        Ui.P.setStrokeCap(Paint.Cap.BUTT);
        Ui.P.setStrokeWidth(DISC_S * 0.085f);
        float sweep = (rot * 0.55f) % 360f;
        Ui.R.set(-DISC_S * 0.465f, -DISC_S * 0.465f, DISC_S * 0.465f, DISC_S * 0.465f);
        Ui.P.setColor(0x13FFFFFF);
        c.drawArc(Ui.R, sweep, 54, false, Ui.P);
        Ui.P.setColor(0x0BFFFFFF);
        Ui.P.setStrokeWidth(DISC_S * 0.16f);
        c.drawArc(Ui.R, sweep + 74, 32, false, Ui.P);
        c.restoreToCount(hs);
    }

    /** ♫ 兜底盘：.mnofallback 与悬浮唱片的 .fdfb 同一套画法，只有半径、字号、配色不同。 */
    static void noArt(Canvas c, float r, float glyph, Shader base, Shader rim, int col) {
        Ui.shader(base);
        Ui.P.setStyle(Paint.Style.FILL);
        c.drawCircle(0, 0, r, Ui.P);
        if (rim != null) {
            Ui.shader(rim);
            c.drawCircle(0, 0, r, Ui.P);
        }
        Ui.P.setShader(null);
        Ui.txtC(c, "♫", 0, 0, glyph, col, Ui.SANS);
    }

    /** 黑胶盘面：径向高光 + 40 圈纹路 + 135° 底色，一次性烘到位图（物理像素，画质优先）。
     *  hue 彩胶：盘面底色跟封面主色走，每 15° 一档重烘（每档最多约半分钟一次，摊销可忽略）。 */
    private Bitmap buildDisc(float hue) {
        float px = Math.max(1f, Ui.pxScale);
        int s = Math.round(DISC_S * px);
        Bitmap bm = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bm);
        c.setDensity(Bitmap.DENSITY_NONE);
        c.scale(px, px);
        float cx = DISC_S / 2f, cy = DISC_S / 2f, R = DISC_S / 2f;
        int c0 = android.graphics.Color.HSVToColor(new float[]{hue, 0.28f, 0.20f});
        int c1 = android.graphics.Color.HSVToColor(new float[]{hue, 0.42f, 0.09f});
        int c2 = android.graphics.Color.HSVToColor(new float[]{hue, 0.32f, 0.27f});
        LinearGradient base = new LinearGradient(0, 0, DISC_S, DISC_S,
                new int[]{c0, c1, c2}, new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP);
        Ui.shader(base);
        Ui.P.setStyle(Paint.Style.FILL);
        c.drawCircle(cx, cy, R, Ui.P);
        Ui.P.setShader(null);
        // 纹路
        for (int i = 0; i < 40; i++) {
            float r = R * (0.36f + i * 0.0155f);
            Ui.PS.setShader(null);
            Ui.PS.setStyle(Paint.Style.STROKE);
            Ui.PS.setStrokeWidth(i % 2 == 0 ? 3f : 2f);
            Ui.PS.setColor(i % 2 == 0 ? 0x1A000000 : 0x12FFFFFF);
            c.drawCircle(cx, cy, r, Ui.PS);
        }
        // 左上高光
        RadialGradient hl = new RadialGradient(DISC_S * 0.32f, DISC_S * 0.22f, DISC_S * 0.62f,
                new int[]{0x3DFFFFFF, 0x00FFFFFF}, new float[]{0f, 1f}, Shader.TileMode.CLAMP);
        Ui.shader(hl);
        c.drawCircle(cx, cy, R, Ui.P);
        Ui.P.setShader(null);
        return bm;
    }

    private void drawArm(Canvas c) {
        // tonearm{ filter:drop-shadow(0 5px 9px rgba(150,25,30,0.32)) }：整组剪影压一层半透明
        LAYER.set(ARM_X - 6, ARM_Y - 6, ARM_X + ARM_S + 6, ARM_Y + ARM_S + 6);
        int sv = c.saveLayerAlpha(LAYER, 0x52);
        c.translate(0, 5);
        armShapes(c, true);
        c.restoreToCount(sv);
        armShapes(c, false);
    }

    /** @param flat 投影通道只画剪影，配色一律压成同一个不透明深红。 */
    private void armShapes(Canvas c, boolean flat) {
        initShaders();
        float k = ARM_S / 200f;
        float ox = ARM_X, oy = ARM_Y;
        float px = ox + 185 * k, py = oy + 27 * k;
        // 臂杆：M185 27 C 187 82 176 124 152 148
        Ui.PATH.reset();
        Ui.PATH.moveTo(px, py);
        Ui.PATH.cubicTo(ox + 187 * k, oy + 82 * k, ox + 176 * k, oy + 124 * k, ox + 152 * k, oy + 148 * k);
        Ui.PS.setShader(flat ? null : armGrad);
        Ui.PS.setStyle(Paint.Style.STROKE);
        Ui.PS.setStrokeWidth((flat ? 5.2f : 3.8f) * k);
        Ui.PS.setStrokeCap(Paint.Cap.ROUND);
        Ui.PS.setColor(0xFF96191E);
        c.drawPath(Ui.PATH, Ui.PS);
        if (!flat) {
            // 高亮道是同一根曲线 translate(-0.8 -0.6)
            Ui.PATH.reset();
            Ui.PATH.moveTo(px - 0.8f * k, py - 0.6f * k);
            Ui.PATH.cubicTo(ox + 186.2f * k, oy + 81.4f * k, ox + 175.2f * k, oy + 123.4f * k,
                    ox + 151.2f * k, oy + 147.4f * k);
            Ui.PS.setShader(null);
            Ui.PS.setStrokeWidth(1.1f * k);
            Ui.PS.setColor(0xB3FFFFFF);
            c.drawPath(Ui.PATH, Ui.PS);
        }

        // 枢轴
        Ui.P.setShader(null);
        Ui.P.setStyle(Paint.Style.FILL);
        Ui.P.setColor(0xFF96191E);
        c.drawCircle(px, py, 10 * k, Ui.P);
        if (!flat) {
            Ui.shader(armGrad);
            c.drawCircle(px, py, 10 * k, Ui.P);
            Ui.P.setShader(null);
            Ui.PS.setStyle(Paint.Style.STROKE);
            Ui.PS.setStrokeWidth(1.2f * k);
            Ui.PS.setColor(0xEBFFFFFF);
            c.drawCircle(px, py, 10 * k, Ui.PS);
            Ui.P.setColor(0xFF8F1010);
            c.drawCircle(px, py, 3.4f * k, Ui.P);
            Ui.P.setColor(0xFFFFFFFF);
            c.drawCircle(px - 1.6f * k, py - 2.2f * k, 1.5f * k, Ui.P);
        }

        // 唱头：rotate(46 150 152) 的 26×8.8 圆角矩形
        int save = c.save();
        c.rotate(46, ox + 150 * k, oy + 152 * k);
        Ui.shader(flat ? null : headGrad);
        Ui.P.setColor(0xFF96191E);
        Ui.P.setStyle(Paint.Style.FILL);
        Ui.R.set(ox + 137 * k, oy + 147.6f * k, ox + 163 * k, oy + 156.4f * k);
        c.drawRoundRect(Ui.R, 4.4f * k, 4.4f * k, Ui.P);
        Ui.P.setShader(null);
        if (!flat) {
            Ui.P.setColor(0x8CFFFFFF);
            Ui.R.set(ox + 137 * k, oy + 147.6f * k, ox + 163 * k, oy + 150.6f * k);
            c.drawRoundRect(Ui.R, 1.5f * k, 1.5f * k, Ui.P);
            Ui.P.setColor(0xD97D0A0A);
            Ui.R.set(ox + 154.5f * k, oy + 149 * k, ox + 156.7f * k, oy + 154.8f * k);
            c.drawRoundRect(Ui.R, 1.1f * k, 1.1f * k, Ui.P);
        }
        c.restoreToCount(save);

        if (flat) {
            Ui.PS.setColor(0xFF96191E);
            Ui.PS.setStrokeWidth(3.2f * k);
            c.drawLine(ox + 139 * k, oy + 149 * k, ox + 131 * k, oy + 141 * k, Ui.PS);
            Ui.P.setColor(0xFF96191E);
            c.drawCircle(ox + 130.4f * k, oy + 140.4f * k, 2.4f * k, Ui.P);
            return;
        }
        // 唱针
        Ui.PS.setColor(0xFFE04A4A);
        Ui.PS.setStrokeWidth(1.6f * k);
        c.drawLine(ox + 139 * k, oy + 149 * k, ox + 131 * k, oy + 141 * k, Ui.PS);
        Ui.P.setShader(null);
        Ui.P.setStyle(Paint.Style.FILL);
        Ui.P.setColor(0xFFFFFFFF);
        c.drawCircle(ox + 130.4f * k, oy + 140.4f * k, 1.7f * k, Ui.P);
    }

    private void drawRight(Canvas c, Data d, long now) {
        float cxm = RIGHT_X + RIGHT_W / 2f;
        String title = Ui.ellipsize(d.mTitle == null ? "--" : d.mTitle, RIGHT_W, 32, Ui.SANS_B);
        String artist = d.mArtist == null ? "" : d.mArtist;
        float p1 = entTitle.p(now), p2 = entArtist.p(now);
        if (p1 < 1f) {
            int s = c.saveLayerAlpha(RIGHT_X, 66, RIGHT_X + RIGHT_W, 112, (int) (255 * p1 + 0.5f));
            c.translate(0, 18 * (1 - p1));
            Ui.txtC(c, title, cxm, 88, 32, Ui.MUSIC_TEXT, Ui.SANS_B);
            c.restoreToCount(s);
        } else {
            Ui.txtC(c, title, cxm, 88, 32, Ui.MUSIC_TEXT, Ui.SANS_B);
        }
        float ax = cxm - Ui.width(artist, 13.5f, Ui.SANS, 1.4f) / 2f;
        if (p2 < 1f) {
            int s = c.saveLayerAlpha(RIGHT_X, 106, RIGHT_X + RIGHT_W, 132, (int) (255 * p2 + 0.5f));
            c.translate(0, 18 * (1 - p2));
            Ui.txtLS(c, artist, ax, 118, 13.5f, 0xB32B2B2B, Ui.SANS, 1.4f);
            c.restoreToCount(s);
        } else {
            Ui.txtLS(c, artist, ax, 118, 13.5f, 0xB32B2B2B, Ui.SANS, 1.4f);
        }
        lyrics(c, d, now);
    }

    private void lyrics(Canvas c, Data d, long now) {
        int n;
        synchronized (this) { n = lrc.size(); }
        if (n == 0) return;
        double t = posCur;
        int idx = -1;
        synchronized (this) {
            for (int i = 0; i < n; i++) if (lrc.get(i)[0] <= t) idx = i;
        }
        if (idx != curIdx) {
            if (curIdx >= 0) { fadeIdx = curIdx; fadeAt = now; }
            curIdx = idx;
            cum = null;
            float tgt = idx < 0 ? 0 : Math.max(0, idx * LYR_ROW + LYR_ROW / 2 - LYR_H / 2);
            if (Math.abs(tgt - scrollTo) > 0.01f) {
                scrollFrom = scrollY;
                scrollTo = tgt;
                lyrScroll.play(now, 500, Tw.LYR, 0);   // .lyr{ transition:transform .5s cubic-bezier(.22,.61,.36,1) }
            }
        }
        scrollY = lyrScroll.busy() ? scrollFrom + (scrollTo - scrollFrom) * lyrScroll.p(now) : scrollTo;

        int first = Math.max(0, (int) ((scrollY - LYR_ROW) / LYR_ROW));
        int last = Math.min(n - 1, (int) ((scrollY + LYR_H) / LYR_ROW) + 1);
        if (first > last) return;

        // 逐行 alpha 渐隐，替代旧的 saveLayer+DST_IN 蒙版：老 HWUI 把带 xfermode 的
        // 离屏图层合成出重采样毛边，整屏歌词都糊了；行间渐隐按行乘 alpha 效果等价，
        // 字直接画在主画布上，和标题一样锐。
        int sv = c.save();
        c.clipRect(LYR_BOX.left, LYR_BOX.top, LYR_BOX.right, LYR_BOX.bottom);
        for (int i = first; i <= last; i++) {
            float y = LYR_Y + i * LYR_ROW - scrollY;
            float cy = y + LYR_ROW / 2;
            if (cy < LYR_Y - LYR_ROW || cy > LYR_Y + LYR_H + LYR_ROW) continue;
            float fade = lyrFade(cy);
            String text = lrcText.get(i);
            boolean act = (i == idx);
            if (act) {
                if (Cfg.get().kar) {
                    drawKaraoke(c, i, text, RIGHT_X, cy, t + leadMs / 1000.0, d.mPlaying, fade);
                } else {
                    Ui.txt(c, Ui.ellipsize(text, RIGHT_W, 23, Ui.SANS_M), RIGHT_X + RIGHT_W / 2, cy, 23,
                            withAlpha(LYR_HOT, fade), Ui.SANS_M, Paint.Align.CENTER);
                }
            } else {
                int col = LYR_DIM;
                if (i == fadeIdx) {
                    float q = (now - fadeAt) / 300f;
                    if (q < 1f) col = mix(LYR_HOT, LYR_DIM, q);
                    else fadeIdx = -2;
                }
                Ui.txt(c, Ui.ellipsize(text, RIGHT_W, 19, Ui.SANS), RIGHT_X + RIGHT_W / 2, cy, 19,
                        withAlpha(col, fade), Ui.SANS, Paint.Align.CENTER);
            }
        }
        c.restoreToCount(sv);
    }

    /** 行间渐隐：上下各 20% 线性淡到 5%（等价旧蒙版的四段渐变）。 */
    private static float lyrFade(float cy) {
        float t = (cy - LYR_Y) / LYR_H;
        if (t <= 0f || t >= 1f) return 0.05f;
        if (t < 0.2f) return 0.05f + 0.95f * (t / 0.2f);
        if (t > 0.8f) return 0.05f + 0.95f * ((1f - t) / 0.2f);
        return 1f;
    }

    private static final RectF LYR_BOX = new RectF(RIGHT_X - 4, LYR_Y, RIGHT_X + RIGHT_W + 8, LYR_Y + LYR_H);

    private void drawKaraoke(Canvas c, int idx, String text, float x, float cy, double tk, boolean playing, float fade) {
        if (text == null || text.isEmpty()) return;
        // 截断后居中：测量与绘制用同一个字符串，唱位光标才不会偏
        text = Ui.ellipsize(text, RIGHT_W, 23, Ui.SANS_M);
        x = RIGHT_X + (RIGHT_W - Ui.width(text, 23, Ui.SANS_M, 0)) / 2f;
        int n = text.length();
        if (cum == null || cum.length != n + 1) {
            cum = new float[n + 1];
            Ui.PT.setTypeface(Ui.SANS_M);
            Ui.PT.setTextSize(23);
            Ui.PT.setLetterSpacing(0f);
            for (int i = 0; i < n; i++) cum[i] = Ui.PT.measureText(text, 0, i);
            cum[n] = Ui.PT.measureText(text);
        }

        double t0;
        int[] w, dd;
        synchronized (this) {
            t0 = lrc.get(idx)[0];
            w = lrcW.get(idx);
            dd = lrcD.get(idx);
        }
        if (w == null || w.length != n + 1) {
            // 均分兜底：没有逐字数据时按字均分这一行的时长（上限 0.4s/字）
            double tNext;
            synchronized (this) {
                tNext = (idx + 1 < lrc.size()) ? lrc.get(idx + 1)[0] : t0 + Math.max(2.5, n * 0.4);
            }
            double eff = Math.min(tNext - t0, Math.max(1.0, n * 0.4));
            w = new int[n + 1];
            for (int j = 0; j < n; j++) w[j] = (int) Math.round((n > 1 ? eff * j / n : 0) * 100);
            w[n] = (int) Math.round(eff * 100);
            dd = null;
        }
        int ci = -1;
        for (int i = 0; i < n; i++) if (t0 + w[i] / 100.0 <= tk) ci = i;

        // 当前字呼吸高亮：相位跟播放时间走，暂停即冻结
        if (ci >= 0) {
            float breath = 0.5f + 0.5f * (float) Math.sin(tk * 3.2 + 1.1);
            Ui.P.setStyle(Paint.Style.FILL);
            Ui.P.setShader(null);
            Ui.P.setColor(((int) ((26 + 30 * breath) * fade) << 24) | 0x00FFFFFF);
            Ui.R.set(x + cum[ci] - 2, cy - LYR_ROW * 0.42f,
                    x + cum[Math.min(n, ci + 1)] + 2, cy + LYR_ROW * 0.42f);
            c.drawRoundRect(Ui.R, 6, 6, Ui.P);
        }

        // 先整行灰
        Ui.txtL(c, Ui.ellipsize(text, RIGHT_W, 23, Ui.SANS_M), x, cy, 23, withAlpha(LYR_BASE, fade), Ui.SANS_M);
        if (ci < 0) return;

        double s0 = t0 + w[ci] / 100.0;
        double e0 = t0 + w[ci + 1] / 100.0;
        if (dd != null && ci < dd.length && dd[ci] > 0) {
            double e1 = s0 + dd[ci] / 100.0;
            if (e1 < e0) e0 = e1;
        }
        double dd2 = e0 - s0;
        double p = dd2 > 0.02 ? (tk - s0) / dd2 : 1;
        if (p < 0) p = 0; else if (p > 1) p = 1;

        float clipX = x + cum[ci] + (float) p * (cum[ci + 1] - cum[ci]);
        int save = c.save();
        c.clipRect(x - 2, cy - LYR_ROW / 2, clipX, cy + LYR_ROW / 2);
        // 单遍实画：偏移叠影会让整行发糊，发光交给唱位光标
        Ui.txtL(c, Ui.ellipsize(text, RIGHT_W, 23, Ui.SANS_M), x, cy, 23, withAlpha(LYR_HOT, fade), Ui.SANS_M);
        c.restoreToCount(save);
        if (p < 1) {
            // 唱位光标：柔晕 + 亮芯，贴着逐字推进的边界走
            Ui.P.setStyle(Paint.Style.FILL);
            Ui.P.setShader(null);
            Ui.P.setColor(((int) (0x2E * fade) << 24) | 0x00FFFFFF);
            Ui.R.set(clipX - 2.5f, cy - LYR_ROW * 0.38f, clipX + 2.5f, cy + LYR_ROW * 0.38f);
            c.drawRoundRect(Ui.R, 2.5f, 2.5f, Ui.P);
            Ui.P.setColor(((int) (0x8C * fade) << 24) | 0x00FFFFFF);
            Ui.R.set(clipX - 0.8f, cy - LYR_ROW * 0.34f, clipX + 0.8f, cy + LYR_ROW * 0.34f);
            c.drawRoundRect(Ui.R, 0.8f, 0.8f, Ui.P);
        }
        if (p < 1 || playing) animating = true;
    }

    // 频谱平滑与峰值保持：起振快、回落慢，顶帽跟峰
    private final float[] vizVal = new float[BARS];
    private final float[] vizPeak = new float[BARS];
    private long vizLastMs = 0;

    private void drawViz(Canvas c, Data d, long now) {
        if (d.mPlaying) vizT = posCur;              // 暂停不推进相位，柱子冻在最后一帧
        boolean live = d.specN > 1 && now - d.specAtMs < 1500;
        int sn = d.specN;
        float dt = vizLastMs == 0 ? 16f : Math.min(120f, now - vizLastMs);
        vizLastMs = now;

        // 目标值：live 走频段间插值（56 根各有真实值，不再索引重复拉伸）；
        // 暂停且没有新数据 → 冻结相位，柱子停在最后一帧，不塌底。
        boolean frozen = !live && !d.mPlaying;
        if (!frozen) {
            for (int i = 0; i < BARS; i++) {
                float target;
                if (live) {
                    float pos = sn > 1 ? i * (sn - 1) / (float) (BARS - 1) : 0f;
                    int k0 = (int) pos;
                    float f = pos - k0;
                    int k1 = Math.min(sn - 1, k0 + 1);
                    float v = d.spec[k0] * (1 - f) + d.spec[k1] * f;
                    target = (float) Math.min(1.0, 0.10 + 1.25 * (Math.max(0, Math.min(100, v)) / 100.0));
                } else {
                    double a = Math.sin(vizT * 2.6 + i * 0.45);
                    double b = Math.sin(vizT * 1.1 - i * 0.19 + 1.2);
                    double env = 0.62 + 0.38 * Math.abs(Math.sin(i / (double) BARS * Math.PI));
                    target = (float) Math.min(1.0, (0.16 + 0.84 * Math.abs(a * b)) * env * 1.2);
                    if (d.mPlaying) animating = true;
                }
                float cur = vizVal[i];
                // 包络：起振约 55ms 贴上、回落约 260ms 慢慢收，比每帧硬跳更像在跟音
                float k = target > cur ? 1f - (float) Math.exp(-dt / 55.0)
                        : 1f - (float) Math.exp(-dt / 260.0);
                vizVal[i] = cur + (target - cur) * k;
                // 峰值保持：亮帽立刻起、约 1.8s 落回
                vizPeak[i] = Math.max(vizVal[i], vizPeak[i] - dt / 1800f);
            }
        }

        float total = BARS * BAR_PITCH - 6;
        float startX = VIZ_L + (VIZ_W - total) / 2f;
        int sv = c.save();
        c.clipRect(VIZ_L, VIZ_T - 2, VIZ_L + VIZ_W, VIZ_T + VIZ_H + 2);
        Ui.P.setStyle(Paint.Style.FILL);
        for (int i = 0; i < BARS; i++) {
            float x = startX + i * BAR_PITCH;
            if (x + BAR_W <= VIZ_L || x >= VIZ_L + VIZ_W) continue;
            // .mviz 的横向 mask：7%/93% 之外渐隐
            float rel = (x + BAR_W / 2 - VIZ_L) / VIZ_W;
            float mA = rel < 0.07f ? rel / 0.07f : (rel > 0.93f ? (1 - rel) / 0.07f : 1f);
            if (mA <= 0.02f) continue;
            float v = Math.max(0, Math.min(1, vizVal[i]));
            float y = VIZ_T + VIZ_H;
            float bottom = VIZ_T + VIZ_H - VIZ_H * v;
            // 柱体条纹（3px 条 + 2px 缝），颜色往顶部走亮（底部深红 → 顶段近白粉）
            while (y > bottom) {
                float top = Math.max(bottom, y - 3);
                float t = 1f - (top - bottom) / Math.max(1f, VIZ_H * v);
                Ui.P.setColor(withAlpha(0xFFFFFFFF, Math.min(1f, mA) * (0.45f + 0.36f * t)));
                c.drawRect(x, top, x + BAR_W, y, Ui.P);
                y -= 5;
            }
            // 亮顶帽贴柱顶；峰值帽留在峰位慢慢落
            Ui.P.setColor(withAlpha(0xCCFFFFFF, 0.78f * mA));
            c.drawRect(x, bottom - 2.2f, x + BAR_W, bottom + 0.2f, Ui.P);
            float pk = VIZ_T + VIZ_H - VIZ_H * Math.max(0, Math.min(1, vizPeak[i]));
            if (bottom - pk > 6) {
                Ui.P.setColor(withAlpha(0xB3FFFFFF, 0.30f * mA));
                c.drawRect(x, pk, x + BAR_W, pk + 1.6f, Ui.P);
            }
        }
        Ui.P.setShader(null);
        c.restoreToCount(sv);
    }

    private void drawControls(Canvas c, Data d, long now) {
        float cy = CTRL_CY;
        // 上一首（幽灵圆）
        setHit(A_PREV, PLAY_CX - 76, cy, 42);
        int s1 = btnScale(c, A_PREV, PLAY_CX - 76, cy, now);
        circleBtn(c, PLAY_CX - 76, cy, 21, 0);
        prevIcon(c, PLAY_CX - 76, cy, 13);
        if (s1 >= 0) c.restoreToCount(s1);
        // 播放/暂停：全页唯一的大色块，视觉锚点
        setHit(A_PLAY, PLAY_CX, cy, 56);
        boolean pause = d.mPlaying;
        if (pause != iconPause) {
            iconPause = pause;
            btnTw[A_PLAY].play(now, 400, Tw.BACK, 2.5f);   // 换图标时弹一下，基线 back.out(2.5)
        }
        int s2 = btnScale(c, A_PLAY, PLAY_CX, cy, now);
        Ui.shader(Ui.vshader(cy - 28, 56, 0xE6FFFFFF, 0xCCE4DEDE));
        Ui.P.setStyle(Paint.Style.FILL);
        c.drawCircle(PLAY_CX, cy, 28, Ui.P);
        Ui.P.setShader(null);
        if (pause) pauseIcon(c, PLAY_CX, cy, 12);
        else playIcon(c, PLAY_CX, cy, 12);
        if (s2 >= 0) c.restoreToCount(s2);
        // 下一首（幽灵圆）
        setHit(A_NEXT, PLAY_CX + 76, cy, 42);
        int s3 = btnScale(c, A_NEXT, PLAY_CX + 76, cy, now);
        circleBtn(c, PLAY_CX + 76, cy, 21, 0);
        nextIcon(c, PLAY_CX + 76, cy, 13);
        if (s3 >= 0) c.restoreToCount(s3);
        drawMic(c, d, now);
    }

    // ══ K 歌话筒：扁平小图标（歌词右下角）═══
    private RadialGradient micGlowG;

    private float micLv = 0;

    private void drawMic(Canvas c, Data d, long now) {
        setHit(A_MIC, MIC_CX, MIC_CY, 96);
        if (d.micOn) {
            // 指示做进光晕：音量越大红晕越大越亮（替代电平条），安静时收小变暗
            float lv = (float) Math.max(0, Math.min(100, d.micLevel)) / 100f;
            micLv += (lv - micLv) * 0.22f;
            if (micGlowG == null)
                micGlowG = new RadialGradient(MIC_CX, MIC_CY + 2, 56,
                        new int[]{0x52FFFFFF, 0x00FFFFFF}, new float[]{0f, 1f}, Shader.TileMode.CLAMP);
            float br = 0.62f + 0.38f * (float) Math.sin(now / 520.0);
            Ui.P.setShader(micGlowG);
            Ui.P.setStyle(Paint.Style.FILL);
            Ui.P.setAlpha((int) ((70 + 165 * micLv) * br));
            c.drawCircle(MIC_CX, MIC_CY + 2, 30 + 26 * micLv, Ui.P);
            Ui.P.setAlpha(255);
            Ui.P.setShader(null);
            Ui.P.setStyle(Paint.Style.FILL);
            Ui.P.setColor(0xE6FFFFFF);
            c.drawCircle(MIC_CX, MIC_CY, 19, Ui.P);
            animating = true;
        }
        micIcon(c, MIC_CX, MIC_CY, 13, d.micOn);
    }

    // 3D 话筒改用生成图资源 res/drawable-nodpi/mic_3d.png（抠白底透明，512px）。

    /** 基线按钮的 back.out 弹性：绕自身圆心缩放，静止时零成本。 */
    private int btnScale(Canvas c, int act, float cx, float cy, long now) {
        Tw t = btnTw[act];
        if (!t.busy()) return -1;
        float s = 0.82f + 0.18f * t.p(now);
        int sv = c.save();
        c.translate(cx, cy);
        c.scale(s, s);
        c.translate(-cx, -cy);
        return sv;
    }

    private void circleBtn(Canvas c, float cx, float cy, float r, int fill) {
        Ui.P.setShader(null);
        Ui.P.setStyle(Paint.Style.FILL);
        if (fill != 0) {
            Ui.P.setColor(fill);
            c.drawCircle(cx, cy, r, Ui.P);
        } else {
            Ui.P.setColor(0x22FFFFFF);
            c.drawCircle(cx, cy, r, Ui.P);
            Ui.PS.setShader(null);
            Ui.PS.setStyle(Paint.Style.STROKE);
            Ui.PS.setStrokeWidth(1);
            Ui.PS.setColor(0x33FFFFFF);
            c.drawCircle(cx, cy, r, Ui.PS);
        }
    }

    private void playIcon(Canvas c, float cx, float cy, float s) {
        Ui.PATH.reset();
        Ui.PATH.moveTo(cx - s * 0.42f, cy - s);
        Ui.PATH.lineTo(cx + s * 0.78f, cy);
        Ui.PATH.lineTo(cx - s * 0.42f, cy + s);
        Ui.PATH.close();
        Ui.P.setShader(null);
        Ui.P.setStyle(Paint.Style.FILL);
        Ui.P.setColor(0xFF2B2B2B);
        c.drawPath(Ui.PATH, Ui.P);
    }

    private void pauseIcon(Canvas c, float cx, float cy, float s) {
        Ui.P.setShader(null);
        Ui.P.setColor(0xFF2B2B2B);
        c.drawRect(cx - s * 0.55f, cy - s, cx - s * 0.15f, cy + s, Ui.P);
        c.drawRect(cx + s * 0.15f, cy - s, cx + s * 0.55f, cy + s, Ui.P);
    }

    private void prevIcon(Canvas c, float cx, float cy, float s) {
        Ui.P.setShader(null);
        Ui.P.setStyle(Paint.Style.FILL);
        Ui.P.setColor(0xD9FFFFFF);
        c.drawRect(cx - s * 0.9f, cy - s * 0.85f, cx - s * 0.62f, cy + s * 0.85f, Ui.P);
        Ui.PATH.reset();
        Ui.PATH.moveTo(cx + s * 0.9f, cy - s * 0.85f);
        Ui.PATH.lineTo(cx + s * 0.9f, cy + s * 0.85f);
        Ui.PATH.lineTo(cx - s * 0.45f, cy);
        Ui.PATH.close();
        c.drawPath(Ui.PATH, Ui.P);
    }

    private void nextIcon(Canvas c, float cx, float cy, float s) {
        Ui.P.setShader(null);
        Ui.P.setStyle(Paint.Style.FILL);
        Ui.P.setColor(0xD9FFFFFF);
        c.drawRect(cx + s * 0.62f, cy - s * 0.85f, cx + s * 0.9f, cy + s * 0.85f, Ui.P);
        Ui.PATH.reset();
        Ui.PATH.moveTo(cx - s * 0.9f, cy - s * 0.85f);
        Ui.PATH.lineTo(cx - s * 0.9f, cy + s * 0.85f);
        Ui.PATH.lineTo(cx + s * 0.45f, cy);
        Ui.PATH.close();
        c.drawPath(Ui.PATH, Ui.P);
    }

    /** 音量加/减：小喇叭 + ± 号。 */
    private void volStepIcon(Canvas c, float cx, float cy, float s, boolean plus) {
        Ui.P.setShader(null);
        Ui.P.setStyle(Paint.Style.FILL);
        Ui.P.setColor(0xFFFFFFFF);
        Ui.PATH.reset();
        Ui.PATH.moveTo(cx - s * 0.95f, cy - s * 0.32f);
        Ui.PATH.lineTo(cx - s * 0.5f, cy - s * 0.32f);
        Ui.PATH.lineTo(cx - s * 0.08f, cy - s * 0.78f);
        Ui.PATH.lineTo(cx - s * 0.08f, cy + s * 0.78f);
        Ui.PATH.lineTo(cx - s * 0.5f, cy + s * 0.32f);
        Ui.PATH.lineTo(cx - s * 0.95f, cy + s * 0.32f);
        Ui.PATH.close();
        c.drawPath(Ui.PATH, Ui.P);
        Ui.PS.setShader(null);
        Ui.PS.setStyle(Paint.Style.STROKE);
        Ui.PS.setStrokeWidth(1.8f);
        Ui.PS.setStrokeCap(Paint.Cap.ROUND);
        Ui.PS.setColor(0xFFEC4141);
        c.drawLine(cx + s * 0.22f, cy, cx + s * 0.92f, cy, Ui.PS);
        if (plus) c.drawLine(cx + s * 0.57f, cy - s * 0.35f, cx + s * 0.57f, cy + s * 0.35f, Ui.PS);
    }

    private void volIcon(Canvas c, float cx, float cy, float s) {
        Ui.PATH.reset();
        Ui.PATH.moveTo(cx - s * 0.9f, cy - s * 0.35f);
        Ui.PATH.lineTo(cx - s * 0.45f, cy - s * 0.35f);
        Ui.PATH.lineTo(cx, cy - s * 0.85f);
        Ui.PATH.lineTo(cx, cy + s * 0.85f);
        Ui.PATH.lineTo(cx - s * 0.45f, cy + s * 0.35f);
        Ui.PATH.lineTo(cx - s * 0.9f, cy + s * 0.35f);
        Ui.PATH.close();
        Ui.P.setShader(null);
        Ui.P.setStyle(Paint.Style.FILL);
        Ui.P.setColor(0xFFFFFFFF);
        c.drawPath(Ui.PATH, Ui.P);
        Ui.PS.setShader(null);
        Ui.PS.setStyle(Paint.Style.STROKE);
        Ui.PS.setStrokeWidth(1.6f);
        Ui.PS.setColor(0xFFEC4141);
        Ui.R.set(cx + s * 0.1f, cy - s * 0.55f, cx + s * 1.0f, cy + s * 0.55f);
        c.drawArc(Ui.R, -60, 120, false, Ui.PS);
    }

    private void micIcon(Canvas c, float cx, float cy, float s, boolean on) {
        int col = on ? 0xFF2B2B2B : 0xD9FFFFFF;
        Ui.P.setShader(null);
        Ui.P.setStyle(Paint.Style.FILL);
        Ui.P.setColor(col);
        Ui.R.set(cx - s * 0.32f, cy - s * 0.95f, cx + s * 0.32f, cy + s * 0.25f);
        c.drawRoundRect(Ui.R, s * 0.32f, s * 0.32f, Ui.P);
        Ui.PS.setShader(null);
        Ui.PS.setStyle(Paint.Style.STROKE);
        Ui.PS.setStrokeWidth(1.6f);
        Ui.PS.setColor(col);
        Ui.R.set(cx - s * 0.72f, cy - s * 0.35f, cx + s * 0.72f, cy + s * 0.75f);
        c.drawArc(Ui.R, 0, 180, false, Ui.PS);
        c.drawLine(cx, cy + s * 0.75f, cx, cy + s * 1.05f, Ui.PS);
    }

    private void drawProgress(Canvas c, Data d) {
        // 进度条通栏卡片底部：条贯穿全宽，时间小灰字挂在两端下方
        Ui.rr(c, PROG_L, PROG_T, PROG_L + PROG_W, PROG_T + PROG_H, PROG_H / 2, 0x2EFFFFFF);
        Ui.txtL(c, fmtT(posCur), PROG_L, 437, 11, LYR_DIM, Ui.SANS);
        Ui.txtR(c, fmtT(d.mDur), PROG_L + PROG_W, 437, 11, LYR_DIM, Ui.SANS);
        if (d.mDur <= 0) return;
        float p = (float) Math.max(0, Math.min(1, posCur / d.mDur));
        float w = PROG_W * p;
        if (w < 0.5f) return;
        Ui.shader(Ui.hshader(PROG_L, PROG_W, 0xD9FFFFFF, 0xB9E2DEDE));
        Ui.P.setStyle(Paint.Style.FILL);
        Ui.R.set(PROG_L, PROG_T, PROG_L + w, PROG_T + PROG_H);
        c.drawRoundRect(Ui.R, PROG_H / 2, PROG_H / 2, Ui.P);
        Ui.P.setShader(null);
        // .mprog i:after：红点 + 2px 白环 + 0 1px 4px 红影
        float hx = PROG_L + w, hy = PROG_T + PROG_H / 2f;
        Ui.P.setStyle(Paint.Style.FILL);
        Ui.P.setShader(null);
        Ui.P.setColor(0xE6FFFFFF);
        c.drawCircle(hx, hy, 5.5f, Ui.P);
    }

    static String fmtT(double s) {
        int v = (int) Math.max(0, Math.floor(s));
        return (v / 60) + ":" + ((v % 60) < 10 ? "0" : "") + (v % 60);
    }

    private static int withAlpha(int color, float a) {
        int al = (int) (((color >>> 24) & 0xFF) * a);
        return (al << 24) | (color & 0xFFFFFF);
    }

    private static int mix(int from, int to, float q) {
        if (q < 0) q = 0; else if (q > 1) q = 1;
        int a0 = (from >>> 24) & 0xFF, r0 = (from >> 16) & 0xFF, g0 = (from >> 8) & 0xFF, b0 = from & 0xFF;
        int a1 = (to >>> 24) & 0xFF, r1 = (to >> 16) & 0xFF, g1 = (to >> 8) & 0xFF, b1 = to & 0xFF;
        return ((int) (a0 + (a1 - a0) * q) << 24) | ((int) (r0 + (r1 - r0) * q) << 16)
                | ((int) (g0 + (g1 - g0) * q) << 8) | (int) (b0 + (b1 - b0) * q);
    }

    /**
     * 时长对齐的补间：An 只有 cubic-bezier(.2,.8,.2,1)/800ms 一条曲线，
     * 音乐页还要 .5s cubic-bezier(.22,.61,.36,1)、power3.out、back.out(s)，这里补齐。
     * 一律按 now 与起点时间差算进度，帧率无关。
     */
    private static final class Tw {
        static final int LYR = 0, QUART = 1, BACK = 2;
        long t0;
        int dur = 1;
        int kind = LYR;
        float amt;
        boolean run;

        /** @param at 起点时刻；晚于 now 即为交错延迟。 */
        void play(long at, int durMs, int kind, float amt) {
            t0 = at;
            dur = Math.max(1, durMs);
            this.kind = kind;
            this.amt = amt;
            run = true;
        }

        void snap() { run = false; }
        boolean busy() { return run; }

        /** @return 缓动后的 0~1（back.out 会短暂越过 1）。 */
        float p(long now) {
            if (!run) return 1f;
            float q = (now - t0) / (float) dur;
            if (q <= 0f) return 0f;
            if (q >= 1f) { run = false; return 1f; }
            switch (kind) {
                case QUART: float u = 1 - q; return 1 - u * u * u * u;
                case BACK: {
                    float b = q - 1;
                    return b * b * ((amt + 1) * b + amt) + 1;
                }
                default: return bez(q);
            }
        }

        /** cubic-bezier(.22,.61,.36,1)：牛顿/二分混合解 x(t)=q 再取 y(t)。 */
        private static float bez(float q) {
            float lo = 0f, hi = 1f, t = q;
            for (int i = 0; i < 12; i++) {
                float x = cb(t, 0f, 0.22f, 0.36f, 1f);
                if (Math.abs(x - q) < 1e-4f) break;
                if (x < q) lo = t; else hi = t;
                t = (lo + hi) * 0.5f;
            }
            return cb(t, 0f, 0.61f, 1f, 1f);
        }

        private static float cb(float t, float p0, float p1, float p2, float p3) {
            float u = 1 - t;
            return u * u * u * p0 + 3 * u * u * t * p1 + 3 * u * t * t * p2 + t * t * t * p3;
        }
    }
}
