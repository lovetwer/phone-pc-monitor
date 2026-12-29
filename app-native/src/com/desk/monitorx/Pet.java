package com.desk.monitorx;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Random;

/**
 * 副屏宠物小剧场（右下角整块区域，纯展示为主，不需要在副屏上点按钮操作）。
 *
 * 互动全部由电脑端事件驱动，副屏不需要手动操作：
 *  - 电脑来消息（系统 Toast / 托盘发话 / /api/notify）：宠物自动叼信封蹦出来展示摘要，
 *    约 4 秒后自己拆开并给出专属回应，多条来信自动一封接一封排队播完，全程无需手点；
 *  - 电脑放歌 / 切歌：自动跳一段舞（danceA / danceB / play 轮换）；
 *  - 电脑温度越线（CPU ≥ 80°C / GPU ≥ 82°C）：惊跳报警（alarm）并冒汗扇扇子；
 *  - 电脑端仍可遥控（托盘「副屏宠物互动」菜单 / POST /api/pet）：陪玩毛线球、摸头、
 *    降温扇风、切换三种形象（小团子 / 奶团猫 / 小机友），这些互动同样只加心情/亲密/经验；
 *  - 成长只靠电脑事件自动累积：放歌、来信、报警、互动都会自动涨经验、心情、亲密度，
 *    升级后体型长大、撒花庆祝。没有投喂/饥饿机制，数值不随时间衰减。
 *
 * 绘制全部使用自带 Paint（fP / sP），绝不污染 Ui.P / Ui.PS 的共享状态。
 */
public final class Pet {
    // 右下宠物剧场区域（960×540 逻辑坐标；左卡歌词右界 475，底栏卡片 y=395..526）
    public static final float PL = 494, PR = 934, PT = 404, PB = 521;
    private static final float STAGE_CX = 598f, GROUND_Y = 505f, RUG_CY = 508f;
    private static final float BL_L = 704, BL_T = 429, BL_R = 934, BL_B = 518;   // 右侧大气泡卡（纯展示）

    public static final String[] PET_NAMES = {"小团子", "奶团猫", "小机友"};
    /** 成长阶段：按等级长大，体型随之变大，卡面显示当前阶段。 */
    public static final String[] STAGES = {"幼崽期", "成长期", "活力期", "闪耀期"};
    public static final String[] BOND_TITLES = {"初识", "熟悉", "亲密", "挚友"};

    private SharedPreferences sp;
    private final PetSheet sheet = new PetSheet();
    public int type = 0, level = 1, xp = 0;
    // 3D 渲染桥：draw() 每帧填好当前动作与倾角，MainActivity 喂给 Pet3D.View
    public boolean use3DActive = false;
    public String act3D = "idle";
    public float tilt3D = 0f;
    public float grow3D = 1f;
    // ── 养成数值（0..100）──
    public float mood = 85f;          // 心情：只由电脑事件驱动上升，不再随时间衰减
    public float satiety = 100f;      // 已移除投喂/饥饿机制，固定满值（兼容旧存档字段）
    public float bond = 0f;           // 亲密度：电脑事件累积，不随时间衰减
    private long lastTick = 0, lastSaveAt = 0;
    private String lastAct = "";      // 最近一次互动（名称）
    private long lastActAt = 0;       // 最近一次互动时间戳
    private long cardUntil = 0, growPopUntil = 0;
    private boolean lvUp = false, stageUp = false;

    // ── 动作 / 互动时间戳 ──
    private long lastPatAt = 0, lastXpPatAt = 0, happyUntil = 0;
    private long feedAt = 0, playUntil = 0, coolUntil = 0, switchAt = 0, levelUpUntil = 0;
    private long mailPopAt = 0, readingUntil = 0, wakeUntil = 0;
    private long overrideUntil = 0, nextActiveAt = 0;
    private String overrideTitle = "", overrideText = "";

    // ── 电脑事件驱动动作（放歌/切歌/温度报警/来消息），不做定时主动表演 ──
    private long eventActUntil = 0;
    private String eventAct = "";
    private String lastMusicTitle = "", lastMusicArtist = "";
    private boolean musicInited = false;
    private boolean wasMusicPlaying = false, wasMusicHold = false, wasHot = false;
    private int danceIdx = 0;

    // ── 来信队列（最多 6 封待播 + 1 封正在播）与自动拆信状态机 ──
    private static final class Mail { String app, title, body, kind; }
    private final ArrayList<Mail> mails = new ArrayList<>();
    private Mail curMail = null;
    private int mailStage = 0;            // 0 无 / 1 叼信封展示摘要（倒计时自动拆） / 2 拆开后的专属回应
    private long mailStageUntil = 0, mailOpenFxAt = 0;
    private String curReact = "";
    private long lastSeenNotifyAt = 0, lastSeenPetCmdAt = 0, lastNudgeAt = 0;

    // ── 特效粒子（爱心 / 星星 / 汗滴 / 音符 / 变身云圈）──
    private static final class Fx { int kind; float x, y, vx, vy, sz; long born, life; int col; }
    private final ArrayList<Fx> fx = new ArrayList<>();
    private final Random rng = new Random();

    // 自带画笔：fill / stroke
    private final Paint fP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF tmpR = new RectF();
    private final Path tmpPath = new Path();

    // 低温空闲计时（电脑轻载且用户没摸宠物超过 5 分钟 → 打瞌睡）
    private long idleSince = System.currentTimeMillis();
    private int lastIdleSig = 0;

    public void init(Context ctx) {
        if (sp != null) return;
        sp = ctx.getApplicationContext().getSharedPreferences("monitorx_pet", Context.MODE_PRIVATE);
        sheet.init(ctx);
        if (Cfg.get().pet3d) Pet3D.prewarmAsync(ctx);   // 默认 2D：没开 3D 就不解析 GLB，省内存/首帧
        type = clamp(sp.getInt("type", 0), 0, 2);
        level = Math.max(1, sp.getInt("lv", 1));
        xp = Math.max(0, sp.getInt("xp", 0));
        mood = clampF(sp.getFloat("mood", 85f), 0f, 100f);
        satiety = 100f;   // 不再读旧存档的饱食值，避免历史低值残留影响文案
        bond = clampF(sp.getFloat("bond", 0f), 0f, 100f);
        lastTick = sp.getLong("tick", 0L);
        if (lastTick <= 0L || lastTick > System.currentTimeMillis()) lastTick = System.currentTimeMillis();
        lastAct = sp.getString("lastAct", "");
        lastActAt = sp.getLong("lastActAt", 0L);
    }

    private void save() {
        if (sp == null) return;
        lastSaveAt = System.currentTimeMillis();
        sp.edit().putInt("type", type).putInt("lv", level).putInt("xp", xp)
                .putFloat("mood", mood).putFloat("sat", satiety).putFloat("bond", bond)
                .putLong("tick", lastTick).putString("lastAct", lastAct).putLong("lastActAt", lastActAt).apply();
    }

    private int xpNeed() { return 50 + level * 30; }

    public static int stageOf(int lv) { return lv >= 8 ? 3 : lv >= 5 ? 2 : lv >= 3 ? 1 : 0; }

    public static int bondTier(float b) { return b >= 80f ? 3 : b >= 50f ? 2 : b >= 25f ? 1 : 0; }

    /** 体型随等级长大：Lv.1 为 1.0，每升一级 +4.5%，到 Lv.9 封顶 1.36 倍。 */
    public float growScale() { return 1f + 0.045f * Math.min(level - 1, 8); }

    /** 当前实际体型（含升级瞬间的弹一下）。 */
    public float growNow(long now) {
        float g = growScale();
        if (growPopUntil > now) {
            float p = 1f - (growPopUntil - now) / 1100f;
            g *= 1f + 0.34f * (float) Math.sin(Math.PI * clampF(p, 0f, 1f));
        }
        return g;
    }

    /** 纯电脑事件经验：不因饱食/心情打折，给多少算多少。 */
    private int xpGain(int base) { return Math.max(1, base); }

    private boolean gainXp(int base) {
        lvUp = false;
        stageUp = false;
        xp += xpGain(base);
        int oldStage = stageOf(level);
        while (xp >= xpNeed()) { xp -= xpNeed(); level++; lvUp = true; }
        if (lvUp) {
            long now = System.currentTimeMillis();
            stageUp = stageOf(level) > oldStage;
            levelUpUntil = now + 3200;
            growPopUntil = now + 1100;
            bond = clampF(bond + 4f, 0f, 100f);
            mood = clampF(mood + 5f, 0f, 100f);
            spawnBurst(12, 2);
            if (stageUp) spawnBurst(8, 0);
        }
        save();
        return lvUp;
    }

    /** 互动台词：本次互动若升级，升级/长大播报优先顶掉普通台词。 */
    private void sayAfterGain(String normalTitle, String normalText, long ms) {
        if (lvUp) {
            String stage = stageUp ? " · 长大啦！" + STAGES[stageOf(level)] : "";
            say("升级啦！Lv." + level + stage,
                    "我又长大了一点，越来越能干的" + PET_NAMES[type] + "～谢谢主人照顾！", 4600);
        } else {
            say(normalTitle, normalText, ms);
        }
    }

