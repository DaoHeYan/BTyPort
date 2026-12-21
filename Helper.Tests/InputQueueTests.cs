using BTyPortHelper;
using BTyPortHelper.Inject;
using BTyPortHelper.Spp;

internal static class TestWait
{
    internal static async Task Until(Func<bool> condition)
    {
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(2));
        while (!condition()) await Task.Delay(5, timeout.Token);
    }
}

internal static class InputQueueTests
{
    private static TaskCompletionSource Signal() => new(TaskCreationOptions.RunContinuationsAsynchronously);
    private static void Check(bool condition, string message) { if (!condition) throw new Exception(message); }
    private static byte[] StagedInput() => new SppFrame(SppFrameType.HELLO, [1, 0, 0]).ToBytes()
        .Concat(new[] { "begin", "chunk_first", "chunk_last", "commit" }.SelectMany(ProtocolFixtureTests.FrameBytes)).ToArray();
    private static SppSession Session(Stream stream, INativeInput native) =>
        new(stream, TimeSpan.FromMilliseconds(150), TimeSpan.FromMilliseconds(20), nativeInput: native);

    internal static async Task HeartbeatDuringInjection()
    {
        using var gate = new ManualResetEventSlim();
        using var stop = new CancellationTokenSource();
        var injecting = Signal();
        var native = new FakeNativeInput
        {
            OnInjectText = (_, ct) => { injecting.TrySetResult(); gate.Wait(ct); }
        };
        using var input = new ScriptedStream(StagedInput());
        using var output = new MemoryStream();
        var running = Session(new DuplexStream(input, output), native).RunAsync(stop.Token);
        try
        {
            await injecting.Task;
            // Keep receiving while local injection is held beyond the normal heartbeat timeout.
            for (var i = 1; i <= 6; i++)
            {
                input.Receive(ProtocolFixtureTests.FrameBytes("ping"));
                var expected = 11 + i * 5; // WELCOME then one independent PONG per PING.
                await TestWait.Until(() => output.Length >= expected);
                Check(output.Length == expected && !running.IsCompleted, "Early text result or blocked heartbeat");
                await Task.Delay(40);
            }
            gate.Set();
            await TestWait.Until(() => output.Length == 51);
            using var replies = new MemoryStream(output.ToArray());
            Check(SppFrame.ReadFrom(replies).Type == SppFrameType.WELCOME, "Missing WELCOME");
            for (var i = 0; i < 6; i++) Check(SppFrame.ReadFrom(replies).Type == SppFrameType.PONG, "Heartbeat became a text receipt");
            Check(SppFrame.ReadFrom(replies).Type == SppFrameType.TEXT_RESULT, "Missing post-injection result");
        }
        finally { gate.Set(); stop.Cancel(); await running; }
    }

    private static byte[] StagedInputWithHeldMouse() => new SppFrame(SppFrameType.HELLO, [1, 0, 0]).ToBytes()
        .Concat(new SppFrame(SppFrameType.TOUCH, [0, 0, 0, 0, 1, 0, 5, 0, 1, 0, 0, 0]).ToBytes())
        .Concat(new[] { "begin", "chunk_first", "chunk_last", "commit" }.SelectMany(ProtocolFixtureTests.FrameBytes))
        .ToArray();

    internal static async Task SilentPeer()
    {
        var injecting = Signal();
        var releaseCalls = 0;
        var native = new FakeNativeInput
        {
            OnInjectText = (_, ct) => { injecting.TrySetResult(); ct.WaitHandle.WaitOne(); ct.ThrowIfCancellationRequested(); },
            OnSendMouseButtons = changes => { if (changes.Any(c => !c.IsDown)) Interlocked.Increment(ref releaseCalls); return (uint)changes.Count; }
        };
        using var input = new ScriptedStream(StagedInputWithHeldMouse());
        using var output = new MemoryStream();
        var running = Session(new DuplexStream(input, output), native).RunAsync(CancellationToken.None);
        await injecting.Task;
        await running;
        Check(input.Disposed && output.ToArray().Length == 11 && Volatile.Read(ref releaseCalls) == 1, "Silent peer bypassed heartbeat or received false result");
    }

