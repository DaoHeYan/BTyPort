using System.Runtime.InteropServices;

namespace BTyPortHelper.Inject;

internal readonly record struct ScreenMetrics(
    int Width,
    int Height,
    int VirtualX,
    int VirtualY,
    int VirtualWidth,
    int VirtualHeight);

internal interface INativeInput
{
    void InjectText(string text, CancellationToken cancellationToken);
    void InjectEditKey(byte action, int count, CancellationToken cancellationToken);
    void TapMediaKey(string key);
    uint SendMouseButtons(IReadOnlyList<MouseButtonChange> changes, out int win32Error);
    int SendRelativeMouse(int dx, int dy, int wheel, int hWheel = 0);
    int SendFineWheel(int vDelta, int hDelta) => 0;
    bool InitializeTouch(uint maxContacts, uint mode);
    bool InjectTouch(NativeInput.POINTER_TOUCH_INFO[] contacts, out int win32Error);
    bool TryGetCursorPos(out int x, out int y);
    ScreenMetrics GetScreenMetrics();
}

internal sealed class Win32NativeInput : INativeInput
{
    private const long UipiWarnIntervalMs = 2000;
    internal static readonly Win32NativeInput Instance = new();
    private readonly object _touchGate = new();
    private bool _touchInitialized;
    private ScreenMetrics? _metrics;
    private long _lastUipiWarnTick;

    private Win32NativeInput() { }

    public void InjectText(string text, CancellationToken cancellationToken) =>
        TextInjector.Inject(text, cancellationToken);

    public void InjectEditKey(byte action, int count, CancellationToken cancellationToken) =>
        TextInjector.InjectEditKey(action, count, cancellationToken);

    public void TapMediaKey(string key) => MediaKeyInjector.Tap(key);

    public uint SendMouseButtons(IReadOnlyList<MouseButtonChange> changes, out int win32Error)
    {
        var inputs = changes.Select(change => new NativeInput.INPUT
        {
            type = NativeInput.INPUT_MOUSE,
            u = new NativeInput.InputUnion
            {
                mi = new NativeInput.MOUSEINPUT
                {
                    dwFlags = change.IsLeft
                        ? (change.IsDown ? NativeInput.MOUSEEVENTF_LEFTDOWN : NativeInput.MOUSEEVENTF_LEFTUP)
                        : (change.IsDown ? NativeInput.MOUSEEVENTF_RIGHTDOWN : NativeInput.MOUSEEVENTF_RIGHTUP),
                }
            }
        }).ToArray();
        var sent = NativeInput.SendInputs((uint)inputs.Length, inputs);
        win32Error = sent != inputs.Length ? Marshal.GetLastWin32Error() : 0;
        if (sent != inputs.Length)
            RecordPointerFailure("滑鼠按鍵注入部分失敗", sent, inputs.Length, win32Error);
        return sent;
    }

    public int SendRelativeMouse(int dx, int dy, int wheel, int hWheel = 0)
    {
        var inputs = new List<NativeInput.INPUT>();

        if (dx != 0 || dy != 0)
        {
            inputs.Add(new NativeInput.INPUT
            {
                type = NativeInput.INPUT_MOUSE,
                u = new NativeInput.InputUnion { mi = new NativeInput.MOUSEINPUT { dx = dx, dy = dy, dwFlags = NativeInput.MOUSEEVENTF_MOVE } }
            });
        }

        if (wheel != 0)
        {
            inputs.Add(new NativeInput.INPUT
            {
                type = NativeInput.INPUT_MOUSE,
                u = new NativeInput.InputUnion { mi = new NativeInput.MOUSEINPUT { mouseData = unchecked((uint)(wheel * NativeInput.WHEEL_DELTA)), dwFlags = NativeInput.MOUSEEVENTF_WHEEL } }
            });
        }

        if (hWheel != 0)
        {
            inputs.Add(new NativeInput.INPUT
            {
                type = NativeInput.INPUT_MOUSE,
                u = new NativeInput.InputUnion { mi = new NativeInput.MOUSEINPUT { mouseData = unchecked((uint)(hWheel * NativeInput.WHEEL_DELTA)), dwFlags = NativeInput.MOUSEEVENTF_HWHEEL } }
            });
        }

        if (inputs.Count > 0)
        {
            var sent = NativeInput.SendInputs((uint)inputs.Count, inputs.ToArray());
            if (sent != inputs.Count)
            {
                var win32Error = Marshal.GetLastWin32Error();
                RecordPointerFailure("SendInput 部分失敗", sent, inputs.Count, win32Error);
                return win32Error;
            }
        }
        return 0;
    }