    private static int clamp(int v, int lo, int hi) { return v < lo ? lo : (v > hi ? hi : v); }
    private static float clampF(float v, float lo, float hi) { return v < lo ? lo : (v > hi ? hi : v); }

    /** 是否有持续动画要画（驱动 Panel 每帧重绘；省电档平时跳帧、互动时才连画）。 */
    public boolean busy(long now) {
        if (!Cfg.get().oldMode) return true;
        return now < nextActiveAt || curMail != null || !mails.isEmpty() || fx.size() > 0
                || now < cardUntil || growPopUntil > now;
    }

    // ══ 养成数值：不再随时间衰减，全靠电脑事件自动增长 ══

    private void markAct(String name) {
        lastAct = name;
        lastActAt = System.currentTimeMillis();
    }

    private void tickStats(long now) {
        lastTick = now;
        if (now - lastSaveAt > 60_000L) { lastSaveAt = now; save(); }
    }

    // ══ 电脑状态判定 ══
    private boolean isHot(Data d) {
        return (d.hasCpuTemp && d.cpuTemp >= 80) || (d.gpuTemp >= 0 && d.gpuTemp >= 82);
    }

    private boolean isBusy(Data d) {
        return d.cpu >= 92 || (!Double.isNaN(d.gpuLoad) && d.gpuLoad >= 92);
    }

    private String lowDiskName(Data d) {
        for (int i = 0; i < d.disksN; i++) {
            if (d.dTotal[i] > 0 && d.dTotal[i] - d.dUsed[i] < 10)
                return (d.dMount[i] == null ? "?" : d.dMount[i]).replace(":", "") + " 盘";
        }
        return null;
    }

    private int modeOf(Data d, long now) {
        // 6 叼信兴奋 / 5 拆信开心 / 3 过热 / 2 忙碌 / 1 睡觉 / 0 日常
        if (curMail != null && mailStage == 1) return 6;
        if (now < happyUntil || now < readingUntil) return 5;
        if (isHot(d) && now >= coolUntil) return 3;
        if (isBusy(d)) return 2;
        Calendar cal = Calendar.getInstance();
        int hr = cal.get(Calendar.HOUR_OF_DAY);
        boolean night = hr >= 0 && hr < 6;
        boolean pcIdle = d.cpu < 12 && (!Double.isNaN(d.gpuLoad) ? d.gpuLoad < 15 : true) && !d.mPlaying;
        if (now >= wakeUntil && (night || (pcIdle && now - idleSince > 5 * 60 * 1000))) return 1;
        return 0;
    }

    /** 按当前状态选精灵图动作；素材自带呼吸/蹦跳/道具，不再叠加矢量动画。 */
    private String sheetAction(Data d, long now, int mode) {
        if (now - feedAt < 2000) return "feed";
        // 3D 就绪时用专门的扑玩/舞动 clip；2D 精灵表没有 play，仍回退 jump
        if (now < playUntil) return (Cfg.get().pet3d && Pet3D.isLoaded(type)) ? "play" : "jump";
        if (now < levelUpUntil || now - switchAt < 1600) return "jump";
        if (now - mailOpenFxAt < 2400) return "open";
        if (now - lastPatAt < 2000) return "pat";
        if (mode == 6) return "mail";
        if (mode == 5) return now < readingUntil ? "open" : "idle";
        if (mode == 3) return "hot";
        if (mode == 2) return "jump";
        if (mode == 1) return "sleep";
        if (now < coolUntil) return "wave";
        if (now < eventActUntil) return eventAct;
        return "idle";
    }

    /** 电脑事件驱动：放歌/切歌跳一段舞，温度越线惊跳报警；顺带自动涨经验/心情 */
    private void tickPcEvents(Data d, long now) {
        boolean musicPlaying = d.mHas && d.mPlaying;
        boolean musicHold = d.mHold;
        boolean hot = isHot(d);
        String mtitle = d.mTitle == null ? "" : d.mTitle;
        String martist = d.mArtist == null ? "" : d.mArtist;
        if (!musicInited) {
            musicInited = true;
            lastMusicTitle = mtitle; lastMusicArtist = martist;
            wasMusicPlaying = musicPlaying; wasMusicHold = musicHold; wasHot = hot;
            return;
        }
        // 切歌只认「歌名 + 歌手」：服务端 music.idx 是歌词行号、lrev 是歌词版本号，
        // 播放中每换一行歌词都会变，拿它们当信号会导致每行歌词都跳一次舞、涨一次经验。
        boolean trackChanged = d.mHas && (!mtitle.equals(lastMusicTitle) || !martist.equals(lastMusicArtist));
        // 真正开始播放（暂停→播放）；切歌/缓冲时服务端会先下发 hold 冻结帧（playing=false, hold=true），
        // 这种假暂停恢复后不算重新播放，避免会话抖动反复触发跳舞。
        boolean started = musicPlaying && !wasMusicPlaying && !wasMusicHold && !musicHold;
        if (musicPlaying && (trackChanged || started)) {
            String[] dances = {"danceA", "danceB", "play"};
            eventAct = dances[danceIdx++ % dances.length];
            eventActUntil = now + 3000;
            mood = clampF(mood + 2, 0, 100);
            bond = clampF(bond + 1, 0, 100);
            gainXp(2);
        }
        if (hot && !wasHot) {
            eventAct = "alarm";
            eventActUntil = now + 3500;
            bond = clampF(bond + 1, 0, 100);
            gainXp(2);
        }
        lastMusicTitle = mtitle; lastMusicArtist = martist;
        wasMusicPlaying = musicPlaying; wasMusicHold = musicHold; wasHot = hot;
    }

    // ══ 互动动作（由电脑端指令或来信触发，副屏无需手动点按）══
    private void say(String title, String text, long ms) {
        overrideTitle = title;
        overrideText = text;
        long now = System.currentTimeMillis();
        overrideUntil = now + ms;
        nextActiveAt = now + ms;
        // 若正在播信，互动台词展示期间顺延当前信件阶段，回来接着播不丢字
        if (curMail != null) mailStageUntil = Math.min(mailStageUntil + ms, now + ms + 9000);
    }

    private void doPat(long now) {
        idleSince = now;
        wakeUntil = now + 12000;
        lastPatAt = now;
        happyUntil = now + 2200;
        markAct("摸头");
        mood = clampF(mood + 7, 0, 100);
        bond = clampF(bond + 2, 0, 100);
        spawnBurst(6, 0);
        gainXp(3);
        String[] pats = {"嘿嘿，被摸头好舒服呀～", "谢谢主人的摸摸！今天也要加油哦～", "蹭蹭你～我在副屏陪着你呢！"};
        sayAfterGain("电脑端摸头", pats[(int) ((now / 1000) % pats.length)], 3400);
    }

    public void feed(Data d) {
        long now = System.currentTimeMillis();
        idleSince = now;
        wakeUntil = now + 12000;
        feedAt = now;
        happyUntil = now + 2600;
        markAct("投喂小鱼干");
        mood = clampF(mood + 5, 0, 100);
        bond = clampF(bond + 2, 0, 100);
        spawnBurst(5, 0);
        gainXp(6);
        String[] lines = {"嗷呜嗷呜…小鱼干太香啦！谢谢主人～", "吧唧吧唧～电脑那边投喂的鱼干也好吃！", "吃得好满足，浑身都是精神气！"};
        sayAfterGain("收到投喂的小鱼干", lines[(int) ((now / 1000) % lines.length)], 3800);
    }

    public void cool(Data d) {
        long now = System.currentTimeMillis();
        idleSince = now;
        coolUntil = now + 10000;
        wakeUntil = now + 12000;
        happyUntil = now + 3500;
        markAct("降温扇风");
        mood = clampF(mood + 5, 0, 100);
        bond = clampF(bond + 1, 0, 100);
        spawnBurst(8, 0);
        gainXp(4);
        sayAfterGain("清凉降温中", "哇～凉凉的风吹过来啦！你也别太热着哦～", 5600);
    }

    private void doPlay(long now) {
        wakeUntil = now + 12000;
        playUntil = now + 7000;
        happyUntil = now + 3200;
        markAct("陪玩毛线球");
        mood = clampF(mood + 10, 0, 100);
        bond = clampF(bond + 4, 0, 100);
        spawnBurst(6, 2);
        gainXp(5);
        sayAfterGain("电脑端陪玩中", "毛线球滚过来啦！接住喽～好开心！", 3800);
    }

    public void switchPet() { switchTo((type + 1) % 3); }

    /** 设置页里换了宠物伙伴（写 monitorx_pet.type）后，回面板时同步并走变身动画。 */
    public void syncTypeFromPrefs() {
        if (sp == null) return;
        int t = clamp(sp.getInt("type", type), 0, 2);
        if (t != type) selectPet(t);
    }

