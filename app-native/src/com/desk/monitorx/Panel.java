package com.desk.monitorx;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;

/**
 * 面板页（规格 §7-A，9 项）。
 *
 * 坐标全部是 960×540 逻辑像素，与 dashboard.html 校准后的 CSS 像素 1:1，
 * 实测来源见 _tools/geom4.json。改这里之前先量一遍网页，别凭感觉调。
 */
public final class Panel {
    // ── 顶栏 ──
    private static final float HD_Y = 10, HD_H = 46;
    private static final float MARK_X = 13, MARK_Y = 23.5f, MARK_W = 4, MARK_H = 18;
    private static final float HOST_X = 26;
    private static final float CLOCK_R = 947;

    // ── 主面板 ──
    private static final float BZ_L = 10, BZ_T = 63, BZ_R = 950, BZ_B = 388;
    // 三列宽就是 CSS 的 flex-basis（CAL :872/883 + FILL :948-949，全局 box-sizing:border-box）：
    // .hero 410 + .rows 298 + .sat 225 = 933，列区从 11 起算，右缘落在 944。
    private static final float COL_X = 11, HERO_W = 410, ROWS_W = 298, SAT_W = 225, RROW_PAD = 17;
    private static final float ROWS_X = COL_X + HERO_W;                       // .rows 左界 421
    private static final float SAT_X = ROWS_X + ROWS_W;                        // .sat 左界 719
    private static final float SAT_R = SAT_X + SAT_W;                          // .sat 右缘 944
    private static final float BODY_W = BZ_R - BZ_L - 2;                       // 列区可用宽 938
    private static final float SEG_X = COL_X + BODY_W * 1.05f / 2.05f;         // 底栏 .seg.cores 右界 491.4
    private static final float DIAL1_X = 21, DIAL1_Y = 95.5f, DIAL1_S = 260;
    // #ggpu 实测 721,114.5 / 222×222（.sat 是 flex 居中，表盘比 225 的列窄 3px）。
    private static final float SAT_Y = 114.5f, SAT_H = 222;
    private static final float DIAL2_X = 721, DIAL2_Y = SAT_Y, DIAL2_S = SAT_H;
    private static final float SPEC_X = 287, SPEC_Y = 112.5f, SPEC_W = 124, SPEC_BLOCK = 53;
    private static final float SPARK_X = 289, SPARK_Y = 297.5f, SPARK_W = 122, SPARK_H = 30;
    // .spark 近 5 分钟曲线（dashboard.html:3247）：60 点、每 5s 一格、CPU/GPU 两条线 + 下行面积。
    private static final int SPK_N = 60;
    private static final long SPK_STEP = 5000;

    // ── 右列 ──
    // .rows 内容区：列左界 421 + .rrow{padding:0 14px} = 438，满宽 298-28 = 264。
    // （CSS 的 flex-basis 是 .hero 410 / .rows 298 / .sat 225，列界在 421/719，别拿内容左界去当列界。）
    private static final float ROW_X = ROWS_X + 14f, ROW_W = ROWS_W - 28f;      // 438 / 264
    // 顶栏发丝线：1px，亮 #f0f1ee@12% / 暗 #1c221f@12%（CSS border-color 半透明档）。
    private static final float DIV_HERO_ROWS = ROWS_X;                   // .hero{border-right}
    private static final float DIV_ROWS_SAT = SAT_X;                     // .sat{border-left}
    /** 发丝线取色随主题（铬层重烘时求值），CSS border-color 的 12% 档。 */
    private static int hair() { return Ui.dark ? 0x1F1C221F : 0x1FF0F1EE; }
    /** 换 alpha 不换色相：CSS 里 rgba(主题色, x) 的等价写法，省掉深浅两套硬编码。 */
    private static int wa(int col, int a) { return (col & 0xFFFFFF) | (a << 24); }
    private static final float NET_W = 262, NET_H = 60, NET_SLOTS = 40;
    private static final int RAM_CELLS = 30;
    private static final float CELL_PITCH = 8.9f, CELL_W = 5.9f, CELL_H = 15;

    // ── 底栏 ──
    private static final float BAR_L = 10, BAR_T = 395, BAR_R = 950, BAR_B = 526;
    // 左半「音乐 / 游戏」卡片（替代原核心负载区），右半仍是磁盘
    private static final float ACT_X = 29, ACT_R = 475, ACT_TOP = 430, ACT_BOT = 518;
    private static final float ART_S = 84, ART_Y = 431;        // 封面 / 海报缩略图
    private static final float INFO_X = ACT_X + ART_S + 13;    // 信息起点 126
    private static final float INFO_R = 288;                   // 音乐信息右界（右侧留给歌词栏）
    private static final float LYR_X = 310, LYR_R = ACT_R;     // 歌词栏 310..475
    private static final float MUS_BAR_H = 6;
    private static final float DK_X = 509, DK_Y = 436, DK_AREA = 421.95f, DK_H = 22, DK_GAP = 8;
    /** 当前左下角卡片展示的是谁：0=音乐 1=游戏 -1=都无（由 draw 写入，hit 读）。 */
    private int shownCard = -1;
    /** 左下角唱片旋转角（播放中按 20°/s 累积，与音乐页黑胶一致）。 */
    private float artRot = 0;
    private long lastArtMs = 0;
    /** Renderer 每帧写入的当前 / 下一句歌词，供左下角音乐卡片右侧歌词栏显示。 */
    public String lyricLine = "", lyricNext = "";
    /** 帧率历史（60 格，NaN 为断口）与亚秒平移量，供游戏卡右侧波浪图。 */
    public final float[] wave = new float[60];
    public final float[] waveShiftOut = new float[1];
    public int waveN = 0;
    private final float[] wx = new float[64], wy = new float[64];
    private final Path wavePath = new Path(), fillPath = new Path();

    private static final DashPathEffect DASH = new DashPathEffect(new float[]{3f, 3f}, 0);

    // ── 动画状态 ──
    private float cpuCur = Float.NaN, gpuCur = Float.NaN;
    private final An cpuPct = new An(0), gpuPct = new An(0), ramPct = new An(0), swapPct = new An(0);
    private final An[] disk = new An[8];
    private final float[] cellCur = new float[RAM_CELLS];

    // 颜色过渡槽（Ui.colTween 每色占相邻两格，故轨道一律取偶数起；64 格池内不重叠）
    // 温度色阶：CPU 10/11、GPU 12/13；负载轨道：CPU 0/1、GPU 2/3、swap 20/21；
    // 磁盘：.dk 轨条与 .n 文字在 CSS 里分头过渡，故各占一对 —— 轨条 30+2i（8 卷到 45）、
    // 文字 46+2i（版面上最多落 4 卷，超出复用末对）；行首读数：CPU 54、GPU 56、内存 58（各一对）；
    // swap 值 24、单位 26。
    private static final int SL_CPU = 0, SL_GPU = 2, SL_SWAP = 20, SL_NET_AREA = 4,
            SL_DISK = 30, SL_DISK_TXT = 46,
            SL_SWAP_VAL = 24, SL_SWAP_UNIT = 26;
    private static final int SL_RC = 54, SL_RG = 56, SL_RR = 58;
    private static final int DUR_RAIL = 500, DUR_CORE = 400, DUR_VAL = 400, DUR_SW = 400;

    // ── 近 5 分钟曲线（.spark）：每 5s 一格，NaN = 那一格没有值（断线，不连过去）──
    private final float[] spCpu = new float[SPK_N], spGpu = new float[SPK_N], spNet = new float[SPK_N];
    private int spN = 0;
    private long spAt = 0, spRx = -1;

    // ── 起步自检：冲顶 → 两段回弹 → 交还补间（CAL :2866-2899 的时间轴）──
    private static final float IR_RISE = 0.72f, IR_DIP = 0.34f, IR_SWELL = 0.26f, IR_SET = 0.50f;
    private long introAt = 0, introUntil = 0;
    private int introRails = 3;
    private boolean introRun = false, introDone = false;

    // ── 入场（opacity + translateY），与自检冲顶互不干扰，1.005 的弹起走 introBulge ──
    private static final int AN_MS = 620;
    private long anStart = 0;
    private boolean anDone = false;

    // ── 交互 / 链路 ──
    private int pressHit = 0;
    private long pressAt = 0, alarmAt = 0;
    private boolean linked = true;
    /** 掉线 pill：Renderer 每包写。true = 链路在、数据断流（≤18s）→ 顶栏出「掉线」。 */
    public boolean offlinePill;
    /** 报警中：顶栏左四元素（机器名/在线 pill/运行时间/点）让位给红条，Renderer 每帧写。 */
    public boolean alertOn;

    // ── 左下角卡片的封面 / 海报缓存 ──
    public final CardArt art;
    /** 右下角宠物小剧场（替代原磁盘绘制区）。 */
    public final Pet pet = new Pet();

    // ── 历史曲线 ──
    private final float[] hD = new float[40], hU = new float[40];
    private int hN = 0;
    private long lastRx = -1;
    private boolean netInit = false;

    /**
     * 推进网络与近 5 分钟历史。基线是在收包回调里 push 的（dashboard.html:2907、3085），
     * 跟当前显示哪一页无关；放在 draw() 里会导致从音乐页滑回来时网络图只剩左边几个点、
     * 5 分钟曲线中间一段空洞。所以由 Renderer 每帧无条件调用。
     */
    void sample(Data d, long now) {
        if (d.rxVer == lastRx) return;
        lastRx = d.rxVer;
        netPush((float) d.netDown, (float) d.netUp);
        if (d.rxVer != spRx) {
            spRx = d.rxVer;
            if (spAt == 0 || now - spAt >= SPK_STEP) {
                spAt = now;
                spPush(d.cpu, d.gpuLoad, d.netDown);
            }
        }
    }

    private void netPush(float dn, float up) {
        if (!netInit) {           // 基线首包就把 40 格铺成同一个值，图一上来就是满宽（:3083）
            netInit = true;
            for (int i = 0; i < hD.length; i++) { hD[i] = dn; hU[i] = up; }
            hN = hD.length;
            return;
        }
        if (hN == hD.length) {
            System.arraycopy(hD, 1, hD, 0, hD.length - 1);
            System.arraycopy(hU, 1, hU, 0, hU.length - 1);
            hN--;
        }
        hD[hN] = dn;
        hU[hN] = up;
        hN++;
    }

    private boolean animating = false;

    public boolean animating() { return animBusy(); }

    /** 是否还有补间在跑（决定面板静止帧能不能跳过）。 */
    public boolean animBusy() {
        if (animating) return true;
        long now = System.currentTimeMillis();
        // Ui.tweening 由本帧的 Ui.colTween 置位（Renderer 每帧 draw 前清零）。
        if (Ui.tweening) return true;
        if (introLive(now)) return true;
        if (pet.busy(now)) return true;
        if (cpuPct.busy() || gpuPct.busy() || ramPct.busy() || swapPct.busy()) return true;
        for (int i = 0; i < disk.length; i++) { An a = disk[i]; if (a != null && a.busy()) return true; }
        return false;
    }

    private static boolean hasMusic(Data d) {
        return d.mHas && d.mTitle != null && !d.mTitle.isEmpty();
    }

    private static boolean hasGame(Data d) {
        return d.gaming && d.gameName != null && !d.gameName.isEmpty();
    }

    /** 链路通断（HTTP/WS 失败时由外部置 false，对应网页 setOnline）。 */
    public void setLink(boolean up) { linked = up; }

    /** 报警起跳时刻，驱动整屏脉冲描边（0 = 无）。 */
    public void setAlarm(long atMs) { alarmAt = atMs; }

    /** 触摸反馈：齿轮按下缩 0.88（CSS :active）。 */
    public void touch(float lx, float ly, boolean down, long now) {
        int h = down ? hit(lx, ly) : 0;
        if (h == pressHit && down) return;
        pressHit = h;
        pressAt = down ? now : 0;
    }

    // ── 铬层烘焙：底图/表盘刻度/全部轨道底/静态标签烘成一张物理分辨率位图，
    //    每帧 blit 一次（实测 <0.1ms），动态层只画填充与数值。主题或核心/磁盘
    //    数量变化时重烘；烘焙失败（内存不足）退回逐笔绘制。
    private Bitmap chrome;

    // 命中区（绘制时写入）
    public static final int A_GEAR = 1, A_CLOCK = 2, A_MUSIC_CARD = 3, A_GAME_CARD = 4,
            A_IDLE_PLAY = 5, A_IDLE_PROCS = 6, A_IDLE_MIRROR = 7;
    /** 时钟点按语义：单击切明暗、220ms 内二次点击回「自动」。分派在 MainActivity。 */
    public static final long CLOCK_DBL_MS = 220;
    private float gearX = 380, gearY = 20.5f, clockX = 852;
    // 默认态卡片（无游戏无音乐）：左侧唤醒音乐，右侧竖线隔开的两枚快捷图标
    private static final float IDLE_DIV_X = 299f;
    private final Runnable onArtReady;
    private volatile long idleWaitUntil = 0, idleMsgUntil = 0;
    private volatile String idleMsgTitle = "", idleMsgSub = "";

