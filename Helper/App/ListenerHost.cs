using System.Runtime.InteropServices;
using Microsoft.Win32;
using Windows.Devices.Bluetooth;
using Windows.Devices.Bluetooth.Rfcomm;
using Windows.Devices.Radios;
using Windows.Foundation;
using Windows.Networking.Sockets;

namespace BTyPortHelper.App;

/// <summary>
/// Decides when a WinRT Radio state notification or initial query represents an actual Off/On
/// transition requiring listener teardown or immediate restart.
/// </summary>
internal sealed class RadioTransitionGuard
{
    private readonly object _gate = new();
    private bool? _lastOn;

    internal void RecordObserved(bool isOn)
    {
        lock (_gate) _lastOn = isOn;
    }

    internal RadioAction OnStateChanged(bool isOn, bool hasActiveListener)
    {
        lock (_gate)
        {
            var previous = _lastOn;
            _lastOn = isOn;
            if (!isOn)
                return previous == false ? RadioAction.None : RadioAction.StopForRadioOff;
            return previous == true && hasActiveListener ? RadioAction.None : RadioAction.RestartForRadioOn;
        }
    }
}

internal enum RadioAction { None, StopForRadioOff, RestartForRadioOn }

/// <summary>
/// Tracks the latest listener/host status and serializes rendering so listener restarts
/// or wake transitions never overwrite an active peer's connected status.
/// </summary>
internal sealed class HostStatusState
{
    private readonly object _gate = new();
    private readonly object _renderGate = new();
    private Func<HelperText, string> _lastStatus = t => t.StatusStarting;
    private StatusTone _lastTone = StatusTone.Busy;

    internal void UpdateHost(Func<HelperText, string> statusProvider, StatusTone tone)
    {
        lock (_gate)
        {
            _lastStatus = statusProvider;
            _lastTone = tone;
        }
    }

    internal void ApplyIdle(Action<Func<HelperText, string>, StatusTone> render)
    {
        lock (_gate) render(_lastStatus, _lastTone);
    }

    internal void Refresh(
        Func<string?> latestActivePeer,
        Func<int> activeCount,
        Action<Func<HelperText, string>, StatusTone> render)
    {
        lock (_renderGate)
        {
            if (latestActivePeer() is string activePeer)
            {
                render(t => string.Format(t.StatusConnectedFmt, activePeer), StatusTone.Connected);
                return;
            }
            if (activeCount() == 0)
                ApplyIdle(render);
        }
    }
}

/// <summary>
/// SPP listener lifetime: SDP registration with backoff retry, WinRT Radio.StateChanged tracking,
/// and PowerRegisterSuspendResumeNotification rebuild across Modern Standby and S3 sleep/resume.
/// Accepted sockets are handed to the connection callback.
/// </summary>
internal sealed class ListenerHost : IDisposable
{
    private static readonly Guid SppUuid = new("00001101-0000-1000-8000-00805F9B34FB");
    private const uint DeviceNotifyCallback = 2;
    private const uint PbtApmSuspend = 0x0004;
    private const uint PbtApmResumeCritical = 0x0006;
    private const uint PbtApmResumeSuspend = 0x0007;
    private const uint PbtApmResumeAutomatic = 0x0012;

    private readonly TrayApp? _tray;
    private readonly TypedEventHandler<StreamSocketListener, StreamSocketListenerConnectionReceivedEventArgs> _onConnection;
    private readonly CancellationToken _shutdown;
    private readonly ListenerRestartCoordinator _restarts = new();
    private readonly ResumeEvidence _resume = new();
    private readonly RadioTransitionGuard _radioState = new();
    private readonly object _watcherGate = new();
    private readonly object _listenerLock = new();
    private readonly HostStatusState _hostStatus;
    private readonly Action? _onHostStatusChanged;

    private DeviceNotifyCallbackRoutine? _powerCallback;
    private IntPtr _powerHandle;
    private Radio? _watchedRadio;
    private bool _disposed;
    private RfcommServiceProvider? _provider;
    private volatile StreamSocketListener? _listener;

