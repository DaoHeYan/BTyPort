using BTyPortHelper.Inject;

internal static class ImmPreeditGuardTests
{
    private sealed class FakeImmBridge : IImmBridge
    {
        public IntPtr ForegroundWindow { get; init; }
        public IntPtr FocusedWindow { get; init; }
        public Dictionary<IntPtr, IntPtr> ImeWindows { get; } = [];
        public Func<IntPtr, int, IntPtr, (bool Ok, IntPtr Result)> OnSendImeControl { get; init; } =
            (_, _, _) => (true, IntPtr.Zero);
        public List<(IntPtr Window, int Command, long LParam)> Calls { get; } = [];
        public int DrainWaits { get; private set; }
        public List<string> Events { get; } = [];

        public IntPtr GetForegroundWindow() => ForegroundWindow;
        public IntPtr GetFocusedWindow(IntPtr foregroundWindow) =>
            foregroundWindow == ForegroundWindow ? FocusedWindow : IntPtr.Zero;
        public IntPtr GetDefaultImeWindow(IntPtr targetWindow) =>
            ImeWindows.TryGetValue(targetWindow, out var ime) ? ime : IntPtr.Zero;
        public bool TrySendImeControl(IntPtr imeWindow, int command, IntPtr lParam, out IntPtr result)
        {
            Calls.Add((imeWindow, command, lParam.ToInt64()));
            Events.Add($"IME:{command}:{lParam.ToInt64()}");
            var outcome = OnSendImeControl(imeWindow, command, lParam);
            result = outcome.Result;
            return outcome.Ok;
        }
        public void WaitForInputDrain()
        {
            DrainWaits++;
            Events.Add("DRAIN");
        }
    }

    private static void Check(bool condition, string message)
    {
        if (!condition) throw new Exception(message);
    }

    internal static Task SuspendsAndRestoresOpenImeAndHandlesFallbacks()
    {
        var fg = new IntPtr(0x100);
        var focus = new IntPtr(0x200);
        var ime = new IntPtr(0x300);

        // 1. Open IME on focused child window -> suspends (0) and restores (1) on Dispose.
        var openBridge = new FakeImmBridge
        {
            ForegroundWindow = fg,
            FocusedWindow = focus,
            ImeWindows = { [focus] = ime },
            OnSendImeControl = (_, cmd, _) => cmd == ImmPreeditGuard.ImcGetOpenStatus
                ? (true, new IntPtr(1))
                : (true, IntPtr.Zero),
        };
        using (ImmPreeditGuard.TrySuspendForForegroundWindow(openBridge))
        {
            Check(openBridge.Calls.Count == 2, "Expected GET then SET(0) on enter");
            Check(openBridge.Calls[1] == (ime, ImmPreeditGuard.ImcSetOpenStatus, 0), "Expected SET(0) to close IME");
        }
        Check(openBridge.Calls.Count == 3, "Expected SET(1) restore on Dispose");
        Check(openBridge.Calls[2] == (ime, ImmPreeditGuard.ImcSetOpenStatus, 1), "Expected SET(1) to restore IME");

        // 2. Closed IME -> queries GETOPENSTATUS only, no SET calls on enter or Dispose.
        var closedBridge = new FakeImmBridge
        {
            ForegroundWindow = fg,
            FocusedWindow = focus,
            ImeWindows = { [focus] = ime },
            OnSendImeControl = (_, _, _) => (true, IntPtr.Zero),
        };
        using (ImmPreeditGuard.TrySuspendForForegroundWindow(closedBridge)) { }
        Check(closedBridge.Calls.Count == 1 && closedBridge.Calls[0].Command == ImmPreeditGuard.ImcGetOpenStatus,
            "Closed IME must not emit SETOPENSTATUS");

        // 3. Focus has no IME window -> falls back to foreground IME window; restores even on exception.
        var fallbackBridge = new FakeImmBridge
        {
            ForegroundWindow = fg,
            FocusedWindow = focus,
            ImeWindows = { [fg] = ime },
            OnSendImeControl = (_, cmd, _) => cmd == ImmPreeditGuard.ImcGetOpenStatus
                ? (true, new IntPtr(1))
                : (true, IntPtr.Zero),
        };
        try
        {
            using var _ = ImmPreeditGuard.TrySuspendForForegroundWindow(fallbackBridge);
            throw new InvalidOperationException("simulated injection failure");
        }
        catch (InvalidOperationException) { }
        Check(fallbackBridge.Calls.Count == 3 && fallbackBridge.Calls[2] == (ime, ImmPreeditGuard.ImcSetOpenStatus, 1),
            "Dispose must restore IME open state on injection exception");

        // 4. Hung/timed-out SendMessageTimeout on GET or SET(0) -> safe no-op without throwing or restoring.
        var hungBridge = new FakeImmBridge
        {
            ForegroundWindow = fg,
            FocusedWindow = focus,
            ImeWindows = { [focus] = ime },
            OnSendImeControl = (_, cmd, _) => cmd == ImmPreeditGuard.ImcGetOpenStatus
                ? (true, new IntPtr(1))
                : (false, IntPtr.Zero),
        };
        using (ImmPreeditGuard.TrySuspendForForegroundWindow(hungBridge)) { }
        Check(hungBridge.Calls.Count == 2, "Failed SET(0) must not restore on Dispose");

        // 5. Non-zero lpdwResult on IMC_SETOPENSTATUS(0) means failure -> must NOT restore on Dispose (BUG-46).
        var rejectedSetBridge = new FakeImmBridge
        {
            ForegroundWindow = fg,
            FocusedWindow = focus,
            ImeWindows = { [focus] = ime },
            OnSendImeControl = (_, cmd, _) => cmd == ImmPreeditGuard.ImcGetOpenStatus
                ? (true, new IntPtr(1))
                : (true, new IntPtr(1)),
        };
        using (ImmPreeditGuard.TrySuspendForForegroundWindow(rejectedSetBridge)) { }
        Check(rejectedSetBridge.Calls.Count == 2, "Non-zero SET(0) result must be treated as failure and not restore");

        // 6. MarkInputSent() triggers WaitForInputDrain strictly before SET(1) restore; no input sent skips drain (BUG-42).
        var drainBridge = new FakeImmBridge
        {
            ForegroundWindow = fg,
            FocusedWindow = focus,
            ImeWindows = { [focus] = ime },
            OnSendImeControl = (_, cmd, _) => cmd == ImmPreeditGuard.ImcGetOpenStatus
                ? (true, new IntPtr(1))
                : (true, IntPtr.Zero),
        };
        using (var guard = ImmPreeditGuard.TrySuspendForForegroundWindow(drainBridge))
        {
            guard.MarkInputSent();
        }
        Check(drainBridge.DrainWaits == 1, "Expected WaitForInputDrain before restoring IME after input");
        Check(drainBridge.Events.SequenceEqual(["IME:5:0", "IME:6:0", "DRAIN", "IME:6:1"]),
            "Expected drain strictly before IMC_SETOPENSTATUS(1) restore");

        var noInputBridge = new FakeImmBridge
        {
            ForegroundWindow = fg,
            FocusedWindow = focus,
            ImeWindows = { [focus] = ime },
            OnSendImeControl = (_, cmd, _) => cmd == ImmPreeditGuard.ImcGetOpenStatus
                ? (true, new IntPtr(1))
                : (true, IntPtr.Zero),
        };
        using (ImmPreeditGuard.TrySuspendForForegroundWindow(noInputBridge)) { }
        Check(noInputBridge.DrainWaits == 0, "Expected no input drain when nothing was sent");

        return Task.CompletedTask;
    }
}
