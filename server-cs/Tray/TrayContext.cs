using System;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Windows.Forms;
using MonitorX.Collect;
using MonitorX.Core;

namespace MonitorX.Tray;

/// <summary>
/// 系统托盘窗口（规格 §4.1「壳」）。约 200 行，不上 WinUI。
/// 配对码、局域网地址、日志入口、提权按钮都在这里。
/// </summary>
public sealed class TrayContext : ApplicationContext
{
    readonly NotifyIcon _icon;
    readonly string _lanIp;
    readonly int _port;

    public TrayContext(string lanIp, int port)
    {
        _lanIp = lanIp;
        _port = port;

        var menu = new ContextMenuStrip();

        var head = new ToolStripMenuItem(StatusText()) { Enabled = false };
        menu.Items.Add(head);
        menu.Items.Add(new ToolStripSeparator());

        var pair = new ToolStripMenuItem("配对码: " + Pairing.Code);
        pair.Click += (_, _) =>
        {
            try { Clipboard.SetText(Pairing.Code); } catch { }
            _icon.ShowBalloonTip(3000, "配对码", Pairing.Code + "（已复制）", ToolTipIcon.Info);
        };
        menu.Items.Add(pair);

        var reset = new ToolStripMenuItem("重置配对码（踢掉所有设备）");
        reset.Click += (_, _) =>
        {
            var c = Pairing.Reset();
            pair.Text = "配对码: " + c;
            try { Clipboard.SetText(c); } catch { }
            _icon.ShowBalloonTip(4000, "配对码已重置", c + "（已复制）", ToolTipIcon.Warning);
        };
        menu.Items.Add(reset);

        menu.Items.Add(new ToolStripSeparator());

        var open = new ToolStripMenuItem("打开面板");
        open.Click += (_, _) => OpenUrl($"http://{(string.IsNullOrEmpty(_lanIp) ? "127.0.0.1" : _lanIp)}:{_port}/");
        menu.Items.Add(open);

        var self = new ToolStripMenuItem("自诊断（/api/selftest）");
        self.Click += (_, _) => OpenUrl($"http://127.0.0.1:{_port}/api/selftest");
        menu.Items.Add(self);

        menu.Items.Add(new ToolStripSeparator());

        var logs = new ToolStripMenuItem("打开日志");
        logs.Click += (_, _) => OpenPath(Paths.LogDir);
        menu.Items.Add(logs);

        var data = new ToolStripMenuItem("打开数据目录");
        data.Click += (_, _) => OpenPath(Paths.DataDir);
        menu.Items.Add(data);

        if (!HardwareSensors.IsElevated)
        {
            var elev = new ToolStripMenuItem("以管理员运行解锁温度");
            elev.Click += (_, _) => RelaunchElevated();
            menu.Items.Add(elev);
        }

        menu.Items.Add(new ToolStripSeparator());

        var quit = new ToolStripMenuItem("退出");
        quit.Click += (_, _) => ExitThread();
        menu.Items.Add(quit);

        _icon = new NotifyIcon
        {
            Icon = LoadIcon(),
            Visible = true,
            Text = StatusText(),
            ContextMenuStrip = menu,
        };
        _icon.DoubleClick += (_, _) => OpenUrl($"http://{(string.IsNullOrEmpty(_lanIp) ? "127.0.0.1" : _lanIp)}:{_port}/");

        _icon.ShowBalloonTip(6000, "MonitorX 已启动",
            $"配对码 {Pairing.Code}\n{(string.IsNullOrEmpty(_lanIp) ? "127.0.0.1" : _lanIp)}:{_port}",
            ToolTipIcon.Info);
    }

    string StatusText()
    {
        var ip = string.IsNullOrEmpty(_lanIp) ? "127.0.0.1" : _lanIp;
        var t = $"MonitorX · {ip}:{_port}";
        return t.Length > 62 ? t[..62] : t;
    }

    static Icon LoadIcon()
    {
        try
        {
            var p = Path.Combine(Paths.BaseDir, "assets", "monitorx.ico");
            if (File.Exists(p)) return new Icon(p);
        }
        catch { }
        return SystemIcons.Application;
    }

    static void OpenUrl(string url)
    {
        try { Process.Start(new ProcessStartInfo(url) { UseShellExecute = true }); }
        catch (Exception e) { Log.Warn("打开链接失败: " + e.Message); }
    }

    static void OpenPath(string path)
    {
        try { Process.Start(new ProcessStartInfo(path) { UseShellExecute = true }); }
        catch (Exception e) { Log.Warn("打开目录失败: " + e.Message); }
    }

    /// <summary>
    /// 提权重启：温度传感器需要 ring0 驱动访问。不提权也是完整可用的产品，
    /// 只是温度类字段留空（规格 §3.1）。
    /// </summary>
    static void RelaunchElevated()
    {
        try
        {
            var exe = Environment.ProcessPath;
            if (string.IsNullOrEmpty(exe)) return;
            Process.Start(new ProcessStartInfo(exe)
            {
                UseShellExecute = true,
                Verb = "runas",
            });
            System.Windows.Forms.Application.Exit();
        }
        catch (Exception e)
        {
            Log.Warn("提权重启失败（用户取消？）: " + e.Message);
        }
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing)
        {
            try { _icon.Visible = false; _icon.Dispose(); } catch { }
        }
        base.Dispose(disposing);
    }
}
