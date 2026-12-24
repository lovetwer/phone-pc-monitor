using System;
using System.Collections.Generic;
using System.Runtime.InteropServices;
using System.Threading;
using MonitorX.Core;
using Windows.UI.Notifications;
using Windows.UI.Notifications.Management;
using WinRT;

namespace MonitorX.Collect;

/// <summary>
/// 副屏宠物消息事件源：
///  1. 轮询 Windows 操作中心 Toast 通知（UserNotificationListener），新通知入队（启动首轮不回放历史）；
///  2. /api/notify 手动/脚本推送的消息入队。
/// 统一队列限流：两条事件至少间隔 4 秒，避免连发多条时 1Hz 整包互相覆盖。
/// 事件通过单调递增 notify_seq 写进 State 整包，手机解析比对 seq 后让右下角宠物演出。
/// </summary>
public static class NotifyLoop
{
    private sealed class Item
    {
        public string App = "", Title = "", Body = "", Kind = "sys";
    }

    static readonly object Gate = new();
    static readonly Queue<Item> queue = new();
    static long seq = 0;
    static long petCmdSeq = 0;
    static double lastEmit = 0;

    /// <summary>
    /// 电脑端主动遥控副屏宠物（喂食/玩耍/摸头/降温/切换形象）。独立序列号立即下发，
    /// 不占消息通知的 4 秒限流队列，也不会互相覆盖。
    /// action: feed / play / pat / cool / switch / select（select 时 arg 为 "0"/"1"/"2"）。
    /// </summary>
    public static void PetCommand(string action, string arg)
    {
        action = (action ?? "").Trim().ToLowerInvariant();
        switch (action)
        {
            case "feed":
            case "play":
            case "pat":
            case "cool":
            case "switch":
                break;
            case "select":
                arg = (arg ?? "").Trim();
                if (arg != "0" && arg != "1" && arg != "2") return;
                break;
            default:
                return;
        }
        long s;
        lock (Gate) { s = ++petCmdSeq; }
        State.SetAll(
            ("pet_cmd_seq", s),
            ("pet_cmd_action", action),
            ("pet_cmd_arg", arg ?? ""),
            ("pet_cmd_at", State.Now())
        );
    }

    public static void Enqueue(string app, string title, string body, string kind)
    {
        app = Clean(app, 24);
        title = Clean(title, 60);
        body = Clean(body, 110);
        if (title.Length == 0 && body.Length == 0) return;
        if (title.Length == 0) title = body.Length > 24 ? body[..24] : body;
        if (app.Length == 0) app = "电脑消息";
        lock (Gate)
        {
            foreach (var q in queue)
                if (q.App == app && q.Title == title && q.Body == body) return;
            if (queue.Count > 12) return;
            queue.Enqueue(new Item { App = app, Title = title, Body = body, Kind = kind });
        }
    }

    private static string Clean(string? s, int max)
    {
        if (string.IsNullOrEmpty(s)) return "";
        var chars = new List<char>(Math.Min(s.Length, max));
        foreach (char c in s)
        {
            char r = char.IsControl(c) ? ' ' : c;
            if (chars.Count > 0 && r == ' ' && chars[chars.Count - 1] == ' ') continue;
            chars.Add(r);
            if (chars.Count >= max) break;
        }
        return new string(chars.ToArray()).Trim();
    }

    private static void EmitNow(Item it)
    {
        long s;
        double now = State.Now();
        lock (Gate) { s = ++seq; lastEmit = now; }
        State.SetAll(
            ("notify_seq", s),
            ("notify_app", it.App),
            ("notify_title", it.Title),
            ("notify_body", it.Body),
            ("notify_kind", it.Kind),
            ("notify_at", now)
        );
    }

    public static void Run()
    {
        State.SetAll(
            ("notify_seq", seq),
            ("notify_app", ""),
            ("notify_title", ""),
            ("notify_body", ""),
            ("notify_kind", ""),
            ("notify_at", 0.0),
            ("pet_cmd_seq", petCmdSeq),
            ("pet_cmd_action", ""),
            ("pet_cmd_arg", ""),
            ("pet_cmd_at", 0.0)
        );

        UserNotificationListener? listener = null;
        bool accessLogged = false;
        try { listener = UserNotificationListener.Current; }
        catch (Exception e) { Log.Warn("通知监听器不可用，仅支持手动推送: " + e.Message); }

        var known = new HashSet<uint>();
        bool firstPoll = true;

        while (true)
        {
            try
            {
                Item? next = null;
                lock (Gate)
                {
                    if (queue.Count > 0 && State.Now() - lastEmit >= 4.0)
                        next = queue.Dequeue();
                }
                if (next != null) EmitNow(next);

                if (listener != null)
                {
                    var st = listener.GetAccessStatus();
                    if (st != UserNotificationListenerAccessStatus.Allowed)
                    {
                        if (!accessLogged)
                        {
                            accessLogged = true;
                            Log.Warn("Windows 通知访问权限为 " + st + "，仅接受 /api/notify 推送");
                        }
                    }
                    else
                    {
                        accessLogged = false;
                        PollToasts(listener, known, ref firstPoll);
                    }
                }
            }
            catch (Exception e)
            {
                Log.Info("通知轮询异常（忽略继续）: " + e.Message);
            }

            Thread.Sleep(1500);
        }
    }

