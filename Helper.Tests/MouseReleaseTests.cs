using System.Text;
using BTyPortHelper;
using BTyPortHelper.Inject;
using BTyPortHelper.Spp;

internal static class MouseReleaseTests
{
    private static void Check(bool value, string reason) { if (!value) throw new Exception(reason); }
    private static byte[] Text(string value) =>
        new SppFrame(SppFrameType.HELLO, [1, 0, 0]).ToBytes()
            .Concat(TextRejectionTests.Transaction(1, value)).ToArray();
    private static SppSession Session(Stream stream, TouchInjector state, INativeInput native)
        => new(stream, TimeSpan.FromSeconds(3), TimeSpan.FromSeconds(1), native, state);

    // The session's worker injects committed text; keep the transport open until it lands
    // (or the session refuses to start), then disconnect.
    private static async Task Deliver(PeerSessionCoordinator peers, INativeInput native, string peer, string text, Func<bool> landed)
    {
        using var input = new ScriptedStream(Text(text));
        using var stop = new CancellationTokenSource();
        var running = peers.RunAsync(peer, (ct, state) => Session(new DuplexStream(input, new MemoryStream()), state, native).RunAsync(ct), stop.Token);
        await TestWait.Until(() => landed() || running.IsCompleted);
        stop.Cancel();
        await running;
    }

    internal static Task PartialRelease()
    {
        var state = new MouseButtonState();
        Check(state.Update(true, true, changes => (uint)changes.Count), "DOWN failed");
        Check(!state.Update(false, false, _ => 1) && state.HasHeldButtons, "Partial UP lost the remaining button");
        Check(state.Update(false, false, changes => {
            Check(changes.Count == 1 && !changes[0].IsLeft && !changes[0].IsDown, "Retry resent the accepted UP");
            return 1;
        }) && !state.HasHeldButtons, "Remaining UP did not clear ownership");
        Check(state.Update(false, false, _ => throw new Exception("Clean state issued native input")), "Clean state failed");
        return Task.CompletedTask;
    }

    internal static async Task TouchRecovery()
    {
        var native = new FakeNativeInput();
        var peers = new PeerSessionCoordinator(native);
        TouchInjector? original = null;
        var pinchBegin = new TouchPacket
        {
            Contacts =
            [
                new TouchPacket.Contact { Id = 0, State = 8, X = 2000, Y = 2000, Pressure = 1 },
                new TouchPacket.Contact { Id = 1, State = 8, X = 4000, Y = 4000, Pressure = 1 },
            ]
        };
        await peers.RunAsync("phone", (_, input) => {
            original = input;
            input.Inject(pinchBegin);
            native.OnInjectTouch = _ => false;
            input.ReleaseAll();
            return Task.CompletedTask;
        }, CancellationToken.None);
        var injected = false;
        native.OnInjectText = (_, _) => injected = true;
        using var rejected = new MemoryStream(Text("reject"));
        await peers.RunAsync("PHONE", (ct, input) => {
            Check(ReferenceEquals(original, input), "Failed touch ownership lost across disconnect");
            return Session(new DuplexStream(rejected, new MemoryStream()), input, native).RunAsync(ct);
        }, CancellationToken.None);
        Check(!injected && original!.HasHeldInput, "Fresh input passed an unresolved touch UP");
        native.OnInjectTouch = _ => true;
        await Deliver(peers, native, "phone", "fresh", () => injected);
        Check(injected && !original!.HasHeldInput, "Recovered touch UP did not admit fresh input");
    }