    internal ListenerHost(TrayApp? tray,
        TypedEventHandler<StreamSocketListener, StreamSocketListenerConnectionReceivedEventArgs> onConnection,
        CancellationToken shutdown,
        HostStatusState? hostStatus = null,
        Action? onHostStatusChanged = null)
    {
        _tray = tray;
        _onConnection = onConnection;
        _shutdown = shutdown;
        _hostStatus = hostStatus ?? new HostStatusState();
        _onHostStatusChanged = onHostStatusChanged;

        // 現代 Windows 筆電（S0 低電源閒置 / Modern Standby）不發 SystemEvents.PowerModeChanged.Resume；
        // PowerRegisterSuspendResumeNotification(DEVICE_NOTIFY_CALLBACK) 實測會穩定送出
        // PBT_APMSUSPEND / PBT_APMRESUMEAUTOMATIC / PBT_APMRESUMESUSPEND，並與 PowerModeChanged 共用去重。
        SystemEvents.PowerModeChanged += OnPowerModeChanged;
        _powerCallback = OnPowerSuspendResume;
        var parameters = new DeviceNotifySubscribeParameters
        {
            Callback = _powerCallback,
            Context = IntPtr.Zero,
        };
        var srResult = PowerRegisterSuspendResumeNotification(DeviceNotifyCallback, ref parameters, out _powerHandle);
        if (srResult != 0)
            Logger.Warn($"PowerRegisterSuspendResumeNotification 失敗 (code={srResult})，改依 PowerModeChanged 偵測休眠喚醒");
    }

    /// <summary>
    /// fire-and-forget：若藍牙還沒就緒、SDP 註冊失敗，後續會在背景按 backoff 重試，
    /// tray menu 也能正常互動。
    /// </summary>
    internal void Start() => _ = RestartWithRetryAsync();

    private void SetHostStatus(Func<HelperText, string> statusProvider, StatusTone tone = StatusTone.Busy)
    {
        _hostStatus.UpdateHost(statusProvider, tone);
        if (_onHostStatusChanged != null) _onHostStatusChanged();
        else if (_tray != null) _hostStatus.ApplyIdle(_tray.SetStatus);
    }

    // 給 tray menu「重新啟動監聽」用。
    internal Task RestartAsync()
    {
        Logger.Info("使用者請求重新啟動監聽");
        SetHostStatus(t => t.StatusRestarting);
        return RestartWithRetryAsync();
    }

    internal void Stop() => DisposeListener();

    private void DisposeListener()
    {
        RfcommServiceProvider? provider;
        StreamSocketListener? listener;
        lock (_listenerLock)
        {
            provider = _provider;
            listener = _listener;
            _provider = null;
            _listener = null;
        }
        try { provider?.StopAdvertising(); } catch { }
        try { listener?.Dispose(); } catch { }
    }

    public void Dispose()
    {
        Radio? previousRadio;
        IntPtr powerHandle;
        lock (_watcherGate)
        {
            if (_disposed) return;
            _disposed = true;
            previousRadio = _watchedRadio;
            _watchedRadio = null;
            powerHandle = _powerHandle;
            _powerHandle = IntPtr.Zero;
        }
        if (previousRadio != null)
        {
            try { previousRadio.StateChanged -= OnRadioStateChanged; } catch { }
        }
        SystemEvents.PowerModeChanged -= OnPowerModeChanged;
        if (powerHandle != IntPtr.Zero) PowerUnregisterSuspendResumeNotification(powerHandle);
        _powerCallback = null;
        DisposeListener();
    }

    private uint OnPowerSuspendResume(IntPtr context, uint type, IntPtr setting)
    {
        try
        {
            if (_disposed || _shutdown.IsCancellationRequested) return 0;
            switch (type)
            {
                case PbtApmSuspend:
                    _resume.OnSuspended();
                    break;
                case PbtApmResumeAutomatic:
                case PbtApmResumeSuspend:
                case PbtApmResumeCritical:
                    if (_resume.OnResumed()) _ = RestartAfterResumeAsync();
                    break;
            }
        }
        catch (Exception ex)
        {
            Logger.Warn($"電源事件處理例外: {ex.Message}");
        }
        return 0;
    }

