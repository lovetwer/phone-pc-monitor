using System;
using System.Runtime.InteropServices;
using MonitorX.Core;

namespace MonitorX.Stream;

/// <summary>
/// 远控输入注入：user32 SendInput。
/// 坐标是手机端归一化坐标（0..1，相对串流画面 = 主显示器），用
/// MOUSEEVENTF_ABSOLUTE|VIRTUALDESK 映射到 0..65535。
/// 只被 StreamHub 在鉴权通过的 /stream 会话里调用。
/// </summary>
public static class InputInjector
{
    const int INPUT_MOUSE = 0;
    const int INPUT_KEYBOARD = 1;

    const uint MOUSEEVENTF_MOVE = 0x0001;
    const uint MOUSEEVENTF_LEFTDOWN = 0x0002;
    const uint MOUSEEVENTF_LEFTUP = 0x0004;
    const uint MOUSEEVENTF_RIGHTDOWN = 0x0008;
    const uint MOUSEEVENTF_RIGHTUP = 0x0010;
    const uint MOUSEEVENTF_ABSOLUTE = 0x8000;
    const uint MOUSEEVENTF_VIRTUALDESK = 0x4000;

    const uint KEYEVENTF_KEYUP = 0x0002;
    const uint KEYEVENTF_UNICODE = 0x0004;

    [StructLayout(LayoutKind.Sequential)]
    struct MOUSEINPUT
    {
        public int dx;
        public int dy;
        public uint mouseData;
        public uint dwFlags;
        public uint time;
        public IntPtr dwExtraInfo;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct KEYBDINPUT
    {
        public ushort wVk;
        public ushort wScan;
        public uint dwFlags;
        public uint time;
        public IntPtr dwExtraInfo;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct HARDWAREINPUT
    {
        public uint uMsg;
        public ushort wParamL;
        public ushort wParamH;
    }

    [StructLayout(LayoutKind.Explicit)]
    struct InputUnion
    {
        [FieldOffset(0)] public MOUSEINPUT mi;
        [FieldOffset(0)] public KEYBDINPUT ki;
        [FieldOffset(0)] public HARDWAREINPUT hi;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct INPUT
    {
        public int type;
        public InputUnion u;
    }

    [DllImport("user32.dll", SetLastError = true)]
    static extern uint SendInput(uint nInputs, INPUT[] pInputs, int cbSize);

    static readonly int CbSize = Marshal.SizeOf<INPUT>();   // x64 应为 40

    static void Send(params INPUT[] inputs)
    {
        if (inputs.Length == 0) return;
        var n = SendInput((uint)inputs.Length, inputs, CbSize);
        if (n != (uint)inputs.Length)
            Log.Warn($"SendInput 只注入 {n}/{inputs.Length} 个事件 err={Marshal.GetLastWin32Error()}");
    }

    static INPUT Mouse(uint flags, double nx, double ny)
    {
        int dx = (int)Math.Round(Math.Clamp(nx, 0, 1) * 65535.0);
        int dy = (int)Math.Round(Math.Clamp(ny, 0, 1) * 65535.0);
        return new INPUT
        {
            type = INPUT_MOUSE,
            u = new InputUnion
            {
                mi = new MOUSEINPUT { dx = dx, dy = dy, dwFlags = flags | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK },
            },
        };
    }

    static INPUT Key(ushort vk, ushort scan, uint flags) => new()
    {
        type = INPUT_KEYBOARD,
        u = new InputUnion { ki = new KEYBDINPUT { wVk = vk, wScan = scan, dwFlags = flags } },
    };

    // ── 协议动作 ──

    public static void Down(double x, double y) => Send(Mouse(MOUSEEVENTF_MOVE, x, y), Mouse(MOUSEEVENTF_LEFTDOWN, x, y));
    public static void Move(double x, double y) => Send(Mouse(MOUSEEVENTF_MOVE, x, y));
    public static void Up(double x, double y) => Send(Mouse(MOUSEEVENTF_MOVE, x, y), Mouse(MOUSEEVENTF_LEFTUP, x, y));

    public static void RightClick(double x, double y) =>
        Send(Mouse(MOUSEEVENTF_MOVE, x, y), Mouse(MOUSEEVENTF_RIGHTDOWN, x, y), Mouse(MOUSEEVENTF_RIGHTUP, x, y));

    /// <summary>Unicode 文本：逐 UTF-16 code unit 注入，代理对自然拆成两个单元（与手机端行为一致）。</summary>
    public static void Text(string s)
    {
        if (string.IsNullOrEmpty(s)) return;
        if (s.Length > 512) s = s[..512];   // 防一帧塞爆输入队列
        var inputs = new INPUT[s.Length * 2];
        for (int i = 0; i < s.Length; i++)
        {
            ushort unit = s[i];
            inputs[i * 2] = Key(0, unit, KEYEVENTF_UNICODE);
            inputs[i * 2 + 1] = Key(0, unit, KEYEVENTF_UNICODE | KEYEVENTF_KEYUP);
        }
        Send(inputs);
    }

    public static void KeyPress(string k)
    {
        ushort vk = k switch
        {
            "enter" => 0x0D,
            "esc" => 0x1B,
            "back" => 0x08,
            "tab" => 0x09,
            "left" => 0x25,
            "up" => 0x26,
            "right" => 0x27,
            "down" => 0x28,
            "del" => 0x2E,
            "win" => 0x5B,
            _ => 0,
        };
        if (vk == 0) return;
        Send(Key(vk, 0, 0), Key(vk, 0, KEYEVENTF_KEYUP));
    }
}