    public int hit(float lx, float ly) {
        if (lx >= gearX - 6 && lx <= gearX + 30 && ly >= gearY - 6 && ly <= gearY + 30) return A_GEAR;
        // 时钟命中区铺满右半边顶栏（数字 + 冒号留白），点哪儿都算
        if (lx >= clockX - 10 && lx <= CLOCK_R + 6 && ly >= HD_Y && ly <= HD_Y + HD_H) return A_CLOCK;
        // 左下角：音乐/游戏在跑时点卡片展开全屏页；都不在跑时按默认态三区命中
        if (lx >= ACT_X - 6 && lx <= ACT_R + 6 && ly >= ACT_TOP && ly <= ACT_BOT) {
            if (shownCard == 0) return A_MUSIC_CARD;
            if (shownCard == 1) return A_GAME_CARD;
            if (lx < IDLE_DIV_X) return A_IDLE_PLAY;
            return lx < (IDLE_DIV_X + ACT_R) / 2f ? A_IDLE_PROCS : A_IDLE_MIRROR;
        }
        return 0;
    }

    public Panel(Runnable onArtReady) {
        this.onArtReady = onArtReady;
        art = new CardArt(onArtReady);
        for (int i = 0; i < disk.length; i++) disk[i] = new An(0);
    }

    public void draw(Canvas c, Data d, long now) {
        animating = false;
        // 入场：首帧（铬层还没烘出来）起跑，整层 opacity 0→1 + translateY 14→0。
        // 老安卓档和网页一样不放这段（body.olddroid 关 GSAP），直接落位。
        if (!anDone && chrome == null) { anDone = true; anStart = Cfg.get().oldMode ? 0 : now; }
        introStart(d, now);
        introRun = introLive(now);
        if (introRun) animating = true;
        boolean ent = anStart != 0 && now - anStart < AN_MS;
        if (ent) animating = true;
        int es = -1;
        if (ent) {
            es = c.saveLayerAlpha(null, Math.round(255f * PanelAnim.anVal(anStart, now, AN_MS)));
            c.translate(0, PanelAnim.anA(14f, 0f, AN_MS, now, anStart));
        }
        float bulge = introBulge(now);
        int vs = -1;
        if (bulge > 1f) {
            Ui.drawBackground(c);   // 缩放会露出边缘一像素，先原样铺一层底图
            vs = c.save();
            float bx = (BZ_L + BZ_R) / 2f, by = (BZ_T + BZ_B) / 2f;
            c.translate(bx, by);
            c.scale(bulge, bulge);
            c.translate(-bx, -by);
        }
        if (chrome == null || bakeTheme != Ui.themeVer || bakeCores != d.coresN || bakeDisks != d.disksN
                || bakeOld != oldBit() || bakePx != Ui.pxScale)
            bakeChrome(d);
        if (chrome != null) {
            int s = c.save();
            c.scale(1f / Ui.pxScale, 1f / Ui.pxScale);   // 回到物理像素，1:1 blit 保清晰
            c.drawBitmap(chrome, 0, 0, null);
            c.restoreToCount(s);
        } else {
            paintChrome(c, d);   // 烘焙失败（内存不足等）退回逐笔绘制
        }
        header(c, d, now);
        hero(c, d, now);
        rows(c, d, now);
        sat(c, d, now);
        footer(c, d, now);
        if (vs >= 0) c.restoreToCount(vs);
        if (es >= 0) {
            c.restoreToCount(es);
            if (!ent) anStart = 0;   // 跑完复位，之后每帧不再进这条路径
        }
        if (alarmAt != 0) {
            if (Ui.alarmPulseLive(alarmAt, now)) { animating = true; Ui.alarmPulse(c, alarmAt, now); }
            else alarmAt = 0;
        }
    }

    private void introStart(Data d, long now) {
        if (introDone || introAt != 0 || !d.valid) return;
        introDone = true;
        introAt = now;
        introRails = 3;     // CPU / GPU / 交换三条主轨
        long span = (long) (1000 * (2.0f + 0.015f * (introRails - 1))) + 80;
        introUntil = now + Math.min(span, 4000);   // 4s 兜底，同旧版 safety 定时器
    }

    private boolean introLive(long now) {
        if (introAt == 0) return false;
        if (now >= introUntil) { introAt = 0; return false; }
        return true;
    }

    /** 自检接管期间冲顶：0→峰值 0.72s power2.in，随后三段回弹（CAL :2869-2887）。 */
    private float introEnv(float target, float peak, double riseAt, double backAt, float maxAmp, long now) {
        double t = (now - introAt) / 1000d;
        if (t < riseAt) return 0f;
        if (t < riseAt + IR_RISE) return peak * PanelAnim.pw2in((float) ((t - riseAt) / IR_RISE));
        if (t < backAt) return peak;
        float a1 = Math.max(0.8f, Math.min(maxAmp, Math.abs(peak - target) * 0.16f));
        float a2 = a1 * 0.36f;
        double u = t - backAt;
        if (u < IR_DIP) return peak + (target - a1 - peak) * PanelAnim.pw2out((float) (u / IR_DIP));
        u -= IR_DIP;
        if (u < IR_SWELL) return (target - a1) + (a1 + a2) * PanelAnim.sineInOut((float) (u / IR_SWELL));
        u -= IR_SWELL;
        if (u < IR_SET) return (target + a2) - a2 * PanelAnim.pw2inOut((float) (u / IR_SET));
        return target;
    }

    /** 车头随之一沉：bezel scale 1→1.005（0.6s power2.in）→1（0.5s power2.out，0.66s 起）。 */
    private float introBulge(long now) {
        if (introAt == 0) return 1f;
        double t = (now - introAt) / 1000d;
        if (t < 0.6) return 1f + 0.005f * PanelAnim.pw2in((float) (t / 0.6));
        if (t < 0.66) return 1.005f;
        if (t < 1.16) return 1f + 0.005f * (1f - PanelAnim.pw2out((float) ((t - 0.66) / 0.5)));
        return 1f;
    }

    /** 某条轨道的自检值；railP 顺序 = CPU 轨 / GPU 轨 / 交换轨，逐条错开 15ms。 */
    private float introRail(float target, int idx, long now) {
        return introEnv(target, 100f, 0d, 0.90 + idx * 0.015d, 6f, now);
    }

    // 铬层重烘条件：主题变了，或核心/磁盘数量变了，或低功耗档切了（曲线是逐帧画的，不进铬层）
    private int bakeTheme = -1, bakeCores = -1, bakeDisks = -1, bakeOld = -1;
    private float bakePx = -1f;

    private final PanelAnim.RollNum cpuRoll = new PanelAnim.RollNum(), gpuRoll = new PanelAnim.RollNum();
    private static final String[] DIGITS = {"0", "1", "2", "3", "4", "5", "6", "7", "8", "9"};

    private static int oldBit() { return Cfg.get().oldMode ? 1 : 0; }

    // ══ 铬层 ═══════════════════════════════════════════
    private void bakeChrome(Data d) {
        long bt = android.os.SystemClock.uptimeMillis();
        float px = Ui.pxScale;
        Bitmap b = null;
        try {
            b = Bitmap.createBitmap(Math.round(Ui.W * px), Math.round(Ui.H * px), Bitmap.Config.ARGB_8888);
            Canvas bc = new Canvas(b);
            bc.setDensity(Bitmap.DENSITY_NONE);
            bc.scale(px, px);
            paintChrome(bc, d);
            chrome = b;
            bakePx = px;
            bakeTheme = Ui.themeVer;
            bakeCores = d.coresN;
            bakeDisks = d.disksN;
            bakeOld = oldBit();
            if (Ui.TRACE) android.util.Log.e("MonitorX", "bake " + (android.os.SystemClock.uptimeMillis() - bt)
                    + "ms theme=" + Ui.themeVer + " cores=" + d.coresN + " disks=" + d.disksN
                    + " old=" + bakeOld);
        } catch (Throwable t) {
            chrome = null;
            bakeTheme = -1;
            bakeOld = -1;
            if (b != null) b.recycle();
        }
    }

    /** 静态铬层：底图 + 顶栏竖条/底线 + 面板框 + 表盘铬件 + 静态标签 + 全部轨道底。 */
    private void paintChrome(Canvas c, Data d) {
        Ui.drawBackground(c);
        headerChrome(c);
        bezel(c);
        satBg(c);
        hairlines(c);
        dialChrome(c, DIAL1_X, DIAL1_Y, DIAL1_S, true, 41, "CPU 温度");
        dialChrome(c, DIAL2_X, DIAL2_Y, DIAL2_S, false, 33, "GPU 温度");
        specChrome(c);
        rowsChrome(c);
        footerChrome(c, d);
    }

    /**
     * 顶栏发丝线（① 在 headerChrome 里）+ 块内分隔线。
     * ① .hd 底 ② .hero border-right（= .rows 左界）③ .sat border-left（= .rows 右界）
     * ④ .dual 两列之间的 .vsep。CSS 里竖线只有这三处，别多画。
     * 发丝线统一 1px、12% alpha（亮 #f0f1ee / 暗 #1c221f）；块内分隔走实色一档。
     */
    private void hairlines(Canvas c) {
        int ln = Ui.dark ? 0xFF1C221F : 0xFFF0F1EE;
        int hair = hair();
        // ② .hero 的 border-right：落在 421 这条列界上
        Ui.vline(c, DIV_HERO_ROWS - 0.5f, BZ_T + 1, BZ_B - 1, hair, 1);
        // ③ .sat 的 border-left
        Ui.vline(c, DIV_ROWS_SAT + 0.5f, BZ_T + 1, BZ_B - 1, hair, 1);
        Ui.hline(c, ROWS_X, SAT_X, 172.5f, ln, 1);                       // 第 2/3 行的 border-top
        Ui.hline(c, ROWS_X, SAT_X, 281.5f, ln, 1);
        for (int i = 1; i <= 3; i++)
            Ui.hline(c, SPEC_X, SPEC_X + SPEC_W, SPEC_Y + SPEC_BLOCK * i - 0.5f, ln, 1);
        Ui.vline(c, SEG_X - 0.5f, BAR_T + 1, BAR_B - 1, ln, 1);           // .seg.cores border-right
        // ② 不投影：.hero 只有 border-right 和纯白底（dashboard.html:184-189），没有 box-shadow。
        // 之前给这条 2px 列界套了一层 cardShadow，等于在面板中间画了一根比卡还高的浮起暗柱，
        // 看上去就是「中间有条滚动条」。
    }

    /**
     * 卡片两层投影：CSS `0 1px 1px near, 0 20px 36px -28px far` 的等效半径是
     * (blur 10, dy 2)。老安卓档 CSS 里 box-shadow 直接关掉，这里同判。
     */
    private static void cardShadow(Canvas c, float l, float t, float r, float b, float rad) {
        cardShadow(c, l, t, r, b, rad, 2f);
    }

    /** CSS 双层 box-shadow：紧的一层走 shadowNear（blur 2 / dy 1），散的一层走 shadowFar（blur 10）。 */
    private static void cardShadow(Canvas c, float l, float t, float r, float b, float rad, float dy) {
        if (Cfg.get().oldMode) return;          // body.olddroid .bezel/.rail-bar{box-shadow:none}
        Ui.shadow(c, l, t, r, b, rad, Ui.shadowNear, 2f, 1f, 0f);
        Ui.shadow(c, l, t, r, b, rad, Ui.shadowFar, 10f, dy, 0f);
    }

    /** .sat 列渐变 + 卡片投影（CAL :361-365），右缘止于 944。 */
    private void satBg(Canvas c) {
        // 基线 .sat 只有 border-left 发丝线（:364）和一段竖向渐变，从来没有投影；
        // 之前多烘了一层 cardShadow，右侧就出现一条把整列框起来的硬矩形缝。
        Ui.shader(Ui.dshader(SAT_X, BZ_B - 1, SAT_W, BZ_B - BZ_T - 2, Ui.satB, Ui.satA));
        Ui.P.setStyle(Paint.Style.FILL);
        Ui.R.set(SAT_X, BZ_T + 1, SAT_R, BZ_B - 1);
        c.drawRect(Ui.R, Ui.P);
        Ui.P.setShader(null);
    }

    private void headerChrome(Canvas c) {
        Ui.R.set(MARK_X, MARK_Y, MARK_X + MARK_W, MARK_Y + MARK_H);
        Ui.shader(Ui.vshader(MARK_Y, MARK_H, 0xFF45B47F, Ui.dark ? 0xFF2A9563 : 0xFF0B6139));
        c.drawRoundRect(Ui.R, 2, 2, Ui.P);
        Ui.P.setShader(null);
        Ui.hline(c, 10, 950, HD_Y + HD_H, hair(), 1);   // 发丝线 ①（.hd 底）
    }