    public void selectPet(int idx) {
        if (idx < 0 || idx > 2) return;
        if (idx == type) { happyUntil = System.currentTimeMillis() + 1800; return; }
        switchTo(idx);
    }

    private void switchTo(int target) {
        long now = System.currentTimeMillis();
        type = clamp(target, 0, 2);
        switchAt = now;
        happyUntil = now + 2600;
        for (int i = 0; i < 10; i++) {
            Fx f = new Fx();
            f.kind = 4; f.x = STAGE_CX + (rng.nextFloat() - 0.5f) * 50;
            f.y = 470 + (rng.nextFloat() - 0.5f) * 40;
            f.vx = (rng.nextFloat() - 0.5f) * 0.06f; f.vy = -0.03f - rng.nextFloat() * 0.03f;
            f.sz = 6 + rng.nextFloat() * 7; f.born = now; f.life = 750;
            fx.add(f);
        }
        String[] intro = {"软软的身子变好啦～我是小团子，请多关照！", "喵～换我奶团猫上场！项圈上的小铃铛好听吗？", "哔啵！小机友变形完成，随时陪主人监视电脑！"};
        say("换伙伴 · " + PET_NAMES[type], intro[type], 4400);
        save();
    }

    // ── 来信自动演出与电脑端指令 ──
    private void onNotify(Data d, long now) {
        if (d.notifyEventAt == 0 || d.notifyEventAt == lastSeenNotifyAt) return;
        lastSeenNotifyAt = d.notifyEventAt;
        if (now - d.notifyEventAt > 20000) return;   // 太旧的事件不补弹
        Mail m = new Mail();
        m.app = d.notifyApp == null || d.notifyApp.length() == 0 ? "电脑" : d.notifyApp;
        m.title = d.notifyTitle == null ? "" : d.notifyTitle;
        m.body = d.notifyBody == null ? "" : d.notifyBody;
        m.kind = d.notifyKind == null ? "" : d.notifyKind;
        if (mails.size() >= 6) mails.remove(0);
        mails.add(m);
        wakeUntil = now + 15000;
        nextActiveAt = now + 5000;
        boolean alarmMsg = "alarm".equals(m.kind) || "warn".equals(m.kind)
                || containsAny(m.title + " " + m.body, "报警", "告警", "温度过高", "过热", "警告");
        eventAct = alarmMsg ? "alarm" : "notify";
        eventActUntil = now + (alarmMsg ? 3000 : 2400);
        gainXp(2);
    }

    private void onPetCmd(Data d, long now) {
        if (d.petCmdEventAt == 0 || d.petCmdEventAt == lastSeenPetCmdAt) return;
        lastSeenPetCmdAt = d.petCmdEventAt;
        if (now - d.petCmdEventAt > 20000) return;
        String a = d.petCmdAction == null ? "" : d.petCmdAction;
        String arg = d.petCmdArg == null ? "" : d.petCmdArg;
        switch (a) {
            case "feed": feed(d); break;
            case "play": doPlay(now); break;
            case "pat": doPat(now); break;
            case "cool": cool(d); break;
            case "switch": switchPet(); break;
            case "select":
                try { selectPet(Integer.parseInt(arg.trim())); } catch (Exception ignored) { }
                break;
            default: break;
        }
    }

    /** 自动拆信状态机：来信先叼信封展示摘要 ~4.3s，再自动拆开回应 6~8s，队列里有多封则接连播完。 */
    private void tickMail(long now) {
        if (curMail == null) {
            if (mails.isEmpty()) { mailStage = 0; return; }
            curMail = mails.remove(0);
            mailStage = 1;
            mailStageUntil = now + 4300;
            mailPopAt = now;
            wakeUntil = now + 20000;
            nextActiveAt = now + 12000;
            spawnBurst(4, 1);
        }
        if (now < mailStageUntil) return;
        if (mailStage == 1) {
            mailStage = 2;
            mailOpenFxAt = now;
            readingUntil = now + 5000;
            happyUntil = now + 3600;
            markAct("拆信回应");
            mood = clampF(mood + 3, 0, 100);
            bond = clampF(bond + 1, 0, 100);
            spawnBurst(8, 0);
            curReact = buildReact(curMail);
            if (curReact.startsWith("好耶")) spawnBurst(8, 2);
            gainXp(6);
            mailStageUntil = now + (mails.isEmpty() ? 8500 : 6200);
        } else {
            curMail = null;
            mailStage = 0;
            mailStageUntil = 0;
            curReact = "";
        }
    }

    private String buildReact(Mail m) {
        String all = (m.title + " " + m.body);
        if ("user".equals(m.kind)) {
            if (containsAny(all, "辛苦", "累", "加班", "熬夜")) {
                return "主人辛苦啦！我给你捏捏肩，别太累着自己哦～";
            } else if (containsAny(all, "早", "早安")) {
                return "早安呀主人！新的一天一起元气满满！";
            } else if (containsAny(all, "晚安", "睡了")) {
                return "晚安好梦～今晚我帮你守着电脑，乖乖睡觉吧。";
            } else if (containsAny(all, "饿", "吃饭", "点外卖", "吃")) {
                return "说到吃我也馋啦！主人快去吃好吃的，别饿着肚子～";
            } else if (containsAny(all, "哈哈", "笑", "开心", "过了", "成了", "好耶")) {
                return "好耶！看到你有好事发生，我也跟着开心得转圈圈～";
            } else {
                return "收到主人的话啦：「" + shorten(mailDigest(m), 16) + "」我记在心里啦！";
            }
        }
        if (containsAny(m.app, "微信", "WeChat", "QQ", "钉钉")) {
            return "有人找你聊天哦！是「" + shorten(m.app, 6) + "」，快去电脑上看看吧～";
        } else if (containsAny(m.app, "Edge", "Chrome", "浏览器", "Firefox")) {
            return "浏览器弹出消息啦，看看是不是网页提醒，别被分心哦。";
        } else if (containsAny(all, "更新", "完成", "成功")) {
            return "电脑上「" + shorten(m.app, 6) + "」有好消息，任务完成得很棒嘛！";
        } else {
            return "是「" + shorten(m.app, 8) + "」发来的消息，我已经叼过来念给你听啦！";
        }
    }

    /** 消息摘要：标题与来源重名（如「主人留言」）时只取正文，避免重复啰嗦。 */
    private static String mailDigest(Mail m) {
        String t = m.title == null ? "" : m.title.trim();
        String b = m.body == null ? "" : m.body.trim();
        if (t.equals(m.app)) t = "";
        if (t.length() == 0) return b;
        if (b.length() == 0) return t;
        if (b.startsWith(t)) return b;
        return t + "：" + b;
    }

    private static boolean containsAny(String s, String... keys) {
        if (s == null) return false;
        for (String k : keys) if (s.contains(k)) return true;
        return false;
    }

    private static String shorten(String s, int maxChars) {
        if (s == null) return "";
        return s.length() <= maxChars ? s : s.substring(0, maxChars) + "…";
    }

    // ── 气泡内容计算（纯展示，不含「点哪里」的操作引导）──
    private void pickBubble(Data d, long now, String[] outT, String[] outB) {
        if (now < overrideUntil) { outT[0] = overrideTitle; outB[0] = overrideText; return; }
        if (curMail != null) {
            if (mailStage == 1) {
                outT[0] = "新消息 · " + shorten(curMail.app, 6);
                outB[0] = mailDigest(curMail);
            } else {
                outT[0] = "回应 · 来自" + shorten(curMail.app, 6);
                outB[0] = curReact;
            }
            return;
        }
        if (isHot(d) && now >= coolUntil) {
            int t = (int) Math.round(d.hasCpuTemp ? d.cpuTemp : d.gpuTemp);
            outT[0] = "高温预警";
            outB[0] = "好烫！电脑温度 " + t + "°C 啦，我扇扇子帮它散散热～";
            return;
        }
        String ld = lowDiskName(d);
        if (ld != null) {
            outT[0] = "磁盘快满提醒";
            outB[0] = ld + "快撑满啦！肚子好涨，记得清理一点空间哦～";
            return;
        }
        if (now < playUntil) { outT[0] = "玩耍中"; outB[0] = "毛线球滚来滚去～接住啦！"; return; }

        int mode = modeOf(d, now);
        if (mode == 1) { outT[0] = "打瞌睡中"; outB[0] = "呼…呼…Zzz 电脑轻载休息中，我也眯一会儿。"; return; }
        if (mode == 2) { outT[0] = "电脑很忙"; outB[0] = "CPU/GPU 负载拉满啦，主人是在剪视频还是打游戏呀？"; return; }
        if (d.mHas && d.mPlaying) {
            outT[0] = "一起听歌";
            outB[0] = "正在听《" + shorten(d.mTitle, 12) + "》，节奏真不错，跟着摇摆～";
            return;
        }

        // 平时每隔 10 秒换一句自然台词（纯陪伴，不催促操作）
        String[][] idle = {
                {"日常陪伴", "电脑状态稳稳的，我在这儿帮主人盯着呢。"},
                {"撒娇", "副屏亮着暖暖的，就这样陪着主人办公～"},
                {"来信剧场", "电脑上收到消息时，我会叼过来自己拆开念给你听。"},
                {"远程遥控", "想换只伙伴或喂我吃点心，在电脑右下角托盘里点我就行～"},
        };
        int idx = (int) ((now / 10000) % idle.length);
        outT[0] = idle[idx][0]; outB[0] = idle[idx][1];
    }