    public int SendFineWheel(int vDelta, int hDelta)
    {
        var inputs = new List<NativeInput.INPUT>(2);
        if (vDelta != 0)
        {
            inputs.Add(new NativeInput.INPUT
            {
                type = NativeInput.INPUT_MOUSE,
                u = new NativeInput.InputUnion { mi = new NativeInput.MOUSEINPUT { mouseData = unchecked((uint)vDelta), dwFlags = NativeInput.MOUSEEVENTF_WHEEL } }
            });
        }
        if (hDelta != 0)
        {
            inputs.Add(new NativeInput.INPUT
            {
                type = NativeInput.INPUT_MOUSE,
                u = new NativeInput.InputUnion { mi = new NativeInput.MOUSEINPUT { mouseData = unchecked((uint)hDelta), dwFlags = NativeInput.MOUSEEVENTF_HWHEEL } }
            });
        }
        if (inputs.Count > 0)
        {
            var sent = NativeInput.SendInputs((uint)inputs.Count, inputs.ToArray());
            if (sent != inputs.Count)
            {
                var win32Error = Marshal.GetLastWin32Error();
                RecordPointerFailure("SendFineWheel 部分失敗", sent, inputs.Count, win32Error);
                return win32Error;
            }
        }
        return 0;
    }

    public bool InitializeTouch(uint maxContacts, uint mode)
    {
        lock (_touchGate)
        {
            if (_touchInitialized) return true;
            RefreshScreenMetricsLocked();
            _touchInitialized = NativeInput.InitializeTouchInjection(maxContacts, mode);
            if (!_touchInitialized)
                App.Logger.Error($"[TouchInjector] InitializeTouchInjection 失敗 (Win32Err={Marshal.GetLastWin32Error()})");
            else
                // Helper 開機就常駐；之後接 / 拔螢幕、改解析度或旋轉都要重讀，否則座標沿用舊尺寸。
                Microsoft.Win32.SystemEvents.DisplaySettingsChanged += (_, _) =>
                {
                    lock (_touchGate) RefreshScreenMetricsLocked();
                };
            return _touchInitialized;
        }
    }

    public bool InjectTouch(NativeInput.POINTER_TOUCH_INFO[] contacts, out int win32Error)
    {
        var ok = NativeInput.InjectTouchInput((uint)contacts.Length, contacts);
        win32Error = ok ? 0 : Marshal.GetLastWin32Error();
        if (!ok && win32Error == NativeInput.ERROR_ACCESS_DENIED)
            RecordPointerFailure("InjectTouchInput 受 UIPI 阻擋", 0, contacts.Length, win32Error);
        return ok;
    }

    private void RecordPointerFailure(string message, uint sent, int expected, int win32Error)
    {
        if (win32Error == NativeInput.ERROR_ACCESS_DENIED)
        {
            var now = Environment.TickCount64;
            var prev = Interlocked.Read(ref _lastUipiWarnTick);
            if (now - prev >= UipiWarnIntervalMs &&
                Interlocked.CompareExchange(ref _lastUipiWarnTick, now, prev) == prev)
            {
                App.Logger.Warn($"[TouchInjector] {message} ({sent}/{expected}, Win32Err={win32Error})；通知手機改用 HID 滑鼠");
            }
            return;
        }
        App.Logger.Warn($"[TouchInjector] {message} ({sent}/{expected}, Win32Err={win32Error})");
    }

    public bool TryGetCursorPos(out int x, out int y)
    {
        if (!NativeInput.GetCursorPos(out var p))
        {
            x = 0;
            y = 0;
            return false;
        }
        x = p.x;
        y = p.y;
        return true;
    }