    private void specChrome(Canvas c) {
        float by = SPEC_Y;
        specKey(c, by, "功耗");
        specKey(c, by + SPEC_BLOCK, "主频");
        specKey(c, by + SPEC_BLOCK * 2, "电压");
        // 曲线窗口标题（HTML :1233 是静态文案，柱数不写进标签）
        Ui.txtLS(c, "近 5 分钟",
                SPEC_X + 2, by + SPEC_BLOCK * 3 + 6 + 8, 12, Ui.mut, Ui.SANS_M, 0.8f);
        Ui.hline(c, SPARK_X, SPARK_X + SPARK_W, SPARK_Y + Math.round(SPARK_H * 0.5f) + 0.5f, Ui.line2, 1);
    }

    private static void specKey(Canvas c, float top, String k) {
        Ui.txtLS(c, k, SPEC_X + 2, top + 6 + 8, 12, Ui.mut, Ui.SANS_M, 0.8f);
    }

    private void rowsChrome(Canvas c) {
        float contentTop = 64 + (108 - 42) / 2f;
        float colW = 124.5f;
        float t2 = 172 + (109 - 69) / 2f;
        float cellTop = t2 + 27.5f;
        float t3 = 281 + (108 - 86.5f) / 2f;

        // .rows 内部没有任何 box-shadow：CSS 里带投影的只有 .bezel / .rail-bar / .setcard /
        // .sbdigit / 表盘。以前给六个数据格各画一层卡片投影，真机上看起来像一圈描边。

        // 轨道底：与数值无关，原来每帧重画 ~50 笔，现在烘在铬层里
        Ui.railTrack(c, ROW_X, contentTop + 28, colW, 14);
        Ui.railTrack(c, ROW_X + 139.5f, contentTop + 28, colW, 14);
        // 内存 30 格：未点亮那几格就是 .cells i 的底色（#ecede9 / #242b27，dashboard.html:318-321），
        // 平色、不带档位色相。之前按 12% 档位色打底，右边黄/橙档的空白格染成一片棕，
        // 看起来像「进度条坏掉了」。
        for (int i = 0; i < RAM_CELLS; i++) {
            float x = ROW_X + i * CELL_PITCH;
            Ui.P.setStyle(Paint.Style.FILL);
            Ui.P.setColor(Ui.track);
            Ui.R.set(x, cellTop, x + CELL_W, cellTop + CELL_H);
            c.drawRoundRect(Ui.R, 3, 3, Ui.P);
        }
        // 交换轨：headless 实测 .rail.thin 在 stage 下被 #stage .rail{height:14px}（ID 权重更高）
        // 覆盖回 14px（dashboard.html:954 vs 300），不是 4px；轨道中心仍在 t2+62。
        Ui.railTrack(c, ROW_X + 32, t2 + 55, 178, 14);
        Ui.txtLS(c, "交换", ROW_X, t2 + 62, 11f, Ui.subC, Ui.SANS, 1f);

        // 分隔竖线（两列负载之间）
        Ui.vline(c, ROW_X + 138.5f, contentTop, contentTop + 42, Ui.dark ? 0xFF1C221F : 0xFFF0F1EE, 1);
        rowKey(c, ROW_X, contentTop, "CPU 负载");
        rowKey(c, ROW_X + 139.5f, contentTop, "GPU 负载");
        iconMem(c, ROW_X, t2 + 1.5f);
        Ui.txtLS(c, "内存", ROW_X + 17, t2 + 8, 12.5f, Ui.mut, Ui.SANS_B, 0.5f);
        iconNet(c, ROW_X, t3 - 0.5f);
        Ui.txtLS(c, "网络", ROW_X + 17, t3 + 8, 12.5f, Ui.mut, Ui.SANS_B, 0.5f);
        netWindow(c);
    }

    private static void rowKey(Canvas c, float x, float top, String lbl) {
        Ui.txtLS(c, lbl, x, top + 8, 12.5f, Ui.mut, Ui.SANS_B, 0.5f);
    }

    private void footerChrome(Canvas c, Data d) {
        // .rail-bar 双层投影（CAL :386/:396）；老安卓档 CSS 里直接关掉
        if (!Cfg.get().oldMode) {
            Ui.shadow(c, BAR_L, BAR_T, BAR_R, BAR_B, 16, Ui.shadowNear, Ui.dark ? 2 : 1, 1, 0);
            Ui.shadow(c, BAR_L, BAR_T, BAR_R, BAR_B, 16, Ui.shadowFar,
                    Ui.dark ? 44 : 36, Ui.dark ? 26 : 20, Ui.dark ? -30 : -28);
        }
        Ui.rr(c, BAR_L, BAR_T, BAR_R, BAR_B, 18, Ui.cardBg);
        Ui.rrs(c, BAR_L + 0.5f, BAR_T + 0.5f, BAR_R - 0.5f, BAR_B - 0.5f, 18, Ui.cardBorder, 1);
        Ui.P.setShader(null);
        Ui.P.setColor(Ui.dark ? 0x0DFFFFFF : 0xFFFFFFFF);
        Ui.R.set(BAR_L + 18, BAR_T + 1, BAR_R - 18, BAR_T + 2);
        c.drawRect(Ui.R, Ui.P);
        iconNote(c, ACT_X, 412);
        Ui.txtLS(c, "音乐 / 游戏", ACT_X + 17, 419, 13, Ui.mut, Ui.SANS_B, 0.5f);
        // 左下活动区与右侧宠物小剧场之间的淡分隔线（静态装饰，随铬层烘焙）
        Ui.vline(c, ACT_R + 12, 430, 516, wa(Ui.cardBorder, 0x80), 1);
        // 右半已改为宠物小剧场，标题、等级徽章与舞台由 Pet.draw 动态绘制（不进铬层）
    }

    // ══ 顶栏（竖条与底线在铬层里）════════════════════════
    private void header(Canvas c, Data d, long now) {
        float cy = HD_Y + HD_H / 2f;
        if (pressHit != 0 && pressAt != 0 && now - pressAt > 1500) pressHit = 0;
        // 报警态让位：Renderer 在顶栏左段画红条（alertBar 0~356），机器名/在线胶囊/运行时间/状态点
        // 一并收起，齿轮钉在 380 起位，跟红条留出安全间距。
        if (alertOn) {
            gearX = 380; gearY = 20.5f;
            drawGear(c, gearX + 12, cy, 10, (Ui.ink & 0xFFFFFF) | 0x80000000, pressHit == A_GEAR ? 0.88f : 1f);
            drawClock(c, cy, d);
            return;
        }
        String host = d.hostname == null ? "PC" : d.hostname.toUpperCase();
        host = Ui.ellipsize(host, 200, 16, Ui.SANS_B);
        Ui.txtLS(c, host, HOST_X, cy, 16, Ui.ink, Ui.SANS_B, 0.3f);
        float hw = Ui.width(host, 16, Ui.SANS_B, 0.3f);

        // 在线胶囊（.pill / .pill.off）：三档文案 —— 在线 / 未连接（从没握上手，不参与报警）/ 掉线。
        // 「掉线」只在断流 18s 窗口内可见（offlinePill 由 Renderer 每包写）；超窗整枚收起。
        boolean on = linked && d.valid && !d.stale(now, 6000);
        boolean show = !d.valid || on || !d.stale(now, 18000);
        String pillTxt = on ? "在线" : (!d.valid ? "未连接" : (offlinePill ? "掉线" : "离线"));
        float px = HOST_X + hw + 9, py = 20.5f;
        float cur = px;
        if (show) {
            float pw = 11 + 6 + 7 + Ui.width(pillTxt, 12.5f, Ui.SANS_B, 1f) + 11;
            Ui.rr(c, px, py, px + pw, py + 24, 12, on ? Ui.pillBg : Ui.pillOffBg);
            Ui.rrs(c, px, py, px + pw, py + 24, 12, on ? Ui.pillBorder : Ui.pillOffBorder, 1);
            Ui.P.setShader(null);
            // #dot 离线档不删元素，CSS 里是 opacity:.4
            Ui.P.setColor(on ? Ui.dotColor : (Ui.dotOff & 0xFFFFFF) | 0x66000000);
            c.drawCircle(px + 11 + 3, cy, 3, Ui.P);
            // 光晕环（box-shadow 0 0 0 2.5px，环色与点同色相、alpha .15）
            Ui.PS.setShader(null);
            Ui.PS.setColor(on ? Ui.ringOn : Ui.ringOff);
            Ui.PS.setStrokeWidth(2.5f);
            Ui.PS.setStyle(Paint.Style.STROKE);
            c.drawCircle(px + 11 + 3, cy, 3 + 1.25f, Ui.PS);
            Ui.PS.setStyle(Paint.Style.STROKE);
            Ui.txtLS(c, pillTxt, px + 11 + 6 + 7, cy, 12.5f, on ? Ui.pillText : Ui.pillOffText, Ui.SANS_B, 1f);
            cur = px + pw + 18;
            // #stage .up{margin-left:18px; border-left:0} —— 手机标定层把这条分隔线删了，别画回来
        }

        // uptime（.up）
        String up = fmtUp(d.uptimeS);
        float ux = cur;
        Ui.txtLS(c, up, ux, cy, 12.5f, Ui.mut, Ui.SANS, 1f);
        float uw = Ui.width(up, 12.5f, Ui.SANS, 1f);

        // 齿轮（设置入口，#btn-set：opacity .5 + ink 描边 + :active scale .88）
        gearX = ux + uw + 12; gearY = py;
        drawGear(c, gearX + 12, cy, 10, (Ui.ink & 0xFFFFFF) | 0x80000000, pressHit == A_GEAR ? 0.88f : 1f);

        drawClock(c, cy, d);
    }

    /** 顶栏时钟：右对齐贴 CLOCK_R，命中区由 hit() 的 A_CLOCK 负责；天气挂在时钟左边。 */
    private void drawClock(Canvas c, float cy, Data d) {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        String hhmm = p2(cal.get(java.util.Calendar.HOUR_OF_DAY)) + ":" + p2(cal.get(java.util.Calendar.MINUTE));
        float cw = Ui.width(hhmm, 36, Ui.SANS_B, 0.5f);
        clockX = CLOCK_R - cw;
        Ui.txtLS(c, hhmm, CLOCK_R - cw, cy, 36, Ui.ink, Ui.SANS_B, 0.5f);

        // 天气温度（时钟左边）：图标 + 温度 + 天气，从右往左排
        if (!Float.isNaN(d.wTemp) || !d.wText.isEmpty()) {
            float right = clockX - 20;
            float w2 = 0;
            if (!d.wText.isEmpty()) {
                w2 = Ui.width(d.wText, 12.5f, Ui.SANS, 1);
                Ui.txtLS(c, d.wText, right - w2, cy, 12.5f, Ui.mut, Ui.SANS, 1);
            }
            if (!Float.isNaN(d.wTemp)) {
                String temp = Math.round(d.wTemp) + "°";
                float tw = Ui.width(temp, 21, Ui.SANS_B, 0);
                float tx = right - w2 - 12 - tw;
                Ui.txtLS(c, temp, tx, cy, 21, Ui.ink, Ui.SANS_B, 0);
                Ui.weatherIcon(c, d.wIcon, tx - 15, cy - 1, 9, Ui.subC);
            }
        }
    }

    private void drawGear(Canvas c, float cx, float cy, float r, int color, float sc) {
        r *= sc;
        Ui.PS.setShader(null);
        Ui.PS.setColor(color);
        Ui.PS.setStyle(Paint.Style.STROKE);
        Ui.PS.setStrokeCap(Paint.Cap.ROUND);
        Ui.PS.setStrokeJoin(Paint.Join.ROUND);
        Ui.PS.setStrokeWidth(1.8f * sc);
        c.drawCircle(cx, cy, r * 0.42f, Ui.PS);
        c.drawCircle(cx, cy, r * 0.78f, Ui.PS);
        for (int i = 0; i < 8; i++) {
            double a = i * Math.PI / 4;
            c.drawLine(cx + (float) Math.cos(a) * r * 0.78f, cy + (float) Math.sin(a) * r * 0.78f,
                    cx + (float) Math.cos(a) * r, cy + (float) Math.sin(a) * r, Ui.PS);
        }
        Ui.PS.setStrokeCap(Paint.Cap.BUTT);
    }

    // ══ 主面板底 ═══════════════════════════════════════
    private void bezel(Canvas c) {
        // .bezel 双层投影（CAL :160/:170）；老安卓档 CSS 里直接关掉
        if (!Cfg.get().oldMode) {
            Ui.shadow(c, BZ_L, BZ_T, BZ_R, BZ_B, 18, Ui.shadowNear, Ui.dark ? 2 : 1, 1, 0);
            Ui.shadow(c, BZ_L, BZ_T, BZ_R, BZ_B, 18, Ui.shadowFar,
                    Ui.dark ? 44 : 36, Ui.dark ? 26 : 20, Ui.dark ? -30 : -28);
        }
        Ui.rr(c, BZ_L, BZ_T, BZ_R, BZ_B, 18, Ui.bezelBg);
        Ui.rrs(c, BZ_L + 0.5f, BZ_T + 0.5f, BZ_R - 0.5f, BZ_B - 0.5f, 18, Ui.bezelBorder, 1);
        // 顶部内高光（CSS inset 0 1px 0）
        Ui.P.setShader(null);
        Ui.P.setColor(Ui.dark ? 0x0DFFFFFF : 0xFFFFFFFF);
        Ui.R.set(BZ_L + 18, BZ_T + 1, BZ_R - 18, BZ_T + 2);
        c.drawRect(Ui.R, Ui.P);
    }