    // ── 粒子生成 ──
    private void spawnBurst(int n, int kind) {
        long now = System.currentTimeMillis();
        for (int i = 0; i < n; i++) {
            Fx f = new Fx();
            f.kind = kind;
            f.x = STAGE_CX + (rng.nextFloat() - 0.5f) * 56;
            f.y = 446 + (rng.nextFloat() - 0.5f) * 16;
            f.vx = (rng.nextFloat() - 0.5f) * 0.05f;
            f.vy = -0.035f - rng.nextFloat() * 0.045f;
            f.sz = kind == 2 ? 5f + rng.nextFloat() * 3f : 4.5f + rng.nextFloat() * 3f;
            f.born = now; f.life = 1400 + rng.nextInt(700);
            f.col = kind == 1 ? 0xFFF0A85A : (kind == 2 ? 0xFF45B47F : 0xFFF27D98);
            fx.add(f);
        }
    }

    // ══ 主绘制入口 ══
    public void draw(Canvas c, Data d, long now) {
        tickPcEvents(d, now);
        onNotify(d, now);
        onPetCmd(d, now);
        tickMail(now);
        tickStats(now);

        // ── 顶栏（y=419 与左卡「音乐/游戏」对齐）──
        Ui.txtLS(c, PET_NAMES[type], PL + 8, 419, 12.5f, Ui.mut, Ui.SANS_B, 0.5f);
        float nw = Ui.width(PET_NAMES[type], 12.5f, Ui.SANS_B, 0.5f);
        // Lv 小胶囊（不再画等级后的经验条）
        String lvTxt = "Lv." + level;
        float lvw = Ui.width(lvTxt, 10.5f, Ui.SANS_B, 0) + 10;
        float lx = PL + 8 + nw + 7;
        Ui.rr(c, lx, 411, lx + lvw, 427, 8, Ui.dark ? 0xFF1F3A2C : 0xFFE4F4EB);
        Ui.txtLS(c, lvTxt, lx + lvw / 2f - Ui.width(lvTxt, 10.5f, Ui.SANS_B, 0) / 2f, 419, 10.5f, Ui.acc, Ui.SANS_B, 0);

        // 顶栏右侧：亲密 / 心情 两条迷你数值条（已无饱食/饥饿机制）
        float stx = PR - 2;
        stx = miniStat(c, stx, 419, "亲密", bond, 0xFFF27D98);
        stx -= 8;
        miniStat(c, stx, 419, "心情", mood, Ui.acc);

        boolean cardOpen = now < cardUntil;

        // ── 左侧地毯（椭圆软垫 + 内圈缝线）──
        fP.setStyle(Paint.Style.FILL); fP.setShader(null);
        fP.setColor(Ui.dark ? 0xFF232E28 : 0xFFEEF7F1);
        c.drawOval(STAGE_CX - 76, RUG_CY - 11, STAGE_CX + 76, RUG_CY + 10, fP);
        sP.setStyle(Paint.Style.STROKE); sP.setStrokeWidth(1.2f);
        sP.setColor(Ui.dark ? 0xFF33483D : 0xFFC9E7D5);
        sP.setPathEffect(new android.graphics.DashPathEffect(new float[]{4, 3}, 0));
        c.drawOval(STAGE_CX - 66, RUG_CY - 8, STAGE_CX + 66, RUG_CY + 7, sP);
        sP.setPathEffect(null);

        // ── 宠物动画参数 ──
        int mode = modeOf(d, now);
        double t = now / 1000.0;
        float jy = 0f;          // 跳跃位移（负值向上）
        float tilt = 0f;        // 歪头/摇摆角（度）
        float sx = 1f, sy = 1f;

        // 呼吸
        float br = (float) Math.sin(t * 2.5);
        sx += 0.022f * br; sy -= 0.022f * br;

        // 自然小跳 / 兴奋跳
        if (mode == 6 || mode == 5 || now < playUntil || now < levelUpUntil) {
            float u = (now % 520) / 520f;
            jy = -(float) Math.abs(Math.sin(u * Math.PI)) * (mode == 6 ? 13f : 10f);
        } else if (mode != 1 && (now / 1000) % 7 == 2) {
            // 日常每隔 7 秒轻轻蹦一下
            float u = (now % 1000) / 480f;
            if (u >= 0 && u <= 1) jy = -(float) Math.sin(u * Math.PI) * 8f;
        }
        if (now - lastPatAt < 360) {
            float k = 1f - (now - lastPatAt) / 360f;
            sx += 0.12f * k; sy -= 0.12f * k;
        }
        if (switchAt != 0 && now - switchAt < 480) {
            float u = (now - switchAt) / 480f;
            float s = u < 0.5f ? (0.35f + 1.3f * u) : (1.0f + 0.15f * (float) Math.cos((u - 0.5f) * 12));
            sx *= s; sy *= s;
            if (u < 0.25f) sy *= u / 0.25f;
        }

        // 音乐摇摆：3D 猫自带骨骼动画，不再整体左右晃（否则只剩摇摆、盖过动作）
        boolean music = d.mHas && d.mPlaying;
        boolean is3D = Cfg.get().pet3d && Pet3D.isLoaded(type);
        if (music && mode != 3 && mode != 1 && !is3D) {
            tilt += (float) Math.sin(t * 4.4) * 7f;
        }
        if (mode == 1) {
            // 睡觉头一点一点
            tilt += (float) Math.sin(t * 1.3) * 5f;
            sy *= 0.96f;
        }
        if (isBusy(d) && !is3D) tilt += (float) Math.sin(t * 18) * 4f;

        // 地面投影（跳起时缩小变淡）
        float shScale = clampF(1f + jy * 0.014f, 0.62f, 1f);
        fP.setStyle(Paint.Style.FILL); fP.setColor(Ui.dark ? 0x40101512 : 0x22141E18);
        c.drawOval(STAGE_CX - 26 * shScale, RUG_CY - 4, STAGE_CX + 26 * shScale, RUG_CY + 4, fP);

        // 画宠物本体：优先真 3D 模型（叠加 GLSurfaceView），未就绪回退透明底动作精灵图
        String act = sheetAction(d, now, mode);
        if (!is3D) {
            if (act.equals("danceA") || act.equals("danceB")) act = "jump";
            else if (act.equals("notify")) act = "mail";
            else if (act.equals("alarm")) act = "hot";
        }
        float grow = growNow(now);
        act3D = act;
        tilt3D = tilt;
        grow3D = grow;
        use3DActive = !cardOpen && Cfg.get().pet3d && Pet3D.isLoaded(type);
        // 精灵图自带 mail/jump/open 的蹦跳，避免与 jy 叠加成双重跳
        float bodyJy = (act.equals("mail") || act.equals("jump") || act.equals("open")) ? 0f : jy * 0.5f;
        if (cardOpen) {
            // 养成卡盖住整个舞台（3D 层由 MainActivity 隐藏）
        } else if (use3DActive) {
            // 身体由 Pet3D.View 绘制；3D 模型未内含毛线球，陪玩时仍用 2D 补上
            if (now < playUntil) drawYarnBall(c, now);
        } else if (!sheet.draw(c, type, act, now, STAGE_CX, GROUND_Y + bodyJy, tilt, grow)) {
            int save = c.save();
            c.translate(STAGE_CX, GROUND_Y + jy);
            c.rotate(tilt, 0, -20);
            c.scale(sx * grow, sy * grow);
            if (type == 0) drawSlime(c, d, now, mode);
            else if (type == 1) drawCat(c, d, now, mode);
            else drawRobot(c, d, now, mode);
            drawProps(c, d, now, mode);
            c.restoreToCount(save);
        } else {
            // 精灵图已自带信封/鱼干/扇子/汗滴/爱心/Zzz；只补它没做的毛线球（陪玩）
            if (now < playUntil) drawYarnBall(c, now);
        }

        // ── 特效粒子（心 / 星 / 汗滴 / 音符 / 变身云）──
        for (int i = fx.size() - 1; i >= 0; i--) {
            Fx f = fx.get(i);
            long age = now - f.born;
            if (age >= f.life) { fx.remove(i); continue; }
            float p = age / (float) f.life;
            float px = f.x + f.vx * age, py = f.y + f.vy * age;
            fP.setShader(null); fP.setStyle(Paint.Style.FILL);
            sP.setShader(null); sP.setStyle(Paint.Style.STROKE);
            int alpha = (int) (255 * (1f - p));
            if (f.kind == 0) {          // 爱心（2D 精灵图已自带爱心；3D 模型没有爱心需补画）
                if (!sheet.ready() || use3DActive) drawHeart(c, px, py, f.sz, (f.col & 0xFFFFFF) | (alpha << 24));
            } else if (f.kind == 1) {   // 信封小图标
                fP.setColor(0xFFFFFFFF); fP.setAlpha(alpha);
                c.drawRect(px - 6, py - 4, px + 6, py + 4, fP);
                sP.setColor(0xFF45B47F); sP.setAlpha(alpha); sP.setStrokeWidth(1.4f);
                c.drawRect(px - 6, py - 4, px + 6, py + 4, sP);
                c.drawLine(px - 6, py - 4, px, py + 1, sP);
                c.drawLine(px + 6, py - 4, px, py + 1, sP);
            } else if (f.kind == 2) {   // 小星星
                fP.setColor(0xFFF5C45E); fP.setAlpha(alpha);
                drawStar(c, px, py, f.sz);
            } else if (f.kind == 4) {   // 变身白雾圈
                sP.setColor(Ui.dark ? 0xAA9ADBB9 : 0xAA7AD6A8);
                sP.setStrokeWidth(2f); sP.setAlpha(alpha);
                c.drawCircle(px, py, f.sz + p * 8, sP);
            }
        }

        // 音符飘浮（听歌时定期冒）
        if (music && mode != 3 && mode != 1 && (now % 1400) < 700) {
            float mu = ((now % 1400) - 700) / 700f;
            float nx = STAGE_CX - 38 - mu * 12, ny = 444 - mu * 18;
            fP.setColor(0xFF45B47F); fP.setAlpha((int) (200 * (1 - mu)));
            c.drawCircle(nx, ny, 3.2f, fP);
            sP.setStyle(Paint.Style.STROKE); sP.setStrokeWidth(1.8f); sP.setColor(0xFF45B47F); sP.setAlpha((int) (200 * (1 - mu)));
            c.drawLine(nx + 3, ny, nx + 3, ny - 9, sP);
        }

        // ── 右侧气泡卡（尾巴朝左指向宠物）──
        int bBg = Ui.dark ? 0xFF1E2722 : 0xFFF4F8F5;
        int bBrd = Ui.dark ? 0xFF2B3730 : 0xFFDCEAE2;
        Ui.rr(c, BL_L, BL_T, BL_R, BL_B, 11, bBg);
        Ui.rrs(c, BL_L, BL_T, BL_R, BL_B, 11, bBrd, 1);
        fP.setColor(bBg); fP.setStyle(Paint.Style.FILL);
        tmpPath.reset();
        tmpPath.moveTo(BL_L + 2, BL_T + 24);
        tmpPath.lineTo(BL_L - 7, BL_T + 30);
        tmpPath.lineTo(BL_L + 2, BL_T + 36);
        tmpPath.close();
        c.drawPath(tmpPath, fP);
        Ui.line(c, BL_L + 0.5f, BL_T + 24, BL_L - 7, BL_T + 30, bBrd, 1f);
        Ui.line(c, BL_L - 7, BL_T + 30, BL_L + 0.5f, BL_T + 36, bBrd, 1f);

        String[] bt = new String[1], bb = new String[1];
        pickBubble(d, now, bt, bb);
        // 标题行（左小标签 + 右侧来信进度提示，纯状态文字不是按钮）
        Ui.txtLS(c, bt[0], BL_L + 10, BL_T + 14, 11, Ui.acc, Ui.SANS_B, 0.3f);
        String hint = "";
        if (now >= overrideUntil && curMail != null) {
            if (mailStage == 1) hint = mails.size() > 0 ? "共 " + (mails.size() + 1) + " 条来信" : "稍后自动拆开";
            else hint = mails.size() > 0 ? "后面还有 " + mails.size() + " 条" : "已拆开回应";
        } else if (now < overrideUntil && (overrideTitle.startsWith("换伙伴") || overrideTitle.startsWith("收到投喂")
                || overrideTitle.startsWith("电脑端") || overrideTitle.startsWith("清凉"))) {
            hint = "电脑遥控";
        }
        if (hint.length() > 0) Ui.txtR(c, hint, BL_R - 9, BL_T + 14, 10, Ui.subC, Ui.SANS);

        // 正文最多三行（自动折行，末行省略号），大屏展示看得清
        drawBodyLines(c, bb[0], BL_L + 10, BL_R - 10, BL_T + 35, 19f);

        // 养成卡盖在最上层（点宠物开关，12 秒后自动收起）
        if (cardOpen) drawGrowthCard(c, now);
    }

