using System.Text;
using BTyPortHelper;
using BTyPortHelper.Inject;
using BTyPortHelper.Spp;

internal static class PeerSessionTests
{
    private static TaskCompletionSource Signal() => new(TaskCreationOptions.RunContinuationsAsynchronously);
    private static void Check(bool value, string reason) { if (!value) throw new Exception(reason); }
    private static async Task Cancelled(Task task)
    {
        try { await task; throw new Exception("Expected cancellation"); }
        catch (OperationCanceledException) { }
    }

    internal static async Task InjectionCleanup()
    {
        var native = new FakeNativeInput();
        var peers = new PeerSessionCoordinator(native);
        using var shutdown = new CancellationTokenSource();
        using var releaseGate = new ManualResetEventSlim();
        var mouseDown = Signal();
        var injecting = Signal();
        var releasing = Signal();
        var fresh = Signal();
        native.OnSendMouseButtons = changes => {
            if (changes.Any(c => c.IsDown)) mouseDown.TrySetResult();
            if (changes.Any(c => !c.IsDown)) { releasing.TrySetResult(); releaseGate.Wait(); }
            return (uint)changes.Count;
        };
        native.OnInjectText = (text, ct) => {
            if (text == "old") { injecting.TrySetResult(); ct.WaitHandle.WaitOne(); ct.ThrowIfCancellationRequested(); }
            else fresh.TrySetResult();
        };
        var hello = new SppFrame(SppFrameType.HELLO, [1, 0, 0]).ToBytes();
        var leftDown = new SppFrame(SppFrameType.TOUCH, [0, 0, 0, 0, 1, 0, 5, 0, 1, 0, 0, 0]).ToBytes();
        using var oldInput = new ScriptedStream(hello.Concat(leftDown).Concat(TextRejectionTests.Transaction(1, "old")).ToArray());
        using var newInput = new ScriptedStream(hello.Concat(TextRejectionTests.Transaction(2, "fresh")).ToArray());
        using var oldOutput = new MemoryStream();
        using var newOutput = new MemoryStream();
        var old = peers.RunAsync("phone", (ct, input) => new SppSession(new DuplexStream(oldInput, oldOutput), TimeSpan.FromSeconds(11), TimeSpan.FromSeconds(3), native, input).RunAsync(ct), shutdown.Token);
        Task? replacement = null;
        try
        {
            await mouseDown.Task;
            await injecting.Task;
            replacement = peers.RunAsync("PHONE", (ct, input) => new SppSession(new DuplexStream(newInput, newOutput), TimeSpan.FromSeconds(11), TimeSpan.FromSeconds(3), native, input).RunAsync(ct), shutdown.Token);
            await releasing.Task;
            Check(!fresh.Task.IsCompleted && peers.ActiveCount == 2, "Replacement overtook old input cleanup");
            releaseGate.Set();
            await fresh.Task;
            await newInput.ReadWaiting.Task;
            Check(oldInput.Disposed && oldOutput.ToArray().Length == 11, "Cancelled input was acknowledged or left open");
            Check(peers.ActiveCount == 1, "Late old completion removed the replacement");
        }
        finally
        {
            releaseGate.Set();
            shutdown.Cancel();
            await old;
            if (replacement != null) await replacement;
        }
        Check(peers.ActiveCount == 0 && newInput.Disposed, "Shutdown did not finish replacement cleanup");
    }

    internal static async Task ReplacementChain()
    {
        var peers = new PeerSessionCoordinator(new FakeNativeInput());
        using var shutdown = new CancellationTokenSource();
        var firstStarted = Signal();
        var cleanup = Signal();
        var release = Signal();
        var thirdStarted = Signal();
        var secondInjected = false;
        var first = peers.RunAsync("phone", async (ct, _) => {
            firstStarted.SetResult();
            try { await Task.Delay(Timeout.Infinite, ct); }
            finally { cleanup.SetResult(); await release.Task; }
        }, shutdown.Token);
        Task? second = null, third = null, fourth = null;
        try
        {
            await firstStarted.Task;
            second = peers.RunAsync("phone", (ct, _) => { ct.ThrowIfCancellationRequested(); secondInjected = true; return Task.CompletedTask; }, shutdown.Token);
            await cleanup.Task;
            third = peers.RunAsync("phone", async (ct, _) => { ct.ThrowIfCancellationRequested(); thirdStarted.SetResult(); await Task.Delay(Timeout.Infinite, ct); }, shutdown.Token);
            Check(!secondInjected && !thirdStarted.Task.IsCompleted && peers.ActiveCount == 3, "Replacement chain bypassed the oldest cleanup");
            release.SetResult();
            await thirdStarted.Task;
            await Cancelled(first);
            await Cancelled(second);
            Check(!secondInjected && peers.ActiveCount == 1, "Cancelled queued replacement injected");
            fourth = peers.RunAsync("phone", (ct, _) => { ct.ThrowIfCancellationRequested(); return Task.CompletedTask; }, shutdown.Token);
            await fourth;
            await Cancelled(third);
            Check(peers.ActiveCount == 0, "Old completion lost the current peer entry");
        }
        finally
        {
            release.TrySetResult();
            shutdown.Cancel();
            await Cancelled(first);
            if (second != null) await Cancelled(second);
            if (third != null) await Cancelled(third);
            if (fourth != null) await fourth;
        }
    }

