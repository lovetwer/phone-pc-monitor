package com.desk.monitorx;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 本机配置（替代旧版的 localStorage / intent 传参）。
 *
 * 规格 §3.5：公开分发后没有 adb，`--es server` 传不进来 —— 所以服务器地址
 * 只能靠局域网 UDP 发现 + 手动输入兜底，这里就是那份持久化。
 *
 * 字段与旧版 localStorage 一一对应：ppm-set（kar/lead/stay/alarm/music_auto/theme）、
 * ppm-old、ppm-ptok、almute。
 */
public final class Cfg {
    private static final String SP = "monitorx";
    private static Cfg I;

    public String host = "";          // PC 的局域网 IP
    public int httpPort = 8123;
    public int wsPort = 8124;
    public String token = "";         // 配对后签发的长期 token
    public String deviceName = "";
    public int themeForce = 0;        // 0=自动(19:00-07:00夜) 1=深 2=浅
    public boolean oldMode = false;   // 省电档：去发光/阴影、降帧
    public boolean pet3d = false;     // 宠物使用真 3D 模型渲染；默认 2D 精灵，设置里可手动打开（GL 不可用/资产缺失自动回退 2D）
    public boolean musicAuto = true;  // 音乐自动进入音乐页
    public long pairedAt = 0;

    public boolean kar = true;        // 逐字歌词
    public int lead = 120;            // 逐字提前量 ms（0..300，抵消播放器输出缓冲）
    public boolean stay = false;      // 音乐停止后：false 自动返回 / true 停留音乐页
    public boolean alarm = true;      // 报警红条 + 震动
    public double micGain = 0.45;     // 人声增益（0.10..0.90）；服务端还有 AGC，远近都拉得响
    public String powerToken = "";    // 电源口令，只存本机
    public double standbyHold = 15;   // 服务端 hold 秒数的本机镜像（3..60）
    public String weatherCity = "";   // 天气城市（服务端 weather_city 的本机镜像，空 = IP 定位）
    public String lastMusic = "";     // 最近一次非空歌名：面板默认卡片显示「上次：xxx」

    /** 报警静默：规则名 → {连续被关次数, 静默到期时刻 ms}。 */
    private final java.util.HashMap<String, long[]> mute = new java.util.HashMap<>();

    private SharedPreferences sp;

    private Cfg() {}

    public static synchronized Cfg get() {
        if (I == null) I = new Cfg();
        return I;
    }

    public void load(Context c) {
        if (sp != null) return;
        sp = c.getApplicationContext().getSharedPreferences(SP, Context.MODE_PRIVATE);
        host = sp.getString("host", "");
        httpPort = sp.getInt("httpPort", 8123);
        wsPort = sp.getInt("wsPort", 8124);
        token = TokenStore.decrypt(sp.getString("token", ""));
        deviceName = sp.getString("deviceName", "");
        themeForce = sp.getInt("themeForce", 0);
        oldMode = sp.getBoolean("oldMode", false);
        // 2D 精灵为默认路线：老存档里存过 pet3d=true 的，这次更新后一次性迁移回 2D；之后用户在设置里手动打开仍然生效
        if (!sp.getBoolean("pet2dDefault", false)) {
            pet3d = false;
            sp.edit().putBoolean("pet2dDefault", true).putBoolean("pet3d", false).apply();
        } else {
            pet3d = sp.getBoolean("pet3d", false);
        }
        musicAuto = sp.getBoolean("musicAuto", true);
        pairedAt = sp.getLong("pairedAt", 0);
        kar = sp.getBoolean("kar", true);
        lead = clamp(sp.getInt("lead", 120), 0, 300);
        stay = sp.getBoolean("stay", false);
        alarm = sp.getBoolean("alarm", true);
        micGain = clampD(sp.getFloat("micGain", 0.45f), 0.10, 0.90);
        powerToken = TokenStore.decrypt(sp.getString("powerToken", ""));
        standbyHold = clampD(sp.getFloat("standbyHold", 15f), 3, 60);
        weatherCity = sp.getString("weatherCity", "");
        lastMusic = sp.getString("lastMusic", "");
        readMute(sp.getString("almute", ""));
        if (deviceName.isEmpty()) deviceName = android.os.Build.MODEL;
    }

    public void save() {
        if (sp == null) return;
        sp.edit()
                .putString("host", host)
                .putInt("httpPort", httpPort)
                .putInt("wsPort", wsPort)
                .putString("token", TokenStore.encrypt(token))
                .putString("deviceName", deviceName)
                .putInt("themeForce", themeForce)
                .putBoolean("oldMode", oldMode)
                .putBoolean("pet3d", pet3d)
                .putBoolean("musicAuto", musicAuto)
                .putLong("pairedAt", pairedAt)
                .putBoolean("kar", kar)
                .putInt("lead", lead)
                .putBoolean("stay", stay)
                .putBoolean("alarm", alarm)
                .putFloat("micGain", (float) micGain)
                .putString("powerToken", TokenStore.encrypt(powerToken))
                .putFloat("standbyHold", (float) standbyHold)
                .putString("weatherCity", weatherCity)
                .putString("lastMusic", lastMusic)
                .putString("almute", writeMute())
                .apply();
    }

    public boolean hasServer() { return host != null && host.length() >= 7; }
    public boolean paired() { return token != null && token.length() >= 16; }

    public String base() { return "http://" + host + ":" + httpPort; }
    public String wsUrl() { return "ws://" + host + ":" + wsPort + "/"; }

    public void clearPair() {
        token = "";
        pairedAt = 0;
        save();
    }

    // ── 报警静默：同一条规则反复被关，静默时长翻倍（n 封顶 4 档，最长 600000*8 = 80 分钟）──
    public boolean muted(String name, long nowMs) {
        long[] v = mute.get(name);
        return v != null && nowMs < v[1];
    }

    public void muteFor(String name, long nowMs) {
        long[] v = mute.get(name);
        int n = Math.min((v == null ? 0 : (int) v[0]) + 1, 4);
        mute.put(name, new long[]{n, nowMs + 600000L * (1L << (n - 1))});
        save();
    }

    private void readMute(String s) {
        mute.clear();
        if (s == null || s.isEmpty()) return;
        for (String part : s.split(";")) {
            String[] f = part.split(",");
            if (f.length != 3) continue;
            try {
                mute.put(f[0], new long[]{Long.parseLong(f[1]), Long.parseLong(f[2])});
            } catch (NumberFormatException ignored) { }
        }
    }

    private String writeMute() {
        StringBuilder sb = new StringBuilder();
        long now = System.currentTimeMillis();
        for (java.util.Map.Entry<String, long[]> e : mute.entrySet()) {
            if (now >= e.getValue()[1]) continue;   // 过期条目顺手清掉，不留垃圾
            if (sb.length() > 0) sb.append(';');
            sb.append(e.getKey()).append(',').append(e.getValue()[0]).append(',').append(e.getValue()[1]);
        }
        return sb.toString();
    }

    public void leadSet(int ms) {
        lead = clamp(ms, 0, 300);
        save();
    }

    public void gainSet(double v) {
        micGain = clampD(v, 0.10, 0.90);
        save();
    }

    public void holdSet(double v) {
        standbyHold = clampD(v, 3, 60);
        save();
    }

    private static int clamp(int v, int lo, int hi) { return v < lo ? lo : Math.min(v, hi); }
    private static double clampD(double v, double lo, double hi) { return v < lo ? lo : Math.min(v, hi); }
}