    private void hero(Canvas c, Data d, long now) {
        // CPU 表盘
        float tv = d.hasCpuTemp ? (float) d.cpuTemp : Float.NaN;
        dial(c, DIAL1_X, DIAL1_Y, DIAL1_S, true, 41, tv, "°C", "CPU 温度", now, 0d, 0.92d);

        // 规格四块
        float by = SPEC_Y;
        specBlock(c, by, "功耗", d.hasCpuPower ? f1(d.cpuPower) : "--", "W");
        specBlock(c, by + SPEC_BLOCK, "主频", d.hasCpuClock ? f2(d.cpuClock / 1000.0) : "--", "GHz");
        specBlock(c, by + SPEC_BLOCK * 2, "电压", d.hasCpuVolt ? f3(d.cpuVolt) : "--", "V");

        // 近 5 分钟曲线（标题在铬层里）
        spark(c, d, now);
    }

    private void specBlock(Canvas c, float top, String k, String v, String unit) {
        float vy = top + 26 + 10;
        Ui.txtLS(c, v, SPEC_X + 2, vy, 20, Ui.ink, Ui.SANS_B, -0.1f);
        float vw = Ui.width(v, 20, Ui.SANS_B, -0.1f);
        Ui.txtLS(c, unit, SPEC_X + 2 + vw + 2, vy - 14 + 10, 15, Ui.mut, Ui.SANS_B, 0);
    }

    private void sat(Canvas c, Data d, long now) {
        float tv = d.hasGpuTemp ? (float) d.gpuTemp : Float.NaN;
        dial(c, DIAL2_X, DIAL2_Y, DIAL2_S, false, 33, tv, "°C", "GPU 温度", now, 0.05d, 0.95d);
    }

    // ══ 表盘 ═══════════════════════════════════════════
    /** 表盘静态铬件：盘面、刻度、轨道、红区、表名（铬层里画一次）。 */
    private void dialChrome(Canvas c, float ox, float oy, float S, boolean big, int ticks, String title) {
        float cx = ox + S / 2f, cy = oy + S / 2f + S * 0.012f, R = S / 2f - 4;
        float a0 = (float) (Math.PI * 0.75), a1 = (float) (Math.PI * 2.25);

        // 基线盘面只有 fill + 1px 描边（dashboard.html:1615-1617），没有浮起投影；
        // 原来这里加了一层 cardShadow，表盘外圈就变成一整圈灰色光晕。
        Ui.P.setShader(null);
        Ui.P.setStyle(Paint.Style.FILL);
        Ui.P.setColor(Ui.face);
        c.drawCircle(cx, cy, R, Ui.P);
        Ui.PS.setShader(null);
        Ui.PS.setStyle(Paint.Style.STROKE);
        Ui.PS.setStrokeWidth(1);
        Ui.PS.setColor(Ui.dialLine);
        c.drawCircle(cx, cy, R, Ui.PS);

        for (int i = 0; i < ticks; i++) {
            float t = i / (float) (ticks - 1);
            float ang = a0 + t * (a1 - a0);
            boolean maj = (i % 5 == 0);
            float r1 = R * 0.985f, r2 = R * (maj ? 0.900f : 0.945f);
            Ui.PS.setColor(maj ? Ui.tickMaj : Ui.tickMin);
            Ui.PS.setStrokeWidth(maj ? 1.8f : 1f);
            Ui.PS.setStrokeCap(Paint.Cap.ROUND);
            c.drawLine(cx + (float) Math.cos(ang) * r1, cy + (float) Math.sin(ang) * r1,
                    cx + (float) Math.cos(ang) * r2, cy + (float) Math.sin(ang) * r2, Ui.PS);
        }

        float rr = R * 0.785f, lw = R * (big ? 0.072f : 0.082f);
        Ui.PS.setShader(null);
        Ui.PS.setStrokeWidth(lw);
        Ui.PS.setStrokeCap(Paint.Cap.ROUND);
        Ui.PS.setColor(Ui.track);
        Ui.R.set(cx - rr, cy - rr, cx + rr, cy + rr);
        c.drawArc(Ui.R, 135, 270, false, Ui.PS);

        float redFrom = 0.88f;
        Ui.PS.setStrokeWidth(lw * 0.44f);
        Ui.PS.setStrokeCap(Paint.Cap.BUTT);
        Ui.PS.setColor(0xE0D63B2F);
        float startDeg = 135 + 270 * redFrom;
        c.drawArc(Ui.R, startDeg, 270 * (1 - redFrom), false, Ui.PS);

        Ui.txtC(c, title, cx, cy + R * 0.815f - 6, big ? 15 : 13, Ui.mut, Ui.SANS_B);
    }

    private void dial(Canvas c, float ox, float oy, float S, boolean big, int ticks,
                      float target, String unit, String title, long now, double riseAt, double backAt) {
        float cur;
        if (introRun) {
            cur = Math.max(0, introEnv(Float.isNaN(target) ? 0 : target, 100f, riseAt, backAt, 5f, now));
            if (big) cpuCur = target; else gpuCur = target;   // 交还控制权时直接从真值接手，不复播冲顶
            animating = true;
        } else {
            cur = big ? cpuCur : gpuCur;
            if (Float.isNaN(target)) {
                if (!Float.isNaN(cur)) { if (big) cpuCur = Float.NaN; else gpuCur = Float.NaN; cur = Float.NaN; }
            } else {
                if (Float.isNaN(cur)) cur = target;
                else {
                    float dd = target - cur;
                    if (Math.abs(dd) < 0.05f) cur = target;
                    else { cur += dd * 0.16f; animating = true; }
                }
                if (big) cpuCur = cur; else gpuCur = cur;
            }
        }

        float cx = ox + S / 2f, cy = oy + S / 2f + S * 0.012f, R = S / 2f - 4;
        float a0 = (float) (Math.PI * 0.75), a1 = (float) (Math.PI * 2.25);
        float rr = R * 0.785f, lw = R * (big ? 0.072f : 0.082f);

        // 数值弧（盘面/刻度/轨道/红区在铬层里）
        // 温度颜色连续渐变：40 绿→60 黄→75 橙→88 红，弧线两端色与发光全跟温度平滑走
        //（cur 本身有 0.16/帧的阻尼，直接取连续色就够顺，不再叠过渡量化）
        int[] col;
        int glowCol;
        if (Float.isNaN(cur)) {
            col = Ui.lv()[0];
            glowCol = Ui.GLOW[0];
        } else {
            col = Ui.rampMix(cur);
            glowCol = Ui.rampGlow(cur);
        }
        if (!Float.isNaN(cur)) {
            float tt = Math.max(0, Math.min(1, cur / 100f));
            Ui.R.set(cx - rr, cy - rr, cx + rr, cy + rr);
            if (tt > 0.004f) {
                Ui.glowArc(c, Ui.R, 135, 270 * tt, lw, glowCol);   // 外发光随温度连续变色
                Ui.P.setStyle(Paint.Style.STROKE);
                Ui.P.setStrokeWidth(lw);
                Ui.P.setStrokeCap(Paint.Cap.ROUND);
                Ui.shader(Ui.dshader(cx - rr, cy + rr, rr * 2, rr * 2, col[0], col[1]));
                c.drawArc(Ui.R, 135, 270 * tt, false, Ui.P);
                Ui.P.setShader(null);
            }

            // 玻璃反光：上缘低透明高光弧叠在轨道上（纯描边，零逐帧分配）
            Ui.P.setStyle(Paint.Style.STROKE);
            Ui.P.setShader(null);
            Ui.P.setStrokeCap(Paint.Cap.BUTT);
            Ui.P.setColor(0x12FFFFFF);
            Ui.P.setStrokeWidth(lw * 1.5f);
            c.drawArc(Ui.R, 165, 90, false, Ui.P);
            Ui.P.setColor(0x1CFFFFFF);
            Ui.P.setStrokeWidth(lw * 0.5f);
            c.drawArc(Ui.R, 172, 78, false, Ui.P);

            // 指针
            int save = c.save();
            c.translate(cx, cy);
            c.rotate((float) Math.toDegrees(a0 + tt * (a1 - a0)));
            Ui.PS.setShader(null);
            Ui.PS.setColor(Ui.ink);
            Ui.PS.setStrokeWidth(big ? 2.6f : 2.2f);
            Ui.PS.setStrokeCap(Paint.Cap.ROUND);
            c.drawLine(-R * 0.10f, 0, R * 0.655f, 0, Ui.PS);
            Ui.P.setStyle(Paint.Style.FILL);
            Ui.P.setColor(col[1]);
            c.drawCircle(R * 0.655f, 0, big ? 2.8f : 2.3f, Ui.P);
            c.restoreToCount(save);

            // 中心轴
            Ui.P.setStyle(Paint.Style.FILL);
            Ui.P.setColor(Ui.face);
            c.drawCircle(cx, cy, big ? 7.4f : 6.4f, Ui.P);
            Ui.PS.setStrokeWidth(2);
            Ui.PS.setColor(col[1]);
            c.drawCircle(cx, cy, big ? 7.4f : 6.4f, Ui.PS);
            Ui.P.setColor(col[1]);
            c.drawCircle(cx, cy, big ? 2.7f : 2.3f, Ui.P);
        }

        // 读数（里程表式逐位滚动：每位一个滚轮，数字变时按方向滚过去）
        float ny = cy + R * 0.615f;
        PanelAnim.RollNum roll = big ? cpuRoll : gpuRoll;
        if (Float.isNaN(cur)) {
            roll.reset();               // 断连回 N/A，恢复时直接落位不补播
            Ui.txtC(c, "N/A", cx, ny - (big ? 18 : 15), big ? 22 : 18, Ui.tickMin, Ui.SANS_B);
        } else {
            int v = Math.round(cur);
            if (introRun) roll.snap(v);              // 自检冲顶是快扫，逐位滚跟不上
            else if (roll.set(v)) animating = true;  // 滚轮没停就继续重绘
            String num = String.valueOf(v);
            int numColor = cur >= 88 ? Ui.crit : Ui.ink;
            float nf = big ? 56 : 48;
            drawRollNum(c, roll, num, cx, ny - (big ? 22 : 18), nf, numColor);
            float nw = Ui.width(num, nf, Ui.SANS_B, 0);
            Ui.txtLS(c, unit, cx + nw / 2 + 2, ny - (big ? 14 : 11) - 5, big ? 15 : 12.5f,
                    Ui.unitC, Ui.SANS_B, 0);
        }
    }

    /** 读数逐位滚动：每位一个滚轮格，当前字/下一字上下各半格，裁进格内滚动。 */
    private void drawRollNum(Canvas c, PanelAnim.RollNum roll, String num,
                             float cx, float cy, float nf, int color) {
        float rowH = nf * 0.82f;
        float nw = Ui.width(num, nf, Ui.SANS_B, 0);
        float x = cx - nw / 2f;
        int len = num.length();
        for (int i = 0; i < len; i++) {
            int col = len - 1 - i;                     // 0 = 个位
            int d = num.charAt(i) - '0';
            float w = Ui.width(DIGITS[d], nf, Ui.SANS_B, 0);
            float wp = roll.wheel(col);
            int k = (int) Math.floor(wp);
            float frac = wp - k;
            if (frac < 0.003f) {
                // 落定：直接画滚轮当前字（与目标一致），不裁剪最清晰
                Ui.txtLS(c, DIGITS[((k % 10) + 10) % 10], x, cy, nf, color, Ui.SANS_B, 0);
            } else {
                int sv = c.save();
                c.clipRect(x - 1, cy - rowH / 2f, x + w + 1, cy + rowH / 2f);
                Ui.txtLS(c, DIGITS[((k % 10) + 10) % 10], x, cy - frac * rowH, nf, color, Ui.SANS_B, 0);
                Ui.txtLS(c, DIGITS[(((k + 1) % 10) + 10) % 10], x, cy + (1 - frac) * rowH, nf, color, Ui.SANS_B, 0);
                c.restoreToCount(sv);
            }
            x += w;
        }
    }

