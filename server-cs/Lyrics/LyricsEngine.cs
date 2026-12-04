using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text;
using System.Text.RegularExpressions;
using Microsoft.Data.Sqlite;
using MonitorX.Core;
using MonitorX.Media;

namespace MonitorX.Lyrics;

/// <summary>
/// 歌词：洛雪单源（规格 §3.4）。
/// 1) lx.data.db 里的 lxlyric 增强歌词 → 逐字（字级时间与播放同源，最准）
/// 2) 洛雪 /lyric 的行级 LRC → 行级 + 前端均分兜底
/// 3) 都没有 → 无歌词
/// 网易云 / lrclib 分支已按规格删除（那是切歌进度冻结 25 秒的根因）。
/// </summary>
public static class LyricsEngine
{
    public const int LrcKeep = 60;

    public sealed class Doc
    {
        public List<(double T, string Text)> Lines = new();
        public List<int[]>? Words;      // 每字相对行首的百分秒（末尾多一个「整行结束」）
        public List<int[]>? Durs;       // 每字真实演唱时长（百分秒）
        public string? Src;
    }

    // key → 文档；四个字典同生同死
    static readonly Dictionary<string, Doc> Cache = new();
    static readonly Dictionary<string, double> FailAt = new();
    static readonly object Gate = new();

    /// <summary>当前这首歌的整首歌词文档（不进 1 Hz 推送包，前端按 rev 变化来取）。</summary>
    public static string? DocKey;
    public static List<(double T, string Text)> DocLines = new();
    public static List<int[]>? DocWords;
    public static List<int[]>? DocDurs;
    public static string? DocSrc;
    public static int DocRev;

    public static void Snapshot(out string? key, out int lines, out int rev)
    {
        lock (Gate) { key = DocKey; lines = DocLines.Count; rev = DocRev; }
    }

    public static string DocJson()
    {
        lock (Gate)
        {
            var sb = new StringBuilder(4096);
            sb.Append('{');
            sb.Append("\"key\":");
            State.AppendString(sb, DocKey);
            sb.Append(",\"lrc\":[");
            for (int i = 0; i < DocLines.Count; i++)
            {
                if (i > 0) sb.Append(',');
                sb.Append('[').Append(DocLines[i].T.ToString("0.###", System.Globalization.CultureInfo.InvariantCulture));
                sb.Append(',');
                State.AppendString(sb, DocLines[i].Text);
                sb.Append(']');
            }
            sb.Append("],\"w\":");
            AppendMatrix(sb, DocWords);
            sb.Append(",\"wd\":");
            AppendMatrix(sb, DocDurs);
            sb.Append(",\"lsrc\":");
            State.AppendString(sb, DocSrc);
            sb.Append(",\"rev\":").Append(DocRev);
            sb.Append('}');
            return sb.ToString();
        }
    }

    static void AppendMatrix(StringBuilder sb, List<int[]>? m)
    {
        if (m is null) { sb.Append("null"); return; }
        sb.Append('[');
        for (int i = 0; i < m.Count; i++)
        {
            if (i > 0) sb.Append(',');
            var row = m[i];
            if (row is null) { sb.Append("null"); continue; }
            sb.Append('[');
            for (int j = 0; j < row.Length; j++)
            {
                if (j > 0) sb.Append(',');
                sb.Append(row[j]);
            }
            sb.Append(']');
        }
        sb.Append(']');
    }

    static void Put(string key, Doc doc)
    {
        lock (Gate)
        {
            Cache[key] = doc;
            while (Cache.Count > LrcKeep)
            {
                var oldest = Cache.Keys.First();
                Cache.Remove(oldest);
                FailAt.Remove(oldest);
            }
        }
    }

    static Doc? Get(string key)
    {
        lock (Gate) return Cache.TryGetValue(key, out var d) ? d : null;
    }

    // ── 解析 ──────────────────────────────────────────