    /** 顶栏迷你数值条：标签 + 24px 短条 + 数字，右对齐；返回本格左边界。 */
    private float miniStat(Canvas c, float right, float cy, String label, float v, int col) {
        v = clampF(v, 0f, 100f);
        String num = String.valueOf(Math.round(v));
        float barW = 24f, numW = 17f;
        float lw = Ui.width(label, 10f, Ui.SANS, 0);
        Ui.txtR(c, num, right, cy, 10f, Ui.subC, Ui.SANS);
        float barR = right - numW - 3;
        float barL = barR - barW;
        boolean low = v < 25f;
        Ui.rr(c, barL, cy - 1.5f, barR, cy + 1.5f, 1.5f, Ui.track);
        float fw = barW * v / 100f;
        if (fw > 1.5f) Ui.rr(c, barL, cy - 1.5f, barL + Math.max(2f, fw), cy + 1.5f, 1.5f, low ? 0xFFE06C5A : col);
        Ui.txtR(c, label, barL - 3, cy, 10f, low ? 0xFFE06C5A : Ui.subC, Ui.SANS);
        return barL - 3 - lw;
    }

    // ══ 养成卡（点击宠物弹出：三项数值 + 成长阶段 + 状态提示）══
    private static final float CD_L = 496f, CD_T = 404f, CD_R = 932f, CD_B = 520f;
    private static final int C_MOOD = 0xFF45B47F, C_BOND = 0xFFF27D98, C_XP = 0xFF6C8FD6;

    private String moodNote() {
        if (mood >= 80) return "超开心";
        if (mood >= 50) return "还不错";
        if (mood >= 30) return "有点闷";
        return "好想被摸摸";
    }

    private String cardTip() {
        if (xp >= xpNeed() - 6) return "再来一次电脑事件就升级，体型会长大";
        if (bond < 25f) return "放歌 / 来信 / 报警都会自动涨亲密度";
        return "全靠电脑事件自动成长：放歌跳舞 · 来信 · 报警";
    }

    private static String agoText(long ms) {
        if (ms < 60_000L) return "刚刚";
        if (ms < 3600_000L) return (ms / 60_000L) + " 分钟前";
        if (ms < 86400_000L) return (ms / 3600_000L) + " 小时前";
        return (ms / 86400_000L) + " 天前";
    }

