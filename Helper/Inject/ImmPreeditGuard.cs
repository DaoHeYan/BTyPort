using System.Runtime.InteropServices;

namespace BTyPortHelper.Inject;

internal interface IImmBridge
{
    IntPtr GetForegroundWindow();
    IntPtr GetFocusedWindow(IntPtr foregroundWindow);
    IntPtr GetDefaultImeWindow(IntPtr targetWindow);
    bool TrySendImeControl(IntPtr imeWindow, int command, IntPtr lParam, out IntPtr result);
    void WaitForInputDrain();
}

/// <summary>
/// Ends/commits any active desktop IME composition (preedit) before SendInput(KEYEVENTF_UNICODE)
/// without loading or switching system keyboard layouts.
/// </summary>
internal sealed class ImmPreeditGuard : IDisposable
{
    private const uint WmImeControl = 0x0283;
    internal const int ImcGetOpenStatus = 0x0005;
    internal const int ImcSetOpenStatus = 0x0006;

    internal const int InputDrainDelayMs = 15;

    private readonly IImmBridge _bridge;
    private readonly IntPtr _imeWindow;
    private bool _suspended;
    private bool _inputSent;

    private ImmPreeditGuard(IImmBridge bridge, IntPtr imeWindow, bool suspended)
    {
        _bridge = bridge;
        _imeWindow = imeWindow;
        _suspended = suspended;
    }

    internal static ImmPreeditGuard TrySuspendForForegroundWindow() =>
        TrySuspendForForegroundWindow(Win32ImmBridge.Instance);

    internal static ImmPreeditGuard TrySuspendForForegroundWindow(IImmBridge bridge)
    {
        var foreground = bridge.GetForegroundWindow();
        if (foreground == IntPtr.Zero) return new ImmPreeditGuard(bridge, IntPtr.Zero, false);

        var focused = bridge.GetFocusedWindow(foreground);
        var imeWindow = focused != IntPtr.Zero ? bridge.GetDefaultImeWindow(focused) : IntPtr.Zero;
        if (imeWindow == IntPtr.Zero)
            imeWindow = bridge.GetDefaultImeWindow(foreground);
        if (imeWindow == IntPtr.Zero)
            return new ImmPreeditGuard(bridge, IntPtr.Zero, false);

        if (!bridge.TrySendImeControl(imeWindow, ImcGetOpenStatus, IntPtr.Zero, out var openStatus) ||
            openStatus == IntPtr.Zero)
        {
            return new ImmPreeditGuard(bridge, IntPtr.Zero, false);
        }

        if (!bridge.TrySendImeControl(imeWindow, ImcSetOpenStatus, IntPtr.Zero, out var setResult) ||
            setResult != IntPtr.Zero)
        {
            return new ImmPreeditGuard(bridge, IntPtr.Zero, false);
        }

        return new ImmPreeditGuard(bridge, imeWindow, true);
    }

    internal void MarkInputSent() => _inputSent = true;

    public void Dispose()
    {
        if (!_suspended) return;
        _suspended = false;
        if (_inputSent) _bridge.WaitForInputDrain();
        _bridge.TrySendImeControl(_imeWindow, ImcSetOpenStatus, new IntPtr(1), out _);
    }

    private sealed class Win32ImmBridge : IImmBridge
    {
        private const uint SmtoAbortIfHung = 0x0002;
        private const uint ControlTimeoutMs = 150;

        internal static readonly Win32ImmBridge Instance = new();

        public IntPtr GetForegroundWindow() => NativeMethods.GetForegroundWindow();

        public IntPtr GetFocusedWindow(IntPtr foregroundWindow)
        {
            // idThread = 0 queries the active foreground thread (needed for UWP / ApplicationFrameHost).
            var info = new GUITHREADINFO { cbSize = (uint)Marshal.SizeOf<GUITHREADINFO>() };
            if (NativeMethods.GetGUIThreadInfo(0, ref info) && info.hwndFocus != IntPtr.Zero)
                return info.hwndFocus;

            var threadId = NativeMethods.GetWindowThreadProcessId(foregroundWindow, out _);
            if (threadId == 0) return IntPtr.Zero;
            info = new GUITHREADINFO { cbSize = (uint)Marshal.SizeOf<GUITHREADINFO>() };
            return NativeMethods.GetGUIThreadInfo(threadId, ref info) ? info.hwndFocus : IntPtr.Zero;
        }

        public IntPtr GetDefaultImeWindow(IntPtr targetWindow) =>
            NativeMethods.ImmGetDefaultIMEWnd(targetWindow);

        public bool TrySendImeControl(IntPtr imeWindow, int command, IntPtr lParam, out IntPtr result) =>
            NativeMethods.SendMessageTimeout(
                imeWindow,
                WmImeControl,
                new IntPtr(command),
                lParam,
                SmtoAbortIfHung,
                ControlTimeoutMs,
                out result) != IntPtr.Zero;

        public void WaitForInputDrain() => Thread.Sleep(InputDrainDelayMs);
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct RECT
    {
        public int left, top, right, bottom;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct GUITHREADINFO
    {
        public uint cbSize;
        public uint flags;
        public IntPtr hwndActive;
        public IntPtr hwndFocus;
        public IntPtr hwndCapture;
        public IntPtr hwndMenuOwner;
        public IntPtr hwndMoveSize;
        public IntPtr hwndCaret;
        public RECT rcCaret;
    }

    private static class NativeMethods
    {
        [DllImport("user32.dll")]
        internal static extern IntPtr GetForegroundWindow();

        [DllImport("user32.dll")]
        internal static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint processId);

        [DllImport("user32.dll")]
        internal static extern bool GetGUIThreadInfo(uint idThread, ref GUITHREADINFO lpgui);

        [DllImport("imm32.dll")]
        internal static extern IntPtr ImmGetDefaultIMEWnd(IntPtr hWnd);

        [DllImport("user32.dll", SetLastError = true)]
        internal static extern IntPtr SendMessageTimeout(
            IntPtr hWnd,
            uint msg,
            IntPtr wParam,
            IntPtr lParam,
            uint fuFlags,
            uint uTimeout,
            out IntPtr lpdwResult);
    }
}
