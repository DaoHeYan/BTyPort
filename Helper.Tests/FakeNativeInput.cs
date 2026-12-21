using BTyPortHelper.Inject;

internal sealed class FakeNativeInput : INativeInput
{
    public Action<string, CancellationToken> OnInjectText { get; set; } = (_, _) => { };
    public Action<byte, int, CancellationToken> OnInjectEditKey { get; set; } = (_, _, _) => { };
    public Action<string> OnTapMediaKey { get; set; } = _ => { };
    public Func<IReadOnlyList<MouseButtonChange>, uint> OnSendMouseButtons { get; set; } =
        changes => (uint)changes.Count;
    public Func<IReadOnlyList<MouseButtonChange>, int> OnSendMouseButtonsError { get; set; } = _ => 0;
    public Action<int, int, int, int> OnSendRelativeMouse { get; set; } = (_, _, _, _) => { };
    public Func<int, int, int, int, int> OnSendRelativeMouseError { get; set; } = (_, _, _, _) => 0;
    public Action<int, int> OnSendFineWheel { get; set; } = (_, _) => { };
    public Func<int, int, int> OnSendFineWheelError { get; set; } = (_, _) => 0;
    public Func<NativeInput.POINTER_TOUCH_INFO[], bool> OnInjectTouch { get; set; } = _ => true;
    public Func<NativeInput.POINTER_TOUCH_INFO[], int>? OnInjectTouchError { get; set; }
    public int TouchError { get; set; } = NativeInput.ERROR_ACCESS_DENIED;

    public bool TouchInitializeResult { get; set; } = true;
    public (int X, int Y) CursorPos { get; set; } = (500, 500);
    public ScreenMetrics Metrics { get; set; } = new(1920, 1080, 0, 0, 1920, 1080);

    public void InjectText(string text, CancellationToken cancellationToken) =>
        OnInjectText(text, cancellationToken);

    public void InjectEditKey(byte action, int count, CancellationToken cancellationToken) =>
        OnInjectEditKey(action, count, cancellationToken);

    public void TapMediaKey(string key) => OnTapMediaKey(key);

    public uint SendMouseButtons(IReadOnlyList<MouseButtonChange> changes, out int win32Error)
    {
        var sent = OnSendMouseButtons(changes);
        win32Error = sent < changes.Count ? OnSendMouseButtonsError(changes) : 0;
        return sent;
    }

    public int SendRelativeMouse(int dx, int dy, int wheel, int hWheel = 0)
    {
        OnSendRelativeMouse(dx, dy, wheel, hWheel);
        return OnSendRelativeMouseError(dx, dy, wheel, hWheel);
    }

    public int SendFineWheel(int vDelta, int hDelta)
    {
        OnSendFineWheel(vDelta, hDelta);
        return OnSendFineWheelError(vDelta, hDelta);
    }

    public bool InitializeTouch(uint maxContacts, uint mode) => TouchInitializeResult;

    public bool InjectTouch(NativeInput.POINTER_TOUCH_INFO[] contacts, out int win32Error)
    {
        var ok = OnInjectTouch(contacts);
        win32Error = ok ? 0 : (OnInjectTouchError?.Invoke(contacts) ?? TouchError);
        return ok;
    }

    public bool TryGetCursorPos(out int x, out int y)
    {
        x = CursorPos.X;
        y = CursorPos.Y;
        return true;
    }

    public ScreenMetrics GetScreenMetrics() => Metrics;
}
