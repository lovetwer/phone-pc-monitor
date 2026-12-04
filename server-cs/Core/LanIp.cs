using System;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;

namespace MonitorX.Core;

public static class LanIp
{
    /// <summary>
    /// 本机对外网卡 IP。取不到就退回第一块 Up 的物理网卡，
    /// 再取不到返回空串（此时只绑 127.0.0.1，adb reverse 仍可用）。
    /// </summary>
    public static string Detect()
    {
        try
        {
            using var s = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
            s.Connect("8.8.8.8", 80);
            if (s.LocalEndPoint is IPEndPoint ep && !IPAddress.IsLoopback(ep.Address))
                return ep.Address.ToString();
        }
        catch { }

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
                    if (b[0] == 169 && b[1] == 254) continue;   // 自动私有地址
                    return ua.Address.ToString();
                }
            }
        }
        catch { }

        return "";
    }

    /// <summary>UDP 广播发现用的子网广播地址（规格 §3.5）。</summary>
    public static string BroadcastOf(string ip)
    {
        try
        {
            var addr = IPAddress.Parse(ip);
            foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up) continue;
                foreach (var ua in ni.GetIPProperties().UnicastAddresses)
                {
                    if (!ua.Address.Equals(addr)) continue;
                    if (ua.IPv4Mask is null) break;
                    var a = addr.GetAddressBytes();
                    var m = ua.IPv4Mask.GetAddressBytes();
                    var b = new byte[4];
                    for (int i = 0; i < 4; i++) b[i] = (byte)(a[i] | (~m[i] & 0xFF));
                    return new IPAddress(b).ToString();
                }
            }
        }
        catch { }
        return "255.255.255.255";
    }
}
