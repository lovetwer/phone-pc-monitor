package com.desk.monitorx;

import android.content.Context;
import android.graphics.Canvas;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;

/**
 * 屏幕调度 + 舞台适配 + 报警（功能 C）。
 *
 * 页面判定与网页端 update() 逐分支对齐（dashboard.html:2984-3028）：
 *   数据断流 > 6s → 待机屏；否则 游戏模式 → 游戏页；音乐状态机 → 音乐页；否则 面板。
 * 主题：19:00–07:00 自动夜间，设置里可强制深/浅（规格 §7-A #8）。
 */
public final class Renderer {
    public static final int PANEL = 0, MUSIC = 1, GAME = 2, STANDBY = 3;

    /** 暂停后回面板的宽限，与旧版 PAUSE_BACK_MS 一致。 */
    private static final long PAUSE_BACK_MS = 2500;
    private static final long STANDBY_AFTER_MS = 6000;

    public final Data data;
    public final Panel panel;
    public final Music music = new Music();
    public final Game game = new Game();
    public final Standby standby = new Standby();

    public int screen = PANEL;
    private int lastScreen = PANEL;
    private long screenAt = 0;
    private float scale = 1, ox = 0, oy = 0;
    private int vw = 1920, vh = 1080;

    // ── 音乐/游戏状态机：自动进页 + 用户主动返回后的锁（替代旧悬浮窗态）──
    private boolean muSeen = false;
    private boolean muBootDone = false;   // 首包已判定：冷启动若电脑已在放歌，先落主面板不弹音乐页
    private boolean muHidden = false;
    private long muPausedAt = 0;
    private boolean muDismissed = false;
    private boolean muStopped = false;
    private String muDismissTitle = null;
    private boolean gameDismissed = false;
    private String gameDismissName = null;

    private boolean themeInit = false;
    private long lastThemeCheck = 0;

    // ── 报警（AL.hit / AL.mute / AL.buzz）──
    private final int[] hitCpu = {0}, hitGpu = {0}, hitDisk = {0}, hitFan = {0}, hitFps = {0}, hitOff = {0};
    private String alertMsg = null, alertName = null;
    private long buzzAt = 0, pulseAt = 0, offCheckAt = 0, alertVer = -1;
    public boolean alertOn = false;
    /** 顶栏「掉线」pill：断流 8~18s 亮着，更久就不打扰（页面此时已经是待机钟）。 */
    public boolean offlinePill = false;
    /** 待机页被点了一下：6s 内先看面板，别让 pick() 立刻把人按回时钟。 */
    private long wakeUntil = 0;
    /** 下一帧先把整屏底色刷满（主题切换 / 回到前台 / 焦点恢复），把可能的旧帧残留一次盖掉。 */
    private boolean clearNext = false;

    public void requestFullClear() { clearNext = true; }

    public void wake() { wakeUntil = System.currentTimeMillis() + 6000; }

    private Vibrator vib;

    public Renderer(Data d, Runnable onArtReady) { data = d; panel = new Panel(onArtReady); }

    public void init(Context c) {
        Object s = c.getSystemService(Context.VIBRATOR_SERVICE);
        vib = s instanceof Vibrator ? (Vibrator) s : null;
    }

    public void layout(int w, int h) {
        vw = Math.max(1, w);
        vh = Math.max(1, h);
        scale = Math.min(vw / Ui.W, vh / Ui.H);
        ox = Math.round((vw - Ui.W * scale) / 2f);
        oy = Math.round((vh - Ui.H * scale) / 2f);
        Ui.pxScale = Math.max(1f, scale);
    }