    // ══ 右列（标签/图标/分隔线在铬层里）══════════════════
    private void rows(Canvas c, Data d, long now) {
        // ① CPU / GPU 负载
        float r1 = 64, h1 = 108;
        float contentTop = r1 + (h1 - 42) / 2f;
        float colW = 124.5f;
        float cp = PanelAnim.pct100(d.cpu), gp = PanelAnim.pct100(d.gpuLoad);
        cpuPct.set(cp, 800, now);
        gpuPct.set(gp, 800, now);
        // 自检期间宽度和读数都由包络接管（railList 顺序：CPU 轨 / GPU 轨 / 交换轨 / 核心轨）
        float cpRail = introRun ? introRail(cp, 0, now) : cpuPct.value(now);
        float gpRail = introRun ? introRail(gp, 1, now) : gpuPct.value(now);
        float cpRead = introRun ? introEnv(cp, 100f, 0d, 0.92d, 5f, now) : cp;
        float gpRead = introRun ? introEnv(gp, 100f, 0.05d, 0.95d, 5f, now) : gp;
        rowHead(c, ROW_X, contentTop, colW, Double.isNaN(d.cpu) ? "--" : Math.round(cpRead) + "",
                cpRead > 88, SL_RC, now);
        Ui.railFill(c, ROW_X, contentTop + 28, colW, 14, cpRail, cp, SL_CPU, now);   // 轨道在铬层

        rowHead(c, ROW_X + 139.5f, contentTop, colW, Double.isNaN(d.gpuLoad) ? "--" : Math.round(gpRead) + "",
                gpRead > 88, SL_RG, now);
        Ui.railFill(c, ROW_X + 139.5f, contentTop + 28, colW, 14, gpRail, gp, SL_GPU, now);

        // ② 内存 + 交换
        float r2 = 172, h2 = 109;
        float t2 = r2 + (h2 - 69) / 2f;
        memHead(c, t2, d, now);
        cells(c, t2 + 27.5f, d, now);
        swapRow(c, t2 + 54.5f, d, now);

        // ③ 网络
        float r3 = 281, h3 = 108;
        float t3 = r3 + (h3 - 86.5f) / 2f;
        netHead(c, t3, d);
        netChart(c, d, now);
    }

    private void rowHead(Canvas c, float x0, float top, float w, String val, boolean hot, int slot, long now) {
        // 数值右对齐，<u>%</u> 小一号走灰；>88 整段转红、% 换成半透明红
        float pw = Ui.width("%", 10, Ui.SANS_B, 0);
        float vw = Ui.width(val, 15, Ui.SANS_B, 0.2f);
        float rx = x0 + w;
        int vc = Ui.colTween(slot, hot ? Ui.crit : Ui.ink, now, DUR_VAL);
        int uc = Ui.colTween(slot + 1, hot ? Ui.hotU : Ui.mut, now, DUR_VAL);
        Ui.txtLS(c, val, rx - pw - vw, top + 8, 15, vc, Ui.SANS_B, 0.2f);
        Ui.txtLS(c, "%", rx - pw, top + 9, 10, uc, Ui.SANS_B, 0);
    }

    private void memHead(Canvas c, float top, Data d, long now) {
        boolean miss = Double.isNaN(d.ramPct);
        float pv = introRun ? introEnv(PanelAnim.pct100(d.ramPct), 100f, 0d, 0.92d, 5f, now) : (float) d.ramPct;
        // 右侧 "50% · 7.9/15.9G"（图标与标题在铬层里）：整串都是 .val，只有 <u>%</u> 小号灰
        String p = miss && !introRun ? "--" : Math.round(pv) + "";
        String rest = !miss && !Double.isNaN(d.ramUsed) && !Double.isNaN(d.ramTotal)
                ? " · " + gbRaw(d.ramUsed) + "/" + gbRaw(d.ramTotal) + "G" : "";
        float pw = Ui.width(p, 15, Ui.SANS_B, 0);
        float uw = Ui.width("%", 10, Ui.SANS_B, 0);
        float rw = Ui.width(rest, 15, Ui.SANS_B, 0);
        float rx = ROW_X + ROW_W;
        boolean hot = pv > 88;
        int c1 = Ui.colTween(SL_RR, hot ? Ui.crit : Ui.ink, now, DUR_VAL);
        int cu = Ui.colTween(SL_RR + 1, hot ? Ui.hotU : Ui.mut, now, DUR_VAL);
        float x = rx - rw - uw - pw;
        Ui.txtLS(c, p, x, top + 8, 15, c1, Ui.SANS_B, 0);
        Ui.txtLS(c, "%", x + pw, top + 9, 10, cu, Ui.SANS_B, 0);
        if (!rest.isEmpty()) Ui.txtLS(c, rest, rx - rw, top + 8, 15, c1, Ui.SANS_B, 0);
    }

    private void cells(Canvas c, float top, Data d, long now) {
        int on = Math.min(RAM_CELLS, Math.round(PanelAnim.pct100(d.ramPct) / 100f * RAM_CELLS));
        if (introRun) on = Math.max(0, Math.min(RAM_CELLS,
                Math.round(introEnv(on, RAM_CELLS, 0d, 0.92d, 1.6f, now))));
        // 未点亮格的轨道底已在铬层里，这里只画点亮的那几格
        for (int i = 0; i < on; i++) {
            float x = ROW_X + i * CELL_PITCH;
            int[] col = Ui.lv()[Ui.loadLv((i + 1) * 100.0 / RAM_CELLS)];
            Ui.shader(Ui.vshader(top, CELL_H, col[0], col[1]));
            Ui.P.setStyle(Paint.Style.FILL);
            Ui.R.set(x, top, x + CELL_W, top + CELL_H);
            c.drawRoundRect(Ui.R, 3, 3, Ui.P);
            Ui.P.setShader(null);
        }
    }

    private void swapRow(Canvas c, float top, Data d, long now) {
        boolean miss = Double.isNaN(d.swapPct);
        float tv = PanelAnim.pct100(d.swapPct);
        swapPct.set(tv, 800, now);
        float v = introRun ? introRail(tv, 2, now) : swapPct.value(now);
        Ui.railFill(c, ROW_X + 32, top + 0.5f, 178, 14, v, tv, SL_SWAP, now);   // 轨道在铬层
        // .subv 直出协议原值（前端就是 textContent = d.swap_percent + '%'），数字与 % 分头过渡 0.4s
        boolean hot = !miss && tv > 88;
        String num = miss ? "--" : gbRaw(d.swapPct);
        int vc = Ui.colTween(SL_SWAP_VAL, hot ? Ui.crit : Ui.mut, now, DUR_SW);
        int uc = Ui.colTween(SL_SWAP_UNIT, hot ? Ui.hotU : Ui.mut, now, DUR_SW);
        float uw = Ui.width("%", 12, Ui.SANS_B, 0);
        float nw = Ui.width(num, 12, Ui.SANS_B, 0);
        float rx = ROW_X + ROW_W;
        Ui.txtLS(c, num, rx - uw - nw, top + 7.5f, 12, vc, Ui.SANS_B, 0);
        Ui.txtLS(c, "%", rx - uw, top + 7.5f, 12, uc, Ui.SANS_B, 0);
    }

    private void netHead(Canvas c, float top, Data d) {
        float cy = top + 4;
        boolean miss = Double.isNaN(d.netDown);
        String dn = "↓ " + (miss ? "--" : f2(d.netDown));
        String up = "↑ " + (miss ? "--" : f2(Double.isNaN(d.netUp) ? 0 : d.netUp));
        String unit = "Mb/s";
        float uw = Ui.width(unit, 9.5f, Ui.SANS_B, 0);
        float upw = Ui.width(up, 12.5f, Ui.SANS_B, 0);
        float dnw = Ui.width(dn, 12.5f, Ui.SANS_B, 0);
        float rx = ROW_X + ROW_W;
        Ui.txtLS(c, unit, rx - uw, cy + 4, 9.5f, Ui.subC, Ui.SANS_B, 0);
        Ui.txtLS(c, up, rx - uw - 8 - upw, cy + 4, 12.5f, Ui.clay, Ui.SANS_B, 0);
        Ui.txtLS(c, dn, rx - uw - 8 - upw - 14 - dnw, cy + 4, 12.5f, Ui.acc, Ui.SANS_B, 0);
    }

    /** 表窗 + 网格线（静态，铬层里画一次）。 */
    private void netWindow(Canvas c) {
        float x0 = ROW_X, y0 = 318.75f, W = NET_W, H = NET_H;
        Ui.PATH.reset();
        Ui.PATH.moveTo(x0 + 1, y0 + 2);
        Ui.PATH.lineTo(x0 + W - 6, y0 + 2);
        Ui.PATH.quadTo(x0 + W - 1, y0 + 2, x0 + W - 1, y0 + 7);
        Ui.PATH.lineTo(x0 + W - 1, y0 + H - 7);
        Ui.PATH.quadTo(x0 + W - 1, y0 + H - 2, x0 + W - 6, y0 + H - 2);
        Ui.PATH.lineTo(x0 + 6, y0 + H - 2);
        Ui.PATH.quadTo(x0 + 1, y0 + H - 2, x0 + 1, y0 + H - 7);
        Ui.PATH.lineTo(x0 + 1, y0 + 7);
        Ui.PATH.quadTo(x0 + 1, y0 + 2, x0 + 6, y0 + 2);
        Ui.PATH.close();
        Ui.P.setShader(null);
        Ui.P.setStyle(Paint.Style.FILL);
        Ui.P.setColor(Ui.win);
        c.drawPath(Ui.PATH, Ui.P);
        Ui.PS.setShader(null);
        Ui.PS.setStyle(Paint.Style.STROKE);
        Ui.PS.setStrokeWidth(1);
        Ui.PS.setColor(Ui.line2);
        c.drawPath(Ui.PATH, Ui.PS);
        Ui.hline(c, x0 + 4, x0 + W - 4, y0 + Math.round(H / 3f) + 0.5f, Ui.line2, 1);
        Ui.hline(c, x0 + 4, x0 + W - 4, y0 + Math.round(H * 2 / 3f) + 0.5f, Ui.line2, 1);
    }

    // ══ 网络曲线（表窗与网格在铬层里；历史由 sample() 推进）═══════════════════
    private void netChart(Canvas c, Data d, long now) {
        float x0 = ROW_X, y0 = 318.75f, W = NET_W, H = NET_H;

        if (hN == 0) return;
        float mx = 0.5f;
        for (int i = 0; i < hN; i++) { mx = Math.max(mx, Math.max(hD[i], hU[i])); }
        mx = Math.max(1.2f, mx * 1.35f);
        final float fmx = mx;
        final int n = hN;

        // 下载面积
        Ui.PATH.reset();
        Ui.PATH.moveTo(px(0, n, W, x0), py(hD[0], fmx, H, y0));
        for (int i = 1; i < n; i++) Ui.PATH.lineTo(px(i, n, W, x0), py(hD[i], fmx, H, y0));
        Ui.PATH.lineTo(px(n - 1, n, W, x0), y0 + H - 6);
        Ui.PATH.lineTo(px(0, n, W, x0), y0 + H - 6);
        Ui.PATH.close();
        Ui.shader(Ui.vshader(y0, H, wa(Ui.acc, 0x33), wa(Ui.acc, 0x05)));
        c.drawPath(Ui.PATH, Ui.P);
        Ui.P.setShader(null);

        // 下载折线
        Ui.PATH.reset();
        Ui.PATH.moveTo(px(0, n, W, x0), py(hD[0], fmx, H, y0));
        for (int i = 1; i < n; i++) Ui.PATH.lineTo(px(i, n, W, x0), py(hD[i], fmx, H, y0));
        Ui.PS.setShader(null);
        Ui.PS.setColor(Ui.acc);
        Ui.PS.setStrokeWidth(1.6f);
        Ui.PS.setStrokeJoin(Paint.Join.ROUND);
        c.drawPath(Ui.PATH, Ui.PS);

        // 上传虚线
        Ui.PATH.reset();
        Ui.PATH.moveTo(px(0, n, W, x0), py(hU[0], fmx, H, y0));
        for (int i = 1; i < n; i++) Ui.PATH.lineTo(px(i, n, W, x0), py(hU[i], fmx, H, y0));
        Ui.PS.setColor(Ui.clay);
        Ui.PS.setStrokeWidth(1.4f);
        Ui.PS.setPathEffect(DASH);
        c.drawPath(Ui.PATH, Ui.PS);
        Ui.PS.setPathEffect(null);

        // 末点
        Ui.P.setShader(null);
        Ui.P.setColor(Ui.acc);
        c.drawCircle(px(n - 1, n, W, x0), py(hD[n - 1], fmx, H, y0), 2.2f, Ui.P);
    }

    private static float px(int i, int n, float W, float x0) {
        // 分母是 int，不写 float 强转就是整数除法：i<59 全归 0，60 个采样点全叠在
        // 左边界，只有最后一点跑到右边界 —— 看上去就是「左边一坨 + 一条断开的长线」。
        return n == 1 ? x0 + 5 : x0 + 5 + (i / (float) (NET_SLOTS - 1)) * (W - 10);
    }

    private static float py(float v, float mx, float H, float y0) {
        return (y0 + H - 6) - Math.min(v, mx) / mx * (H - 12);
    }