    static readonly Regex RxLrcStamp = new(@"\[(\d+):(\d+(?:\.\d+)?)\]", RegexOptions.Compiled);
    static readonly Regex RxOffset = new(@"\[offset:\s*(-?\d+)\]", RegexOptions.Compiled);
    static readonly Regex RxYrcHead = new(@"^\[(\d+),(\d+)\]", RegexOptions.Compiled);
    static readonly Regex RxYrcPart = new(@"\((\d+),(\d+),-?\d+\)([^()]*)", RegexOptions.Compiled);
    static readonly Regex RxLxHead = new(@"^\[(\d+):(\d+)(?:[.:](\d+))?\]", RegexOptions.Compiled);
    static readonly Regex RxLxPart = new(@"<(\d+),(\d+)>([^<]*)", RegexOptions.Compiled);
    static readonly Regex RxCredit = new(@"^([^:：]{1,24})[:：]\s*\S", RegexOptions.Compiled);
    static readonly Regex RxBracket = new(@"[\(（\[【].*?[\)）\]】]", RegexOptions.Compiled);
    static readonly Regex RxSpace = new(@"\s+", RegexOptions.Compiled);
    static readonly Regex RxTag = new(@"^\[[^\]]*\]", RegexOptions.Compiled);
    static readonly Regex RxAngle = new(@"<[^>]*>", RegexOptions.Compiled);

    static readonly string[] CreditWords =
    {
        "作词", "作詞", "作曲", "编曲", "編曲", "制作", "製作", "监制", "監製", "出品", "发行", "發行",
        "和声", "和聲", "混音", "录音", "錄音", "母带", "母帶", "吉他", "贝斯", "貝斯", "弦乐", "弦樂",
        "键盘", "鍵盤", "人声", "配唱", "统筹", "企划", "设计", "后期", "原唱", "演唱", "翻唱",
        "策划", "策劃", "营销", "營銷", "推广", "推廣", "总监", "總監", "版权", "版權", "视觉", "視覺",
        "封面", "宣发", "宣發", "商务", "商務", "经纪", "經紀", "唱片", "工作室", "op", "sp",
        "鼓", "打击", "打擊", "大提琴", "小提琴", "中提琴", "低音提琴", "钢琴", "鋼琴", "手风琴",
        "长笛", "長笛", "口琴", "萨克斯", "薩克斯", "小号", "小號", "长号", "長號", "竖琴", "豎琴",
        "二胡", "古筝", "古箏", "琵琶", "笛子", "洞箫", "洞簫", "合唱", "管弦", "乐手", "樂手", "演奏",
        "配器", "音效", "合成", "program", "arranger", "composer", "lyricist", "guitar", "bass",
        "drum", "piano", "strings", "mixing", "mastering", "vocal",
    };

    /// <summary>「角色 : 人名」这种制作人员行，上屏是噪音。</summary>
    public static bool IsCredit(string text)
    {
        var m = RxCredit.Match((text ?? "").Trim());
        if (!m.Success) return false;
        var head = m.Groups[1].Value.Trim();
        if (head is "词" or "曲" or "詞" or "OP" or "SP" or "op" or "sp") return true;
        var hl = head.ToLowerInvariant();
        if ((hl.StartsWith("词") || hl.StartsWith("曲") || hl.StartsWith("詞")) && hl.Length <= 24)
            return true;
        return CreditWords.Any(w => hl.Contains(w, StringComparison.Ordinal));
    }

    public static string Norm(string? t)
    {
        t = RxBracket.Replace(t ?? "", "");
        return RxSpace.Replace(t, "").ToLowerInvariant();
    }

    public static List<(double, string)> ParseLrc(string lrc)
    {
        var outl = new List<(double, string)>();
        foreach (var line in (lrc ?? "").Split('\n'))
        {
            var stamps = RxLrcStamp.Matches(line);
            if (stamps.Count == 0) continue;
            int cut = line.LastIndexOf(']');
            var txt = cut >= 0 ? line[(cut + 1)..].Trim() : line.Trim();
            if (txt.Length == 0) continue;
            if (IsCredit(txt)) continue;
            foreach (Match m in stamps)
            {
                double sec = int.Parse(m.Groups[1].Value) * 60 + double.Parse(
                    m.Groups[2].Value, System.Globalization.CultureInfo.InvariantCulture);
                outl.Add((sec, txt));
            }
        }
        outl.Sort((a, b) => a.Item1.CompareTo(b.Item1));
        return outl;
    }