    internal static async Task DisconnectCancelsInjection()
    {
        var injecting = Signal();
        var cancelling = Signal();
        var releaseCalls = 0;
        using var cleanupGate = new ManualResetEventSlim();
        var native = new FakeNativeInput
        {
            OnInjectText = (_, ct) =>
            {
                injecting.TrySetResult();
                ct.WaitHandle.WaitOne();
                cancelling.TrySetResult();
                cleanupGate.Wait();
                ct.ThrowIfCancellationRequested();
            },
            OnSendMouseButtons = changes => { if (changes.Any(c => !c.IsDown)) Interlocked.Increment(ref releaseCalls); return (uint)changes.Count; }
        };
        using var input = new ScriptedStream(StagedInputWithHeldMouse());
        using var output = new MemoryStream();
        var running = Session(new DuplexStream(input, output), native).RunAsync(CancellationToken.None);
        try
        {
            await injecting.Task;
            input.EndInput();
            await cancelling.Task;
            Check(!running.IsCompleted && Volatile.Read(ref releaseCalls) == 0, "Session returned before native input cleanup");
        }
        finally { cleanupGate.Set(); input.EndInput(); await running; }
        Check(input.Disposed && output.ToArray().Length == 11 && Volatile.Read(ref releaseCalls) == 1, "Disconnected input was acknowledged or left open");
    }

    internal static Task QueueOverflow() => Overflow(false);
    internal static Task ByteOverflow() => Overflow(true);

    internal static async Task RejectResponsiveV1()
    {
        var injected = false;
        var native = new FakeNativeInput { OnInjectText = (_, _) => injected = true };
        using var input = new ScriptedStream(new SppFrame(SppFrameType.HELLO, [1, 0, 0]).ToBytes()
            .Concat(new SppFrame(SppFrameType.TEXT, [65]).ToBytes())
            .Concat(ProtocolFixtureTests.FrameBytes("ping")).ToArray());
        using var output = new MemoryStream();
        await Session(new DuplexStream(input, output), native).RunAsync(CancellationToken.None);
        Check(!injected && output.ToArray().Length == 11, "Ambiguous v1 text was injected or acknowledged");
    }

    private static async Task Overflow(bool byteBudget)
    {
        var injecting = Signal();
        var injected = 0;
        var native = new FakeNativeInput
        {
            OnInjectText = (_, ct) =>
            {
                Interlocked.Increment(ref injected);
                injecting.TrySetResult();
                ct.WaitHandle.WaitOne();
                ct.ThrowIfCancellationRequested();
            }
        };
        using var input = new ScriptedStream(StagedInput());
        using var output = new MemoryStream();
        var running = Session(new DuplexStream(input, output), native).RunAsync(CancellationToken.None);
        await injecting.Task;
        var payload = byteBudget ? new byte[SppFrame.MaxPayloadSize] : new byte[] { 66 };
        input.Receive(Enumerable.Range(0, byteBudget ? 32 : 65)
            .SelectMany(_ => new SppFrame(SppFrameType.CONTROL, payload).ToBytes()).ToArray());
        await running;
        Check(injected == 1 && output.ToArray().Length == 11 && input.Disposed, "Overflow replayed queued input or failed to retire session");
    }

    internal static async Task TouchpadDuringLongTextWorksWithoutDisconnect()
    {
        using var gate = new ManualResetEventSlim();
        using var stop = new CancellationTokenSource();
        var injecting = Signal();
        var moveCount = 0;
        var clickCount = 0;
        var native = new FakeNativeInput
        {
            OnInjectText = (_, ct) => { injecting.TrySetResult(); gate.Wait(ct); },
            OnSendRelativeMouse = (_, _, _, _) => Interlocked.Increment(ref moveCount),
            OnSendMouseButtons = changes => { Interlocked.Increment(ref clickCount); return (uint)changes.Count; },
        };
        using var input = new ScriptedStream(StagedInput());
        using var output = new MemoryStream();
        var running = new SppSession(new DuplexStream(input, output), TimeSpan.FromSeconds(5), TimeSpan.FromMilliseconds(50), nativeInput: native).RunAsync(stop.Token);
        try
        {
            await injecting.Task;
            // Send 200 TOUCH frames (> old MaxPendingInputs = 64) while text injection is blocked.
            var moveFrame = new SppFrame(SppFrameType.TOUCH, [0, 0, 0, 0, 1, 0, 4, 0, 3, 255, 254, 0]).ToBytes();
            var clickDown = new SppFrame(SppFrameType.TOUCH, [0, 0, 0, 0, 1, 0, 5, 0, 1, 0, 0, 0]).ToBytes();
            var clickUp = new SppFrame(SppFrameType.TOUCH, [0, 0, 0, 0, 1, 0, 5, 0, 0, 0, 0, 0]).ToBytes();
            var frames = Enumerable.Range(0, 198).SelectMany(_ => moveFrame)
                .Concat(clickDown).Concat(clickUp).ToArray();
            input.Receive(frames);

            await TestWait.Until(() => Volatile.Read(ref moveCount) == 198 && Volatile.Read(ref clickCount) == 2);
            Check(!running.IsCompleted && output.Length == 11, "Pointer flood disconnected session or forged TEXT_RESULT");

            input.Receive(ProtocolFixtureTests.FrameBytes("ping"));
            await TestWait.Until(() => output.Length >= 16);
            Check(!running.IsCompleted, "Session died before text finished");

            gate.Set();
            await TestWait.Until(() => output.Length >= 26); // WELCOME(11) + PONG(5) + TEXT_RESULT(10)
            Check(!running.IsCompleted, "Session closed unexpectedly after long text");
        }
        finally
        {
            gate.Set();
            stop.Cancel();
            await running;
        }
    }