    /** @return true 表示还有动画在跑，需要继续排帧。 */
    public boolean frame(Canvas c, long now) {
        if (!themeInit || now - lastThemeCheck > 30000) {
            lastThemeCheck = now;
            themeInit = true;
            boolean wantDark = Ui.autoDark();
            if (wantDark != Ui.dark || Ui.background() == null) {
                Ui.setTheme(wantDark);
                clearNext = true;
            }
        }

        pick(now);
        if (data.rxVer != alertVer) { alertVer = data.rxVer; alertCheck(now); }
        offlineCheck(now);
        panel.sample(data, now);      // 历史推进与页面无关，见 Panel.sample
        // 面板页的铬层位图已经铺满整个舞台，再 drawColor 就是每帧多刷一遍 2M 像素；
        // 只在切页 / 有黑边 / 刚切主题或回到前台后的第一帧刷一次整屏底色
        boolean full = clearNext;
        clearNext = false;
        if (full || screen != PANEL || ox > 0.5f || oy > 0.5f) {
            c.drawColor(Ui.dark ? 0xFF0B0F0D : 0xFFF5F5F3);
        }

        int save = c.save();
        c.translate(ox, oy);
        c.scale(scale, scale);
        c.clipRect(0, 0, Ui.W, Ui.H);

        boolean anim = false;
        if (screen != lastScreen) { lastScreen = screen; screenAt = now; }

        // 页面转场：新页 260ms 淡入 + 轻微缩放，屏幕切换不再是硬切
        float tp = (now - screenAt) / 260f;
        int ts = -1;
        if (tp < 1f) {
            tp = Math.max(0f, tp);
            ts = c.saveLayerAlpha(null, Math.round(255f * tp));
            float tsc = 0.982f + 0.018f * tp;
            c.translate(Ui.W / 2f, Ui.H / 2f);
            c.scale(tsc, tsc);
            c.translate(-Ui.W / 2f, -Ui.H / 2f);
            anim = true;
        }

        switch (screen) {
            case GAME:
                game.tick(data, now);
                game.draw(c, data, now);
                anim = game.animating();
                break;
            case MUSIC:
                music.tick(data, now);
                music.draw(c, data, now);
                anim = music.animating();
                break;
            case STANDBY:
                standby.tick(now);
                standby.draw(c, now, data);
                anim = standby.animating();
                break;
            default:
                // 颜色补间每帧重算：先清脏标记，Panel.draw 里的 Ui.colTween 会重新置位
                Ui.tweening = false;
                music.tickLyrics(data, now);
                String[] lyr = music.currentLyrics(data.musicPos());
                panel.lyricLine = lyr[0];
                panel.lyricNext = lyr[1];
                game.tickHist(data, now);
                panel.waveN = game.histCopy(panel.wave, panel.waveShiftOut);
                panel.alertOn = alertOn;
                panel.offlinePill = offlinePill;
                panel.draw(c, data, now);
                anim = panel.animating();
                break;
        }

        // 报警整屏红框（alarmpulse .85s ×3）与顶栏红条：任何页面都要压在上面
        if (ts >= 0) c.restoreToCount(ts);
        if (pulseAt != 0) {
            if (!Ui.alarmPulseLive(pulseAt, now)) pulseAt = 0;
            else {
                anim = true;
                if (Cfg.get().oldMode) alarmRing(c, now - pulseAt);   // 老安卓档：常亮一圈，不做整层补间
                else Ui.alarmPulse(c, pulseAt, now);
            }
        }
        if (alertOn) alertBar(c, now);
        // 任务管理器页：上滑进入，全屏覆盖在任何页面上
        if (Procs.busy()) {
            Procs.draw(c, now);
            anim = true;
        }
        // 窗口镜像页：监控页左滑进入，同层覆盖
        if (Mirror.busy()) {
            Mirror.draw(c, now);
            anim = true;
        }
        c.restoreToCount(save);
        return anim;
    }