    // ══ 近 5 分钟曲线（.spark）：60 点 @5s，CPU 主线 + GPU 虚线色 + 下行面积（:3247-3305）══
    private void spark(Canvas c, Data d, long now) {
        if (spN == 0) return;

        float x0 = SPARK_X, y0 = SPARK_Y, W = SPARK_W, H = SPARK_H;
        Ui.P.setStyle(Paint.Style.STROKE);
        Ui.P.setStrokeCap(Paint.Cap.BUTT);

        // 下行面积：按本段峰值归一，只铺底部一半；峰值 ≤0.05 不画（:3285）
        float nmax = 0f;
        for (int i = 0; i < spN; i++) if (spNet[i] > nmax) nmax = spNet[i];
        if (nmax > 0.05f) {
            Ui.P.setStyle(Paint.Style.FILL);
            Ui.P.setShader(null);
            Ui.P.setColor(Ui.dark ? 0x2945B47F : 0x1F12804A);
            Ui.PATH.reset();
            Ui.PATH.moveTo(x0, y0 + H);
            for (int i = 0; i < spN; i++) {
                float nv = Float.isNaN(spNet[i]) ? 0f : spNet[i];
                Ui.PATH.lineTo(x0 + W * i / (SPK_N - 1f), y0 + H - nv / nmax * (H * 0.5f));
            }
            Ui.PATH.lineTo(x0 + W * (spN - 1) / (SPK_N - 1f), y0 + H);
            Ui.PATH.close();
            c.drawPath(Ui.PATH, Ui.P);
        }

        sparkLine(c, spGpu, Ui.clay, 1.2f, y0, H, 100f);
        float lastCpu = Float.NaN;
        for (int i = spN - 1; i >= 0; i--) if (!Float.isNaN(spCpu[i])) { lastCpu = spCpu[i]; break; }
        sparkLine(c, spCpu, Ui.lv()[Ui.loadLv(lastCpu)][1], 1.8f, y0, H, 100f);
        if (Float.isNaN(lastCpu)) return;
        Ui.P.setStyle(Paint.Style.FILL);
        Ui.txtR(c, Math.round(lastCpu) + "%", x0 + W - 1, y0 + 5.5f, 9, Ui.mut, Ui.SANS_B);
    }

    /** 一条曲线：null 处断开，y 按 0..max 归一（CSS: H-1-max(0,min(1,v/mx))*(H-3)）。 */
    private void sparkLine(Canvas c, float[] arr, int col, float lw, float y0, float H, float mx) {
        Ui.P.setShader(null);
        Ui.P.setStyle(Paint.Style.STROKE);
        Ui.P.setStrokeWidth(lw);
        Ui.P.setColor(col);
        Ui.P.setStrokeJoin(Paint.Join.ROUND);
        Ui.PATH.reset();
        boolean on = false;
        for (int i = 0; i < spN; i++) {
            float v = arr[i];
            if (Float.isNaN(v)) { on = false; continue; }
            float x = SPARK_X + SPARK_W * i / (SPK_N - 1f);
            float y = y0 + H - 1f - Math.max(0f, Math.min(1f, v / mx)) * (H - 3f);
            if (!on) { Ui.PATH.moveTo(x, y); on = true; } else Ui.PATH.lineTo(x, y);
        }
        if (on) c.drawPath(Ui.PATH, Ui.P);
        Ui.P.setStyle(Paint.Style.FILL);
    }

    /** 压入一格：环形丢最老（对应 JS 里 arr.length > SPK.n 时 shift）。 */
    private void spPush(double cpu, double gpu, double net) {
        if (spN < SPK_N) {
            spCpu[spN] = nan(cpu); spGpu[spN] = nan(gpu); spNet[spN] = nan(net);
            spN++;
            return;
        }
        System.arraycopy(spCpu, 1, spCpu, 0, SPK_N - 1);
        System.arraycopy(spGpu, 1, spGpu, 0, SPK_N - 1);
        System.arraycopy(spNet, 1, spNet, 0, SPK_N - 1);
        spCpu[SPK_N - 1] = nan(cpu); spGpu[SPK_N - 1] = nan(gpu); spNet[SPK_N - 1] = nan(net);
    }

    private static float nan(double v) { return (float) v; }   // Double.NaN 原样传成 Float.NaN

    // ══ 底栏（卡片框/图标/标题在铬层里）══════════════════
    private void footer(Canvas c, Data d, long now) {
        activity(c, d, now);
        pet.draw(c, d, now);
    }

    /**
     * 左下角单卡：游戏优先 —— 游戏在跑就只显示游戏卡（即使音乐同时也在放）；没游戏才看音乐。
     * 卡面带海报 / 封面 + 详细状态；都不在跑时留一句低对比度灰字。
     */
    private void activity(Canvas c, Data d, long now) {
        art.sync(d, now);
        if (hasMusic(d) && !d.mTitle.equals(Cfg.get().lastMusic)) {
            Cfg.get().lastMusic = d.mTitle;
            Cfg.get().save();           // 一首歌只变一次，顺手持久化，重启后仍记得上次歌名
        }
        boolean ga = hasGame(d), mu = hasMusic(d);
        shownCard = ga ? 1 : (mu ? 0 : -1);

        if (shownCard < 0) {
            idleCard(c, d, now);
            return;
        }

        if (shownCard == 0) {
            musicCard(c, d, now);
            if (d.mPlaying) animating = true;   // 唱片在转，面板要继续排帧
        } else {
            lastArtMs = 0;
            gameCard(c, d, now);
        }
    }

    /** 默认态点播放：后台发 play（优先洛雪恢复歌单，退回 SMTC 播放），2.6s 内没响就给提示。 */
    public void requestIdlePlay(Data d) {
        long now = System.currentTimeMillis();
        if (idleWaitUntil > now) return;    // 上一次还在等响应，防连点重复发
        idleMsgUntil = 0;
        idleWaitUntil = now + 22000;    // 覆盖播放器冷启动：服务端会自动把洛雪拉起来并开播
        if (onArtReady != null) onArtReady.run();
        Bg.run("music-wake", () -> {
            try {
                String r = Net.httpPost("/api/music/control", "{\"action\":\"play\"}", 4000);
                if (r == null || !r.startsWith("200")) {
                    idleWaitUntil = 0;
                    idleMsgTitle = "电脑拒绝了请求";
                    idleMsgSub = "点一下重试，或到音乐页操作";
                    idleMsgUntil = System.currentTimeMillis() + 3500;
                    if (onArtReady != null) onArtReady.run();
                }
            } catch (Exception e) {
                idleWaitUntil = 0;
                idleMsgTitle = "连不上电脑";
                idleMsgSub = "确认电脑在线后再点一次";
                idleMsgUntil = System.currentTimeMillis() + 3500;
                if (onArtReady != null) onArtReady.run();
            }
        });
    }

    private void idleCard(Canvas c, Data d, long now) {
        if (idleWaitUntil != 0) {
            if (d.mPlaying) idleWaitUntil = 0;      // 已经开始播了，下一帧自动切成音乐卡
            else if (now >= idleWaitUntil) {
                idleWaitUntil = 0;
                idleMsgTitle = "没能唤起音乐";
                idleMsgSub = "请手动打开音乐软件后再试";
                idleMsgUntil = now + 4000;
            } else {
                animating = true;   // 等待期间排帧画进度条滑动动画
            }
        }
        boolean wait = idleWaitUntil != 0;
        boolean msg = !wait && now < idleMsgUntil;

        // ── 左：待机版音乐卡 —— 84×84 柔和圆角方块 + 线条音符 + 右下角播放角标，坐标与 musicCard 对齐 ──
        float cx = ACT_X + ART_S / 2f, cy = ART_Y + ART_S / 2f;
        int sv = c.save();
        if (pressHit == A_IDLE_PLAY) {
            c.translate(cx, cy);
            c.scale(0.94f, 0.94f);
            c.translate(-cx, -cy);
        }
        int tileBg = Ui.mix(Ui.track, Ui.acc, 0.12f);
        Ui.rr(c, ACT_X, ART_Y, ACT_X + ART_S, ART_Y + ART_S, 12, tileBg);
        Ui.PS.setShader(null);
        Ui.PS.setStyle(Paint.Style.STROKE);
        Ui.PS.setColor(Ui.cardBorder);
        Ui.PS.setStrokeWidth(1f);
        Ui.R.set(ACT_X + 0.5f, ART_Y + 0.5f, ACT_X + ART_S - 0.5f, ART_Y + ART_S - 0.5f);
        c.drawRoundRect(Ui.R, 12, 12, Ui.PS);

        // 线条双八分音符（♫），稍微左上移给右下角播放角标让位
        float ny = cy - 7f;
        Ui.PS.setColor(Ui.acc);
        Ui.PS.setStrokeWidth(2.6f);
        Ui.PS.setStrokeCap(Paint.Cap.ROUND);
        Ui.PS.setStrokeJoin(Paint.Join.ROUND);
        c.drawLine(cx - 9, ny - 13, cx + 12, ny - 9, Ui.PS);      // 顶部斜梁
        c.drawLine(cx - 9, ny - 13, cx - 9, ny + 10, Ui.PS);      // 左符杆
        c.drawLine(cx + 12, ny - 9, cx + 12, ny + 14, Ui.PS);     // 右符杆
        Ui.PS.setStrokeWidth(2.4f);
        Ui.P.setShader(null);
        Ui.P.setStyle(Paint.Style.FILL);
        Ui.P.setColor(tileBg);                                    // 符头内填底色，镂空感
        Ui.PS.setStyle(Paint.Style.STROKE);
        Ui.R.set(cx - 15f, ny + 5f, cx - 3f, ny + 15f);           // 左符头椭圆
        c.drawOval(Ui.R, Ui.P); c.drawOval(Ui.R, Ui.PS);
        Ui.R.set(cx + 6f, ny + 9f, cx + 18f, ny + 19f);           // 右符头椭圆
        c.drawOval(Ui.R, Ui.P); c.drawOval(Ui.R, Ui.PS);
        Ui.PS.setStrokeCap(Paint.Cap.BUTT);

        // 右下角内置迷你播放角标（完整收在方块内，不蹭旁边文字）
        float bx = ACT_X + ART_S - 16f, by = ART_Y + ART_S - 16f;
        Ui.P.setColor(tileBg);
        c.drawCircle(bx, by, 12.5f, Ui.P);
        Ui.P.setColor(Ui.acc);
        c.drawCircle(bx, by, 10.5f, Ui.P);
        Ui.P.setColor(0xFFFFFFFF);
        Ui.PATH.reset();
        Ui.PATH.moveTo(bx - 2.2f, by - 4.4f);
        Ui.PATH.lineTo(bx + 4.8f, by);
        Ui.PATH.lineTo(bx - 2.2f, by + 4.4f);
        Ui.PATH.close();
        c.drawPath(Ui.PATH, Ui.P);
        c.restoreToCount(sv);

        float tw = INFO_R - INFO_X;   // 162
        String l1, l2, hintL, hintR;
        int l1c = Ui.ink, l2c = Ui.subC, hintRc = Ui.acc;
        if (wait) {
            // 前 2.6s 显示普通唤醒；之后还没响说明电脑端在自动拉起音乐软件
            boolean launching = idleWaitUntil - now < 19400;
            l1 = launching ? "正在启动洛雪音乐…" : "正在唤醒音乐…";
            l1c = Ui.acc;
            l2 = launching ? "正在自动拉起并播放，稍候" : "已发送播放指令，等待响应";
            hintL = "开播后自动进入音乐页";
            hintR = "请稍候";
        } else if (msg) {
            l1 = idleMsgTitle;
            l1c = Ui.crit;
            l2 = idleMsgSub;
            l2c = Ui.mut;
            hintL = "点左侧区域重新播放";
            hintR = "▶ 重试";
        } else {
            String lt = Cfg.get().lastMusic == null ? "" : Cfg.get().lastMusic.trim();
            l1 = lt.isEmpty() ? "点击播放音乐" : "继续播放音乐";
            l2 = lt.isEmpty() ? "上次暂无播放记录" : "上次：" + lt;
            hintL = "点一下直接播放音乐";
            hintR = "▶ 播放";
        }
        Ui.txtL(c, Ui.ellipsize(l1, tw, 14.5f, Ui.SANS_B), INFO_X, 445, 14.5f, l1c, Ui.SANS_B);
        Ui.txtL(c, Ui.ellipsize(l2, tw, 11.5f, Ui.SANS), INFO_X, 467, 11.5f, l2c, Ui.SANS);

        Ui.railTrack(c, INFO_X, 483, tw, MUS_BAR_H);
        if (wait) {
            // 不定进度条：一段绿色胶囊在轨道内来回滑动，表示正在拉起播放器
            float t = (now % 1400) / 1400f;
            float u = t < 0.5f ? t * 2f : (1f - t) * 2f;
            float segW = 52f, segX = INFO_X + u * (tw - segW);
            Ui.rr(c, segX, 483, segX + segW, 483 + MUS_BAR_H, MUS_BAR_H / 2f, Ui.acc);
        }
        Ui.txtL(c, Ui.ellipsize(hintL, tw - 48, 10.5f, Ui.SANS), INFO_X, 505, 10.5f, Ui.mut, Ui.SANS);
        Ui.txtR(c, hintR, INFO_R, 505, 10.5f, hintRc, Ui.SANS_B);

        // ── 右：竖线 + 「任务管理」「窗口镜像」两枚图标 ──
        Ui.vline(c, IDLE_DIV_X, 436, 516, Ui.cardBorder, 1);
        float span = ACT_R - IDLE_DIV_X;
        idleIconBtn(c, IDLE_DIV_X + span * 0.25f, A_IDLE_PROCS, false);
        idleIconBtn(c, IDLE_DIV_X + span * 0.75f, A_IDLE_MIRROR, true);
    }

