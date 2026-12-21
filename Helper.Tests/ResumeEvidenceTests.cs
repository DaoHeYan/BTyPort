using BTyPortHelper.App;
using Windows.Devices.Radios;

internal static class ResumeEvidenceTests
{
    private static void Check(bool value, string reason) { if (!value) throw new Exception(reason); }

    internal static Task CoalescesDuplicateResumeEventsInSingleWake()
    {
        long now = 0;
        var evidence = new ResumeEvidence(() => now);
        evidence.OnSuspended();
        now += 10_000;
        Check(evidence.OnResumed(), "First resume notification (PBT_APMRESUMEAUTOMATIC) did not trigger rebuild");
        now += 21;
        Check(!evidence.OnResumed(), "Paired PBT_APMRESUMESUSPEND for the same wake was not coalesced");
        now += 50;
        Check(!evidence.OnResumed(), "PowerModeChanged.Resume for the same wake was not coalesced");
        return Task.CompletedTask;
    }

    internal static Task ShortBackToBackStandbyCyclesBothRebuild()
    {
        long now = 0;
        var evidence = new ResumeEvidence(() => now);
        evidence.OnSuspended();
        now += 10_200; // Matches observed <12s S0 standby wake #1.
        Check(evidence.OnResumed(), "First short S0 wake did not rebuild");

        now += 5_400; // Re-enters standby 5.4s later (<30s old threshold!).
        evidence.OnSuspended();
        now += 9_500;
        Check(evidence.OnResumed(), "Second rapid S0 standby cycle was suppressed after a suspend signal");
        return Task.CompletedTask;
    }

    internal static Task ResumeWithoutSuspendRebuildsAfterDuplicateWindow()
    {
        long now = 0;
        var evidence = new ResumeEvidence(() => now);
        now += 1_000;
        Check(evidence.OnResumed(), "Resume notification without prior Suspend was ignored");
        now += 4_000;
        Check(!evidence.OnResumed(), "Resume within duplicate window was not suppressed");
        now += 1_000;
        Check(evidence.OnResumed(), "Later resume after duplicate window did not rebuild");
        return Task.CompletedTask;
    }

    internal static Task RadioTransitionGuardFiltersRedundantEvents()
    {
        var guard = new RadioTransitionGuard();
        guard.RecordObserved(true);
        Check(guard.OnStateChanged(true, hasActiveListener: true) == RadioAction.None,
            "Duplicate Radio.On while listening triggered needless restart");
        Check(guard.OnStateChanged(false, hasActiveListener: true) == RadioAction.StopForRadioOff,
            "Radio.Off did not stop active listener");
        Check(guard.OnStateChanged(false, hasActiveListener: false) == RadioAction.None,
            "Repeated Radio.Off triggered duplicate stop");
        Check(guard.OnStateChanged(true, hasActiveListener: false) == RadioAction.RestartForRadioOn,
            "Radio.On after Off did not immediately restart listener");
        Check(guard.OnStateChanged(true, hasActiveListener: false) == RadioAction.RestartForRadioOn,
            "Radio.On without active listener failed to recover");
        Check(!ListenerHost.ShouldRetryStart(ListenerHost.ListenStart.RadioOff),
            "Known radio-off state must wait for StateChanged instead of polling");
        Check(ListenerHost.ShouldRetryStart(ListenerHost.ListenStart.BluetoothNotReady),
            "Missing adapter during cold boot must keep retry backoff active");
        Check(ListenerHost.ClassifyRadioState(RadioState.On) == ListenerHost.ListenStart.Ok,
            "Radio.On must start the listener");
        Check(ListenerHost.ClassifyRadioState(RadioState.Off) == ListenerHost.ListenStart.RadioOff,
            "Radio.Off must wait for StateChanged");
        Check(ListenerHost.ClassifyRadioState(RadioState.Disabled) == ListenerHost.ListenStart.RadioOff,
            "Radio.Disabled must wait for StateChanged");
        Check(ListenerHost.ClassifyRadioState(RadioState.Unknown) == ListenerHost.ListenStart.BluetoothNotReady,
            "Radio.Unknown during boot/resume must keep retry backoff instead of waiting for Off→On");
        return Task.CompletedTask;
    }
}