    private void pick(long now) {
        if (!data.valid || data.stale(now, STANDBY_AFTER_MS)) {
            // 点过待机就先把面板端出来，让用户看到「掉线/未连接」而不是永远一个钟
            screen = (data.atMs > 0 && now < wakeUntil) ? PANEL : STANDBY;
            return;
        }

        if (data.gaming && data.gameName != null && !data.gameName.isEmpty()) {
            // 游戏模式跳过整套音乐逻辑；用户主动返回面板后本局不再自动弹回
            if (gameDismissed && data.gameName.equals(gameDismissName)) {
                screen = PANEL;
                return;
            }
            gameDismissed = false;
            screen = GAME;
            return;
        }
        gameDismissed = false;

        boolean hasMusic = data.mHas && data.mTitle != null && !data.mTitle.isEmpty();
        boolean muFirst = !muBootDone;
        muBootDone = true;
        if (hasMusic) muSeen = true;

        if (hasMusic) {
            if (muFirst) {
                // 冷启动时电脑本来就在放歌：落在主面板（宠物小剧场），锁定到用户主动打开音乐页为止
                muDismissed = true;
                muHidden = true;
                muPausedAt = 0;
                screen = PANEL;
                return;
            }
            if (muDismissed) {
                // 用户手动退回首页后一直保持锁定：换歌、暂停再播都不再自动弹进音乐页。
                // 只有主动点左下角音乐卡片（openMusic）才重新展开。
                muHidden = true;
                muPausedAt = 0;
                screen = PANEL;
                return;
            }
            if (muHidden && !data.mPlaying) { screen = PANEL; return; }
            if (!Cfg.get().musicAuto) {
                muHidden = true;
                muPausedAt = 0;
                screen = PANEL;
                return;
            }
            muHidden = false;
            screen = MUSIC;
            if (data.mPlaying || data.mHold) muPausedAt = 0;
            else if (muPausedAt == 0) muPausedAt = now;
            else if (!Cfg.get().stay && now - muPausedAt > PAUSE_BACK_MS) {
                screen = PANEL;
                muHidden = true;
                muPausedAt = 0;
            }
            return;
        }

        muStopped = false;
        // 注意：muDismissed 不在这里清零！切歌间隙 SMTC 会话可能短暂消失（mHas=false），
        // 如果在这里解锁，下一首一开始又会自动弹进音乐页。muDismissed 只由 openMusic() 解除。
        // 停留模式：歌停了/会话没了，画面冻在最后一首（Data 保留旧字段）；已手动退出时绝不拉回。
        if (Cfg.get().stay && muSeen && !muHidden) { screen = MUSIC; return; }
        screen = PANEL;
        if (!muDismissed) muHidden = false;
        muPausedAt = 0;
    }

    /** 手动离开音乐页：左滑 / 停留模式点唱片 → 回面板，左下角卡片显示摘要。 */
    public void exitMusic() {
        muDismissed = true;
        muDismissTitle = data.mTitle;
        muStopped = false;
        muHidden = true;
        muPausedAt = 0;
    }

    /** 面板左下角音乐卡片：点一下重新展开音乐页。 */
    public void openMusic() {
        if (!data.mHas || data.mTitle == null || data.mTitle.isEmpty()) return;
        muDismissed = false;
        muHidden = false;
        muPausedAt = 0;
    }

    /** 手动离开游戏页：左滑 / 点「游戏模式」徽标 → 回面板，左下角卡片显示摘要。 */
    public void exitGame() {
        gameDismissed = true;
        gameDismissName = data.gameName;
    }

    /** 面板左下角游戏卡片：点一下重新展开游戏页。 */
    public void openGame() {
        if (!data.gaming || data.gameName == null || data.gameName.isEmpty()) return;
        gameDismissed = false;
    }

    // ══ 功能 C：报警（CPU/GPU 过热、风扇停转、磁盘将满、帧率骤降、掉线）══
    // 连续两次越界才报（采样毛刺不算），报完 60s 内不再重复震；点红条静默 10 分钟起、每关一次翻倍、封顶 80 分钟。

    private static boolean rule(int[] hits, boolean bad) {
        hits[0] = bad ? hits[0] + 1 : 0;
        return hits[0] >= 2;
    }