    private void drawGrowthCard(Canvas c, long now) {
        int bg = Ui.dark ? 0xFF1B2620 : 0xFFFBFEFC;
        int brd = Ui.dark ? 0xFF355443 : 0xFFBFE4CF;
        Ui.rr(c, CD_L, CD_T, CD_R, CD_B, 13, bg);
        Ui.rrs(c, CD_L + 0.5f, CD_T + 0.5f, CD_R - 0.5f, CD_B - 0.5f, 13, brd, 1.2f);

        // 标题行：名字 + Lv 胶囊 + 成长阶段；右侧收起提示
        Ui.txtLS(c, PET_NAMES[type], CD_L + 12, CD_T + 17, 13.5f, Ui.ink, Ui.SANS_B, 0.4f);
        float nw = Ui.width(PET_NAMES[type], 13.5f, Ui.SANS_B, 0.4f);
        String lvTxt = "Lv." + level;
        float lvw = Ui.width(lvTxt, 10.5f, Ui.SANS_B, 0) + 12;
        float lx = CD_L + 12 + nw + 7;
        Ui.rr(c, lx, CD_T + 8, lx + lvw, CD_T + 25, 8.5f, Ui.dark ? 0xFF1F3A2C : 0xFFE4F4EB);
        Ui.txtLS(c, lvTxt, lx + 6, CD_T + 17, 10.5f, Ui.acc, Ui.SANS_B, 0);
        String stTxt = STAGES[stageOf(level)];
        float stw = Ui.width(stTxt, 10f, Ui.SANS_B, 0) + 12;
        float sx0 = lx + lvw + 5;
        Ui.rr(c, sx0, CD_T + 8, sx0 + stw, CD_T + 25, 8.5f, Ui.dark ? 0xFF3A3320 : 0xFFFBF0D4);
        Ui.txtLS(c, stTxt, sx0 + 6, CD_T + 17, 10f, 0xFFB9852A, Ui.SANS_B, 0);
        Ui.txtR(c, "轻点收起", CD_R - 12, CD_T + 17, 9.5f, Ui.subC, Ui.SANS);
        Ui.line(c, CD_L + 12, CD_T + 30, CD_R - 12, CD_T + 30, brd, 0.8f);

        // 三项数值：心情 / 亲密度 / 经验（已移除饱食/饥饿机制）
        String[] labels = {"心情", "亲密度", "经验"};
        float[] vals = {mood, bond, xp / (float) xpNeed() * 100f};
        String[] vTxt = {String.valueOf(Math.round(mood)),
                String.valueOf(Math.round(bond)), xp + "/" + xpNeed()};
        String[] notes = {moodNote(), BOND_TITLES[bondTier(bond)] + " · 亲密度",
                "还差 " + Math.max(0, xpNeed() - xp) + " 经验升级"};
        int[] cols = {C_MOOD, C_BOND, C_XP};
        int nCol = 3;
        float colW = (CD_R - CD_L - 24f) / nCol;
        for (int i = 0; i < nCol; i++) {
            float x0 = CD_L + 12 + i * colW;
            float innerW = colW - 12;
            fP.setShader(null); fP.setStyle(Paint.Style.FILL); fP.setColor(cols[i]);
            c.drawCircle(x0 + 3, CD_T + 45, 3, fP);
            Ui.txtLS(c, labels[i], x0 + 10, CD_T + 45, 11f, Ui.ink, Ui.SANS_B, 0.2f);
            Ui.txtR(c, vTxt[i], x0 + innerW, CD_T + 45, i == 2 ? 10.5f : 13f, cols[i], Ui.SANS_B);
            float barY = CD_T + 55;
            Ui.rr(c, x0, barY, x0 + innerW, barY + 5, 2.5f, Ui.track);
            float frac = clampF(vals[i] / 100f, 0f, 1f);
            if (frac > 0.02f) Ui.rr(c, x0, barY, x0 + Math.max(3f, innerW * frac), barY + 5, 2.5f, cols[i]);
            Ui.txtLS(c, notes[i], x0, CD_T + 71, 9.5f, Ui.subC, Ui.SANS, 0);
        }
        Ui.line(c, CD_L + 12, CD_T + 84, CD_R - 12, CD_T + 84, brd, 0.8f);
        String last = lastAct.length() == 0 ? "还没互动过" : ("最近互动：" + lastAct + " · " + agoText(now - lastActAt));
        Ui.txtLS(c, last, CD_L + 12, CD_T + 100, 9.5f, Ui.subC, Ui.SANS, 0);
        Ui.txtR(c, cardTip(), CD_R - 12, CD_T + 100, 9.5f, Ui.subC, Ui.SANS);
    }

    private void drawBodyLines(Canvas c, String text, float l, float r, float y1, float step) {
        float maxW = r - l;
        String flat = (text == null ? "" : text).replace('\n', ' ').trim();
        ArrayList<String> lines = new ArrayList<>();
        int start = 0;
        while (start < flat.length() && lines.size() < 3) {
            float w = 0;
            int end = start;
            while (end < flat.length()) {
                float cw = Ui.width(String.valueOf(flat.charAt(end)), 11.5f, Ui.SANS, 0);
                if (w + cw > maxW) break;
                w += cw; end++;
            }
            if (end <= start) end = start + 1;
            if (end >= flat.length()) { lines.add(flat.substring(start)); break; }
            if (lines.size() == 2) {
                lines.add(Ui.ellipsize(flat.substring(start), maxW, 11.5f, Ui.SANS));
                break;
            }
            lines.add(flat.substring(start, end));
            start = end;
        }
        if (lines.isEmpty()) lines.add("");
        for (int i = 0; i < lines.size() && i < 3; i++) {
            Ui.txtLS(c, lines.get(i), l, y1 + i * step, 11.5f, Ui.ink, i == 0 ? Ui.SANS_M : Ui.SANS, 0);
        }
    }

    // ══ 眼睛 / 嘴部表情共用工具 ══
    // 在局部坐标（原点在脚底中心，y 向上为负）画两只眼睛与嘴巴
    private void drawFace(Canvas c, float ex, float ey, float spacing, int mode, long now, boolean robot) {
        fP.setShader(null); fP.setStyle(Paint.Style.FILL);
        sP.setShader(null); sP.setStyle(Paint.Style.STROKE);
        int eyeCol = robot ? 0xFF6FF0B5 : 0xFF28352E;
        sP.setStrokeCap(Paint.Cap.ROUND);

        // 喂食张嘴/咀嚼中
        boolean chewing = now - feedAt < 1250;
        boolean happyEye = mode == 5 || mode == 6 || (now - lastPatAt < 900);
        boolean sleepEye = mode == 1;
        boolean hotEye = mode == 3;

        // 眨眼：每 ~3.4s 眨一次（持续 120ms）
        boolean blink = (((now + 777) % 3400) < 120) && !sleepEye;

        for (int side = -1; side <= 1; side += 2) {
            float x = side * spacing;
            if (sleepEye || blink) {
                sP.setColor(eyeCol); sP.setStrokeWidth(2.4f);
                tmpPath.reset();
                tmpPath.moveTo(x - 4, ey + 0.5f);
                tmpPath.quadTo(x, ey + 3.5f, x + 4, ey + 0.5f);
                c.drawPath(tmpPath, sP);
            } else if (happyEye) {
                // ^ 笑眼
                sP.setColor(eyeCol); sP.setStrokeWidth(2.6f);
                tmpPath.reset();
                tmpPath.moveTo(x - 4.5f, ey + 2.5f);
                tmpPath.quadTo(x, ey - 4.5f, x + 4.5f, ey + 2.5f);
                c.drawPath(tmpPath, sP);
            } else if (hotEye) {
                // > < 难受眯眼
                sP.setColor(robot ? eyeCol : 0xFF7A3B2E); sP.setStrokeWidth(2.4f);
                tmpPath.reset();
                tmpPath.moveTo(x - side * 3f, ey - 3f);
                tmpPath.lineTo(x + side * 3f, ey);
                tmpPath.lineTo(x - side * 3f, ey + 3f);
                c.drawPath(tmpPath, sP);
            } else {
                fP.setColor(eyeCol);
                tmpR.set(x - 3.1f, ey - 4.2f, x + 3.1f, ey + 4.2f);
                c.drawRoundRect(tmpR, 3, 3, fP);
                if (!robot) {
                    fP.setColor(0xFFFFFFFF);
                    c.drawCircle(x + 1f, ey - 1.8f, 1.3f, fP);
                }
            }
        }

        // 腮红（非机器人）
        if (!robot) {
            fP.setColor(hotEye ? 0x99FF6F6F : 0x80FF8FA8);
            c.drawOval(-spacing - 11, ey + 5, -spacing - 2, ey + 10.5f, fP);
            c.drawOval(spacing + 2, ey + 5, spacing + 11, ey + 10.5f, fP);
        }

        // 嘴巴
        float my = ey + 10.5f;
        if (chewing) {
            float open = (float) (2 + 2.2 * Math.abs(Math.sin((now - feedAt) * 0.02)));
            fP.setColor(0xFFD96565);
            c.drawOval(-3, my - open * 0.5f, 3, my + open, fP);
        } else if (sleepEye) {
            sP.setColor(eyeCol); sP.setStrokeWidth(1.8f);
            c.drawCircle(0, my + 1, 2, sP);
        } else if (mode == 5 || mode == 6) {
            // ω 开心张嘴笑
            fP.setColor(robot ? eyeCol : 0xFFD96565);
            tmpPath.reset();
            tmpPath.moveTo(-4, my);
            tmpPath.quadTo(0, my + 6, 4, my);
            tmpPath.close();
            c.drawPath(tmpPath, fP);
        } else {
            sP.setColor(eyeCol); sP.setStrokeWidth(2f);
            tmpPath.reset();
            tmpPath.moveTo(-4.5f, my - 0.5f);
            tmpPath.quadTo(-2.2f, my + 2.5f, 0, my);
            tmpPath.quadTo(2.2f, my + 2.5f, 4.5f, my - 0.5f);
            c.drawPath(tmpPath, sP);
        }
        sP.setStrokeCap(Paint.Cap.BUTT);
    }

