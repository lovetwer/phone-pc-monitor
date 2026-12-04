using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Http;
using System.Text;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;
using System.Threading;
using MonitorX.Core;

namespace MonitorX.Game;

/// <summary>
/// 游戏海报：本地优先 → 内置官方源 → Steam 中文名 → Bing 搜图。
/// 规格 §4.2 Game.Wall：wall_interval_s 要真的生效（旧版硬编码 2.0）；
/// 空 exe 绝不能触发抓取（旧版落下了 166KB 垃圾文件）。
/// </summary>
public static class Wall
{
    public static readonly object Gate = new();
    public static byte[]? Bytes;
    public static int? Pid;
    public static double Ts;

    static readonly HttpClient Http = new() { Timeout = TimeSpan.FromSeconds(12) };
    const string Ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Safari/537.36";

    public static void Run()
    {
        Log.Info("Wall 启动");
        int? loadedFor = null;
        double retryAt = 0;

        while (true)
        {
            try
            {
                GameConfig.Reload();
                Thread.Sleep(TimeSpan.FromSeconds(GameConfig.WallInterval));

                int? pid;
                string? gexe, gname;
                lock (State.Gate)
                {
                    pid = State.Get("game_pid") as int?;
                    gexe = State.Get("game_exe") as string;
                    gname = State.Get("game_name") as string;
                }

                if (pid is null)
                {
                    if (loadedFor is not null)
                    {
                        lock (Gate) { Bytes = null; Pid = null; Ts = 0; }
                        loadedFor = null;
                    }
                    continue;
                }
                if (loadedFor == pid) continue;
                if (State.Now() < retryAt) continue;

                // exe 名拿不到就绝不下载：旧版 _acquire_wall(gexe or "") 会以空名建出
                // game_walls/.jpg，之后所有游戏都命中这张垃圾图
                if (string.IsNullOrWhiteSpace(gexe))
                {
                    loadedFor = pid;
                    continue;
                }

                loadedFor = pid;
                var path = Acquire(gexe!, gname);
                byte[]? blk = null;
                if (path is not null) blk = Encode(path, 1280, 78);

                lock (Gate) { Pid = pid; Ts = State.Now(); Bytes = blk; }
                if (blk is null)
                {
                    loadedFor = null;          // 允许重试
                    retryAt = State.Now() + 90.0;
                }
            }
            catch (Exception e)
            {
                Log.Warn("海报线程异常: " + e.Message);
                Thread.Sleep(2000);
            }
        }
    }

    /// <summary>
    /// 本地双跑对照用（--test-wall=&lt;图片&gt;）：没有真游戏在跑时把一张本地图塞进缓存，
    /// 这样 /api/game/wall 的 200 分支（出图 + 响应头）也能被 curl 验到。
    /// 只读调用者指定的单个文件，默认不启用，不影响正常链路。
    /// </summary>
    public static bool SeedFrom(string path)
    {
        try
        {
            if (string.IsNullOrWhiteSpace(path) || !File.Exists(path)) return false;
            var blk = Encode(path, 1280, 78);
            if (blk is null) return false;
            lock (Gate) { Bytes = blk; Pid = Process.GetCurrentProcess().Id; Ts = State.Now(); }
            return true;
        }
        catch { return false; }
    }

    static byte[]? Encode(string path, int maxSide, int quality)
    {
        try
        {
            using var src = Image.FromFile(path);
            int w = src.Width, h = src.Height;
            double scale = Math.Min(1.0, maxSide / (double)Math.Max(w, h));
            int nw = Math.Max(1, (int)Math.Round(w * scale));
            int nh = Math.Max(1, (int)Math.Round(h * scale));
            using var bmp = new Bitmap(nw, nh, PixelFormat.Format24bppRgb);
            using (var g = Graphics.FromImage(bmp))
            {
                g.InterpolationMode = InterpolationMode.HighQualityBilinear;
                g.PixelOffsetMode = PixelOffsetMode.HighQuality;
                g.DrawImage(src, 0, 0, nw, nh);
            }
            using var ms = new MemoryStream();
            var enc = ImageCodecInfo.GetImageEncoders().First(c => c.FormatID == ImageFormat.Jpeg.Guid);
            using var pars = new EncoderParameters(1);
            pars.Param[0] = new EncoderParameter(System.Drawing.Imaging.Encoder.Quality, (long)quality);
            bmp.Save(ms, enc, pars);
            return ms.ToArray();
        }
        catch (Exception e)
        {
            Log.Warn("海报编码失败: " + e.Message);
            return null;
        }
    }