    private void OnPowerModeChanged(object? sender, PowerModeChangedEventArgs e)
    {
        if (_disposed || _shutdown.IsCancellationRequested) return;
        if (e.Mode == PowerModes.Suspend) _resume.OnSuspended();
        else if (e.Mode == PowerModes.Resume && _resume.OnResumed()) _ = RestartAfterResumeAsync();
    }

    private void AttachRadioWatcher(Radio radio)
    {
        Radio? previous = null;
        lock (_watcherGate)
        {
            if (_disposed || ReferenceEquals(_watchedRadio, radio)) return;
            previous = _watchedRadio;
            _watchedRadio = radio;
            radio.StateChanged += OnRadioStateChanged;
        }
        if (previous != null)
        {
            try { previous.StateChanged -= OnRadioStateChanged; } catch { }
        }
    }

    private void OnRadioStateChanged(Radio sender, object args)
    {
        try
        {
            if (_disposed || _shutdown.IsCancellationRequested) return;
            lock (_watcherGate)
            {
                if (_disposed || !ReferenceEquals(_watchedRadio, sender)) return;
            }
            bool hasActiveListener;
            lock (_listenerLock) hasActiveListener = _listener != null;
            var action = _radioState.OnStateChanged(sender.State == RadioState.On, hasActiveListener);
            switch (action)
            {
                case RadioAction.StopForRadioOff:
                    Logger.Warn("偵測到 Windows 藍牙已關閉；Helper 保持常駐並等待恢復監聽");
                    SetHostStatus(t => t.StatusWaitingBtOn);
                    _ = StopForRadioOffAsync();
                    break;
                case RadioAction.RestartForRadioOn:
                    Logger.Info("偵測到 Windows 藍牙已開啟，重新啟動監聽");
                    SetHostStatus(t => t.StatusBtOnRestarting);
                    _ = RestartWithRetryAsync();
                    break;
            }
        }
        catch (Exception ex)
        {
            Logger.Error($"藍牙狀態變更處理例外: {ex.Message}");
        }
    }

    // 「藍牙未就緒」、「無線電明確關閉」與「真的失敗」分開回報：
    // - BluetoothNotReady：開機自啟常見，靠 backoff 重試直到堆疊就緒；
    // - RadioOff：已取得 Radio 且掛上 StateChanged，停止重試並等 Radio 打開事件；
    // - Failed：真的失敗，才用氣球通知使用者。
    internal enum ListenStart { Ok, BluetoothNotReady, RadioOff, Failed }

    internal static bool ShouldRetryStart(ListenStart result) =>
        result is ListenStart.BluetoothNotReady or ListenStart.Failed;

    // 開機或休眠喚醒瞬間 Radio 可能回 Unknown：不能當成確定關閉而停止 backoff，交給重試。
    internal static ListenStart ClassifyRadioState(RadioState state) => state switch
    {
        RadioState.On => ListenStart.Ok,
        RadioState.Off or RadioState.Disabled => ListenStart.RadioOff,
        _ => ListenStart.BluetoothNotReady,
    };

    private static CancellationTokenRegistration RegisterSafeCancel(CancellationToken ct, IAsyncInfo operation) =>
        ct.Register(() => { try { operation.Cancel(); } catch { } });