    // ══ 形象 0：薄荷小团子 ══
    private void drawSlime(Canvas c, Data d, long now, int mode) {
        // 小手
        fP.setShader(null); fP.setStyle(Paint.Style.FILL);
        fP.setColor(0xFF68C896);
        float wave = (mode == 5 || mode == 6) ? 9f : (mode == 1 ? -2f : 2f * (float) Math.sin(now * 0.003));
        c.drawCircle(-30, -25 - wave, 6f, fP);
        c.drawCircle(30, -25 - (mode == 6 ? 12f : wave), 6f, fP);

        // 身体（圆滚滚软泥团）
        tmpPath.reset();
        tmpPath.moveTo(-31, -6);
        tmpPath.cubicTo(-35, -34, -23, -64, 0, -64);
        tmpPath.cubicTo(23, -64, 35, -34, 31, -6);
        tmpPath.cubicTo(20, 1, -20, 1, -31, -6);
        tmpPath.close();
        fP.setShader(new LinearGradient(0, -64, 0, 0, 0xFF8CE3B9, 0xFF5CC491, Shader.TileMode.CLAMP));
        c.drawPath(tmpPath, fP);
        fP.setShader(null);

        // 肚皮浅亮斑
        fP.setColor(0x55FFFFFF);
        c.drawOval(-17, -22, 17, -4, fP);

        // 头顶小叶子
        sP.setColor(0xFF3E9B6B); sP.setStyle(Paint.Style.STROKE); sP.setStrokeWidth(2.5f); sP.setStrokeCap(Paint.Cap.ROUND);
        c.drawLine(0, -63, 2, -69, sP);
        sP.setStrokeCap(Paint.Cap.BUTT); sP.setStyle(Paint.Style.FILL);
        fP.setColor(0xFF45B47F);
        c.save(); c.rotate(28, 2, -69);
        c.drawOval(1, -74, 14, -66, fP);
        c.restore();

        drawFace(c, -10.5f, -36, 10.5f, mode, now, false);
    }

    // ══ 形象 1：奶团小猫 ══
    private void drawCat(Canvas c, Data d, long now, int mode) {
        // 摇尾巴（身体右侧后面）
        float tailWag = (float) Math.sin(now * 0.005) * 7f;
        sP.setStyle(Paint.Style.STROKE); sP.setStrokeCap(Paint.Cap.ROUND);
        sP.setColor(0xFFEAD5B8); sP.setStrokeWidth(8f);
        tmpPath.reset();
        tmpPath.moveTo(20, -9);
        tmpPath.cubicTo(42, -10, 44, -34 + tailWag, 34, -38 + tailWag);
        c.drawPath(tmpPath, sP);
        sP.setStrokeCap(Paint.Cap.BUTT); sP.setStyle(Paint.Style.FILL);

        // 耳朵（先于身体画，内耳粉色）
        fP.setColor(0xFFFFF4E4);
        tmpPath.reset(); tmpPath.moveTo(-25, -46); tmpPath.lineTo(-29, -68); tmpPath.lineTo(-7, -56); tmpPath.close();
        c.drawPath(tmpPath, fP);
        tmpPath.reset(); tmpPath.moveTo(25, -46); tmpPath.lineTo(29, -68); tmpPath.lineTo(7, -56); tmpPath.close();
        c.drawPath(tmpPath, fP);
        fP.setColor(0xFFFFB8C6);
        tmpPath.reset(); tmpPath.moveTo(-23, -50); tmpPath.lineTo(-25, -62); tmpPath.lineTo(-12, -54); tmpPath.close();
        c.drawPath(tmpPath, fP);
        tmpPath.reset(); tmpPath.moveTo(23, -50); tmpPath.lineTo(25, -62); tmpPath.lineTo(12, -54); tmpPath.close();
        c.drawPath(tmpPath, fP);

        // 身体/圆脸一体 chibi
        fP.setColor(0xFFFFF4E4);
        tmpR.set(-28, -59, 28, -2);
        c.drawRoundRect(tmpR, 24, 24, fP);
        sP.setStyle(Paint.Style.STROKE); sP.setColor(0xFFE4CFB4); sP.setStrokeWidth(1.5f);
        c.drawRoundRect(tmpR, 24, 24, sP);
        sP.setStyle(Paint.Style.FILL);

        // 小手
        fP.setColor(0xFFFFF4E4);
        c.drawCircle(-27, -21, 5, fP);
        c.drawCircle(27, -21, 5, fP);

        // 薄荷围巾 + 金铃铛
        fP.setColor(0xFF7AD6A8);
        tmpR.set(-26, -19, 26, -12);
        c.drawRoundRect(tmpR, 3.5f, 3.5f, fP);
        fP.setColor(0xFFF5C45E);
        c.drawCircle(0, -11.5f, 4f, fP);
        fP.setColor(0xFF9C7424);
        c.drawCircle(0, -10f, 1.2f, fP);

        // 胡须
        sP.setStyle(Paint.Style.STROKE); sP.setColor(0xFFC4AC8E); sP.setStrokeWidth(1.4f); sP.setStrokeCap(Paint.Cap.ROUND);
        c.drawLine(-15, -38, -25, -40, sP);
        c.drawLine(-15, -34, -25, -32, sP);
        c.drawLine(15, -38, 25, -40, sP);
        c.drawLine(15, -34, 25, -32, sP);
        sP.setStrokeCap(Paint.Cap.BUTT); sP.setStyle(Paint.Style.FILL);

        drawFace(c, -10f, -40, 10f, mode, now, false);
        // 小猫粉色三角鼻子
        fP.setColor(0xFFF287A0);
        tmpPath.reset(); tmpPath.moveTo(-2.5f, -32); tmpPath.lineTo(2.5f, -32); tmpPath.lineTo(0, -29.5f); tmpPath.close();
        c.drawPath(tmpPath, fP);
    }

    // ══ 形象 2：小机器人 ══
    private void drawRobot(Canvas c, Data d, long now, int mode) {
        // 天线（温度高变橙红色警示）
        sP.setStyle(Paint.Style.STROKE); sP.setColor(0xFF9FB4BD); sP.setStrokeWidth(3f);
        c.drawLine(0, -56, 0, -66, sP);
        sP.setStyle(Paint.Style.FILL);
        boolean hot = mode == 3;
        fP.setColor(hot ? 0xFFFF784F : 0xFF5CE0A8);
        c.drawCircle(0, -68, 4.5f, fP);
        fP.setColor(hot ? 0x33FF784F : 0x335CE0A8);
        c.drawCircle(0, -68, 8 + (float) Math.sin(now * 0.008) * 2f, fP);

        // 小脚
        fP.setColor(0xFF9FB4BD);
        tmpR.set(-16, -5, -5, 0); c.drawRoundRect(tmpR, 2, 2, fP);
        tmpR.set(5, -5, 16, 0); c.drawRoundRect(tmpR, 2, 2, fP);

        // 耳侧模块
        fP.setColor(0xFF7AD6A8);
        tmpR.set(-34, -44, -27, -28); c.drawRoundRect(tmpR, 3, 3, fP);
        tmpR.set(27, -44, 34, -28); c.drawRoundRect(tmpR, 3, 3, fP);

        // 机身
        fP.setColor(0xFFEDF3F5);
        tmpR.set(-28, -57, 28, -4);
        c.drawRoundRect(tmpR, 14, 14, fP);
        sP.setStyle(Paint.Style.STROKE); sP.setColor(0xFFBECFD6); sP.setStrokeWidth(1.6f);
        c.drawRoundRect(tmpR, 14, 14, sP);
        sP.setStyle(Paint.Style.FILL);

        // 深色屏幕脸
        fP.setColor(0xFF1E2A27);
        tmpR.set(-23, -51, 23, -16);
        c.drawRoundRect(tmpR, 9, 9, fP);

        // 眼睛（薄荷荧光）
        drawFace(c, -10f, -38, 10f, mode, now, true);

        // 音乐播放时嘴部加跳动电平柱（画在屏幕下半部，盖住普通嘴位置）
        if (d.mHas && d.mPlaying && mode != 1 && now - feedAt >= 1250) {
            fP.setColor(0xFF6FF0B5);
            for (int i = -1; i <= 1; i++) {
                float h = 2f + 3.5f * (float) Math.abs(Math.sin(now * 0.012 + i * 1.7));
                tmpR.set(i * 4.5f - 1.2f, -26 - h, i * 4.5f + 1.2f, -26);
                c.drawRoundRect(tmpR, 1, 1, fP);
            }
        }
    }

