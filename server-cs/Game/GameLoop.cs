using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Linq;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;
using MonitorX.Core;

namespace MonitorX.Game;

/// <summary>
/// 游戏模式主循环（规格 §4.2 Game.Whitelist / §7 #17–#22）。
/// 白名单进程消失后保留 fps_exit_delay_s 再退出，避免启动器→本体换 pid 时页面来回闪。
/// </summary>
public static class GameLoop
{
    // ── 找游戏窗口（显示名优先用窗口标题）──
    delegate bool EnumWindowsProc(IntPtr hWnd, IntPtr lParam);

    [DllImport("user32.dll")]
    static extern bool EnumWindows(EnumWindowsProc cb, IntPtr lParam);

    [DllImport("user32.dll")]
    static extern bool IsWindowVisible(IntPtr hWnd);

    [DllImport("user32.dll")]
    static extern bool IsIconic(IntPtr hWnd);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    static extern int GetWindowText(IntPtr hWnd, StringBuilder text, int max);

    [DllImport("user32.dll")]
    static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint pid);

    [DllImport("user32.dll")]
    static extern bool GetWindowRect(IntPtr hWnd, out RECT rect);

    [DllImport("user32.dll", EntryPoint = "GetWindowLongPtrW")]
    static extern IntPtr GetWindowLongPtr(IntPtr hWnd, int nIndex);

    [DllImport("user32.dll")]
    static extern int GetSystemMetrics(int nIndex);

    [StructLayout(LayoutKind.Sequential)]
    struct RECT { public int Left, Top, Right, Bottom; }

    static string? WindowTitleOf(int pid)
    {
        string? best = null;
        long bestArea = 0;
        try
        {
            EnumWindows((h, _) =>
            {
                try
                {
                    if (!IsWindowVisible(h) || IsIconic(h)) return true;
                    GetWindowThreadProcessId(h, out var wpid);
                    if (wpid != (uint)pid) return true;
                    var sb = new StringBuilder(512);
                    if (GetWindowText(h, sb, sb.Capacity) <= 0) return true;
                    GetWindowRect(h, out var r);
                    long area = Math.Max(0, r.Right - r.Left) * (long)Math.Max(0, r.Bottom - r.Top);
                    if (area > bestArea) { bestArea = area; best = sb.ToString(); }
                }
                catch { }
                return true;
            }, IntPtr.Zero);
        }
        catch { }
        return best;
    }

    /// <summary>
    /// 所有命中的 (pid, 进程名, main?)，按「最可能在渲染」排序：
    /// main 标记的游戏本体优先，其次 pid 大的（后启动的，通常就是刚进的对局）。
    /// 早先只取进程遍历遇到的第一个命中，大厅进程 pid 小、总排在前面，本体反而被忽略。
    /// </summary>
    static List<(int Pid, string Exe, bool Main)> MatchGames()
    {
        var wl = GameConfig.Games;
        var result = new List<(int, string, bool)>();
        if (wl.Count == 0) return result;

        Process[] procs;
        try { procs = Process.GetProcesses(); }
        catch { return result; }

        foreach (var p in procs)
        {
            try
            {
                var name = (p.ProcessName + ".exe").ToLowerInvariant();
                if (wl.TryGetValue(name, out var ent))
                    result.Add((p.Id, name, ent.Main));
            }
            catch { }
            finally { try { p.Dispose(); } catch { } }
        }

        result.Sort((a, b) =>
        {
            int c = a.Item3.CompareTo(b.Item3);
            if (c != 0) return -c;
            return b.Item1.CompareTo(a.Item1);
        });
        return result;
    }

    // ── 全屏自动识别（白名单之外兜底）：无边框全屏窗口 = 游戏 ─────────
    const int GWL_STYLE = -16;
    const long WS_CAPTION = 0x00C00000L, WS_THICKFRAME = 0x00040000L;

    static readonly HashSet<string> NoGame = new(StringComparer.OrdinalIgnoreCase)
    {
        "explorer", "dwm", "applicationframehost", "systemsettings", "textinputhost",
        "startmenuexperiencehost", "runtimebroker", "searchhost", "searchapp", "lockapp",
        "chrome", "msedge", "firefox", "browser", "opera", "brave", "iexplore",
        "potplayer", "potplayermini64", "mpv", "vlc", "wmplayer", "musicbee",
    };

    /// <summary>
    /// 白名单没命中时的兜底：找到「无边框、铺满整屏」的窗口就当游戏。
    /// 浏览器/播放器/系统壳排除，避免 F11 全屏误触发。
    /// </summary>
    static (int Pid, string Exe)? FullScreenGame()
    {
        int sw = GetSystemMetrics(0), sh = GetSystemMetrics(1);
        (int Pid, string Exe)? found = null;
        try
        {
            EnumWindows((h, _) =>
            {
                try
                {
                    if (!IsWindowVisible(h) || IsIconic(h)) return true;
                    long style = GetWindowLongPtr(h, GWL_STYLE).ToInt64();
                    if ((style & (WS_CAPTION | WS_THICKFRAME)) != 0) return true;   // 有边框 = 普通窗口
                    GetWindowRect(h, out var r);
                    if (r.Left > 2 || r.Top > 2 || r.Right < sw - 2 || r.Bottom < sh - 2) return true; // 没铺满屏
                    GetWindowThreadProcessId(h, out var pid);
                    if (pid == 0) return true;
                    using var p = Process.GetProcessById((int)pid);
                    if (NoGame.Contains(p.ProcessName)) return true;
                    found = ((int)pid, (p.ProcessName + ".exe").ToLowerInvariant());
                    return false;
                }
                catch { return true; }
            }, IntPtr.Zero);
        }
        catch { }
        return found;
    }

    static void SetNormal()
    {
        lock (State.Gate)
        {
            State.SetAll(
                ("mode", "normal"),
                ("game_pid", null),
                ("game_name", null),
                ("game_exe", null),
                ("game_start", null),
                ("fps", null),
                ("fps_1low", null),
                ("frame_ms", null));
            State.GameFpsTs = 0;
        }
    }

    public static void Run()
    {
        Log.Info("GameLoop 启动");
        (int Pid, string Exe)? cur = null;
        int? nfLastPid = null;
        double idleAt = 0, lostAt = 0;

        while (true)
        {
            try
            {
                GameConfig.Reload();
                var cands = MatchGames();

                // 「无帧退出」后大厅进程还挂着，会每轮命中同一个 pid。锁只锁这一个 pid：
                // 只要还有别的白名单进程（新起的对局本体）就照常进游戏模式。
                if (nfLastPid is not null)
                {
                    var fresh = cands.Where(c => c.Pid != nfLastPid.Value).ToList();
                    if (fresh.Count == 0 && cands.Count == 0) nfLastPid = null;
                    else cands = fresh;
                }

                (int Pid, string Exe)? hit = cands.Count > 0 ? (cands[0].Pid, cands[0].Exe) : FullScreenGame();

                if (hit is not null && (cur is null || hit.Value.Pid != cur.Value.Pid))
                {
                    if (cur is not null) PresentMon.Stop();
                    cur = hit;
                    nfLastPid = null;
                    lostAt = 0;

                    var title = WindowTitleOf(cur.Value.Pid);
                    var custom = GameConfig.Games.TryGetValue(cur.Value.Exe, out var e) ? e.Name : null;
                    var display = custom ?? (string.IsNullOrWhiteSpace(title) ? cur.Value.Exe : title!);

                    lock (State.Gate)
                    {
                        // 大厅 → 本体换 pid 还算同一局，报表接着上一段累计，game_start 不重置
                        bool same = GameSessions.Switch(cur.Value.Pid, display);
                        var upd = new List<(string, object?)>
                        {
                            ("mode", "gaming"),
                            ("game_pid", cur.Value.Pid),
                            ("game_name", display),
                            ("game_exe", cur.Value.Exe),
                            ("fps", null),
                            ("fps_1low", null),
                            ("frame_ms", null),
                        };
                        if (!same)
                        {
                            upd.Add(("game_start", (int)State.Now()));
                            GameSessions.Start(cur.Value.Pid, display, cur.Value.Exe);
                        }
                        State.SetAll(upd.ToArray());
                        State.GameFpsTs = 0;
                    }
                    Log.Info($"游戏模式开启: {display} ({cur.Value.Exe}) {cur.Value.Pid}");
                    PresentMon.Start(cur.Value.Pid);
                }
                else if (cur is not null && hit is null)
                {
                    if (lostAt <= 0) lostAt = State.Now();
                    else if (State.Now() - lostAt > GameConfig.FpsExitDelay)
                    {
                        PresentMon.Stop();
                        GameSessions.End();
                        cur = null;
                        nfLastPid = null;
                        lostAt = 0;
                        SetNormal();
                        Log.Info("游戏模式关闭");
                    }
                }
                else if (cur is not null)
                {
                    lostAt = 0;
                    // 挂机判定：给某些进程标了 main，而当前渲染的是非 main 进程（启动器大厅在刷帧），
                    // 说明人已经不在游戏里 —— 挂满 idle_exit_s 自动切回面板。
                    bool anyMain = GameConfig.Games.Values.Any(v => v.Main);
                    if (anyMain)
                    {
                        bool playing = true;
                        var gpid = State.Get("game_pid");
                        if (gpid is int gp)
                        {
                            try
                            {
                                using var p = Process.GetProcessById(gp);
                                var pn = (p.ProcessName + ".exe").ToLowerInvariant();
                                if (GameConfig.Games.TryGetValue(pn, out var ent) && !ent.Main)
                                    playing = false;      // 大厅 UI 在刷帧，人不在游戏里
                            }
                            catch { playing = true; }      // 进程查不到（刚退出中）不误判
                        }

                        if (playing) idleAt = 0;
                        else if (idleAt <= 0) idleAt = State.Now();
                        else if (State.Now() - idleAt > GameConfig.IdleExit)
                        {
                            PresentMon.Stop();
                            GameSessions.End();          // 人去挂机了，这一局到此结算
                            nfLastPid = cur.Value.Pid;
                            cur = null;
                            lostAt = 0;
                            idleAt = 0;
                            SetNormal();
                            Log.Info($"挂机启动器 {GameConfig.IdleExit}s，游戏模式关闭（回面板）");
                        }
                    }
                }

                // 帧数据断流（加载画面/读盘 4s+）：显示成 --，别让旧数字定格
                if (cur is not null)
                {
                    lock (State.Gate)
                    {
                        if (State.GameFpsTs > 0 && State.Get("fps") is not null &&
                            State.Now() - State.GameFpsTs > 4.0)
                        {
                            State.SetAll(("fps", null), ("fps_1low", null), ("frame_ms", null));
                        }
                    }
                    // PresentMon 挂着但 30s 没吐过一行（僵尸 ETW 会话卡死等）：强杀，reader 会自动重启
                    if (PresentMon.Running && PresentMon.LastRowAt > 0 &&
                        State.Now() - PresentMon.LastRowAt > 30.0)
                    {
                        Log.Warn("PresentMon 30s 无输出，重启子进程");
                        PresentMon.KillChild();
                    }
                }
            }
            catch (Exception e)
            {
                Log.Error("游戏循环失败", e);
            }

            Thread.Sleep(TimeSpan.FromSeconds(GameConfig.PollInterval));
        }
    }
}