    /// <summary>
    /// 海报 key 白名单（?k= 与进程名共用一套判定）。
    ///
    /// k 的来源是 State.game_exe，而它是 `(ProcessName + ".exe").ToLowerInvariant()`
    /// （GameLoop.cs:88）—— 也就是真实的 Windows 进程文件名。所以白名单必须等于
    /// 「合法且不可能逃出目录的文件名字符集」，否则 `DOOM (1993).exe` 这种名字就会
    /// 被拒，手机退成纯色底、海报没了 —— 收紧收到误伤正常游戏是没道理的。
    ///
    /// 挡掉的是：`..` 穿越、`/` `\` 分隔符、`:` 盘符与 ADS、Windows 不允许的
    /// `* ? " < > |`、控制字符（含 %00 解出来的 NUL）、点开头的隐藏名、
    /// 保留设备名（CON/NUL/COM1…）、超长串，以及任何非可打印字符。
    /// </summary>
    public static bool KeyOk(string k)
    {
        if (string.IsNullOrEmpty(k) || k.Length > 64) return false;
        if (k.Contains("..", StringComparison.Ordinal)) return false;
        if (k.IndexOfAny(new[] { '/', '\\', ':', '*', '?', '"', '<', '>', '|' }) >= 0) return false;
        foreach (var ch in k)
        {
            if (char.IsLetterOrDigit(ch)) continue;   // 含中文/中日韩/带音标的进程名
            if (SafePunct.IndexOf(ch) >= 0) continue;
            return false;   // 控制字符、空格以外的不可打印字符、各种符号 —— 全不收
        }
        // 不用点开头的隐藏名，也不给 shell 留尾巴空格
        if (k[0] == '.' || k[^1] == ' ') return false;
        if (ReservedNames.Contains(Path.GetFileNameWithoutExtension(k))) return false;
        return true;
    }

    /// <summary>
    /// Windows 文件名允许、且对「拼进 WallDir 的文件名」没有路径含义的标点。
    /// 故意不含 / \ : * ? " &lt; &gt; | —— 前两个是分隔符，后面是非法或语义可疑字符。
    /// </summary>
    const string SafePunct = "._- ()[]{},#@$%&+=~';!^`";

    /// <summary>Windows 保留设备名：这类 key 就算不含分隔符也不能当文件名用。</summary>
    static readonly HashSet<string> ReservedNames = new(StringComparer.OrdinalIgnoreCase)
    {
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
    };

    /// <summary>
    /// 海报文件名 → game_walls 下的绝对路径。exe 名来自游戏进程（外部可控），
    /// Acquire 已经 Path.GetFileName 洗过一遍，这里是第二道锁：
    /// 含 `..` 的、或者算完全路径跳出 WallDir 的，一律作废，别想摸到 C:\ 去。
    /// </summary>
    public static string? ResolveInWallDir(string exe, string ext)
    {
        try
        {
            var dir = Path.GetFullPath(Paths.WallDir);
            var name = Path.GetFileName((exe ?? "").Trim());
            if (string.IsNullOrEmpty(name) || name.Contains("..", StringComparison.Ordinal)) return null;
            foreach (var ch in name) if (char.IsControl(ch)) return null;

            var full = Path.GetFullPath(Path.Combine(dir, name + ext));
            var prefix = dir.EndsWith(Path.DirectorySeparatorChar) ? dir : dir + Path.DirectorySeparatorChar;
            return full.StartsWith(prefix, StringComparison.OrdinalIgnoreCase) ? full : null;
        }
        catch { return null; }
    }

    static string? LocalPathFor(string exe)
    {
        foreach (var ext in new[] { ".jpg", ".jpeg", ".png", ".webp" })
        {
            var p = ResolveInWallDir(exe, ext);
            if (p is not null && File.Exists(p)) return p;
        }
        return null;
    }

    /// <summary>LoL → Riot ddragon 官方 splash。稳定 CDN 比搜索引擎靠谱得多。</summary>
    static (string Url, string File)? SpecialFor(string exe)
    {
        if (exe.Contains("league"))
            return ("https://ddragon.leagueoflegends.com/cdn/img/champion/splash/Jinx_0.jpg", exe + ".jpg");
        return null;
    }

    static string? Acquire(string exeRaw, string? displayName)
    {
        // 进程名会直接拼进文件路径：空名/带分隔符的名字都得挡掉
        var exe = Path.GetFileName((exeRaw ?? "").Trim());
        if (string.IsNullOrEmpty(exe)) return null;

        var local = LocalPathFor(exe);
        if (local is not null) return local;

        try { Directory.CreateDirectory(Paths.WallDir); } catch { }

        var special = SpecialFor(exe);
        if (special is not null)
        {
            var outPath = ResolveInWallDir(special.Value.File, "");
            if (outPath is not null && Download(special.Value.Url, outPath))
            {
                Log.Info("壁纸已下载(官方源): " + special.Value.File);
                return outPath;
            }
        }

        var baseName = exe.ToLowerInvariant().EndsWith(".exe") ? exe[..^4] : exe;
        var queries = new List<string>();
        var seen = new HashSet<string>();
        void AddQuery(string? n)
        {
            if (string.IsNullOrWhiteSpace(n) || !seen.Add(n!)) return;
            queries.Add(n + " 游戏 壁纸 高清");
        }

        var zh = SteamZhName(displayName ?? baseName);
        AddQuery(zh);
        AddQuery(displayName);
        AddQuery(baseName);
        if (!string.IsNullOrWhiteSpace(displayName)) queries.Add(displayName + " wallpaper 4k");

        var target = ResolveInWallDir(exe, ".jpg");
        if (target is null) return null;
        foreach (var q in queries)
        {
            var urls = BingImages(q);
            if (urls.Count > 0 && FetchFirst(urls, target))
            {
                Log.Info($"壁纸已下载: {q} -> {exe}.jpg");
                return target;
            }
        }
        return null;
    }