    private void idleIconBtn(Canvas c, float icx, int action, boolean mirror) {
        boolean down = pressHit == action;
        Ui.rr(c, icx - 24, 438, icx + 24, 478, 10,
                down ? Ui.mix(Ui.track, Ui.acc, 0.3f) : Ui.track);
        Ui.txtC(c, mirror ? "窗口镜像" : "任务管理", icx, 495, 11, down ? Ui.acc : Ui.subC, Ui.SANS);

        Ui.P.setShader(null);
        Ui.P.setStyle(Paint.Style.FILL);
        Ui.P.setColor(Ui.ink);
        Ui.PS.setColor(Ui.ink);
        if (mirror) {
            // 显示器外框 + 内嵌小窗（表示把窗口投到副屏）+ 底座
            Ui.PS.setStyle(Paint.Style.STROKE);
            Ui.PS.setStrokeWidth(1.8f);
            Ui.R.set(icx - 12, 447, icx + 12, 463);
            c.drawRoundRect(Ui.R, 3, 3, Ui.PS);
            Ui.P.setColor(Ui.acc);
            Ui.R.set(icx - 8, 451, icx - 1, 459);
            c.drawRoundRect(Ui.R, 1, 1, Ui.P);
            Ui.line(c, icx, 463, icx, 467, Ui.ink, 1.8f);
            Ui.line(c, icx - 6, 467, icx + 6, 467, Ui.ink, 1.8f);
        } else {
            // 进程列表：左侧圆点 + 右侧长短不一的横条
            Ui.line(c, icx - 4, 451, icx + 11, 451, Ui.ink, 2.2f);
            Ui.line(c, icx - 4, 458, icx + 6, 458, Ui.ink, 2.2f);
            Ui.line(c, icx - 4, 465, icx + 9, 465, Ui.ink, 2.2f);
            c.drawCircle(icx - 9, 451, 1.8f, Ui.P);
            c.drawCircle(icx - 9, 458, 1.8f, Ui.P);
            c.drawCircle(icx - 9, 465, 1.8f, Ui.P);
        }
        Ui.PS.setStyle(Paint.Style.STROKE);
    }

    private void musicCard(Canvas c, Data d, long now) {
        if (d.mPlaying) {
            float dt = lastArtMs == 0 ? 0f : (now - lastArtMs) / 1000f;
            if (dt > 0.25f) dt = 0.25f;
            artRot = (artRot + dt * 20f) % 360f;
        }
        lastArtMs = now;
        discBox(c, art.art(d), artRot);

        // 左栏：歌名 / 歌手 / 状态 / 进度
        String title = Ui.ellipsize(d.mTitle, INFO_R - INFO_X, 14.5f, Ui.SANS_B);
        Ui.txtL(c, title, INFO_X, 445, 14.5f, Ui.ink, Ui.SANS_B);
        String artist = Ui.ellipsize(d.mArtist == null ? "" : d.mArtist, 108, 11.5f, Ui.SANS);
        Ui.txtL(c, artist, INFO_X, 467, 11.5f, Ui.subC, Ui.SANS);
        Ui.txtR(c, d.mPlaying ? "播放中" : "已暂停", INFO_R, 467, 10.5f,
                d.mPlaying ? Ui.acc : Ui.mut, Ui.SANS);
        double pos = d.musicPos(), dur = d.mDur;
        int pct = dur > 0 ? (int) Math.max(0, Math.min(100, pos / dur * 100)) : 0;
        float barW = INFO_R - INFO_X;
        Ui.railTrack(c, INFO_X, 483, barW, MUS_BAR_H);
        if (pct > 0) {
            Ui.rr(c, INFO_X, 483, INFO_X + Math.max(2f, barW * pct / 100f), 483 + MUS_BAR_H,
                    MUS_BAR_H / 2f, Ui.acc);
        }
        Ui.txtL(c, MusicTw.fmtT(pos) + " / " + MusicTw.fmtT(dur), INFO_X, 505, 10.5f, Ui.mut, Ui.SANS);
        Ui.txtR(c, pct + "%", INFO_R, 505, 10.5f, Ui.mut, Ui.SANS_B);

        // 右栏：当前歌词 + 下一句，填满卡片右侧
        Ui.vline(c, (INFO_R + LYR_X) / 2f, 436, 516, Ui.cardBorder, 1);
        Ui.txtL(c, "歌词", LYR_X, 442, 10.5f, Ui.subC, Ui.SANS);
        String cur = lyricLine == null ? "" : lyricLine.trim();
        String nxt = lyricNext == null ? "" : lyricNext.trim();
        float lw = LYR_R - LYR_X;
        Ui.rect(c, LYR_X, 461, LYR_X + 2.5f, 481, cur.isEmpty() ? Ui.track : Ui.acc);
        Ui.txtL(c, Ui.ellipsize(cur.isEmpty() ? "等待歌词…" : cur, lw - 8, 12.5f, Ui.SANS_M),
                LYR_X + 8, 471, 12.5f, cur.isEmpty() ? Ui.subC : Ui.ink, Ui.SANS_M);
        if (!nxt.isEmpty()) {
            Ui.txtL(c, Ui.ellipsize(nxt, lw, 11, Ui.SANS), LYR_X, 497, 11, Ui.subC, Ui.SANS);
        }
    }

    private void gameCard(Canvas c, Data d, long now) {
        artBox(c, art.wall(), false);
        float rx = INFO_R;
        String name = Ui.ellipsize(d.gameName, rx - INFO_X, 14, Ui.SANS_B);
        Ui.txtL(c, name, INFO_X, 445, 14, Ui.ink, Ui.SANS_B);
        Ui.txtR(c, "游戏中", rx, 445, 10.5f, Ui.acc, Ui.SANS);

        int fpsCol = d.fps < 35 ? Ui.GAME_FPS_BAD : (d.fps < 60 ? Ui.GAME_FPS_WARN : Ui.GAME_FPS_GOOD);
        String fps = d.hasFps ? String.valueOf(Math.round(d.fps)) : "--";
        Ui.txtL(c, fps, INFO_X, 469, 18, fpsCol, Ui.SANS_B);
        float fw = Ui.width(fps, 18, Ui.SANS_B, 0);
        Ui.txtL(c, "FPS", INFO_X + fw + 4, 471, 9.5f, Ui.mut, Ui.SANS_B);
        String low = !Double.isNaN(d.fps1low) ? String.valueOf(Math.round(d.fps1low)) : "--";
        Ui.txtR(c, "低 " + low, rx, 470, 10.5f, Ui.mut, Ui.SANS);

        String ft = !Double.isNaN(d.frameMs) ? f1(d.frameMs) + "ms" : "--";
        String dur = d.gameStart > 0 ? Game.dur(now / 1000.0 - d.gameStart) : "--";
        Ui.txtL(c, ft + " · " + dur, INFO_X, 492, 10.5f, Ui.mut, Ui.SANS);

        String cpu = !Double.isNaN(d.cpu) ? Math.round(d.cpu) + "%" : "--";
        String gpu = !Double.isNaN(d.gpuLoad) ? Math.round(d.gpuLoad) + "%" : "--";
        Ui.txtL(c, "CPU " + cpu + " · GPU " + gpu, INFO_X, 510, 10, Ui.subC, Ui.SANS);

        waveBox(c, d);
    }

    /** 右侧帧率波浪：带 FPS 纵轴刻度（满量程/半量程/0）和 60 秒横轴时间刻度，缺测处断口。 */
    private void waveBox(Canvas c, Data d) {
        Ui.vline(c, (INFO_R + LYR_X) / 2f, 436, 516, Ui.cardBorder, 1);
        Ui.txtL(c, "帧率曲线", LYR_X, 442, 10.5f, Ui.subC, Ui.SANS);
        Ui.txtR(c, "FPS", LYR_R, 442, 10, Ui.mut, Ui.MONO);

        // 左侧留数值轴标签槽，底部留时间刻度行，绘图区夹在中间
        float x0 = LYR_X + 25, x1 = LYR_R;          // 绘图区 335..475
        float yTop = 455, yBot = 498;               // 顶线 = 满量程，底线 = 0
        float midX = (x0 + x1) / 2f, midY = (yTop + yBot) / 2f;

        float mx = 0;
        for (int i = 0; i < waveN; i++) if (wave[i] > mx) mx = wave[i];
        float range = Math.max(90, (float) Math.ceil(mx * 1.08f / 60f) * 60f);

        // 横向参考线：满量程 / 半量程 / 0 基线，以及 30 秒竖向参考线
        Ui.hline(c, x0, x1, yTop, Ui.track, 1);
        Ui.hline(c, x0, x1, midY, Ui.track, 1);
        Ui.hline(c, x0, x1, yBot, Ui.cardBorder, 1);
        Ui.vline(c, midX, yTop, yBot, Ui.track, 1);

        // 纵轴刻度数值（右对齐贴数值槽，cy 与各自参考线对齐）
        Ui.txtR(c, String.valueOf((int) Math.round(range)), x0 - 4, yTop, 8.5f, Ui.subC, Ui.MONO);
        Ui.txtR(c, String.valueOf((int) Math.round(range / 2f)), x0 - 4, midY, 8.5f, Ui.mut, Ui.MONO);
        Ui.txtR(c, "0", x0 - 4, yBot, 8.5f, Ui.mut, Ui.MONO);

        // 横轴基线小刻度 + 时间标签
        Ui.vline(c, x0, yBot, yBot + 3, Ui.cardBorder, 1);
        Ui.vline(c, midX, yBot, yBot + 3, Ui.cardBorder, 1);
        Ui.vline(c, x1, yBot, yBot + 3, Ui.cardBorder, 1);
        Ui.txtL(c, "60秒前", x0, 511.5f, 8.5f, Ui.mut, Ui.SANS);
        Ui.txtC(c, "30秒前", midX, 511.5f, 8.5f, Ui.mut, Ui.SANS);
        Ui.txtR(c, "现在", x1, 511.5f, 8.5f, Ui.mut, Ui.SANS);

        if (waveN <= 0) return;
        float w = x1 - x0, h = yBot - yTop;
        float step = w / 59f;
        float shift = waveShiftOut[0];

        int m = 0;
        for (int i = 0; i < waveN; i++) {
            float v = wave[i];
            if (!(v > 0)) continue;
            wx[m] = x0 + (59 - (waveN - 1 - i)) * step - shift * step;
            wy[m] = yBot - Math.min(1, v / range) * h;
            m++;
        }
        if (m == 0) return;

        int sv = c.save();
        c.clipRect(x0, yTop - 2, x1 + 2, yBot);
        Ui.P.setShader(null);
        Ui.PS.setShader(null);
        int segStart = 0;
        for (int i = 1; i <= m; i++) {
            if (i == m || wx[i] - wx[i - 1] > step * 1.6f) {
                drawWaveSeg(c, segStart, i, yBot);
                segStart = i;
            }
        }
        // 最新值端点圆点
        Ui.P.setColor(Ui.acc);
        Ui.P.setStyle(Paint.Style.FILL);
        c.drawCircle(wx[m - 1], wy[m - 1], 2.4f, Ui.P);
        c.restoreToCount(sv);
    }

    private void drawWaveSeg(Canvas c, int from, int to, float baseY) {
        if (to - from < 1) return;
        float xL = wx[to - 1], yL = wy[to - 1];
        Ui.P.setColor((0x2E << 24) | (Ui.acc & 0xFFFFFF));
        Ui.P.setStyle(Paint.Style.FILL);
        fillPath.reset();
        fillPath.moveTo(wx[from], baseY);
        for (int i = from; i < to; i++) fillPath.lineTo(wx[i], wy[i]);
        fillPath.lineTo(xL, baseY);
        fillPath.close();
        c.drawPath(fillPath, Ui.P);

        if (to - from >= 2) {
            Ui.P.setColor(Ui.acc);
            Ui.P.setStyle(Paint.Style.STROKE);
            Ui.P.setStrokeWidth(1.6f);
            wavePath.reset();
            wavePath.moveTo(wx[from], wy[from]);
            for (int i = from + 1; i < to; i++) wavePath.lineTo(wx[i], wy[i]);
            c.drawPath(wavePath, Ui.P);
        }
        Ui.P.setStyle(Paint.Style.FILL);
    }

