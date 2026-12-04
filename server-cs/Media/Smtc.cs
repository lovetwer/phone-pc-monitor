using System;
using System.Collections.Generic;
using System.Linq;
using System.Runtime.InteropServices;
using System.Threading.Tasks;
using MonitorX.Core;
using Windows.Media.Control;
using Windows.Storage.Streams;

namespace MonitorX.Media;

/// <summary>
/// Windows 媒体会话（SMTC）封装。规格 §4.2 Media.Smtc。
/// 只认音乐类应用：浏览器放视频也会注册 SMTC，不拦的话面板会跟着视频进音乐模式。
/// </summary>
public sealed class SmtcSource
{
    static readonly string[] Allow =
    {
        "lx-music", "lxmusic", "toside",           // 洛雪（cn.toside.music.desktop）
        "cloudmusic", "netease",
        "qqmusic", "kugou", "kuwo", "migu",
        "foobar", "aimp", "musicbee", "spotify",
    };

    GlobalSystemMediaTransportControlsSessionManager? _mgr;

    public bool Connected => _mgr is not null;
    public double LastOkAt { get; private set; }

    public void Reset()
    {
        _mgr = null;
    }

    public async Task<bool> EnsureAsync()
    {
        try
        {
            _mgr = await GlobalSystemMediaTransportControlsSessionManager.RequestAsync();
            Log.Info("SMTC 媒体控制已连接");
            return true;
        }
        catch (Exception e)
        {
            Log.Warn("SMTC 不可用（音乐退回洛雪开放 API）: " + e.Message);
            _mgr = null;
            return false;
        }
    }

    public static bool IsMusicApp(string? appId)
    {
        if (string.IsNullOrEmpty(appId)) return false;
        var a = appId.ToLowerInvariant();
        return Allow.Any(k => a.Contains(k, StringComparison.Ordinal));
    }

    public List<GlobalSystemMediaTransportControlsSession> Sessions()
    {
        if (_mgr is null) return new List<GlobalSystemMediaTransportControlsSession>();
        try
        {
            return _mgr.GetSessions().ToList();
        }
        catch (Exception e)
        {
            // winrt 已知 bug：长时间运行后事件缓存失效，get_sessions 永远返回空/抛异常
            Log.Warn("SMTC 会话读取失败，重建管理器: " + e.Message);
            _mgr = null;
            return new List<GlobalSystemMediaTransportControlsSession>();
        }
    }

    public bool HasMusicSession(List<GlobalSystemMediaTransportControlsSession> list)
    {
        foreach (var s in list)
        {
            try { if (IsMusicApp(s.SourceAppUserModelId)) return true; } catch { }
        }
        return false;
    }

    /// <summary>优先「正在放」的，否则留一个白名单里的（哪怕暂停，洛雪暂停时也要保住音乐界面）。</summary>
    public static GlobalSystemMediaTransportControlsSession? Pick(
        List<GlobalSystemMediaTransportControlsSession> list)
    {
        GlobalSystemMediaTransportControlsSession? fallback = null;
        foreach (var s in list)
        {
            try
            {
                if (!IsMusicApp(s.SourceAppUserModelId)) continue;
                var st = s.GetPlaybackInfo().PlaybackStatus;
                if (st == GlobalSystemMediaTransportControlsSessionPlaybackStatus.Playing) return s;
                fallback ??= s;
            }
            catch { }
        }
        return fallback;
    }

    public sealed class Snapshot
    {
        public string Title = "";
        public string Artist = "";
        public bool Playing;
        public double Pos;
        public double Dur;
        public string Key => Title + "|" + Artist;
    }

    public async Task<Snapshot?> ReadAsync(GlobalSystemMediaTransportControlsSession sess)
    {
        try
        {
            var props = await sess.TryGetMediaPropertiesAsync();
            var title = (props?.Title ?? "").Trim();
            if (title.Length == 0) return null;
            var tl = sess.GetTimelineProperties();
            var st = sess.GetPlaybackInfo().PlaybackStatus;
            return new Snapshot
            {
                Title = title,
                Artist = (props?.Artist ?? "").Trim(),
                Playing = st == GlobalSystemMediaTransportControlsSessionPlaybackStatus.Playing,
                Pos = tl.Position.TotalSeconds,
                Dur = tl.EndTime.TotalSeconds,
            };
        }
        catch (Exception e)
        {
            Log.Warn("SMTC 读取失败: " + e.Message);
            return null;
        }
    }

    /// <summary>专辑封面。刚切歌时 thumbnail 可能还是 null，失败不要锁死 key。</summary>
    public async Task<(byte[] Bytes, string Ctype)?> ThumbnailAsync(
        GlobalSystemMediaTransportControlsSession sess)
    {
        try
        {
            var props = await sess.TryGetMediaPropertiesAsync();
            if (props?.Thumbnail is null) return null;
            var stream = await props.Thumbnail.OpenReadAsync();
            if (stream is null) return null;
            ulong size = stream.Size;
            if (size == 0 || size > 12UL * 1024 * 1024) return null;
            var reader = new DataReader(stream);
            await reader.LoadAsync((uint)size);
            var buf = new byte[(int)size];
            reader.ReadBytes(buf);
            reader.Dispose();
            var ctype = string.IsNullOrEmpty(stream.ContentType) ? "image/png" : stream.ContentType;
            return (buf, ctype);
        }
        catch (Exception e)
        {
            Log.Warn("封面获取失败: " + e.Message);
            return null;
        }
    }

    public async Task ControlAsync(GlobalSystemMediaTransportControlsSession sess, string action)
    {
        switch (action)
        {
            case "toggle": await sess.TryTogglePlayPauseAsync(); break;
            case "play": await sess.TryPlayAsync(); break;
            case "pause": await sess.TryPauseAsync(); break;
            case "next": await sess.TrySkipNextAsync(); break;
            case "prev": await sess.TrySkipPreviousAsync(); break;
        }
    }

    // ── 系统多媒体键：音量不在 SMTC 里 ──
    const int VK_VOLUME_MUTE = 0xAD;
    const int VK_VOLUME_DOWN = 0xAE;
    const int VK_VOLUME_UP = 0xAF;
    const uint KEYEVENTF_KEYUP = 0x0002;

    [DllImport("user32.dll")]
    static extern void keybd_event(byte vk, byte scan, uint flags, UIntPtr extra);

    public static void VolumeKey(string action)
    {
        if (action == "mute")
        {
            keybd_event(VK_VOLUME_MUTE, 0, 0, UIntPtr.Zero);
            keybd_event(VK_VOLUME_MUTE, 0, KEYEVENTF_KEYUP, UIntPtr.Zero);
            return;
        }
        byte vk = (byte)(action == "vol_up" ? VK_VOLUME_UP : VK_VOLUME_DOWN);
        for (int i = 0; i < 3; i++)
        {
            keybd_event(vk, 0, 0, UIntPtr.Zero);
            keybd_event(vk, 0, KEYEVENTF_KEYUP, UIntPtr.Zero);
            System.Threading.Thread.Sleep(20);
        }
    }
}