    internal static async Task FailedTouchInitKeepsMouseAndClearsPinchCap()
    {
        var readyMoves = 0;
        var nativeReady = new FakeNativeInput
        {
            TouchInitializeResult = true,
            OnSendRelativeMouse = (_, _, _, _) => readyMoves++,
        };
        using var inputReady = new ScriptedStream(new SppFrame(SppFrameType.HELLO, [1, 0, 0]).ToBytes());
        using var outputReady = new MemoryStream();
        using var stopReady = new CancellationTokenSource();
        var runReady = Session(new DuplexStream(inputReady, outputReady), nativeReady).RunAsync(stopReady.Token);
        await TestWait.Until(() => outputReady.Length >= 11);
        var capsReady = (ushort)((outputReady.ToArray()[6] << 8) | outputReady.ToArray()[7]);
        Check(capsReady == 0x19EF, $"Expected 0x19EF when touch init succeeds, got 0x{capsReady:X4}");
        stopReady.Cancel();
        await runReady;

        var moves = 0;
        var hWheels = 0;
        var fineVTotal = 0;
        var fineHTotal = 0;
        var buttonCalls = 0;
        var touchCalls = 0;
        var nativeFailed = new FakeNativeInput
        {
            TouchInitializeResult = false,
            OnSendRelativeMouse = (_, _, _, hw) => { if (hw != 0) hWheels++; else moves++; },
            OnSendFineWheel = (v, h) => { fineVTotal += v; fineHTotal += h; },
            OnSendMouseButtons = changes => { buttonCalls++; return (uint)changes.Count; },
            OnInjectTouch = _ => { touchCalls++; return false; },
        };
        var hello = new SppFrame(SppFrameType.HELLO, [1, 0, 0]).ToBytes();
        var move = new SppFrame(SppFrameType.TOUCH, [0, 0, 0, 0, 1, 0, 4, 0, 5, 255, 250, 0]).ToBytes();
        var btnDown = new SppFrame(SppFrameType.TOUCH, [0, 0, 0, 0, 1, 0, 5, 0, 1, 0, 0, 0]).ToBytes();
        var btnUp = new SppFrame(SppFrameType.TOUCH, [0, 0, 0, 0, 1, 0, 5, 0, 0, 0, 0, 0]).ToBytes();
        var hWheel = new SppFrame(SppFrameType.TOUCH, [0, 0, 0, 0, 1, 0, 6, 0, 10, 0, 0, 0]).ToBytes();
        // state=7 high-res wheel: x=hDelta (-15 = 0xFFF1), y=vDelta (+30 = 0x001E)
        var fineWheel = new SppFrame(SppFrameType.TOUCH, [0, 0, 0, 0, 1, 0, 7, 255, 241, 0, 30, 0]).ToBytes();
        // 2-contact pinch begin (state=8): 4-byte ts + count(2) + 2 * 7 bytes
        var pinch = new SppFrame(SppFrameType.TOUCH, [
            0, 0, 0, 0, 2,
            0, 8, 1, 0, 1, 0, 1,
            1, 8, 2, 0, 2, 0, 1,
        ]).ToBytes();
        using var input = new ScriptedStream(hello.Concat(move).Concat(btnDown).Concat(btnUp).Concat(hWheel).Concat(fineWheel).Concat(pinch).ToArray());
        using var output = new MemoryStream();
        using var stop = new CancellationTokenSource();
        var runFailed = Session(new DuplexStream(input, output), nativeFailed).RunAsync(stop.Token);
        await TestWait.Until(() => output.Length >= 11 && moves == 1 && buttonCalls == 2 && hWheels == 1 && fineVTotal == 30 && fineHTotal == -15);
        var capsFailed = (ushort)((output.ToArray()[6] << 8) | output.ToArray()[7]);
        Check(capsFailed == 0x19E7 && touchCalls == 0, $"Expected 0x19E7 and no InjectTouch calls, got 0x{capsFailed:X4} touchCalls={touchCalls}");
        stop.Cancel();
        await runFailed;
    }