    /// <summary>LRC 头里的 [offset:N]（毫秒），正数表示歌词提前。</summary>
    public static List<(double, string)> ApplyOffset(List<(double, string)> lines, string raw)
    {
        var m = RxOffset.Match(raw ?? "");
        if (!m.Success) return lines;
        double off = int.Parse(m.Groups[1].Value) / 1000.0;
        if (Math.Abs(off) < 0.01) return lines;
        for (int i = 0; i < lines.Count; i++)
            lines[i] = (Math.Max(0.0, lines[i].Item1 - off), lines[i].Item2);
        return lines;
    }

    /// <summary>网易云 yrc / lx 转换后的 yrc → (行, 逐字偏移, 逐字时长)。</summary>
    public static (List<(double, string)> Lines, List<int[]> Words, List<int[]> Durs) ParseYrc(string raw)
    {
        var lines = new List<(double, string)>();
        var words = new List<int[]>();
        var durs = new List<int[]>();

        foreach (var line in (raw ?? "").Split('\n'))
        {
            var m = RxYrcHead.Match(line);
            if (!m.Success) continue;
            int t0 = int.Parse(m.Groups[1].Value);
            int lineDur = int.Parse(m.Groups[2].Value);
            var rest = line[m.Length..];

            var parts = new List<(int St, int Du, string Txt)>();
            var head = rest.Split('(')[0];
            if (head.Trim().Length > 0) parts.Add((t0, 0, head));
            foreach (Match pm in RxYrcPart.Matches(rest))
            {
                parts.Add((int.Parse(pm.Groups[1].Value), int.Parse(pm.Groups[2].Value), pm.Groups[3].Value));
            }

            // 丢掉纯空白的首尾块，中间的空格要保留（"Di li li" 全靠它）
            while (parts.Count > 0 && parts[0].Txt.Trim().Length == 0) parts.RemoveAt(0);
            while (parts.Count > 0 && parts[^1].Txt.Trim().Length == 0) parts.RemoveAt(parts.Count - 1);
            if (parts.Count == 0) continue;

            var joined = string.Concat(parts.Select(p => p.Txt));
            if (IsCredit(joined)) continue;

            var chars = new StringBuilder();
            var rel = new List<int>();
            var dur = new List<int>();
            foreach (var p in parts)
            {
                int n = p.Txt.Length;
                if (n <= 1)
                {
                    chars.Append(p.Txt);
                    rel.Add((int)Math.Round((p.St - t0) / 10.0, MidpointRounding.AwayFromZero));
                    dur.Add((int)Math.Round(p.Du / 10.0, MidpointRounding.AwayFromZero));
                }
                else
                {
                    double step = p.Du > 0 ? p.Du / (double)n : 0;
                    for (int j = 0; j < n; j++)
                    {
                        chars.Append(p.Txt[j]);
                        rel.Add((int)Math.Round((p.St + step * j - t0) / 10.0, MidpointRounding.AwayFromZero));
                        dur.Add((int)Math.Round(step / 10.0, MidpointRounding.AwayFromZero));
                    }
                }
            }

            lines.Add((t0 / 1000.0, chars.ToString()));
            // 末尾多带一个「整行结束」的偏移：否则末字会一直拖到下一句
            double end = lineDur > 0 ? lineDur / 10.0 : (rel.Count > 0 ? rel[^1] + 30 : 30);
            rel.Add((int)Math.Round(Math.Max(end, (rel.Count > 0 ? rel[^1] : 0) + 10),
                                    MidpointRounding.AwayFromZero));
            words.Add(rel.ToArray());
            durs.Add(dur.ToArray());
        }

        if (lines.Count > 0)
        {
            var order = Enumerable.Range(0, lines.Count).OrderBy(i => lines[i].Item1).ToArray();
            lines = order.Select(i => lines[i]).ToList();
            words = order.Select(i => words[i]).ToList();
            durs = order.Select(i => durs[i]).ToList();
        }
        return (lines, words, durs);
    }

