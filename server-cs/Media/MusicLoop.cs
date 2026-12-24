using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using Microsoft.Win32;
using MonitorX.Core;
using MonitorX.Lyrics;

namespace MonitorX.Media;

/// <summary>
/// 1 Hz 音乐源：洛雪开放 API（精确进度）+ SMTC（封面、其他播放器兜底）。
/// 规格 §4.2 Media.MusicPicker / Media.Hold。
/// </summary>
public static class MusicLoop
{
    static readonly object CmdGate = new();
    static readonly Queue<string> Cmds = new();

    public static readonly object ArtGate = new();
    public static byte[]? ArtBytes;
    public static string? ArtKey;
    public static string ArtCtype = "image/png";
    static string? _artWarn;

    public static void Enqueue(string action)
    {
        lock (CmdGate) Cmds.Enqueue(action);
    }

    public static void Run()
    {
        Log.Info("MusicLoop 启动");
        var smtc = new SmtcSource();
        _ = Task.Run(() => ControlWorker(smtc));
        LoopAsync(smtc).GetAwaiter().GetResult();
    }

    static async Task ControlWorker(SmtcSource smtc)
    {
        while (true)
        {
            string action;
            lock (CmdGate)
            {
                if (Cmds.Count == 0) { Monitor.Wait(CmdGate, 250); continue; }
                action = Cmds.Dequeue();
            }

            try
            {
                // 洛雪开放 API 在线时优先走它：不依赖媒体会话，静音/音量也能控
                if (LxApi.Ok && LxApi.Control(action)) continue;

                if (action is "mute" or "vol_up" or "vol_down")
                {
                    SmtcSource.VolumeKey(action);
                    continue;
                }

                var sess = SmtcSource.Pick(smtc.Sessions());
                if (sess is not null) await smtc.ControlAsync(sess, action);

                // play 落空兜底：电脑上没有正在响应的播放器时，自动把洛雪拉起来并开播
                if (action == "play") Task.Run(() => EnsurePlayableAsync());
            }
            catch (Exception e) { Log.Warn("音乐控制失败: " + e.Message); }
        }
    }

    static readonly object WakeGate = new();
    static bool _waking;

    static bool PlayingNow()
    {
        var m = State.Music;
        return m is not null && m.Playing && State.Now() - m.Ts < 6.0;
    }

    static string? FindLxExe()
    {
        try
        {
            string local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
            string p1 = Path.Combine(local, "Programs", "lx-music-desktop", "lx-music-desktop.exe");
            if (File.Exists(p1)) return p1;
        }
        catch { }
        // 兜底：注册表 App Paths / 卸载项（用户自定义目录安装的情况）
        try
        {
            foreach (var hive in new[] { Registry.CurrentUser, Registry.LocalMachine })
            {
                try
                {
                    using var ap = hive.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\App Paths\lx-music-desktop.exe");
                    var p = ap?.GetValue(null) as string;
                    if (!string.IsNullOrWhiteSpace(p) && File.Exists(p.Trim('"'))) return p.Trim('"');
                }
                catch { }
            }
            using var un = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Uninstall");
            if (un is not null)
            {
                foreach (var sub in un.GetSubKeyNames())
                {
                    try
                    {
                        using var k = un.OpenSubKey(sub);
                        var dn = k?.GetValue("DisplayName") as string ?? "";
                        if (dn.IndexOf("lx-music", StringComparison.OrdinalIgnoreCase) < 0) continue;
                        var loc = k?.GetValue("InstallLocation") as string;
                        if (!string.IsNullOrWhiteSpace(loc))
                        {
                            var cand = Path.Combine(loc, "lx-music-desktop.exe");
                            if (File.Exists(cand)) return cand;
                        }
                    }
                    catch { }
                }
            }
        }
        catch { }
        return null;
    }