    internal static async Task TouchOverflowDropsMotionButNeverAStateChange()
    {
        var move = new byte[] { 0, 0, 0, 0, 1, 0, 4, 0, 3, 255, 254, 0 };
        var fineWheel = new byte[] { 0, 0, 0, 0, 1, 0, 7, 0, 0, 0, 24, 0 };
        var pinchUpdate = new byte[] { 0, 0, 0, 0, 2, 0, 9, 1, 0, 1, 0, 0, 1, 9, 2, 0, 2, 0, 0 };
        var button = new byte[] { 0, 0, 0, 0, 1, 0, 5, 0, 1, 0, 0, 0 };
        Check(SppSession.IsDroppableMotion(move) && SppSession.IsDroppableMotion(fineWheel) && SppSession.IsDroppableMotion(pinchUpdate), "Motion was not droppable");
        Check(!SppSession.IsDroppableMotion(button) && !SppSession.IsDroppableMotion([0, 0, 0, 0, 1, 0, 4]) &&
            !SppSession.IsDroppableMotion([0, 0, 0, 0, 2, 0, 4, 0, 0, 0, 0, 0, 0, 5, 0, 1, 0, 0, 0]),
            "A state change or malformed packet was droppable");

        using var gate = new ManualResetEventSlim();
        using var stop = new CancellationTokenSource();
        var blocked = Signal();
        var moves = 0;
        var buttons = 0;
        var native = new FakeNativeInput
        {
            OnSendRelativeMouse = (_, _, _, _) => { Interlocked.Increment(ref moves); blocked.TrySetResult(); gate.Wait(); },
            OnSendMouseButtons = changes => { Interlocked.Increment(ref buttons); return (uint)changes.Count; },
        };
        var moveFrame = new SppFrame(SppFrameType.TOUCH, move).ToBytes();
        using var input = new ScriptedStream(new SppFrame(SppFrameType.HELLO, [1, 0, 0]).ToBytes().Concat(moveFrame).ToArray());
        using var output = new MemoryStream();
        var running = new SppSession(new DuplexStream(input, output), TimeSpan.FromSeconds(5), TimeSpan.FromMilliseconds(50), nativeInput: native).RunAsync(stop.Token);
        try
        {
            await blocked.Task;
            // The pointer worker is stuck on the first move: far more motion than the queue holds.
            input.Receive(Enumerable.Range(0, 600).SelectMany(_ => moveFrame).ToArray());
            input.Receive(ProtocolFixtureTests.FrameBytes("ping"));
            await TestWait.Until(() => output.Length >= 16); // WELCOME(11) + PONG(5): the reader passed the flood.
            Check(!running.IsCompleted, "Motion overflow retired the session");

            // The queue is still full. A button transition cannot be dropped, so the session retires.
            input.Receive(new SppFrame(SppFrameType.TOUCH, button).ToBytes());
            // Nothing observable changes until the stuck worker returns, so give the reader time
            // to reach the frame before releasing it; released too early the queue would have room.
            await Task.Delay(200);
            gate.Set();
            await running.WaitAsync(TimeSpan.FromSeconds(2));
            Check(Volatile.Read(ref buttons) == 0, "A button transition was injected after queue overflow");
            Check(Volatile.Read(ref moves) <= 257, "Dropped motion was injected");
        }
        finally
        {
            gate.Set();
            stop.Cancel();
            await running;
        }
    }

