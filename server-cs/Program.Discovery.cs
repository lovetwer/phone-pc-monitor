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
    /// 局域网自动发现（规格 §3.5）：没有 adb 传不进 --es server，所以服务端主动广播，
    /// APP 监听后弹一次配对引导（PairActivity.java:159-161 已经在听 8125）。
    ///
    /// 包格式按手机解析方 Discovery.java:77-83 冻结（R3，字段名一个都不能改）：
    ///   {"app":"monitorx","ip":...,"port":...,"ws_port":...,"pairHint":...}
    /// hostname 是这次补的：配对页要显示机器名，字段基线里也已有（monitor_server.py:126）。
    /// 基线 monitor_server.py 并没有这个线程（全文 grep 8125/udp 只有 lan_ip() 里
    /// 那句探网卡用的 SOCK_DGRAM），所以这里是按规格 §3.5 + 手机侧现有监听端补齐。
    ///
    /// 两件事：① 每 3 秒定向子网广播 + 255.255.255.255，覆盖多网卡；
    ///        ② 谁往这个端口发查询就单播回一帧 —— AP 屏蔽定向广播时手机还能自己问出来。
    /// </summary>
    static void Discovery(string lanIp)
    {
        UdpClient udp;
        try
        {
            udp = new UdpClient(DiscoveryPort);   // 绑上才能同时收查询
            udp.EnableBroadcast = true;
            udp.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.Broadcast, true);
        }
        catch (Exception e)
        {
            // 端口被别的实例占了也照样能活：广播用临时端口再试一次，只是不再应答查询
            Log.Warn($"UDP {DiscoveryPort} 绑定失败，退回纯广播: {e.Message}");
            try { udp = new UdpClient { EnableBroadcast = true }; }
            catch (Exception e2) { Log.Warn("UDP 发现广播不可用: " + e2.Message); return; }
        }

        using (udp)
        {
            udp.Client.ReceiveTimeout = 900;
            long lastBeat = 0;
            Log.Info($"发现信标: UDP {DiscoveryPort}（ip={(string.IsNullOrEmpty(lanIp) ? "待识别" : lanIp)} port={HttpPort} ws_port={WsPort}）");

            while (true)
            {
                try
                {
                    var now = Environment.TickCount64;
                    if (now - lastBeat >= 3000)
                    {
                        lastBeat = now;
                        if (string.IsNullOrEmpty(lanIp)) lanIp = LanIp.Detect();   // 启动时没网卡不代表一直没有
                        var payload = Encoding.UTF8.GetBytes(Beacon(lanIp));
                        foreach (var dst in BroadcastTargets(lanIp))
                        {
                            try { udp.Send(payload, payload.Length, dst); } catch { }
                        }
                    }

                    // 应答查询。自己的广播会回环进来，所以「已经是信标」的包一律不回，
                    // 否则信标→应答→信标 会自激。
                    try
                    {
                        var ep = new IPEndPoint(IPAddress.Any, 0);
                        var got = udp.Receive(ref ep);
                        // 自激靠 IsQuery 挡（信标一定带 "ip"，不会被当成查询）；
                        // 本机 adb reverse / 诊断脚本发查询是要允许的。
                        if (got.Length is > 0 and <= 512 && IsQuery(got))
                        {
                            var reply = Encoding.UTF8.GetBytes(Beacon(lanIp));
                            udp.Send(reply, reply.Length, ep);
                        }
                    }
                    catch (SocketException se)
                        when (se.SocketErrorCode is SocketError.TimedOut or SocketError.Interrupted)
                    { }
                }
                catch (ThreadInterruptedException) { break; }
                catch (Exception e)
                {
                    Log.Warn("发现线程异常: " + e.Message);
                    Thread.Sleep(2000);
                }
            }
        }
    }

    /// <summary>信标 JSON。走序列化，别手拼 —— 机器名里带引号就会把包弄坏。</summary>
    static string Beacon(string ip) => new JsonObject
    {
        ["app"] = "monitorx",
        ["ip"] = ip,
        ["port"] = HttpPort,
        ["ws_port"] = WsPort,
        ["pairHint"] = "见托盘菜单",
        ["hostname"] = State.HostName,
    }.ToJsonString();

    /// <summary>查询 = 认得 monitorx 且不是信标本身（信标一定带 "ip"）。</summary>
    static bool IsQuery(byte[] raw)
    {
        var txt = Encoding.UTF8.GetString(raw);
        return txt.Contains("monitorx", StringComparison.OrdinalIgnoreCase)
               && !txt.Contains("\"ip\"", StringComparison.Ordinal);
    }

    /// <summary>本机能广播到的目的地址：每块在用的网卡各算一遍，再加全局广播，去重。</summary>
    static List<IPEndPoint> BroadcastTargets(string lanIp)
    {
        var list = new List<IPEndPoint>();
        void Add(string ip)
        {
            if (string.IsNullOrEmpty(ip) || !IPAddress.TryParse(ip, out var a)) return;
            if (list.Any(x => x.Address.Equals(a))) return;
            list.Add(new IPEndPoint(a, DiscoveryPort));
        }

        try
        {
            foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up) continue;
                if (ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                foreach (var ua in ni.GetIPProperties().UnicastAddresses)
                {
                    if (ua.Address.AddressFamily != AddressFamily.InterNetwork) continue;
                    var b = ua.Address.GetAddressBytes();
                    if (b[0] == 127 || b[0] == 169 && b[1] == 254) continue;
                    if (ua.IPv4Mask is { } m && m.AddressFamily == AddressFamily.InterNetwork)
                    {
                        var ab = ua.Address.GetAddressBytes(); var mb = m.GetAddressBytes();
                        var br = new byte[4];
                        for (int i = 0; i < 4; i++) br[i] = (byte)(ab[i] | ~mb[i]);
                        Add(new IPAddress(br).ToString());
                    }
                }
            }
        }
        catch { }

        if (!string.IsNullOrEmpty(lanIp)) Add(LanIp.BroadcastOf(lanIp));
        Add("255.255.255.255");
        return list;
    }
}