    static async Task EnsurePlayableAsync()
    {
        lock (WakeGate)
        {
            if (_waking) return;
            _waking = true;
        }
        try
        {
            // 1) 刚发的普通 play 可能正在生效（例如 SMTC 播放器恢复中），先看 1.5s
            for (int i = 0; i < 6 && !PlayingNow(); i++) await Task.Delay(250);
            if (PlayingNow()) return;

            // 2) 洛雪进程还在但 API 退避没回来：直接重试一次洛雪 play
            LxApi.ResetBackoff();
            if (LxApi.Control("play"))
            {
                for (int i = 0; i < 6 && !PlayingNow(); i++) await Task.Delay(250);
                if (PlayingNow()) return;
            }

            // 3) 洛雪没运行 → 找到安装路径并拉起
            var procs = Process.GetProcessesByName("lx-music-desktop");
            bool running = procs.Length > 0;
            foreach (var p in procs) p.Dispose();
            if (!running)
            {
                string? exe = FindLxExe();
                if (exe is null)
                {
                    Log.Warn("唤醒播放：未找到洛雪音乐（lx-music-desktop.exe）安装路径");
                    return;
                }
                try
                {
                    Process.Start(new ProcessStartInfo
                    {
                        FileName = exe,
                        WorkingDirectory = Path.GetDirectoryName(exe) ?? "",
                        UseShellExecute = true,
                    });
                    Log.Info("唤醒播放：已启动洛雪音乐 " + exe);
                }
                catch (Exception e)
                {
                    Log.Warn("唤醒播放：启动洛雪失败 " + e.Message);
                    return;
                }
            }

            // 4) 等洛雪开放 API 上线（冷启动一般 3~10s），上线后补一发 play 双保险
            double deadline = State.Now() + 20.0;
            bool retried = false;
            while (State.Now() < deadline)
            {
                if (PlayingNow())
                {
                    Log.Info("唤醒播放：洛雪已开始播放");
                    return;
                }
                LxApi.ResetBackoff();
                var st = LxApi.Status();
                if (st is not null)
                {
                    // 若洛雪已在放，无需重复打扰；没在放就发 play
                    if (st.status != "playing" && (st.name ?? "").Length > 0)
                    {
                        LxApi.Control("play");
                        await Task.Delay(800);
                    }
                    else if ((st.name ?? "").Length == 0 && !retried)
                    {
                        LxApi.Control("play");
                        retried = true;
                    }
                }
                await Task.Delay(500);
            }
            Log.Warn("唤醒播放：等待超时仍未开始播放（可能歌单为空）");
        }
        catch (Exception e) { Log.Warn("唤醒播放异常: " + e.Message); }
        finally { lock (WakeGate) _waking = false; }
    }

    sealed class Info
    {
        public string Title = "";
        public string Artist = "";
        public bool Playing;
        public double Pos;
        public double Dur;
        public string Key => Title + "|" + Artist;
    }

    static Info? Pick(Info? lx, Info? smtc)
    {
        if (lx is not null && lx.Playing) return lx;
        if (smtc is not null && smtc.Playing) return smtc;
        return lx ?? smtc;
    }