    internal static Task StagedTimeoutScalesUpToMaxBytes()
    {
        Check(SppSession.StagedTimeoutForBytes(1024) == TimeSpan.FromSeconds(90), "Small payload should stay at 90s minimum");
        Check(SppSession.StagedTimeoutForBytes(96 * 1024) > TimeSpan.FromSeconds(90), "96 KiB should scale above 90s");
        Check(SppSession.StagedTimeoutForBytes(256 * 1024) == TimeSpan.FromSeconds(300), "256 KiB payload should reach 300s ceiling");
        return Task.CompletedTask;
    }

    internal static async Task PreHandshakeAndShortRepeatedHelloRejected()
    {
        // Pre-HELLO TEXT_BEGIN and CONTROL must reject and close without injecting or replying.
        var injected = false;
        var mediaTapped = false;
        var native = new FakeNativeInput
        {
            OnInjectText = (_, _) => injected = true,
            OnTapMediaKey = _ => mediaTapped = true,
        };
        using (var textIn = new ScriptedStream(TextRejectionTests.Transaction(1, "early")))
        using (var textOut = new MemoryStream())
        {
            await Session(new DuplexStream(textIn, textOut), native).RunAsync(CancellationToken.None);
            Check(!injected && textOut.ToArray().Length == 0 && textIn.Disposed, "Pre-HELLO TEXT_BEGIN was not rejected");
        }
        using (var ctrlIn = new ScriptedStream(new SppFrame(SppFrameType.CONTROL, "media_key:mute"u8.ToArray()).ToBytes()))
        using (var ctrlOut = new MemoryStream())
        {
            await Session(new DuplexStream(ctrlIn, ctrlOut), native).RunAsync(CancellationToken.None);
            Check(!mediaTapped && ctrlOut.ToArray().Length == 0 && ctrlIn.Disposed, "Pre-HELLO CONTROL was not rejected");
        }
        // Short (< 3 bytes) repeated HELLO must still fail rather than send a second WELCOME.
        var hello = new SppFrame(SppFrameType.HELLO, [1, 0, 0]).ToBytes();
        var shortHello = new SppFrame(SppFrameType.HELLO, [1, 0]).ToBytes();
        using var repIn = new ScriptedStream(hello.Concat(shortHello).Concat(ProtocolFixtureTests.FrameBytes("ping")).ToArray());
        using var repOut = new MemoryStream();
        await Session(new DuplexStream(repIn, repOut), native).RunAsync(CancellationToken.None);
        Check(repOut.ToArray().Length == 11 && repIn.Disposed, $"Short repeated HELLO was accepted (out={repOut.ToArray().Length})");
    }

    internal static async Task MalformedInitialHelloRejected()
    {
        var native = new FakeNativeInput();
        var badHellos = new byte[][]
        {
            [1, 0],                                                   // Too short
            [2, 0, 0],                                                // Unsupported major version
            [1, 1, 0],                                                // Unsupported minor version
            [1, 0, 4],                                                // Name length exceeds payload
            [1, 0, 65, .. Enumerable.Repeat((byte)'A', 65)],          // Name length above 64-byte limit
            [1, 0, 1, 0xFF],                                          // Invalid UTF-8 device name
        };
        foreach (var payload in badHellos)
        {
            var hello = new SppFrame(SppFrameType.HELLO, payload).ToBytes();
            using var input = new ScriptedStream(hello.Concat(ProtocolFixtureTests.FrameBytes("ping")).ToArray());
            using var output = new MemoryStream();
            await Session(new DuplexStream(input, output), native).RunAsync(CancellationToken.None);
            Check(output.ToArray().Length == 0 && input.Disposed,
                $"Malformed initial HELLO ({Convert.ToHexString(payload)}) produced WELCOME/PONG");
        }

        // Valid v1.0 HELLO with UTF-8 device name still succeeds.
        var validHello = new SppFrame(SppFrameType.HELLO, [1, 0, 4, (byte)'h', (byte)'o', (byte)'s', (byte)'t']).ToBytes();
        using var okIn = new ScriptedStream(validHello.Concat(ProtocolFixtureTests.FrameBytes("ping")).ToArray());
        using var okOut = new MemoryStream();
        await Session(new DuplexStream(okIn, okOut), native).RunAsync(CancellationToken.None);
        Check(okOut.ToArray().Length == ProtocolFixtureTests.FrameBytes("welcome_windows").Length + ProtocolFixtureTests.FrameBytes("pong").Length,
            "Valid named HELLO did not receive WELCOME + PONG");
    }
}