    // ══ 道具层（与宠物同坐标系：脚底中心为原点）══
    private void drawProps(Canvas c, Data d, long now, int mode) {
        // 1a. 送信阶段：完整信封叼在怀里（倒计时到就自动拆开）
        if (curMail != null && mailStage == 1) {
            fP.setShader(null); fP.setStyle(Paint.Style.FILL); fP.setColor(0xFFFFFFFF);
            tmpR.set(-13, -26, 13, -9);
            c.drawRoundRect(tmpR, 3, 3, fP);
            sP.setStyle(Paint.Style.STROKE); sP.setColor(0xFF45B47F); sP.setStrokeWidth(1.5f);
            c.drawRoundRect(tmpR, 3, 3, sP);
            sP.setStyle(Paint.Style.FILL);
            sP.setStrokeWidth(1.4f);
            tmpPath.reset();
            tmpPath.moveTo(-13, -25); tmpPath.lineTo(0, -16); tmpPath.lineTo(13, -25);
            c.drawPath(tmpPath, sP);
            drawHeart(c, 0, -16, 3.2f, 0xFFF27D98);
            sP.setStyle(Paint.Style.FILL);
        } else if (now - mailOpenFxAt < 1900) {
            // 1b. 刚拆开：信纸从信封里展开上浮
            float u = (now - mailOpenFxAt) / 1900f;
            float lift = Math.min(1f, u * 2.4f) * 15f;
            fP.setShader(null); fP.setStyle(Paint.Style.FILL);
            fP.setColor(0xFFFFFFFF);
            tmpR.set(-11, -26 - lift, 11, -10 - lift);
            c.drawRoundRect(tmpR, 2, 2, fP);
            sP.setStyle(Paint.Style.STROKE); sP.setColor(0xFFDCEAE2); sP.setStrokeWidth(1f);
            c.drawRoundRect(tmpR, 2, 2, sP);
            sP.setStyle(Paint.Style.FILL);
            sP.setColor(0xFF7AD6A8); sP.setStrokeWidth(1.5f);
            c.drawLine(-7, -21 - lift, 7, -21 - lift, sP);
            c.drawLine(-7, -17 - lift, 5, -17 - lift, sP);
            sP.setStyle(Paint.Style.FILL);
            fP.setColor(0xFFFFFFFF);
            tmpR.set(-13, -21, 13, -8);
            c.drawRoundRect(tmpR, 3, 3, fP);
            sP.setStyle(Paint.Style.STROKE); sP.setColor(0xFF45B47F); sP.setStrokeWidth(1.3f);
            c.drawRoundRect(tmpR, 3, 3, sP);
            c.drawLine(-12, -20, 0, -12, sP);
            c.drawLine(12, -20, 0, -12, sP);
            sP.setStyle(Paint.Style.FILL);
        }

        // 2. 过热扇子（扇扇子动作）或清凉冰感圈
        if (mode == 3 || now < coolUntil) {
            boolean cooling = now < coolUntil && mode != 3;
            if (now < coolUntil) {
                // 清凉光环气泡
                sP.setStyle(Paint.Style.STROKE); sP.setColor(0x886EC6F5); sP.setStrokeWidth(2f);
                c.drawCircle(0, -36, 42 + (float) Math.sin(now * 0.006) * 3f, sP);
                sP.setStyle(Paint.Style.FILL);
            }
            // 右手小扇子：扇形往复摆动
            float fanA = (float) Math.sin(now * 0.014) * 26f;
            c.save();
            c.translate(31, -24);
            c.rotate(fanA);
            fP.setColor(0xFFFFF6E8);
            tmpPath.reset();
            tmpPath.moveTo(0, 0);
            tmpPath.arcTo(new RectF(-18, -28, 18, 8), -150, 120);
            tmpPath.close();
            c.drawPath(tmpPath, fP);
            sP.setStyle(Paint.Style.STROKE); sP.setColor(0xFF45B47F); sP.setStrokeWidth(1.2f);
            c.drawArc(new RectF(-18, -28, 18, 8), -150, 120, false, sP);
            sP.setStyle(Paint.Style.FILL);
            fP.setColor(0xFF8B6F47);
            tmpR.set(-1.5f, -1, 1.5f, 9); c.drawRect(tmpR, fP);
            c.restore();

            // 汗滴（非降温状态时头顶两侧飞汗）
            if (mode == 3) {
                float sp = (now % 700) / 700f;
                for (int s = -1; s <= 1; s += 2) {
                    fP.setColor(0xFF6EC6F5);
                    fP.setAlpha((int) (230 * (1 - sp)));
                    c.drawCircle(s * (30 + sp * 12), -54 + sp * 18, 2.8f, fP);
                    fP.setAlpha(255);
                }
            }
        }

        // 3. 玩耍毛线球（在地毯上弹跳的线球）
        if (now < playUntil) {
            float u = ((now % 900) / 900f);
            float bx = 46 + (float) Math.sin(u * Math.PI * 2) * 10;
            float by = -4 - (float) Math.abs(Math.sin(u * Math.PI)) * 22;
            fP.setColor(0xFFFF9EB5);
            c.drawCircle(bx, by, 9, fP);
            sP.setStyle(Paint.Style.STROKE); sP.setColor(0xFFE46B8A); sP.setStrokeWidth(1.4f);
            c.drawLine(bx - 6, by - 4, bx + 6, by + 4, sP);
            c.drawLine(bx - 7, by + 1, bx + 4, by + 7, sP);
            c.drawLine(bx - 2, by - 8, bx + 8, by - 2, sP);
            sP.setStyle(Paint.Style.FILL);
        }

        // 4. 小鱼干投喂抛物线（从右侧飞进嘴）
        if (now - feedAt < 480) {
            float u = (now - feedAt) / 480f;
            float fx0 = 90 - u * 92;
            float fy0 = -46 - (float) Math.sin(u * Math.PI) * 26 + u * 20;
            c.save();
            c.translate(fx0, fy0);
            c.rotate(-u * 90);
            fP.setColor(0xFFE8A85C);
            c.drawOval(-8, -4, 6, 4, fP);
            tmpPath.reset(); tmpPath.moveTo(5, 0); tmpPath.lineTo(11, -5); tmpPath.lineTo(11, 5); tmpPath.close();
            c.drawPath(tmpPath, fP);
            c.restore();
        }

        // 5. 睡觉 Zzz
        if (mode == 1) {
            for (int i = 0; i < 3; i++) {
                float u = (((now + i * 500) % 1800) / 1800f);
                fP.setColor(Ui.dark ? 0xFFB8C8BE : 0xFF7C9A88);
                fP.setAlpha((int) (255 * (1f - u)));
                Ui.txtLS(c, "Z", 24 + u * 14, -58 - u * 24, 9 + u * 5, Ui.dark ? 0xFFB8C8BE : 0xFF7C9A88, Ui.SANS_B, 0);
            }
            fP.setAlpha(255);
        }
    }

    /** 陪玩毛线球（精灵图没有 play 动作，在地毯右侧单独弹跳）。 */
    private void drawYarnBall(Canvas c, long now) {
        float u = ((now % 900) / 900f);
        float bx = STAGE_CX + 46 + (float) Math.sin(u * Math.PI * 2) * 10;
        float by = GROUND_Y - 4 - (float) Math.abs(Math.sin(u * Math.PI)) * 22;
        fP.setShader(null); fP.setStyle(Paint.Style.FILL); fP.setColor(0xFFFF9EB5);
        c.drawCircle(bx, by, 9, fP);
        sP.setStyle(Paint.Style.STROKE); sP.setColor(0xFFE46B8A); sP.setStrokeWidth(1.4f);
        c.drawLine(bx - 6, by - 4, bx + 6, by + 4, sP);
        c.drawLine(bx - 7, by + 1, bx + 4, by + 7, sP);
        c.drawLine(bx - 2, by - 8, bx + 8, by - 2, sP);
        sP.setStyle(Paint.Style.FILL);
    }

    // ── 矢量小爱心与小星星 ──
    private void drawHeart(Canvas c, float cx, float cy, float s, int color) {
        fP.setShader(null); fP.setStyle(Paint.Style.FILL); fP.setColor(color);
        tmpPath.reset();
        tmpPath.moveTo(cx, cy + s);
        tmpPath.cubicTo(cx - s * 1.7f, cy - s * 0.2f, cx - s * 0.9f, cy - s * 1.5f, cx, cy - s * 0.6f);
        tmpPath.cubicTo(cx + s * 0.9f, cy - s * 1.5f, cx + s * 1.7f, cy - s * 0.2f, cx, cy + s);
        tmpPath.close();
        c.drawPath(tmpPath, fP);
    }

    private void drawStar(Canvas c, float cx, float cy, float r) {
        tmpPath.reset();
        for (int i = 0; i < 10; i++) {
            double a = -Math.PI / 2 + i * Math.PI / 5;
            float rr = (i % 2 == 0) ? r : r * 0.45f;
            float x = cx + (float) Math.cos(a) * rr, y = cy + (float) Math.sin(a) * rr;
            if (i == 0) tmpPath.moveTo(x, y); else tmpPath.lineTo(x, y);
        }
        tmpPath.close();
        c.drawPath(tmpPath, fP);
    }

    // ══ 触摸（可选彩蛋：不点也完全自动播；点一下可加速拆当前这封或摸摸头）══
    public boolean hitArea(float x, float y) {
        return x >= PL - 2 && x <= PR + 4 && y >= 404 && y <= PB + 4;
    }

    public void tapBody(Data d) {
        long now = System.currentTimeMillis();
        if (now < cardUntil) {
            cardUntil = 0;        // 养成卡开着：再点一下收起
            return;
        }
        if (curMail != null) {
            mailStageUntil = 0;   // 当前信封立即拆开 / 当前回应看完切下一封
            return;
        }
        cardUntil = now + 12000;  // 点宠物 → 弹出养成卡
        nextActiveAt = Math.max(nextActiveAt, cardUntil);
    }
}
