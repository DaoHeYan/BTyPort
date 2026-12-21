using BTyPortHelper.App;

internal static class ListenerRestartTests
{
    private static TaskCompletionSource Signal() => new(TaskCreationOptions.RunContinuationsAsynchronously);
    private static void Check(bool value, string reason) { if (!value) throw new Exception(reason); }

    internal static async Task LatestQueuedRequest()
    {
        var coordinator = new ListenerRestartCoordinator();
        var active = Signal();
        var cancelled = Signal();
        var release = Signal();
        var bStarted = false;
        var cStarted = false;
        var a = coordinator.RunAsync(async ct => {
            using var registration = ct.Register(() => cancelled.TrySetResult());
            active.SetResult();
            await release.Task; // Native operation ignores cancellation until it returns.
        }, CancellationToken.None);
        await active.Task;
        var b = coordinator.RunAsync(_ => { bStarted = true; return Task.CompletedTask; }, CancellationToken.None);
        await cancelled.Task;
        var c = coordinator.RunAsync(_ => { cStarted = true; return Task.CompletedTask; }, CancellationToken.None);
        try
        {
            await b; // A stale queued request must finish before A's platform gate opens.
            Check(!bStarted && !cStarted && !a.IsCompleted && !c.IsCompleted, "Queue cancellation bypassed the active platform operation");
        }
        finally { release.TrySetResult(); }
        await Task.WhenAll(a, b, c);
        Check(!bStarted && cStarted, "Newest request did not replace the queued request");
    }

    internal static async Task ActiveCancellation()
    {
        var coordinator = new ListenerRestartCoordinator();
        await coordinator.RunAsync(_ => Task.CompletedTask, CancellationToken.None);
        var active = Signal();
        var cancelled = Signal();
        var cleanup = Signal();
        var cleaned = false;
        var replacementStarted = false;
        var b = coordinator.RunAsync(async ct => {
            active.SetResult();
            try { await Task.Delay(Timeout.Infinite, ct); }
            finally { cancelled.SetResult(); await cleanup.Task; cleaned = true; }
        }, CancellationToken.None);
        await active.Task;
        var c = coordinator.RunAsync(_ => {
            Check(cleaned, "Replacement overtook native cleanup");
            replacementStarted = true;
            return Task.CompletedTask;
        }, CancellationToken.None);
        try { await cancelled.Task; Check(!replacementStarted && !b.IsCompleted, "Cancel was treated as completed cleanup"); }
        finally { cleanup.TrySetResult(); }
        await Task.WhenAll(b, c);
        Check(replacementStarted, "Newest request failed to cancel an active predecessor");
    }

    internal static async Task Shutdown()
    {
        var coordinator = new ListenerRestartCoordinator();
        using var shutdown = new CancellationTokenSource();
        var started = Signal();
        var release = Signal();
        var queuedStarted = false;
        var a = coordinator.RunAsync(async _ => { started.SetResult(); await release.Task; }, shutdown.Token);
        await started.Task;
        var b = coordinator.RunAsync(_ => { queuedStarted = true; return Task.CompletedTask; }, shutdown.Token);
        shutdown.Cancel();
        try { await b; Check(!queuedStarted && !a.IsCompleted, "Shutdown started queued work or ignored in-progress native work"); }
        finally { release.TrySetResult(); }
        await a;
        await coordinator.RunAsync(_ => { throw new Exception("Work started after shutdown"); }, shutdown.Token);
    }

    internal static async Task FaultAndRecovery()
    {
        var coordinator = new ListenerRestartCoordinator();
        try
        {
            await coordinator.RunAsync(_ => throw new InvalidDataException("platform fault"), CancellationToken.None);
            throw new Exception("Platform error was swallowed");
        }
        catch (InvalidDataException) { }
        var recovered = false;
        await coordinator.RunAsync(_ => { recovered = true; return Task.CompletedTask; }, CancellationToken.None);
        Check(recovered, "Failed request leaked the serial lock");
    }

    internal static async Task CancellationCallbackFailure()
    {
        var coordinator = new ListenerRestartCoordinator();
        var started = Signal();
        var release = Signal();
        var latestStarted = false;
        var a = coordinator.RunAsync(async ct => {
            using var registration = ct.Register(() => throw new InvalidDataException("native cancel fault"));
            started.SetResult();
            await release.Task;
        }, CancellationToken.None);
        await started.Task;
        Task? latest = null;
        try
        {
            try
            {
                await coordinator.RunAsync(_ => throw new Exception("Failed cancellation started another body"), CancellationToken.None);
                throw new Exception("Cancellation callback error was swallowed");
            }
            catch (AggregateException ex) when (ex.InnerExceptions.Single() is InvalidDataException) { }
            latest = coordinator.RunAsync(_ => { latestStarted = true; return Task.CompletedTask; }, CancellationToken.None);
            Check(!latestStarted && !a.IsCompleted, "Cancel callback failure released active native work");
        }
        finally { release.TrySetResult(); }
        await a;
        if (latest != null) await latest;
        Check(latestStarted, "Cancel callback failure leaked request ownership");
    }

    internal static Task HostStatusPreservesConnectedPeer()
    {
        var state = new HostStatusState();
        var rendered = new List<(string Text, StatusTone Tone)>();
        var text = HelperStrings.Current;
        string? activePeer = null;
        var activeCount = 0;

        void Refresh() => state.Refresh(
            () => activePeer,
            () => activeCount,
            (provider, tone) => rendered.Add((provider(text), tone)));

        // Idle start/restart updates the visible status normally.
        state.UpdateHost(t => t.StatusListening, StatusTone.Listening);
        Refresh();
        Check(rendered.Count == 1 && rendered[0] == (text.StatusListening, StatusTone.Listening),
            "Idle host status did not render StatusListening");

        // Connected peer wins over wake/manual listener restart status, while storing latest idle status.
        activePeer = "AA:BB:CC:DD:EE:FF";
        activeCount = 1;
        state.UpdateHost(t => t.StatusWakeRestarting, StatusTone.Busy);
        Refresh();
        state.UpdateHost(t => t.StatusListening, StatusTone.Listening);
        Refresh();
        var expectedConnected = string.Format(text.StatusConnectedFmt, activePeer);
        Check(rendered[^2] == (expectedConnected, StatusTone.Connected) &&
              rendered[^1] == (expectedConnected, StatusTone.Connected),
            "Host status update overwrote active connected peer");

        // Latest idle status is restored only when no active sessions remain.
        state.UpdateHost(t => t.StatusWaitingBtOn, StatusTone.Busy);
        Refresh();
        activePeer = null;
        Refresh();
        Check(rendered[^1] == (expectedConnected, StatusTone.Connected),
            "Idle status overwrote tray while ActiveCount was still non-zero");

        activeCount = 0;
        Refresh();
        Check(rendered[^1] == (text.StatusWaitingBtOn, StatusTone.Busy),
            "Disconnect did not restore the latest stored host status");
        return Task.CompletedTask;
    }
}