    /** 每包判一次；掉线独立按 2s 轮询（对齐旧版 setInterval）。 */
    private void alertCheck(long now) {
        if (!Cfg.get().alarm) { clearAlert(); return; }
        Cfg cf = Cfg.get();

        // 优先级取第一条，和基线 `msg = msg || rule(...)` 一致：JS 的 || 也是短路的，
        // 高优先级规则命中时低优先级的"连续两次"计数同样不推进，这里不要自作主张改成全评估。
        String msg = null, name = null;
        String diskMount = null;
        double diskFree = 0;
        for (int i = 0; i < data.disksN; i++) {
            double t = data.dTotal[i], u = data.dUsed[i];
            if (Double.isNaN(t) || Double.isNaN(u) || t <= 0) continue;
            double f = t - u;
            if (f < 10) { diskMount = data.dMount[i]; diskFree = f; break; }
        }
        boolean fanBad = data.fanKeys > 0 && data.fanZero > 0 && data.fanKeys == data.fanZero
                && data.hasCpuTemp && data.cpuTemp >= 75;

        if (hit("cpu", hitCpu, data.hasCpuTemp && data.cpuTemp >= 85, cf, now)) {
            msg = "CPU 过热 " + Math.round(data.cpuTemp) + "°C"; name = "cpu";
        }
        if (msg == null && hit("gpu", hitGpu, data.hasGpuTemp && data.gpuTemp >= 88, cf, now)) {
            msg = "GPU 过热 " + Math.round(data.gpuTemp) + "°C"; name = "gpu";
        }
        if (msg == null && hit("disk", hitDisk, diskMount != null, cf, now)) {
            msg = diskMount + " 盘只剩 " + Math.max(0, Math.round(diskFree)) + "G"; name = "disk";
        }
        if (msg == null && hit("fan", hitFan, fanBad, cf, now)) {
            msg = "风扇读数 0（CPU " + Math.round(data.cpuTemp) + "°C）"; name = "fan";
        }
        if (msg == null && hit("fps", hitFps, data.gaming && data.hasFps && data.fps < 12, cf, now)) {
            msg = "帧率骤降 " + Math.round(data.fps) + " FPS"; name = "fps";
        }
        if (msg != null) show(msg, name, now);
        else clearAlert();
    }

    /** 计数推进 + 静默判定：越界满两次且没被静默才算"这条要报"（基线 rule()）。 */
    private boolean hit(String name, int[] hits, boolean bad, Cfg cf, long now) {
        return rule(hits, bad) && !cf.muted(name, now);
    }

    private void offlineCheck(long now) {
        long age = data.atMs == 0 ? -1 : now - data.atMs;
        // 断流 8~18s 挂「掉线」pill；再久就只剩待机钟，红 pill 一直亮着反而像坏了
        offlinePill = data.valid && age > 8000 && age <= 18000;
        if (now - offCheckAt < 2000) return;
        offCheckAt = now;
        if (!Cfg.get().alarm || Cfg.get().muted("offline", now)) return;
        if (data.atMs > 0 && now - data.atMs > 8000) {
            alertName = "offline";
            show("PC 连接断开，正在重试", "offline", now);
        } else if (alertName != null && "offline".equals(alertName) && alertMsg != null) {
            clearAlert();
        }
    }

    private void show(String msg, String name, long now) {
        alertMsg = msg;
        alertName = name;
        if (!alertOn) { alertOn = true; buzz(now); }
        else if (now - buzzAt > 60000) buzz(now);
    }

    private void clearAlert() {
        alertOn = false;
        alertMsg = null;
        if (alertName != null && !"offline".equals(alertName)) alertName = null;
    }

    private void buzz(long now) {
        buzzAt = now;
        pulseAt = now;   // 老机模式不闪整屏红框，改成常亮一圈，见下
        if (!Cfg.get().oldMode && vib != null) {
            try {
                long[] pat = {0, 220, 90, 220};
                if (Build.VERSION.SDK_INT >= 26) vib.vibrate(VibrationEffect.createWaveform(pat, -1));
                else vib.vibrate(pat, -1);
            } catch (Exception ignored) { }
        }
    }