    internal static async Task DifferentPeers()
    {
        var peers = new PeerSessionCoordinator(new FakeNativeInput());
        using var shutdown = new CancellationTokenSource();
        var started = Signal();
        var old = peers.RunAsync("first", async (ct, _) => { started.SetResult(); await Task.Delay(Timeout.Infinite, ct); }, shutdown.Token);
        try
        {
            await started.Task;
            await peers.RunAsync("second", (ct, _) => { ct.ThrowIfCancellationRequested(); return Task.CompletedTask; }, shutdown.Token);
            Check(!old.IsCompleted && peers.ActiveCount == 1, "An unrelated peer cancelled or blocked another peer");
        }
        finally { shutdown.Cancel(); await Cancelled(old); }
        Check(peers.ActiveCount == 0, "Peer count leaked");
    }

    internal static async Task QueuedShutdown()
    {
        var peers = new PeerSessionCoordinator(new FakeNativeInput());
        using var shutdown = new CancellationTokenSource();
        var started = Signal();
        var cleanup = Signal();
        var release = Signal();
        var pendingBodyDisposed = false;
        var first = peers.RunAsync("phone", async (ct, _) => {
            started.SetResult();
            try { await Task.Delay(Timeout.Infinite, ct); }
            finally { cleanup.SetResult(); await release.Task; }
        }, shutdown.Token);
        Task? pending = null;
        try
        {
            await started.Task;
            pending = peers.RunAsync("phone", (ct, _) => {
                try { ct.ThrowIfCancellationRequested(); throw new Exception("Queued work injected after shutdown"); }
                finally { pendingBodyDisposed = true; }
            }, shutdown.Token);
            await cleanup.Task;
            shutdown.Cancel();
            Check(!pendingBodyDisposed && peers.ActiveCount == 2, "Queued cleanup overtook the active body");
            release.SetResult();
            await Cancelled(first);
            await Cancelled(pending);
            Check(pendingBodyDisposed && peers.ActiveCount == 0, "Cancelled pending body did not dispose its socket");
        }
        finally
        {
            release.TrySetResult();
            shutdown.Cancel();
            await Cancelled(first);
            if (pending != null) await Cancelled(pending);
        }
    }

    internal static async Task DisconnectActiveAndQueued()
    {
        var native = new FakeNativeInput();
        var peers = new PeerSessionCoordinator(native);
        using var shutdown = new CancellationTokenSource();
        using var releaseGate = new ManualResetEventSlim();
        var mouseDown = Signal();
        var releasing = Signal();
        var released = 0;
        var queuedRanSession = false;
        var queuedBodyEntered = false;
        native.OnSendMouseButtons = changes =>
        {
            if (changes.Any(c => c.IsDown)) mouseDown.TrySetResult();
            if (changes.Any(c => !c.IsDown)) { releasing.TrySetResult(); releaseGate.Wait(); Interlocked.Increment(ref released); }
            return (uint)changes.Count;
        };
        var hello = new SppFrame(SppFrameType.HELLO, [1, 0, 0]).ToBytes();
        var leftDown = new SppFrame(SppFrameType.TOUCH, [0, 0, 0, 0, 1, 0, 5, 0, 1, 0, 0, 0]).ToBytes();
        using var input = new ScriptedStream(hello.Concat(leftDown).ToArray());
        using var output = new MemoryStream();
        var active = peers.RunAsync("aabbccddeeff",
            (ct, inputOwner) => new SppSession(new DuplexStream(input, output), TimeSpan.FromSeconds(11), TimeSpan.FromSeconds(3), native, inputOwner).RunAsync(ct),
            shutdown.Token);
        Task? queued = null;
        try
        {
            await mouseDown.Task;
            await input.ReadWaiting.Task;
            queued = peers.RunAsync("AABBCCDDEEFF", async (ct, inputOwner) =>
            {
                queuedBodyEntered = true;
                ct.ThrowIfCancellationRequested();
                queuedRanSession = true;
                await Task.CompletedTask;
            }, shutdown.Token);
            await releasing.Task;
            Check(peers.Disconnect("aabbccddeeff"), "Expected queued peer disconnect to find latest session");
            releaseGate.Set();
            await active;
            await Cancelled(queued);
            Check(Volatile.Read(ref released) == 1 && input.Disposed && !queuedRanSession && queuedBodyEntered && peers.ActiveCount == 0,
                "Disconnected peer did not release active inputs and cancel queued replacement");
            Check(!peers.Disconnect("AABBCCDDEEFF"), "Expected second disconnect to report no active session");
        }
        finally
        {
            releaseGate.Set();
            shutdown.Cancel();
            await active;
            if (queued != null) await Cancelled(queued);
        }
    }

    internal static async Task LatestActivePeerTracksRemainingAndEmptyState()
    {
        var peers = new PeerSessionCoordinator(new FakeNativeInput());
        var aStarted = Signal();
        var bStarted = Signal();
        var releaseA = Signal();
        var releaseB = Signal();
        Check(peers.LatestActivePeer == null, "Expected null LatestActivePeer initially");

        var taskA = peers.RunAsync("001122334455", async (_, _) =>
        {
            aStarted.SetResult();
            await releaseA.Task;
        }, CancellationToken.None);
        await aStarted.Task;
        Check(peers.LatestActivePeer == "001122334455", "Expected peer A as LatestActivePeer");

        var taskB = peers.RunAsync("AABBCCDDEEFF", async (_, _) =>
        {
            bStarted.SetResult();
            await releaseB.Task;
        }, CancellationToken.None);
        await bStarted.Task;
        Check(peers.LatestActivePeer == "AABBCCDDEEFF", "Expected peer B as LatestActivePeer");

        releaseB.SetResult();
        await taskB;
        Check(peers.LatestActivePeer == "001122334455", "Expected peer A as LatestActivePeer after B disconnected");

        releaseA.SetResult();
        await taskA;
        Check(peers.LatestActivePeer == null && peers.ActiveCount == 0, "Expected null LatestActivePeer after all disconnect");
    }
}
