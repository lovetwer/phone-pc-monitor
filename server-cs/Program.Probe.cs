using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;
using System.Text.Json.Nodes;
using System.Threading;
using MonitorX.Core;
using MonitorX.Game;
using MonitorX.Lyrics;
using MonitorX.Media;

namespace MonitorX;

/// <summary>Program 的分部文件：由 Program.cs 机械拆出，只搬代码不改行为。</summary>
internal static partial class Program
{
    /// <summary>
    /// 歌词链路自检：--lyrics-probe="歌名|歌手"
    /// 打印命中来源、行数、逐字命中行数，以及前 3 行的时间轴。
    /// </summary>
    static void ProbeLyrics(string arg)
    {
        var parts = arg.Split('|');
        var title = parts[0].Trim();
        var artist = parts.Length > 1 ? parts[1].Trim() : "";

        Console.WriteLine($"歌名: {title}");
        Console.WriteLine($"歌手: {artist}");
        Console.WriteLine($"lx.data.db: {(File.Exists(Paths.LxDbFile) ? Paths.LxDbFile : "不存在")}");

        var enhanced = LyricsEngine.LxEnhanced(title, artist);
        Console.WriteLine($"lx 缓存逐字: {(enhanced is null ? "未命中" : enhanced.Length + " 字节 yrc")}");

        var doc = LyricsEngine.Fetch(title, artist);
        Console.WriteLine($"来源: {doc.Src}");
        Console.WriteLine($"行数: {doc.Lines.Count}");
        if (doc.Words is not null)
            Console.WriteLine($"逐字行数: {doc.Words.Count(w => w is { Length: > 0 })}");
        LyricsEngine.SetDoc(title + "|" + artist, doc);
        var json = LyricsEngine.DocJson();
        Console.WriteLine($"文档 JSON: {json.Length} 字节，前 220 字符：");
        Console.WriteLine("  " + json[..Math.Min(220, json.Length)]);

        for (int i = 0; i < Math.Min(3, doc.Lines.Count); i++)
        {
            var (t, txt) = doc.Lines[i];
            var w = doc.Words is not null && i < doc.Words.Count ? string.Join(",", doc.Words[i]) : "-";
            Console.WriteLine($"  [{t,7:0.000}] {txt}   w={w}");
        }
    }
}