    /// <summary>
    /// lx 增强歌词（lxlyric）→ yrc 文本，之后复用 ParseYrc 的全部后处理。
    /// 行头 [mm:ss.xxx]（可带 [offset:]），每字 &lt;起点ms相对行首,时长ms&gt;字。
    /// </summary>
    public static string LxLyricToYrc(string raw)
    {
        var sb = new StringBuilder(raw.Length + 256);
        int off = 0;
        var mo = RxOffset.Match(raw ?? "");
        if (mo.Success) off = int.Parse(mo.Groups[1].Value);

        foreach (var line in (raw ?? "").Split('\n'))
        {
            var m = RxLxHead.Match(line);
            if (!m.Success) continue;
            var frac = m.Groups[3].Success ? m.Groups[3].Value : "";
            frac = (frac + "000")[..3];
            int t0 = int.Parse(m.Groups[1].Value) * 60000 + int.Parse(m.Groups[2].Value) * 1000 + int.Parse(frac);
            t0 = Math.Max(0, t0 - off);

            var rest = line[m.Length..];
            var parts = new List<(int St, int Du, string Txt)>();
            foreach (Match pm in RxLxPart.Matches(rest))
                parts.Add((int.Parse(pm.Groups[1].Value), int.Parse(pm.Groups[2].Value), pm.Groups[3].Value));

            while (parts.Count > 0 && parts[0].Txt.Trim().Length == 0) parts.RemoveAt(0);
            while (parts.Count > 0 && parts[^1].Txt.Trim().Length == 0) parts.RemoveAt(parts.Count - 1);
            if (parts.Count == 0) continue;
            if (IsCredit(string.Concat(parts.Select(p => p.Txt)))) continue;

            int s0 = parts[0].St;
            int end = parts.Max(p => p.St + p.Du);
            sb.Append('[').Append(t0 + s0).Append(',').Append(Math.Max(end - s0, 100)).Append(']');
            foreach (var p in parts)
            {
                sb.Append('(').Append(t0 + p.St).Append(',').Append(p.Du).Append(",0)").Append(p.Txt);
            }
            sb.Append('\n');
        }
        return sb.ToString();
    }

    /// <summary>
    /// 读洛雪本地缓存的增强歌词。缓存条目不一定有 [ti:] 标签（QQ 源就没有），
    /// 所以用前几行歌词文本匹配歌名+歌手。
    /// </summary>
    public static string? LxEnhanced(string title, string artist)
    {
        var db = Paths.LxDbFile;
        if (!File.Exists(db)) return null;

        List<string> rows = new();
        try
        {
            var cs = new SqliteConnectionStringBuilder
            {
                DataSource = db,
                Mode = SqliteOpenMode.ReadOnly,
                DefaultTimeout = 1,
                Pooling = false,
            }.ToString();

            using var con = new SqliteConnection(cs);
            con.Open();
            using (var pragma = con.CreateCommand())
            {
                pragma.CommandText = "PRAGMA busy_timeout=500";
                pragma.ExecuteNonQuery();
            }
            using var cmd = con.CreateCommand();
            cmd.CommandText = "select text from lyric where type = $type order by rowid desc";
            // 全仓唯一的 SQL：即便是字面量也走参数化，杜绝以后改成拼字符串的口子
            cmd.Parameters.AddWithValue("$type", "lxlyric");
            using var rd = cmd.ExecuteReader();
            while (rd.Read())
            {
                if (rd.IsDBNull(0)) continue;
                rows.Add(rd.GetString(0));
            }
        }
        catch (Exception e)
        {
            Log.Warn("lx.data.db 读取失败（洛雪没装/被占用）: " + e.Message);
            return null;
        }

        var wantT = Norm(title);
        var wantA = Norm(artist);

        foreach (var b64 in rows)
        {
            string raw;
            try
            {
                raw = Encoding.UTF8.GetString(Convert.FromBase64String(b64.Trim()));
            }
            catch { continue; }

            var ls = FirstLines(raw, 6);
            if (ls.Count == 0) continue;
            var head2 = Norm(string.Concat(ls.Take(2)));
            var head6 = Norm(string.Concat(ls));
            if (wantT.Length == 0 || !head2.Contains(wantT, StringComparison.Ordinal)) continue;
            if (wantA.Length > 0 && !head6.Contains(wantA, StringComparison.Ordinal)) continue;
            return LxLyricToYrc(raw);
        }
        return null;
    }

    static List<string> FirstLines(string raw, int max)
    {
        var ls = new List<string>();
        foreach (var ln in raw.Split('\n'))
        {
            if (!ln.Contains('<')) continue;
            var t = RxAngle.Replace(RxTag.Replace(ln, ""), "").Trim();
            if (t.Length > 0) ls.Add(t);
            if (ls.Count >= max) break;
        }
        return ls;
    }

