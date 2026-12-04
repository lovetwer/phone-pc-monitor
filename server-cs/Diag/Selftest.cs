using System;
using System.Collections.Generic;
using System.Text;
using MonitorX.Audio;
using MonitorX.Collect;
using MonitorX.Core;
using MonitorX.Game;
using MonitorX.Lyrics;
using MonitorX.Media;
using MonitorX.Net;

namespace MonitorX.Diag;

/// <summary>
/// /api/selftest：把「数字不动」变成「哪一路断了」（规格 §5.3）。
/// 这一页的存在理由就是静默降级——旧版三条 P0 bug 全是静默 print。
/// </summary>
public static class Selftest
{
    public static string Json(
        double bootAt, string lanIp, int port, int wsPort, WsHub hub,
        HardwareSensors sensors, string version)
    {
        var now = State.Now();
        var sb = new StringBuilder(1024);
        sb.Append('{');

        sb.Append("\"up_s\":").Append((long)Math.Round(now - bootAt));
        sb.Append(",\"lan_ip\":");
        State.AppendString(sb, lanIp);
        sb.Append(",\"port\":").Append(port);
        sb.Append(",\"ws_port\":").Append(wsPort);
        sb.Append(",\"ws_clients\":").Append(hub.Count);

        sb.Append(",\"threads\":{");
        bool first = true;
        foreach (var kv in Workers.Status())
        {
            if (!first) sb.Append(',');
            first = false;
            State.AppendString(sb, kv.Key);
            sb.Append(':').Append(kv.Value ? "true" : "false");
        }
        sb.Append('}');

        sb.Append(",\"restarts\":{}");

        sb.Append(",\"src\":{");
        sb.Append("\"psutil\":");
        AppendAge(sb, (State.Get("ts") as double?) ?? 0);
        sb.Append(",\"lhm\":");
        AppendAge(sb, sensors.LastOkAt);
        sb.Append(",\"smtc\":");
        AppendAge(sb, Src.Smtc);
        sb.Append(",\"lx\":");
        AppendAge(sb, LxApi.LastOkAt);
        sb.Append(",\"pm\":");
        AppendAge(sb, Src.Pm);
        sb.Append(",\"spec\":");
        AppendAge(sb, Src.Spec);
        sb.Append('}');

        bool hasMusic;
        lock (State.Gate) hasMusic = State.Music is not null;
        sb.Append(",\"music\":").Append(hasMusic ? "true" : "false");

        int bands;
        lock (State.SpecGate) bands = State.Spec?.Length ?? 0;
        sb.Append(",\"spec_bands\":").Append(bands);

        sb.Append(",\"power_on\":").Append(string.IsNullOrEmpty(AppSettings.PowerToken) ? "false" : "true");

        sb.Append(",\"ua\":");
        State.AppendString(sb, Src.Ua);

        LyricsEngine.Snapshot(out var lkey, out var llines, out var lrev);
        sb.Append(",\"lyric_key\":");
        State.AppendString(sb, lkey);
        sb.Append(",\"lyric_lines\":").Append(llines);
        sb.Append(",\"lyric_source\":");
        State.AppendString(sb, LyricsEngine.DocSrc);
        sb.Append(",\"lyric_rev\":").Append(lrev);

        sb.Append(",\"lx_port\":").Append(LxApi.Port);
        sb.Append(",\"lx_ok\":").Append(LxApi.Ok ? "true" : "false");

        // 新增字段（规格 §3.1 / §5.3）
        sb.Append(",\"sensor_driver\":");
        State.AppendString(sb, sensors.DriverStatus);
        sb.Append(",\"elevated\":").Append(HardwareSensors.IsElevated ? "true" : "false");
        sb.Append(",\"version\":");
        State.AppendString(sb, version);

        sb.Append(",\"paired_clients\":[");
        var clients = Pairing.PublicClients();
        for (int i = 0; i < clients.Count; i++)
        {
            if (i > 0) sb.Append(',');
            sb.Append(System.Text.Json.JsonSerializer.Serialize(clients[i]));
        }
        sb.Append(']');

        sb.Append(",\"mic\":");
        sb.Append(MicThrough.PublicJson());

        sb.Append(",\"presentmon\":").Append(PresentMon.Running ? "true" : "false");
        sb.Append('}');
        return sb.ToString();
    }

    static void AppendAge(StringBuilder sb, double ts)
    {
        if (ts <= 0) { sb.Append("null"); return; }
        sb.Append(Math.Round(State.Now() - ts, 1).ToString("0.#", System.Globalization.CultureInfo.InvariantCulture));
    }
}