    internal static async Task DisconnectedRecovery()
    {
        var native = new FakeNativeInput();
        var peers = new PeerSessionCoordinator(native);
        using var stop = new CancellationTokenSource();
        var acceptUp = false;
        var held = false;
        var ups = 0;
        native.OnSendMouseButtons = changes => {
            if (changes.Any(c => !c.IsDown)) { ups++; if (!acceptUp) return 0; }
            foreach (var change in changes) held = change.IsDown;
            return (uint)changes.Count;
        };
        var injected = new List<string>();
        native.OnInjectText = (text, _) => { Check(!held || text == "other", "Fresh input preceded old UP"); injected.Add(text); };
        var down = new SppFrame(SppFrameType.TOUCH, [0, 0, 0, 0, 1, 0, 5, 0, 1, 0, 0, 0]).ToBytes();
        var hello = new SppFrame(SppFrameType.HELLO, [1, 0, 0]).ToBytes();
        using var oldInput = new ScriptedStream(hello.Concat(down).ToArray());
        var old = peers.RunAsync("phone", (ct, state) => Session(new DuplexStream(oldInput, new MemoryStream()), state, native).RunAsync(ct), stop.Token);
        // The reader no longer waits for input; disconnect only after the DOWN was injected.
        await TestWait.Until(() => held);
        stop.Cancel();
        await old;
        Check(held && ups == 1 && peers.ActiveCount == 0, "Failed cleanup was not retained after disconnect");

        await Deliver(peers, native, "second", "other", () => injected.Contains("other"));
        Check(ups == 1, "An unrelated peer released the old peer's button");
        using var rejected = new MemoryStream(Text("rejected"));
        using var output = new MemoryStream();
        await peers.RunAsync("PHONE", (ct, state) => Session(new DuplexStream(rejected, output), state, native).RunAsync(ct), CancellationToken.None);
        Check(held && ups == 2 && output.ToArray().Length == 0 && injected.SequenceEqual(["other"]), "Failed recovery read or acknowledged fresh input");

        acceptUp = true;
        await Deliver(peers, native, "phone", "fresh", () => injected.Contains("fresh"));
        Check(!held && ups == 3 && injected.SequenceEqual(["other", "fresh"]), "Later session failed to release retained input");
        using var clean = new MemoryStream();
        await peers.RunAsync("phone", (ct, state) => Session(new DuplexStream(clean, new MemoryStream()), state, native).RunAsync(ct), CancellationToken.None);
        Check(ups == 3 && peers.ActiveCount == 0, "Successful release left stale ownership");
    }

    internal static async Task QueuedRecovery()
    {
        var native = new FakeNativeInput();
        var peers = new PeerSessionCoordinator(native);
        var started = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var cleanup = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var release = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var first = peers.RunAsync("phone", async (ct, state) => {
            state.Inject(new TouchPacket { Contacts = [new TouchPacket.Contact { Id = 0, State = 5, X = 1, Y = 0, Pressure = 0 }] });
            started.SetResult();
            try { await Task.Delay(Timeout.Infinite, ct); }
            finally { cleanup.SetResult(); await release.Task; native.OnSendMouseButtons = _ => 0; state.ReleaseInputs(); }
        }, CancellationToken.None);
        await started.Task;
        using var queuedStop = new CancellationTokenSource();
        var second = peers.RunAsync("phone", (ct, _) => { ct.ThrowIfCancellationRequested(); throw new Exception("Cancelled queued work ran"); }, queuedStop.Token);
        await cleanup.Task;
        queuedStop.Cancel();
        release.SetResult();
        try { await first; } catch (OperationCanceledException) { }
        try { await second; } catch (OperationCanceledException) { }
        var released = false;
        native.OnSendMouseButtons = changes => {
            Check(changes.Count == 1 && changes[0] == new MouseButtonChange(true, false), "Queued cancellation lost old ownership");
            released = true; return 1;
        };
        native.OnInjectText = (_, _) => Check(released, "Fresh TEXT arrived before retained UP");
        using var input = new MemoryStream(Text("fresh"));
        await peers.RunAsync("phone", (ct, state) => Session(new DuplexStream(input, new MemoryStream()), state, native).RunAsync(ct), CancellationToken.None);
        Check(released && peers.ActiveCount == 0, "Queued session lost failed release");
    }