    /** 圆角缩略图框：有图就居中裁剪铺满，没图给同色占位图标，绝不贴上一首/上一局的图。 */
    private void artBox(Canvas c, Bitmap bm, boolean isMusic) {
        int sv = c.save();
        Ui.PATH.reset();
        Ui.PATH.addRoundRect(ACT_X, ART_Y, ACT_X + ART_S, ART_Y + ART_S, 9, 9, Path.Direction.CW);
        c.clipPath(Ui.PATH);
        if (bm != null && bm.getWidth() > 0 && bm.getHeight() > 0) {
            float sr = Math.max(ART_S / bm.getWidth(), ART_S / bm.getHeight());
            float dw = bm.getWidth() * sr, dh = bm.getHeight() * sr;
            Ui.R.set(ACT_X + (ART_S - dw) / 2f, ART_Y + (ART_S - dh) / 2f,
                    ACT_X + (ART_S + dw) / 2f, ART_Y + (ART_S + dh) / 2f);
            c.drawBitmap(bm, null, Ui.R, Ui.PBLIT);
        } else {
            Ui.rect(c, ACT_X, ART_Y, ACT_X + ART_S, ART_Y + ART_S, Ui.track);
            if (isMusic) iconNote(c, ACT_X + 36, ART_Y + 34);
            else iconPad(c, ACT_X + 35, ART_Y + 35);
        }
        c.restoreToCount(sv);
        Ui.rrs(c, ACT_X + 0.5f, ART_Y + 0.5f, ACT_X + ART_S - 0.5f, ART_Y + ART_S - 0.5f,
                9, Ui.cardBorder, 1);
    }

    /** 黑胶唱片：深色盘面 + 同心纹 + 内圈随播放旋转的封面标签 + 中心孔。 */
    private void discBox(Canvas c, Bitmap bm, float rot) {
        float cx = ACT_X + ART_S / 2f, cy = ART_Y + ART_S / 2f, R = ART_S / 2f;
        float labelR = R * 0.64f;

        Ui.P.setShader(null);
        Ui.P.setStyle(Paint.Style.FILL);
        Ui.P.setColor(Ui.dark ? 0xFF121715 : 0xFF232826);
        c.drawCircle(cx, cy, R, Ui.P);

        Ui.PS.setShader(null);
        Ui.PS.setColor(0x1AFFFFFF);
        Ui.PS.setStyle(Paint.Style.STROKE);
        Ui.PS.setStrokeWidth(1f);
        for (int i = 0; i < 4; i++) c.drawCircle(cx, cy, R * 0.79f + i * 3.6f, Ui.PS);

        int sv = c.save();
        c.rotate(rot, cx, cy);
        Ui.PATH.reset();
        Ui.PATH.addCircle(cx, cy, labelR, Path.Direction.CW);
        c.clipPath(Ui.PATH);
        if (bm != null && bm.getWidth() > 0 && bm.getHeight() > 0) {
            float side = labelR * 2.12f;
            Ui.R.set(cx - side / 2f, cy - side / 2f, cx + side / 2f, cy + side / 2f);
            c.drawBitmap(bm, null, Ui.R, Ui.PBLIT);
        } else {
            Ui.P.setColor(Ui.acc);
            c.drawCircle(cx, cy, labelR, Ui.P);
        }
        c.restoreToCount(sv);

        Ui.P.setColor(Ui.cardBg);
        c.drawCircle(cx, cy, 4.2f, Ui.P);
        Ui.PS.setColor(Ui.cardBorder);
        Ui.PS.setStrokeWidth(1f);
        c.drawCircle(cx, cy, R - 0.5f, Ui.PS);
    }

    /**
     * 磁盘行距。DK_Y 到数据区底（507）只有 71px，左列核心负载是 4 行 × 20 的节奏；
     * 两卷时按 22+8 只占 52px，两行全挤在上半截、底下空一块，看着就是「挤」。
     * 铬层和实时填充必须用同一套算法，否则轨条和条底错位。
     */
    private static float dkPitch(int n) { return Math.min(40f, 71f / Math.max(1, n)); }

    private static float dkH(int n) {
        float h = Math.min(n <= 2 ? DK_H : 14f, dkPitch(n) - 8f);
        return h < 9f ? 9f : h;
    }

    private void disks(Canvas c, Data d, long now) {
        int n = d.disksN;
        if (n <= 0) return;
        float dh = dkH(n);
        for (int i = 0; i < n; i++) {
            float y = DK_Y + i * dkPitch(n);
            float cy = y + dh / 2f;
            Ui.txtLS(c, d.dMount[i], DK_X, cy, 12.5f, Ui.mut, Ui.SANS_B, 0);
            double p = (!Double.isNaN(d.dUsed[i]) && !Double.isNaN(d.dTotal[i]) && d.dTotal[i] > 0)
                    ? d.dUsed[i] / d.dTotal[i] * 100 : Double.NaN;
            double dv = Double.isNaN(d.dPct[i]) ? p : d.dPct[i];
            if (Double.isNaN(dv)) dv = 0;
            disk[i].set((float) dv, 800, now);
            float railX = DK_X + 29, railW = DK_AREA - 29 - 132;
            int dSlot = dv > 88 ? 3 : (dv > 70 ? 2 : (dv > 50 ? 1 : 0));
            // 轨条颜色随占用连续走绿→黄→橙→红（与其他轨道同一套锚点），宽度仍跟真实用量走
            Ui.railFill(c, railX, cy - 5, railW, 10, disk[i].value(now), dv, SL_DISK + 2 * i, now);
            String used = gbRaw(d.dUsed[i]), tot = gbRaw(d.dTotal[i]);
            String pv = Math.round(dv) + "%";
            int ts = SL_DISK_TXT + 2 * Math.min(i, 3);
            int nc = Ui.colTween(ts, Ui.lv()[dSlot][0], now, DUR_CORE);   // .dk .n：LV[lv][0]，color .4s
            Ui.colTween(ts + 1, Ui.lv()[dSlot][1], now, DUR_CORE);        // 同档另一端，保持成对语义
            float pw = Ui.width(pv, 12, Ui.SANS_B, 0);
            float tw = Ui.width("/" + tot + "G ", 12, Ui.SANS_B, 0);
            float uw = Ui.width(used, 12, Ui.SANS_B, 0);
            float rx = DK_X + DK_AREA;
            Ui.txtLS(c, used, rx - pw - tw - uw, cy, 12, nc, Ui.SANS_B, 0);
            Ui.txtLS(c, "/" + tot + "G ", rx - pw - tw, cy, 12, Ui.dkTot, Ui.SANS_B, 0);   // .dk .n .tot
            Ui.txtLS(c, pv, rx - pw, cy, 12, nc, Ui.SANS_B, 0);
        }
    }

    // ══ 小图标 ═════════════════════════════════════════
    private void iconMem(Canvas c, float x, float y) {
        Ui.PS.setShader(null);
        Ui.PS.setColor(Ui.mut);
        Ui.PS.setStyle(Paint.Style.STROKE);
        Ui.PS.setStrokeWidth(1.1f);
        Ui.R.set(x + 0.5f, y + 3, x + 10.5f, y + 11);
        c.drawRoundRect(Ui.R, 1.4f, 1.4f, Ui.PS);
        for (int i = 0; i < 4; i++) {
            float lx = x + 2.6f + i * 2.2f;
            c.drawLine(lx, y + 11, lx, y + 14, Ui.PS);
        }
    }

    private void iconNet(Canvas c, float x, float y) {
        Ui.PATH.reset();
        Ui.PATH.moveTo(x, y + 6);
        Ui.PATH.lineTo(x + 4, y + 10);
        Ui.PATH.lineTo(x + 7, y + 7.5f);
        Ui.PATH.lineTo(x + 11, y + 12);
        Ui.PS.setShader(null);
        Ui.PS.setColor(Ui.mut);
        Ui.PS.setStyle(Paint.Style.STROKE);
        Ui.PS.setStrokeWidth(1.1f);
        c.drawPath(Ui.PATH, Ui.PS);
        Ui.PATH.reset();
        Ui.PATH.moveTo(x + 8.5f, y + 12);
        Ui.PATH.lineTo(x + 11, y + 12);
        Ui.PATH.lineTo(x + 11, y + 9.5f);
        c.drawPath(Ui.PATH, Ui.PS);
    }

    /** 卡片标题左侧的小音符图标（替代原「核心负载」四格图标）。 */
    private void iconNote(Canvas c, float x, float y) {
        Ui.PS.setShader(null);
        Ui.PS.setColor(Ui.mut);
        Ui.PS.setStyle(Paint.Style.STROKE);
        Ui.PS.setStrokeWidth(1.1f);
        Ui.PS.setStrokeCap(Paint.Cap.ROUND);
        c.drawLine(x + 9, y + 1.5f, x + 9, y + 10.5f, Ui.PS);
        c.drawLine(x + 3, y + 10.5f, x + 9, y + 9, Ui.PS);
        Ui.P.setShader(null);
        Ui.P.setColor(Ui.mut);
        Ui.P.setStyle(Paint.Style.FILL);
        c.drawCircle(x + 2.3f, y + 11, 2.2f, Ui.P);
        c.drawCircle(x + 8.3f, y + 9.5f, 2.2f, Ui.P);
        Ui.PS.setStrokeCap(Paint.Cap.BUTT);
    }

    /** 游戏海报未就位时的手柄占位图标（纯绘制，不依赖字体特殊符号）。 */
    private void iconPad(Canvas c, float x, float y) {
        Ui.PS.setShader(null);
        Ui.PS.setColor(Ui.mut);
        Ui.PS.setStyle(Paint.Style.STROKE);
        Ui.PS.setStrokeWidth(1.2f);
        Ui.R.set(x, y + 2, x + 14, y + 10);
        c.drawRoundRect(Ui.R, 4, 4, Ui.PS);
        c.drawLine(x + 3, y + 6, x + 6, y + 6, Ui.PS);
        c.drawLine(x + 4.5f, y + 4.5f, x + 4.5f, y + 7.5f, Ui.PS);
        Ui.P.setShader(null);
        Ui.P.setColor(Ui.mut);
        c.drawCircle(x + 10.2f, y + 5.3f, 0.9f, Ui.P);
        c.drawCircle(x + 12f, y + 7f, 0.9f, Ui.P);
    }

    private void iconDisk(Canvas c, float x, float y) {
        Ui.PS.setShader(null);
        Ui.PS.setColor(Ui.mut);
        Ui.PS.setStyle(Paint.Style.STROKE);
        Ui.PS.setStrokeWidth(1.1f);
        Ui.R.set(x, y + 3.5f, x + 11, y + 11.5f);
        c.drawRoundRect(Ui.R, 1.8f, 1.8f, Ui.PS);
        c.drawLine(x, y + 8, x + 11, y + 8, Ui.PS);
        Ui.P.setShader(null);
        Ui.P.setColor(Ui.mut);
        c.drawCircle(x + 2.6f, y + 5.8f, 0.9f, Ui.P);
    }

    // ══ 格式化 ═════════════════════════════════════════
    static String p2(int v) { return (v < 10 ? "0" : "") + v; }

    // String.format 每次都要 new 一个 Formatter（解析格式串，约 10 个临时对象 + 正则），
    // 面板满帧时每秒要调上千次 —— 实测一次 Explicit GC 清掉 65 万个对象 / 20MB，
    // 帧间隔里的 185~203ms 尖刺就是它造成的。这里手写定点格式化，只留 1 次 String 分配。
    private static final StringBuilder SB = new StringBuilder(24);
    private static final long[] POW10 = {1L, 10L, 100L, 1000L};

    static String fixed(double v, int digits) {
        if (Double.isNaN(v)) return "NaN";
        if (v > 1e15 || v < -1e15) return String.valueOf((long) v);
        long scale = POW10[digits];
        long r = Math.round(Math.abs(v) * scale);
        boolean neg = v < 0 || (v == 0 && Math.copySign(1, v) < 0);
        SB.setLength(0);
        if (neg) SB.append('-');
        SB.append(r / scale).append('.');
        long fp = r % scale;
        for (int i = digits - 1; i >= 0; i--) SB.append((char) ('0' + (fp / POW10[i]) % 10));
        return SB.toString();
    }

    static String f1(double v) { return fixed(v, 1); }
    static String f2(double v) { return fixed(v, 2); }
    static String f3(double v) { return fixed(v, 3); }
    static String trim1(double v) { return fixed(v, 1); }

    /** 与前端一致：整数值不带小数（445.5 / 464.7 / 15.9 / 16）。 */
    static String trim(double v) {
        if (Math.abs(v - Math.rint(v)) < 0.05) return String.valueOf(Math.round(v));
        return fixed(v, 1);
    }

    /** 容量原始值直出：不四舍五入到整数，整数补 ".0"，小数截到 1 位（协议里 15.9 就是 15.9）。 */
    public static String gbRaw(double v) {
        if (Double.isNaN(v)) return "--";
        String s = String.valueOf(v);
        int d = s.indexOf('.');
        if (d < 0) return s + ".0";
        return s.length() - d - 1 == 1 ? s : s.substring(0, d + 2);
    }

    static String fmtUp(long s) {
        if (s <= 0) return "运行 —";
        if (s < 3600) return "运行 " + (s / 60) + " 分钟";
        if (s < 86400) return "运行 " + (s / 3600) + " 时 " + (s % 3600 / 60) + " 分";
        return "运行 " + (s / 86400) + " 天";
    }
}