    static readonly HttpClient Http = new() { Timeout = TimeSpan.FromSeconds(3) };

    /// <summary>洛雪当前这首歌的歌词原文（就是它自己上屏那份，时间轴与播放必然一致）。</summary>
    public static string LxLyricRaw()
    {
        try
        {
            using var cts = new System.Threading.CancellationTokenSource(1500);
            return Http.GetStringAsync($"http://127.0.0.1:{LxApi.Port}/lyric", cts.Token)
                       .GetAwaiter().GetResult();
        }
        catch { return ""; }
    }

    /// <summary>降级顺序：lx 逐字 → 洛雪行级 → 无歌词。</summary>
    public static Doc Fetch(string title, string artist)
    {
        var key = (title + "|" + artist).ToLowerInvariant();
        var cached = Get(key);
        if (cached is not null) return cached;

        lock (Gate)
        {
            if (FailAt.TryGetValue(key, out var at) && State.Now() - at < 600)
                return new Doc { Src = "无歌词" };
        }

        // 1) lx 自己缓存的逐字歌词
        try
        {
            var lxk = LxEnhanced(title, artist);
            if (!string.IsNullOrEmpty(lxk))
            {
                var (yl, yw, ywd) = ParseYrc(lxk);
                if (yl.Count >= 5)
                {
                    var doc = new Doc { Lines = yl, Words = yw, Durs = ywd, Src = "lx 逐字" };
                    Put(key, doc);
                    Log.Info($"歌词用 lx 缓存逐字: {title} - {artist} ({yl.Count} 行)");
                    return doc;
                }
            }
        }
        catch (Exception e) { Log.Warn("lx 逐字解析失败: " + e.Message); }

        // 2) 洛雪自带歌词（行级）
        try
        {
            var raw = LxLyricRaw();
            var lines = ApplyOffset(ParseLrc(raw), raw);
            var wantT = Norm(title);
            lines = lines.Where(ln =>
                !(ln.Item1 < 12 && wantT.Length > 0 &&
                  Norm(ln.Item2.Split(" - ")[0]) == wantT)).ToList();

            if (lines.Count >= 5)
            {
                var doc = new Doc { Lines = lines, Src = "洛雪行" };
                Put(key, doc);
                Log.Info($"歌词用洛雪自带: {title} - {artist} ({lines.Count} 行，无逐字)");
                return doc;
            }
        }
        catch (Exception e) { Log.Warn("洛雪歌词解析失败: " + e.Message); }

        // 3) 都没有
        var empty = new Doc { Src = "无歌词" };
        Put(key, empty);
        lock (Gate) FailAt[key] = State.Now();
        Log.Info($"lyrics empty: {title} - {artist}");
        return empty;
    }

    /// <summary>切歌时排队；结果回来时若已切歌就丢弃。</summary>
    public static void OnSongChanged(string title, string artist)
    {
        var key = title + "|" + artist;
        System.Threading.Tasks.Task.Run(() =>
        {
            try
            {
                var doc = Fetch(title, artist);
                lock (Gate)
                {
                    if (_currentSongKey != key) return;   // 期间已切歌，这份结果没人要
                }
                SetDoc(key, doc);
            }
            catch (Exception e) { Log.Warn("歌词抓取失败: " + e.Message); }
        });
    }

    /// <summary>把抓好的文档挂成「当前这首歌」，rev+1 通知前端来取。</summary>
    public static void SetDoc(string key, Doc doc)
    {
        lock (Gate)
        {
            DocKey = key;
            DocLines = doc.Lines;
            DocWords = doc.Words;
            DocDurs = doc.Durs;
            DocSrc = doc.Src;
            DocRev++;
        }
    }

    static string? _currentSongKey;

    public static void SetCurrentSong(string key)
    {
        lock (Gate) _currentSongKey = key;
    }

    /// <summary>/api/lyrics 只在这首歌的文档已就绪时才给 200，否则 404（前端保留上一屏）。</summary>
    public static bool Matches(string? musicKey)
    {
        lock (Gate)
        {
            if (string.IsNullOrEmpty(DocKey)) return false;
            if (string.IsNullOrEmpty(musicKey)) return true;
            return string.Equals(DocKey, musicKey, StringComparison.OrdinalIgnoreCase);
        }
    }
}