    private async Task<ListenStart> StartListenerAsync(CancellationToken ct)
    {
        RfcommServiceProvider? provider = null;
        StreamSocketListener? listener = null;
        try
        {
            ct.ThrowIfCancellationRequested();
            // 開機時藍牙堆疊常還沒就緒：此時 BindServiceNameAsync/StartAdvertising 可能「成功」
            // 卻沒真的把 SDP 廣播出去（症狀：tray 顯示「監聽中」、手機卻連不上，要手動「重新啟動
            // 監聽」才好）。先確認無線電真的 On 再註冊；若已掛上 StateChanged 且 Radio 關閉則停等事件。
            var readiness = await QueryAndWatchRadioAsync(ct);
            if (readiness != ListenStart.Ok)
            {
                Logger.Warn(readiness == ListenStart.RadioOff
                    ? "Windows 藍牙目前關閉，等待開啟事件恢復監聽"
                    : "藍牙無線電尚未就緒，稍後重試");
                return readiness;
            }
            ct.ThrowIfCancellationRequested();

            var creation = RfcommServiceProvider.CreateAsync(RfcommServiceId.FromUuid(SppUuid));
            // Request native cancellation, but always await its own completion. Do not build
            // an already-cancelled adapter task and treat it as proof that native work ended.
            using (RegisterSafeCancel(ct, creation))
                provider = await creation.AsTask();
            ct.ThrowIfCancellationRequested();
            listener = new StreamSocketListener();
            listener.ConnectionReceived += _onConnection;

            // 要求「已認證 + 加密」的 link 才接受連線，與兩個 Linux helper 的
            // RequireAuthentication=True 對齊。
            //
            // 為什麼不是 PlainSocket：PlainSocket 下我們完全只靠 remote MAC 判斷身分
            // （TryParseMacOrReject + AllowList），但 MAC 可被藍牙範圍內的攻擊者偽造，
            // 偽造一個已信任的 MAC 就能略過 TrustPrompt、直接把按鍵/觸控注入焦點視窗。
            // 要求 BluetoothEncryptionWithAuthentication 後，連線必須持有配對時建立的
            // link key 才能完成加密交握——把信任從「聲稱這個 MAC」收緊成「確實握有
            // 與本機 bonding 的金鑰」，光偽造 MAC 無法連入。
            //
            // 成本：對「已 HID 配對 (bonded)」的裝置，加密沿用既有 link key、不會重跑
            // 完整 SSP 配對，額外延遲很小（舊註解擔心的 ~500ms 是「重新配對」而非
            // 「沿用 bond 加密」的成本）。Android 端 SppController 已同步改為
            // secure-only RFCOMM，兩端直接對齊。
            var binding = listener.BindServiceNameAsync(
                provider.ServiceId.AsString(),
                SocketProtectionLevel.BluetoothEncryptionWithAuthentication);
            using (RegisterSafeCancel(ct, binding))
                await binding.AsTask();

            ct.ThrowIfCancellationRequested();
            provider.StartAdvertising(listener, true);
            var accepted = false;
            lock (_listenerLock)
            {
                if (!ct.IsCancellationRequested && !_disposed)
                {
                    _provider = provider;
                    _listener = listener;
                    accepted = true;
                }
            }
            if (!accepted)
            {
                ct.ThrowIfCancellationRequested();
                return ListenStart.Failed;
            }
            provider = null;
            listener = null;
            Logger.Info("SPP 監聽中");
            SetHostStatus(t => t.StatusListening, StatusTone.Listening);
            return ListenStart.Ok;
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
        catch (Exception ex)
        {
            ct.ThrowIfCancellationRequested();
            Logger.Error($"啟動監聽失敗: {ex.Message}");
            return ListenStart.Failed;
        }
        finally
        {
            // Failed/cancelled attempts own these locals until native completion and cleanup.
            try { provider?.StopAdvertising(); } catch { }
            try { listener?.Dispose(); } catch { }
        }
    }

    // 查詢藍牙無線電並綁定 StateChanged。查不到 / 查詢失敗時「不擋」（回 Ok 照舊嘗試）；
    // 還沒列舉到配接器回 BluetoothNotReady（交給 backoff 重試）；已綁定 Radio 且確定關閉回 RadioOff（等 StateChanged）。
    private async Task<ListenStart> QueryAndWatchRadioAsync(CancellationToken ct)
    {
        try
        {
            var enumeration = BluetoothAdapter.GetDefaultAsync();
            BluetoothAdapter? adapter;
            using (RegisterSafeCancel(ct, enumeration))
                adapter = await enumeration.AsTask();
            ct.ThrowIfCancellationRequested();
            if (adapter == null) return ListenStart.BluetoothNotReady;
            var query = adapter.GetRadioAsync();
            Radio? radio;
            using (RegisterSafeCancel(ct, query))
                radio = await query.AsTask();
            ct.ThrowIfCancellationRequested();
            if (radio == null) return ListenStart.Ok; // 查不到 radio 物件：別擋，照舊嘗試
            AttachRadioWatcher(radio);
            var state = radio.State;
            _radioState.RecordObserved(state == RadioState.On);
            return ClassifyRadioState(state);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
        catch (Exception ex)
        {
            ct.ThrowIfCancellationRequested();
            Logger.Warn($"查詢藍牙狀態失敗，照舊嘗試監聽: {ex.Message}");
            return ListenStart.Ok;               // 查詢失敗不擋
        }
    }

    private async Task RestartAfterResumeAsync()
    {
        try
        {
            // 喚醒當下藍牙堆疊常還在重新初始化，稍等再重建；之後仍失敗有 retry loop 兜底。
            await Task.Delay(TimeSpan.FromSeconds(3), _shutdown).ConfigureAwait(false);
            Logger.Info("系統從睡眠/待命喚醒，重新啟動監聽");
            SetHostStatus(t => t.StatusWakeRestarting);
            await RestartWithRetryAsync().ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (_shutdown.IsCancellationRequested) { }
        catch (Exception ex) { Logger.Error($"喚醒後重啟監聽失敗: {ex.Message}"); }
    }

    private Task StopForRadioOffAsync() => _restarts.RunAsync(_ =>
    {
        DisposeListener();
        SetHostStatus(t => t.StatusWaitingBtOn);
        return Task.CompletedTask;
    }, _shutdown);

    // 啟動失敗（最常見：開機時藍牙還沒就緒）就按 backoff 重試，tray 同步顯示進度；
    // 若已取得 Radio 且明確處於關閉狀態，由 StateChanged 在重新開啟時透過 RestartWithRetryAsync 喚醒，不再定時空轉。
    private Task RestartWithRetryAsync() => _restarts.RunAsync(RunListenerLoopAsync, _shutdown);

    private async Task RunListenerLoopAsync(CancellationToken ct)
    {
        // restart 路徑：把舊資源先 dispose 乾淨，否則 BindServiceNameAsync 會撞到既有 listener
        DisposeListener();

        // 開機時藍牙就緒前會連續回 NotReady，故前段間隔縮短，讓 BT 一就緒就能很快接上；
        // 之後才拉長到 30s 穩定重試，避免長期空轉。
        var delays = new[] { 2, 4, 8, 15, 30 };
        var attempt = 0;
        var failureBalloonShown = false;
        while (!ct.IsCancellationRequested)
        {
            var result = await StartListenerAsync(ct);
            ct.ThrowIfCancellationRequested();
            if (result == ListenStart.Ok) return;
            if (!ShouldRetryStart(result))
            {
                SetHostStatus(t => t.StatusWaitingBtOn);
                return;
            }

            var delaySec = delays[Math.Min(attempt, delays.Length - 1)];
            attempt++;
            var attemptNum = attempt;
            if (result == ListenStart.BluetoothNotReady)
            {
                // 開機或藍牙關閉常態：安靜等待，不當失敗嚇人。
                SetHostStatus(t => string.Format(t.StatusWaitBtRetryFmt, delaySec, attemptNum));
            }
            else
            {
                SetHostStatus(t => string.Format(t.StatusStartFailedRetryFmt, delaySec, attemptNum), StatusTone.Error);
                // 氣球只在第一次「真的失敗」時跳一次，之後重試靠 tray 狀態列就好。
                if (!failureBalloonShown)
                {
                    failureBalloonShown = true;
                    _tray?.ShowBalloon("BTyPort Helper", HelperStrings.Current.BalloonStartListenFailed);
                }
            }
            await Task.Delay(TimeSpan.FromSeconds(delaySec), ct);
        }
    }

    [UnmanagedFunctionPointer(CallingConvention.Winapi)]
    private delegate uint DeviceNotifyCallbackRoutine(IntPtr context, uint type, IntPtr setting);

    [StructLayout(LayoutKind.Sequential)]
    private struct DeviceNotifySubscribeParameters
    {
        public DeviceNotifyCallbackRoutine Callback;
        public IntPtr Context;
    }

    [DllImport("powrprof.dll", SetLastError = true)]
    private static extern uint PowerRegisterSuspendResumeNotification(
        uint flags,
        ref DeviceNotifySubscribeParameters recipient,
        out IntPtr registrationHandle);

    [DllImport("powrprof.dll", SetLastError = true)]
    private static extern uint PowerUnregisterSuspendResumeNotification(IntPtr registrationHandle);
}