    static async Task LoopAsync(SmtcSource smtc)
    {
        string? rtKey = null;
        double rtEff = 0, rtLast = 0;

        Info? holdInfo = null;
        double holdSince = 0;

        double okAt = State.Now();
        double reconnectAt = 0;
        string? lastLrcKey = null;
        double artTryAt = 0;

        if (smtc.Connected) Log.Info("SMTC 媒体控制已连接");

        while (true)
        {
            try
            {
                AppSettings.ReloadIfChanged();
                double holdSeconds = AppSettings.StandbyHold;

                if (!smtc.Connected)
                {
                    if (State.Now() - reconnectAt > 300.0)
                    {
                        reconnectAt = State.Now();
                        await smtc.EnsureAsync();
                    }
                }

                var sessions = smtc.Sessions();

                // winrt 已知 bug：运行久了事件缓存失效，get_sessions 从此永远返回空
                if (smtc.HasMusicSession(sessions)) okAt = State.Now();
                else if (smtc.Connected && State.Now() - okAt > 60.0)
                {
                    Log.Warn("SMTC 会话流失效（60s 无白名单音乐会话），重建管理器");
                    okAt = State.Now();
                    smtc.Reset();
                    await smtc.EnsureAsync();
                    sessions = smtc.Sessions();
                }

                var sess = SmtcSource.Pick(sessions);

                // ── 源 A：洛雪开放 API（精确进度）──
                Info? lxInfo = null;
                var lx = LxApi.Status();
                if (lx is not null)
                {
                    var ltitle = (lx.name ?? "").Trim();
                    if (ltitle.Length > 0)
                    {
                        double ld = lx.duration ?? 0;
                        double lp = lx.progress ?? 0;
                        if (ld > 0) lp = Math.Clamp(lp, 0, ld);
                        lxInfo = new Info
                        {
                            Title = ltitle,
                            Artist = (lx.singer ?? "").Trim(),
                            Playing = lx.status == "playing",
                            Pos = Math.Round(lp, 1),
                            Dur = Math.Round(ld, 1),
                        };
                        Src.Lx = State.Now();
                    }
                }

                // ── 源 B：系统媒体会话（封面来源 + 其他播放器兜底）──
                Info? smtcInfo = null;
                if (sess is not null)
                {
                    var snap = await smtc.ReadAsync(sess);
                    if (snap is not null)
                    {
                        double reported = snap.Pos;
                        double dur = snap.Dur;
                        var now = State.Now();
                        var key = snap.Key;

                        if (rtKey != key)
                        {
                            rtKey = key;
                            rtEff = reported;
                            rtLast = now;
                        }
                        else
                        {
                            var eff = snap.Playing ? rtEff + (now - rtLast) : rtEff;
                            if (reported > 0.5 && Math.Abs(reported - eff) > 1.5) eff = reported;
                            rtEff = eff;
                            rtLast = now;
                        }

                        double pos = dur > 0 ? Math.Min(rtEff, dur) : rtEff;
                        smtcInfo = new Info
                        {
                            Title = snap.Title,
                            Artist = snap.Artist,
                            Playing = snap.Playing,
                            Pos = Math.Round(pos, 1),
                            Dur = Math.Round(dur, 1),
                        };
                        Src.Smtc = now;

                        // 刚切歌时 thumbnail 可能还是 None，失败不能锁死 key，隔 2s 再试
                        if (ArtKey != key && now - artTryAt > 2.0)
                        {
                            artTryAt = now;
                            var thumb = await smtc.ThumbnailAsync(sess);
                            if (thumb is not null)
                            {
                                lock (ArtGate)
                                {
                                    ArtKey = key;
                                    ArtBytes = thumb.Value.Bytes;
                                    ArtCtype = thumb.Value.Ctype;
                                }
                                _artWarn = null;
                            }
                            else if (_artWarn != key)
                            {
                                _artWarn = key;
                                Log.Info("封面暂不可用: " + key);
                            }
                        }
                    }
                }

                var info = Pick(lxInfo, smtcInfo);
                State.MusicInfo? snapshot = null;

                if (info is not null)
                {
                    var key = info.Key;
                    if (lastLrcKey != key)
                    {
                        lastLrcKey = key;
                        LyricsEngine.SetCurrentSong(key);
                        LyricsEngine.OnSongChanged(info.Title, info.Artist);
                    }

                    int idx = -1;
                    var lines = LyricsEngine.DocLines;
                    for (int i = 0; i < lines.Count; i++)
                        if (lines[i].T <= info.Pos) idx = i;
                    else break;

                    LyricsEngine.Snapshot(out _, out var nl, out var rev);

                    snapshot = new State.MusicInfo
                    {
                        Title = info.Title,
                        Artist = info.Artist,
                        Playing = info.Playing,
                        Pos = info.Pos,
                        Dur = info.Dur,
                        Idx = idx,
                        Nl = nl,
                        Lrev = rev,
                        Ts = State.Now(),
                    };
                }

                lock (State.Gate)
                {
                    if (snapshot is not null)
                    {
                        holdInfo = info;
                        holdSince = 0;
                        State.Music = snapshot;
                    }
                    else if (holdInfo is not null)
                    {
                        // 会话消失（切歌/缓冲）：先冻结上一首画面，超时才回待机
                        if (holdSince <= 0) holdSince = State.Now();
                        if (State.Now() - holdSince <= holdSeconds)
                        {
                            State.Music = new State.MusicInfo
                            {
                                Title = holdInfo.Title,
                                Artist = holdInfo.Artist,
                                Playing = false,
                                Pos = holdInfo.Pos,
                                Dur = holdInfo.Dur,
                                Idx = -1,
                                Nl = State.Music?.Nl ?? 0,
                                Lrev = State.Music?.Lrev ?? -1,
                                Hold = true,
                                Ts = State.Now(),
                            };
                        }
                        else
                        {
                            holdInfo = null;
                            holdSince = 0;
                            State.Music = null;
                        }
                    }
                    else
                    {
                        State.Music = null;
                    }
                }
            }
            catch (Exception e)
            {
                Log.Error("音乐轮询失败", e);
            }

            await Task.Delay(1000);
        }
    }
}