    internal static async Task ExpiredTouchContactsClearPinchAndAllowReconnect()
    {
        foreach (var errorCode in new[] { NativeInput.ERROR_INVALID_PARAMETER, NativeInput.ERROR_NOT_READY })
        {
            var native = new FakeNativeInput();
            var peers = new PeerSessionCoordinator(native);
            var pinchBegin = new TouchPacket
            {
                Contacts =
                [
                    new TouchPacket.Contact { Id = 0, State = 8, X = 2000, Y = 2000, Pressure = 1 },
                    new TouchPacket.Contact { Id = 1, State = 8, X = 4000, Y = 4000, Pressure = 1 },
                ]
            };
            uint seenUpFlags = 0;
            TouchInjector? original = null;
            await peers.RunAsync("phone", (_, input) => {
                original = input;
                input.Inject(pinchBegin);
                native.TouchError = errorCode;
                native.OnInjectTouch = contacts => {
                    seenUpFlags = contacts[0].pointerInfo.pointerFlags;
                    return false;
                };
                input.ReleaseAll();
                return Task.CompletedTask;
            }, CancellationToken.None);

            Check((seenUpFlags & NativeInput.POINTER_FLAG_CANCELED) != 0,
                $"ReleaseAll did not pass POINTER_FLAG_CANCELED (err={errorCode})");
            Check(!original!.HasHeldInput,
                $"Expired touch error {errorCode} permanently locked HasHeldInput");

            var injected = false;
            native.OnInjectTouch = _ => true;
            native.OnInjectText = (_, _) => injected = true;
            await Deliver(peers, native, "phone", "fresh", () => injected);
            Check(injected, $"Reconnect was rejected after Win32Err={errorCode}");
        }
    }

    internal static Task FailedUpdatePinchKeepsPreviousCoordinates()
    {
        var native = new FakeNativeInput();
        var injector = new TouchInjector(native);
        var captured = new List<(int Ax, int Ay, int Bx, int By)>();
        native.OnInjectTouch = contacts =>
        {
            captured.Add((
                contacts[0].pointerInfo.ptPixelLocation.x,
                contacts[0].pointerInfo.ptPixelLocation.y,
                contacts[1].pointerInfo.ptPixelLocation.x,
                contacts[1].pointerInfo.ptPixelLocation.y));
            return true;
        };

        injector.Inject(new TouchPacket
        {
            Contacts =
            [
                new TouchPacket.Contact { Id = 0, State = 8, X = 2000, Y = 2000, Pressure = 1 },
                new TouchPacket.Contact { Id = 1, State = 8, X = 4000, Y = 4000, Pressure = 1 },
            ]
        });
        Check(captured.Count == 1, "BeginPinch did not inject");
        var initialCoords = captured[0];

        Thread.Sleep(20); // Exceed PINCH_MIN_UPDATE_MS (12ms)
        native.TouchError = 1460; // ERROR_TIMEOUT (not fatal like 87/21, so pinch remains active)
        native.OnInjectTouch = contacts =>
        {
            captured.Add((
                contacts[0].pointerInfo.ptPixelLocation.x,
                contacts[0].pointerInfo.ptPixelLocation.y,
                contacts[1].pointerInfo.ptPixelLocation.x,
                contacts[1].pointerInfo.ptPixelLocation.y));
            return false;
        };
        injector.Inject(new TouchPacket
        {
            Contacts =
            [
                new TouchPacket.Contact { Id = 0, State = 9, X = 1000, Y = 1000, Pressure = 1 },
                new TouchPacket.Contact { Id = 1, State = 9, X = 7000, Y = 7000, Pressure = 1 },
            ]
        });
        Check(captured.Count == 2, "UpdatePinch was rate-limited unexpectedly");

        native.OnInjectTouch = contacts =>
        {
            captured.Add((
                contacts[0].pointerInfo.ptPixelLocation.x,
                contacts[0].pointerInfo.ptPixelLocation.y,
                contacts[1].pointerInfo.ptPixelLocation.x,
                contacts[1].pointerInfo.ptPixelLocation.y));
            return true;
        };
        injector.Inject(new TouchPacket
        {
            Contacts =
            [
                new TouchPacket.Contact { Id = 0, State = 10, X = 1000, Y = 1000, Pressure = 0 },
                new TouchPacket.Contact { Id = 1, State = 10, X = 7000, Y = 7000, Pressure = 0 },
            ]
        });
        Check(captured.Count == 3, "EndPinch did not inject");
        Check(captured[2] == initialCoords, "EndPinch used unapplied coordinates from failed UpdatePinch");
        return Task.CompletedTask;
    }
}