    private static void PollToasts(UserNotificationListener listener, HashSet<uint> known, ref bool firstPoll)
    {
        IReadOnlyList<UserNotification>? list;
        try { list = listener.GetNotificationsAsync(NotificationKinds.Toast).AsTask().GetAwaiter().GetResult(); }
        catch (Exception e)
        {
            if (firstPoll) Log.Info("首次读取系统通知失败: " + e.Message);
            firstPoll = false;
            return;
        }
        if (list is null) { firstPoll = false; return; }

        var present = new HashSet<uint>();
        foreach (var u in list)
        {
            present.Add(u.Id);
            if (firstPoll || known.Contains(u.Id)) continue;

            string app = "系统通知", title = "", body = "";
            try { app = u.AppInfo?.DisplayInfo?.DisplayName ?? "系统通知"; } catch { }
            try
            {
                foreach (string t in ReadToastTexts(u.Notification))
                {
                    if (title.Length == 0) title = t;
                    else { body = body.Length > 0 ? body + " " : ""; body += t; }
                }
            }
            catch { }

            if (title.Length == 0 && body.Length == 0) continue;
            Enqueue(app, title, body, "sys");
        }
        known.Clear();
        foreach (uint id in present) known.Add(id);
        firstPoll = false;
    }

    // ── 纯 COM 读取 Toast XML <text>（不依赖 CsWinRT 内部接口）──
    static readonly Guid IID_IToastNotification = new("997e2675-059e-4e60-8b06-1760917c8b80");
    static readonly Guid IID_IXmlDocument = new("f7f3a506-1e87-42d6-bcfb-b8c809fa5494");
    static readonly Guid IID_IXmlNodeList = new("8c60ad77-83a4-4ec1-9c54-7ba429e13da6");
    static readonly Guid IID_IXmlNodeSerializer = new("5cc5b382-e6dd-4991-abef-06d8d2e7bd0c");

    [DllImport("combase.dll")]
    static extern int WindowsCreateString([MarshalAs(UnmanagedType.LPWStr)] string s, uint len, out IntPtr hstr);
    [DllImport("combase.dll")]
    static extern int WindowsDeleteString(IntPtr hstr);
    [DllImport("combase.dll")]
    static extern IntPtr WindowsGetStringRawBuffer(IntPtr hstr, out uint len);

    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
    delegate int QIDel(IntPtr self, ref Guid iid, out IntPtr obj);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
    delegate uint RelDel(IntPtr self);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
    delegate int GetContentDel(IntPtr self, out IntPtr xmlDoc);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
    delegate int GetTagsDel(IntPtr self, IntPtr hstr, out IntPtr list);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
    delegate int GetLenDel(IntPtr self, out uint len);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
    delegate int GetItemDel(IntPtr self, uint idx, out IntPtr node);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
    delegate int GetInnerTextDel(IntPtr self, out IntPtr hstr);

    static T V<T>(IntPtr obj, int slot) where T : class
    {
        IntPtr vt = Marshal.ReadIntPtr(obj);
        IntPtr fn = Marshal.ReadIntPtr(vt, slot * IntPtr.Size);
        return Marshal.GetDelegateForFunctionPointer<T>(fn);
    }

    private static List<string> ReadToastTexts(Windows.UI.Notifications.Notification n)
    {
        var outp = new List<string>();
        if (n is not IWinRTObject wo) return outp;
        IntPtr self = wo.NativeObject.ThisPtr;
        Guid tGuid = IID_IToastNotification;
        if (V<QIDel>(self, 0)(self, ref tGuid, out IntPtr pToast) < 0 || pToast == IntPtr.Zero) return outp;

        IntPtr xmlDoc = IntPtr.Zero, list = IntPtr.Zero, hTag = IntPtr.Zero;
        try
        {
            if (V<GetContentDel>(pToast, 6)(pToast, out xmlDoc) < 0 || xmlDoc == IntPtr.Zero) return outp;
            Guid dGuid = IID_IXmlDocument;
            if (V<QIDel>(xmlDoc, 0)(xmlDoc, ref dGuid, out IntPtr pDoc) < 0 || pDoc == IntPtr.Zero) return outp;
            try
            {
                WindowsCreateString("text", 4, out hTag);
                if (V<GetTagsDel>(pDoc, 16)(pDoc, hTag, out list) < 0 || list == IntPtr.Zero) return outp;
                uint count = 0;
                if (V<GetLenDel>(list, 6)(list, out count) < 0) return outp;
                for (uint i = 0; i < count && i < 16; i++)
                {
                    if (V<GetItemDel>(list, 7)(list, i, out IntPtr node) < 0 || node == IntPtr.Zero) continue;
                    try
                    {
                        Guid sGuid = IID_IXmlNodeSerializer;
                        if (V<QIDel>(node, 0)(node, ref sGuid, out IntPtr pSer) >= 0 && pSer != IntPtr.Zero)
                        {
                            IntPtr hTxt = IntPtr.Zero;
                            if (V<GetInnerTextDel>(pSer, 7)(pSer, out hTxt) >= 0 && hTxt != IntPtr.Zero)
                            {
                                IntPtr buf = WindowsGetStringRawBuffer(hTxt, out uint tlen);
                                string s = Marshal.PtrToStringUni(buf, (int)tlen) ?? "";
                                if (s.Trim().Length > 0) outp.Add(s.Trim());
                                WindowsDeleteString(hTxt);
                            }
                            V<RelDel>(pSer, 2)(pSer);
                        }
                    }
                    finally { V<RelDel>(node, 2)(node); }
                }
            }
            finally { V<RelDel>(pDoc, 2)(pDoc); }
        }
        finally
        {
            if (hTag != IntPtr.Zero) WindowsDeleteString(hTag);
            if (list != IntPtr.Zero) V<RelDel>(list, 2)(list);
            if (xmlDoc != IntPtr.Zero) V<RelDel>(xmlDoc, 2)(xmlDoc);
            V<RelDel>(pToast, 2)(pToast);
        }
        return outp;
    }
}