    public ScreenMetrics GetScreenMetrics()
    {
        lock (_touchGate)
        {
            return _metrics ?? ReadScreenMetrics();
        }
    }

    private void RefreshScreenMetricsLocked()
    {
        var metrics = ReadScreenMetrics();
        _metrics = metrics;
        App.Logger.Info($"[TouchInjector] 螢幕 {metrics.Width}x{metrics.Height}，虛擬桌面 " +
            $"({metrics.VirtualX},{metrics.VirtualY}) {metrics.VirtualWidth}x{metrics.VirtualHeight}");
    }

    private static ScreenMetrics ReadScreenMetrics()
    {
        int screenWidth = NativeInput.GetSystemMetrics(NativeInput.SM_CXSCREEN);
        int screenHeight = NativeInput.GetSystemMetrics(NativeInput.SM_CYSCREEN);
        int vScreenX = NativeInput.GetSystemMetrics(NativeInput.SM_XVIRTUALSCREEN);
        int vScreenY = NativeInput.GetSystemMetrics(NativeInput.SM_YVIRTUALSCREEN);
        int vScreenWidth = NativeInput.GetSystemMetrics(NativeInput.SM_CXVIRTUALSCREEN);
        int vScreenHeight = NativeInput.GetSystemMetrics(NativeInput.SM_CYVIRTUALSCREEN);
        if (vScreenWidth <= 0) vScreenWidth = screenWidth;
        if (vScreenHeight <= 0) vScreenHeight = screenHeight;
        return new ScreenMetrics(screenWidth, screenHeight, vScreenX, vScreenY, vScreenWidth, vScreenHeight);
    }
}

internal static class NativeInput
{
    internal const int ERROR_ACCESS_DENIED = 5;
    internal const int ERROR_NOT_READY = 21;
    internal const int ERROR_INVALID_PARAMETER = 87;

    internal const uint INPUT_MOUSE = 0;
    internal const uint INPUT_KEYBOARD = 1;
    internal const uint KEYEVENTF_KEYUP = 0x0002;
    internal const uint KEYEVENTF_UNICODE = 0x0004;
    internal const uint MAPVK_VK_TO_VSC = 0;

    internal const uint MOUSEEVENTF_MOVE = 0x0001;
    internal const uint MOUSEEVENTF_LEFTDOWN = 0x0002;
    internal const uint MOUSEEVENTF_LEFTUP = 0x0004;
    internal const uint MOUSEEVENTF_RIGHTDOWN = 0x0008;
    internal const uint MOUSEEVENTF_RIGHTUP = 0x0010;
    internal const uint MOUSEEVENTF_WHEEL = 0x0800;
    internal const uint MOUSEEVENTF_HWHEEL = 0x1000;
    internal const int WHEEL_DELTA = 120;

    internal const int SM_CXSCREEN = 0;
    internal const int SM_CYSCREEN = 1;
    internal const int SM_XVIRTUALSCREEN = 76;
    internal const int SM_YVIRTUALSCREEN = 77;
    internal const int SM_CXVIRTUALSCREEN = 78;
    internal const int SM_CYVIRTUALSCREEN = 79;

    internal const uint TOUCH_FEEDBACK_DEFAULT = 0x1;
    internal const uint TOUCH_FLAGS_NONE = 0x00000000;
    internal const uint TOUCH_MASK_CONTACTAREA = 0x00000001;
    internal const uint TOUCH_MASK_ORIENTATION = 0x00000002;
    internal const uint TOUCH_MASK_PRESSURE = 0x00000004;

    internal const uint POINTER_FLAG_NONE = 0x00000000;
    internal const uint POINTER_FLAG_DOWN = 0x00010000;
    internal const uint POINTER_FLAG_UPDATE = 0x00020000;
    internal const uint POINTER_FLAG_UP = 0x00040000;
    internal const uint POINTER_FLAG_CANCELED = 0x00008000;
    internal const uint POINTER_FLAG_INRANGE = 0x00000002;
    internal const uint POINTER_FLAG_INCONTACT = 0x00000004;
    internal const uint POINTER_FLAG_PRIMARY = 0x00002000;

