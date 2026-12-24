package com.desk.monitorx;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 服务端 1 Hz 整包（规格 §5.1）在手机侧的内存镜像。
 *
 * 只做「拆包 + 保存原始量」，所有换算（age 校正、格式化、百分比分档）留给绘制侧，
 * 这样重绘时不用碰 JSON，也不会每秒产生一堆临时对象。
 */
public final class Data {
    public volatile boolean valid = false;
    public volatile long atMs = 0;          // 收到这一包的本机时刻

    public volatile double cpu = 0, cpuTemp = 0, cpuPower = 0, cpuClock = 0, cpuVolt = 0;
    public volatile boolean sensorsStale = false;   // 服务端降级标记：这组传感器读数是上次的好值
    public volatile double gpuTemp = 0, gpuLoad = 0, gpuMemUsed = 0, gpuMemTotal = 0;
    public volatile double ramUsed = 0, ramTotal = 0, ramPct = 0, swapPct = 0;
    public volatile double netDown = 0, netUp = 0;
    public volatile long uptimeS = 0;
    public volatile String hostname = "PC";

    public volatile boolean hasCpuTemp, hasGpuTemp, hasCpuPower, hasCpuClock, hasCpuVolt, hasFan;
    public volatile int fanRpm = 0;
    /** 风扇读数非 null 的个数与其中读 0 的个数：报警规则要的是「转过又停」而不是「没接风扇」。 */
    public volatile int fanKeys = 0, fanZero = 0;

    public final float[] cores = new float[128];
    public volatile int coresN = 0;

    public static final int MAX_DISK = 8;
    public final String[] dMount = new String[MAX_DISK];
    public final double[] dUsed = new double[MAX_DISK];
    public final double[] dTotal = new double[MAX_DISK];
    public final double[] dPct = new double[MAX_DISK];
    public volatile int disksN = 0;

    // ── 音乐 ──
    public volatile boolean mHas = false;
    public volatile String mTitle = "", mArtist = "";
    public volatile boolean mPlaying = false, mHold = false;
    public volatile double mPos = 0, mDur = 0, mAge = 0;
    public volatile int mIdx = -1, mNl = 0;
    public volatile long mLrev = -1;
    public volatile long mAtMs = 0;         // 收到音乐快照的本机时刻

    // ── 游戏 ──
    public volatile String mode = "normal";
    public volatile boolean gaming = false;
    public volatile String gameName = "", gameExe = "";
    public volatile int gamePid = 0;
    public volatile boolean hasFps = false;
    public volatile double fps = 0, fps1low = 0, frameMs = 0;
    public volatile double gameStart = 0;

    // ── 天气（待机钟左侧）──
    public volatile String wCity = "", wText = "", wIcon = "";
    public volatile float wTemp = Float.NaN;

    // ── 麦克风 ──
    public volatile boolean micOn = false;
    public volatile double micGain = 0.25, micLevel = 0;
    public volatile int micLeft = 0, micWritten = 0;
    public volatile String micErr = null;

    public final float[] spec = new float[32];
    public volatile int specN = 0;
    public volatile long specAtMs = 0;
    /** 最近一次 12fps 轻帧到达的时刻；整包里的 spec 只在它过期后才采信。 */
    private volatile long specLightAt = 0;

    // ── 电脑消息/事件（右下角宠物剧场收信互动用）──
    public volatile long notifySeq = 0;
    public volatile long notifyEventAt = 0;      // 本次会话内新收到消息的本机毫秒时刻（0 = 无新事件）
    public volatile String notifyApp = "", notifyTitle = "", notifyBody = "", notifyKind = "";
    private boolean notifyInited = false;
    private long lastNotifySeq = 0;

    // 电脑端遥控副屏宠物（喂食/玩耍/摸头/降温/换形象），立即下发不占消息队列
    public volatile long petCmdEventAt = 0;
    public volatile String petCmdAction = "", petCmdArg = "";
    private boolean petCmdInited = false;
    private long lastPetCmdSeq = 0;

    public volatile long ver = 0;
    /** 服务端下发的 ws 端口（契约 ws_port）：与本机不一致时纠偏，下一次重连生效。 */
    public volatile int wsPort = 0;
    /** 本地接收计数：每收到一次整包 +1，面板据此跳过无变化的重绘。 */
    public volatile long rxVer = 0;

    /** 音乐当前播放位置（用 age 校正，避免永远慢一个推送周期）。 */
    public double musicPos() {
        double p = mPos;
        if (mPlaying) p += (System.currentTimeMillis() - mAtMs) / 1000.0;
        if (mDur > 0 && p > mDur) p = mDur;
        return p < 0 ? 0 : p;
    }