    /** 点整条红条 = 静默这条规则（老手机上瞄不准小叉，所以整条都是按钮）。 */
    public boolean alertHit(float x, float y) {
        return alertOn && y >= 6 && y <= 52 && x >= 0 && x <= 356;
    }

    public void silenceAlert() {
        long now = System.currentTimeMillis();
        Cfg.get().muteFor(alertName == null ? "disk" : alertName, now);
        clearAlert();
    }

    private void alertBar(Canvas c, long now) {
        if (alertMsg == null) return;
        float w = 356, h = 46, y = 6;
        Ui.shader(Ui.hshader(0, w, Ui.alertA, Ui.alertB));
        Ui.P.setStyle(android.graphics.Paint.Style.FILL);
        Ui.R.set(0, y, w, y + h);
        c.drawRoundRect(Ui.R, 14, 14, Ui.P);
        Ui.P.setShader(null);
        Ui.P.setColor(Ui.alertA);
        Ui.R.set(0, y, 14, y + h);
        c.drawRect(Ui.R, Ui.P);

        // 移动光带：一道斜亮带每 2.2s 扫过红条
        int sv = c.save();
        Ui.R.set(0, y, w, y + h);
        c.clipRect(Ui.R);
        float sx = ((now / 2200f) % 1f) * (w + 180f) - 90f;
        Ui.P.setStyle(android.graphics.Paint.Style.FILL);
        Ui.P.setShader(null);
        Ui.P.setColor(0x20FFFFFF);
        Ui.PATH.reset();
        Ui.PATH.moveTo(sx, y + h);
        Ui.PATH.lineTo(sx + 46, y);
        Ui.PATH.lineTo(sx + 92, y);
        Ui.PATH.lineTo(sx + 46, y + h);
        Ui.PATH.close();
        c.drawPath(Ui.PATH, Ui.P);
        c.restoreToCount(sv);

        Ui.txtL(c, alertMsg, 14, y + h / 2f, 13, Ui.alertText, Ui.SANS_B);
        Ui.txtC(c, "×", w - 26, y + h / 2f, 24, (Ui.alertText & 0x00FFFFFF) | (230 << 24), Ui.SANS);

        // 呼吸辉光：红条外圈随脉冲明灭
        float br = 0.5f + 0.5f * (float) Math.sin(now / 460.0);
        Ui.P.setStyle(android.graphics.Paint.Style.STROKE);
        Ui.P.setStrokeWidth(2.4f);
        Ui.P.setColor(((int) (52 + 76 * br) << 24) | 0x00EC4141);
        Ui.R.set(-1.2f, y - 1.2f, w + 1.2f, y + h + 1.2f);
        c.drawRoundRect(Ui.R, 16, 16, Ui.P);
        Ui.P.setStyle(android.graphics.Paint.Style.FILL);
    }

    /** inset 0 0 0 3px rgba(236,65,65,.92)，.85s ease-in-out 三次。 */
    private void alarmRing(Canvas c, long p) {
        float cyc = (p % 850) / 850f;
        float tri = cyc < 0.5f ? cyc * 2f : 2f - cyc * 2f;
        float e = tri * tri * (3f - 2f * tri);
        if (Cfg.get().oldMode) e = 1f;
        int a = (int) (235 * e);
        if (a < 6) return;
        int col = (a << 24) | 0x00EC4141;
        Ui.rect(c, 0, 0, Ui.W, 3, col);
        Ui.rect(c, 0, Ui.H - 3, Ui.W, Ui.H, col);
        Ui.rect(c, 0, 0, 3, Ui.H, col);
        Ui.rect(c, Ui.W - 3, 0, Ui.W, Ui.H, col);
    }
}