    internal static uint SendInputs(uint count, INPUT[] inputs) =>
        SendInput(count, inputs, Marshal.SizeOf<INPUT>());

    [DllImport("user32.dll", SetLastError = true)]
    internal static extern uint SendInput(uint nInputs, [MarshalAs(UnmanagedType.LPArray)] INPUT[] pInputs, int cbSize);

    [DllImport("user32.dll", SetLastError = true)]
    internal static extern bool InitializeTouchInjection(uint maxCount, uint dwMode);

    [DllImport("user32.dll", SetLastError = true)]
    internal static extern bool InjectTouchInput(uint count, [MarshalAs(UnmanagedType.LPArray)] POINTER_TOUCH_INFO[] contacts);

    [DllImport("user32.dll")]
    internal static extern int GetSystemMetrics(int nIndex);

    [DllImport("user32.dll")]
    internal static extern bool GetCursorPos(out POINT lpPoint);

    [DllImport("user32.dll")]
    internal static extern uint MapVirtualKey(uint uCode, uint uMapType);

    [DllImport("winmm.dll")]
    internal static extern uint timeBeginPeriod(uint uPeriod);

    [DllImport("winmm.dll")]
    internal static extern uint timeEndPeriod(uint uPeriod);

    // INPUT 的 union 必須含 MOUSEINPUT（最大成員）才會算出 user32 期望的 cbSize，
    // 只放 KEYBDINPUT 會讓 SendInput 以 ERROR_INVALID_PARAMETER 全數失敗。
    [StructLayout(LayoutKind.Sequential)]
    internal struct INPUT
    {
        public uint type;
        public InputUnion u;
    }

    [StructLayout(LayoutKind.Explicit)]
    internal struct InputUnion
    {
        [FieldOffset(0)] public KEYBDINPUT ki;
        [FieldOffset(0)] public MOUSEINPUT mi;
        [FieldOffset(0)] public HARDWAREINPUT hi;
    }

    [StructLayout(LayoutKind.Sequential)]
    internal struct KEYBDINPUT
    {
        public ushort wVk;
        public ushort wScan;
        public uint dwFlags;
        public uint time;
        public IntPtr dwExtraInfo;
    }

    [StructLayout(LayoutKind.Sequential)]
    internal struct MOUSEINPUT
    {
        public int dx;
        public int dy;
        public uint mouseData;
        public uint dwFlags;
        public uint time;
        public IntPtr dwExtraInfo;
    }

    [StructLayout(LayoutKind.Sequential)]
    internal struct HARDWAREINPUT
    {
        public uint uMsg;
        public ushort wParamL;
        public ushort wParamH;
    }

    internal enum POINTER_TYPE : uint { PT_POINTER = 1, PT_TOUCH = 2, PT_PEN = 3, PT_MOUSE = 4 }

    [StructLayout(LayoutKind.Sequential)]
    internal struct POINT { public int x; public int y; }

    [StructLayout(LayoutKind.Sequential)]
    internal struct RECT { public int left, top, right, bottom; }

    [StructLayout(LayoutKind.Sequential)]
    internal struct POINTER_INFO
    {
        public POINTER_TYPE pointerType;
        public uint pointerId;
        public uint frameId;
        public uint pointerFlags;
        public IntPtr sourceDevice;
        public IntPtr hwndTarget;
        public POINT ptPixelLocation;
        public POINT ptHimetricLocation;
        public POINT ptPixelLocationRaw;
        public POINT ptHimetricLocationRaw;
        public uint dwTime;
        public uint historyCount;
        public int inputData;
        public uint dwKeyStates;
        public ulong PerformanceCount;
        public uint ButtonChangeType;
    }

    [StructLayout(LayoutKind.Sequential)]
    internal struct POINTER_TOUCH_INFO
    {
        public POINTER_INFO pointerInfo;
        public uint touchFlags;
        public uint touchMask;
        public RECT rcContact;
        public RECT rcContactRaw;
        public uint orientation;
        public uint pressure;
    }
}