    public boolean stale(long nowMs, long ms) { return nowMs - atMs > ms; }

    /** 整包解析。缺测字段写 NaN（画成 "--"），但整包本身缺关键字段就当没收到。 */
    public void parse(String json) {
        try {
            JSONObject d = new JSONObject(json);
            // 只有真正的整包才配推进 rxVer：轻帧/半包一旦当整包解析，下面那些 NaN
            // 会把满屏数字瞬间刷成 "--"，比慢一秒严重得多。
            if (!d.has("mode") && !d.has("uptime_s") && !d.has("hostname")) return;
            rxVer++;
            // 缺测一律写 NaN（不是留旧值）：网页端 `x ?? null` 会显 "--"，
            // 留旧值等于把上一秒的数当现在的数报给用户。
            cpu = d.optDouble("cpu_percent", Double.NaN);
            cpuTemp = d.optDouble("cpu_temp", Double.NaN);
            sensorsStale = d.optBoolean("sensors_stale", false);
            cpuPower = d.optDouble("cpu_power_w", Double.NaN);
            cpuClock = d.optDouble("cpu_clock_mhz", Double.NaN);
            cpuVolt = d.optDouble("cpu_volt_v", Double.NaN);
            hasCpuTemp = !Double.isNaN(cpuTemp);
            hasCpuPower = !Double.isNaN(cpuPower);
            hasCpuClock = !Double.isNaN(cpuClock);
            hasCpuVolt = !Double.isNaN(cpuVolt);

            gpuTemp = d.optDouble("gpu_temp", Double.NaN);
            hasGpuTemp = !Double.isNaN(gpuTemp);
            gpuLoad = d.optDouble("gpu_load", Double.NaN);
            gpuMemUsed = d.optDouble("gpu_mem_used_gb", Double.NaN);
            gpuMemTotal = d.optDouble("gpu_mem_total_gb", Double.NaN);

            ramUsed = d.optDouble("ram_used_gb", Double.NaN);
            ramTotal = d.optDouble("ram_total_gb", Double.NaN);
            ramPct = d.optDouble("ram_percent", Double.NaN);
            swapPct = d.optDouble("swap_percent", Double.NaN);

            netDown = d.optDouble("net_down_mbps", Double.NaN);
            netUp = d.optDouble("net_up_mbps", Double.NaN);
            uptimeS = d.optLong("uptime_s", uptimeS);
            String h = d.optString("hostname", null);
            if (h != null && !h.isEmpty()) hostname = h;

            // 消息事件：首次整包只同步 seq 基准（避免一打开就把历史消息当新信弹），之后 seq 变了才算新消息
            long ns = d.optLong("notify_seq", 0);
            if (!notifyInited) {
                notifyInited = true;
                lastNotifySeq = ns;
                notifySeq = ns;
            } else if (ns != lastNotifySeq) {
                lastNotifySeq = ns;
                notifySeq = ns;
                notifyApp = d.optString("notify_app", "");
                notifyTitle = d.optString("notify_title", "");
                notifyBody = d.optString("notify_body", "");
                notifyKind = d.optString("notify_kind", "");
                notifyEventAt = System.currentTimeMillis();
            }

            long ps = d.optLong("pet_cmd_seq", 0);
            if (!petCmdInited) {
                petCmdInited = true;
                lastPetCmdSeq = ps;
            } else if (ps != lastPetCmdSeq) {
                lastPetCmdSeq = ps;
                petCmdAction = d.optString("pet_cmd_action", "");
                petCmdArg = d.optString("pet_cmd_arg", "");
                petCmdEventAt = System.currentTimeMillis();
            }

            JSONObject fans = d.optJSONObject("fans");
            hasFan = false;
            fanRpm = 0;
            fanKeys = 0;
            fanZero = 0;
            if (fans != null) {
                java.util.Iterator<String> it = fans.keys();
                while (it.hasNext()) {
                    String fk = it.next();
                    if (fans.isNull(fk)) continue;          // 读不到 ≠ 停转
                    int v = fans.optInt(fk, -1);
                    if (v < 0) continue;
                    fanKeys++;
                    if (v > 0) { hasFan = true; if (v > fanRpm) fanRpm = v; } else fanZero++;
                }
            }

            JSONArray cc = d.optJSONArray("cpu_per_core");
            if (cc != null) {
                int n = Math.min(cc.length(), cores.length);
                for (int i = 0; i < n; i++) cores[i] = (float) cc.optDouble(i, 0);
                coresN = n;
            }

            JSONArray dk = d.optJSONArray("disks");
            if (dk != null) {
                int n = Math.min(dk.length(), MAX_DISK);
                for (int i = 0; i < n; i++) {
                    JSONObject o = dk.optJSONObject(i);
                    if (o == null) { n = i; break; }
                    dMount[i] = o.optString("mount", "?");
                    dUsed[i] = o.optDouble("used_gb", 0);
                    dTotal[i] = o.optDouble("total_gb", 0);
                    dPct[i] = o.optDouble("percent", 0);
                }
                disksN = n;
            }

            // 同一份 spec 下发两次：整包（State.cs:174）和 12fps 轻帧（WsHub.cs:121）。
            // 整包那份最多旧一个轻帧周期，每秒回灌一次频谱就倒退一格。判据是「轻帧还
            // 在不在」而不是「上次什么时候应用过」—— 轮询兜底只有 1Hz 整包，按应用时刻
            // 卡 1.5 秒会把频谱抽成 0.5Hz，WS 端口被防火墙拦掉时这是唯一的路径。
            JSONArray sp = d.optJSONArray("spec");
            if (sp != null && System.currentTimeMillis() - specLightAt > 1500) {
                int n = Math.min(sp.length(), spec.length);
                for (int i = 0; i < n; i++) spec[i] = (float) sp.optDouble(i, 0);
                specN = n;
                specAtMs = System.currentTimeMillis();
            }

            mode = d.optString("mode", "normal");
            gaming = "gaming".equals(mode);
            gameName = d.optString("game_name", "");
            gameExe = d.optString("game_exe", "");
            gamePid = d.optInt("game_pid", 0);
            double f = d.optDouble("fps", Double.NaN);
            hasFps = !Double.isNaN(f);
            fps = hasFps ? f : 0;
            fps1low = d.optDouble("fps_1low", Double.NaN);
            frameMs = d.optDouble("frame_ms", Double.NaN);
            gameStart = d.optDouble("game_start", 0);

            JSONObject w = d.optJSONObject("weather");
            if (w != null && w != JSONObject.NULL) {
                wCity = w.optString("city", wCity);
                wText = w.optString("text", wText);
                wIcon = w.optString("icon", wIcon);
                wTemp = (float) w.optDouble("temp", wTemp);
            }

            JSONObject mu = d.optJSONObject("music");
            if (mu == null || mu == JSONObject.NULL) {
                mHas = false;
            } else {
                String t = mu.optString("title", "");
                if (t == null || t.isEmpty()) {
                    mHas = false;
                } else {
                    mHas = true;
                    mTitle = t;
                    mArtist = mu.optString("artist", "");
                    mPlaying = mu.optBoolean("playing", false);
                    mHold = mu.optBoolean("hold", false);
                    mPos = mu.optDouble("pos", 0);
                    mDur = mu.optDouble("dur", 0);
                    mAge = mu.optDouble("age", 0);
                    mIdx = mu.optInt("idx", -1);
                    mNl = mu.optInt("nl", 0);
                    mLrev = mu.optLong("lrev", -1);
                    mAtMs = System.currentTimeMillis();
                }
            }

            JSONObject mi = d.optJSONObject("mic");
            if (mi != null) {
                micOn = mi.optBoolean("on", false);
                micGain = mi.optDouble("gain", micGain);
                micLevel = mi.optDouble("level", 0);
                micLeft = mi.optInt("left", 0);
                micWritten = mi.optInt("written", 0);
                String e = mi.optString("err", null);
                micErr = (e == null || e.isEmpty() || "null".equals(e)) ? null : e;
            }

            ver = d.optLong("ver", ver);
            wsPort = d.optInt("ws_port", 0);
            atMs = System.currentTimeMillis();
            valid = true;
        } catch (Exception e) {
            // 半包/坏包直接丢，下一包 1 秒后到
        }
    }

    /** 轻帧 {"spec":[...],"mic_lvl":N} —— 12 fps，频谱 + 麦克风电平。 */
    public void parseSpec(String json) {
        try {
            JSONObject d = new JSONObject(json);
            if (d.has("mic_lvl")) micLevel = d.optDouble("mic_lvl", micLevel);
            JSONArray sp = d.optJSONArray("spec");
            if (sp == null) return;
            int n = Math.min(sp.length(), spec.length);
            for (int i = 0; i < n; i++) spec[i] = (float) sp.optDouble(i, 0);
            specN = n;
            specLightAt = System.currentTimeMillis();
            specAtMs = specLightAt;
        } catch (Exception ignored) { }
    }
}