    static string? SteamZhName(string name)
    {
        try
        {
            var url = "https://store.steampowered.com/api/storesearch/?term=" +
                      WebUtility.UrlEncode(name) + "&l=schinese&cc=cn";
            var txt = Get(url);
            var node = JsonNode.Parse(txt) as JsonObject;
            if (node?["items"] is JsonArray items && items.Count > 0 && items[0] is JsonObject o)
                return o["name"]?.GetValue<string>();
        }
        catch { }
        return null;
    }

    static string Get(string url)
    {
        using var req = new HttpRequestMessage(HttpMethod.Get, url);
        req.Headers.TryAddWithoutValidation("User-Agent", Ua);
        using var resp = Http.Send(req);
        resp.EnsureSuccessStatusCode();
        using var sr = new StreamReader(resp.Content.ReadAsStream(), Encoding.UTF8);
        return sr.ReadToEnd();
    }

    static readonly Regex RxMeta = new("m=\"(\\{.*?\\})\"", RegexOptions.Compiled);

    static List<string> BingImages(string query, int n = 30)
    {
        var outl = new List<string>();
        try
        {
            var url = $"https://cn.bing.com/images/search?q={WebUtility.UrlEncode(query)}&first=1&count={n}";
            var src = Get(url);
            foreach (Match m in RxMeta.Matches(src))
            {
                try
                {
                    var json = WebUtility.HtmlDecode(m.Groups[1].Value);
                    var node = JsonNode.Parse(json) as JsonObject;
                    var murl = node?["murl"]?.GetValue<string>();
                    if (!string.IsNullOrEmpty(murl)) outl.Add(murl);
                }
                catch { }
            }
        }
        catch (Exception e) { Log.Warn("Bing 搜图失败: " + e.Message); }
        return outl;
    }

    static bool FetchFirst(List<string> urls, string outPath)
    {
        foreach (var u in urls.Take(26))
        {
            try
            {
                using var req = new HttpRequestMessage(HttpMethod.Get, u);
                req.Headers.TryAddWithoutValidation("User-Agent", Ua);
                req.Headers.TryAddWithoutValidation("Referer", "https://cn.bing.com/");
                using var resp = Http.Send(req);
                if (!resp.IsSuccessStatusCode) continue;
                var data = resp.Content.ReadAsByteArrayAsync().GetAwaiter().GetResult();
                if (data.Length < 60 * 1024) continue;     // 太小的不当壁纸

                using var ms = new MemoryStream(data);
                using var img = Image.FromStream(ms);
                int w = img.Width, h = img.Height;
                double ratio = w / (double)h;
                if (w < 1280 || ratio < 1.2 || ratio > 2.4) continue;   // 要横版

                int nw = w > 1600 ? 1600 : w;
                int nh = (int)Math.Round(h * nw / (double)w);
                using var bmp = new Bitmap(nw, nh, PixelFormat.Format24bppRgb);
                using (var g = Graphics.FromImage(bmp))
                {
                    g.InterpolationMode = InterpolationMode.HighQualityBilinear;
                    g.DrawImage(img, 0, 0, nw, nh);
                }
                var enc = ImageCodecInfo.GetImageEncoders().First(c => c.FormatID == ImageFormat.Jpeg.Guid);
                using var pars = new EncoderParameters(1);
                pars.Param[0] = new EncoderParameter(System.Drawing.Imaging.Encoder.Quality, 80L);
                bmp.Save(outPath, enc, pars);
                return true;
            }
            catch { }
        }
        return false;
    }

    static bool Download(string url, string outPath)
    {
        try
        {
            using var req = new HttpRequestMessage(HttpMethod.Get, url);
            req.Headers.TryAddWithoutValidation("User-Agent", Ua);
            using var resp = Http.Send(req);
            if (!resp.IsSuccessStatusCode) return false;
            var data = resp.Content.ReadAsByteArrayAsync().GetAwaiter().GetResult();
            if (data.Length < 1024) return false;
            // 单文件大小上限（settings.json 的 max_file_mb，默认 10MB）：远程图床给多大的包都不能照单全收落盘
            if (data.Length > AppSettings.MaxFileMb * 1024 * 1024)
            {
                Log.Warn($"壁纸下载超过大小上限 {AppSettings.MaxFileMb}MB，已丢弃: {url}");
                return false;
            }
            File.WriteAllBytes(outPath, data);
            return true;
        }
        catch (Exception e)
        {
            Log.Warn("壁纸下载失败: " + e.Message);
            return false;
        }
    }
}
