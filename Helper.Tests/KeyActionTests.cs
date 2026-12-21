using System.Buffers.Binary;
using BTyPortHelper;
using BTyPortHelper.Spp;

internal static class KeyActionTests
{
    private sealed class TrackingInput(Func<byte[]> readOutput) : BTyPortHelper.Inject.INativeInput
    {
        public readonly List<string> Events = [];
        public bool FailEditKey { get; set; }
        public Exception? EditKeyException { get; set; }
        public bool EarlyAck { get; private set; }

        public void InjectText(string text, CancellationToken cancellationToken) =>
            Events.Add($"TEXT:{text}");

        public void InjectEditKey(byte action, int count, CancellationToken cancellationToken)
        {
            if (DecodeAll(readOutput()).Any(f => f.Type == SppFrameType.KEY_ACTION_RESULT && Events.Count(e => e.StartsWith("KEY:", StringComparison.Ordinal)) == DecodeAll(readOutput()).Count(x => x.Type == SppFrameType.KEY_ACTION_RESULT) - 1))
                EarlyAck = true;
            if (EditKeyException is not null) throw EditKeyException;
            if (FailEditKey) throw new System.ComponentModel.Win32Exception(5, "InjectEditKey failed");
            Events.Add($"KEY:{action}:{count}");
        }

        public void TapMediaKey(string key) => Events.Add($"MEDIA:{key}");
        public uint SendMouseButtons(IReadOnlyList<BTyPortHelper.Inject.MouseButtonChange> changes, out int win32Error) { win32Error = 0; return (uint)changes.Count; }
        public int SendRelativeMouse(int dx, int dy, int wheel, int hWheel = 0) => 0;
        public bool InitializeTouch(uint maxContacts, uint mode) => true;
        public bool InjectTouch(BTyPortHelper.Inject.NativeInput.POINTER_TOUCH_INFO[] contacts, out int win32Error) { win32Error = 0; return true; }
        public bool TryGetCursorPos(out int x, out int y) { x = 0; y = 0; return true; }
        public BTyPortHelper.Inject.ScreenMetrics GetScreenMetrics() => new(1920, 1080, 0, 0, 1920, 1080);
    }

    private static List<SppFrame> DecodeAll(byte[] wire)
    {
        var list = new List<SppFrame>();
        using var s = new MemoryStream(wire);
        while (s.Position < s.Length) list.Add(SppFrame.ReadFrom(s));
        return list;
    }

    public static async Task InjectsAndAcknowledges()
    {
        using var input = new ScriptedStream();
        using var output = new MemoryStream();
        using var cts = new CancellationTokenSource();
        var native = new TrackingInput(output.ToArray);
        var session = new SppSession(new DuplexStream(input, output),
            TimeSpan.FromMilliseconds(250), TimeSpan.FromMilliseconds(20), native);
        var running = session.RunAsync(cts.Token);
        try
        {
            input.Receive(ProtocolFixtureTests.FrameBytes("hello"));
            await TestWait.Until(() => output.ToArray().Length >= ProtocolFixtureTests.FrameBytes("welcome_windows").Length);
            Check(output.ToArray().SequenceEqual(ProtocolFixtureTests.FrameBytes("welcome_windows")),
                "WELCOME must advertise editKeys bit 11 and fineScroll bit 12 (0x19EF)");

            input.Receive(ProtocolFixtureTests.FrameBytes("begin"));
            input.Receive(ProtocolFixtureTests.FrameBytes("chunk_first"));
            input.Receive(ProtocolFixtureTests.FrameBytes("chunk_last"));
            input.Receive(ProtocolFixtureTests.FrameBytes("commit"));
            await TestWait.Until(() => DecodeAll(output.ToArray()).Count >= 2);

            input.Receive(ProtocolFixtureTests.FrameBytes("key_action_backspaces"));
            await TestWait.Until(() => DecodeAll(output.ToArray()).Count >= 3);

            var customEnter = new byte[7];
            BinaryPrimitives.WriteUInt32BigEndian(customEnter, 0x12345678u);
            customEnter[4] = 2;
            BinaryPrimitives.WriteUInt16BigEndian(customEnter.AsSpan(5), 1);
            input.Receive(new SppFrame(SppFrameType.KEY_ACTION, customEnter).ToBytes());
            await TestWait.Until(() => DecodeAll(output.ToArray()).Count >= 4);

            var frames = DecodeAll(output.ToArray());
            Check(!native.EarlyAck, "KEY_ACTION_RESULT must not arrive before InjectEditKey");
            Check(frames[1].Type == SppFrameType.TEXT_RESULT, "Expected TEXT_RESULT");
            Check(frames[2].ToBytes().SequenceEqual(ProtocolFixtureTests.FrameBytes("key_action_result_success")),
                "Expected key_action_result_success wire");
            Check(frames[3].Type == SppFrameType.KEY_ACTION_RESULT
                && BinaryPrimitives.ReadUInt32BigEndian(frames[3].Payload) == 0x12345678u
                && frames[3].Payload[4] == 0,
                "Expected enter KEY_ACTION_RESULT");

            Check(native.Events.SequenceEqual(["TEXT:中🙂文\nZ", "KEY:1:2", "KEY:2:1"]),
                $"Unexpected event sequence: {string.Join(", ", native.Events)}");

            var (backVk, backScan) = BTyPortHelper.Inject.TextInjector.ResolveEditKey(1);
            var backDown = BTyPortHelper.Inject.TextInjector.MakeVirtualKey(backVk, backScan, keyUp: false);
            Check(backVk == 0x08 && backDown.u.ki.wScan != 0 && backDown.u.ki.wScan == backScan,
                $"Backspace scan code must be populated (vk=0x{backVk:X2}, wScan=0x{backDown.u.ki.wScan:X2})");

            var (enterVk, enterScan) = BTyPortHelper.Inject.TextInjector.ResolveEditKey(2);
            var enterDown = BTyPortHelper.Inject.TextInjector.MakeVirtualKey(enterVk, enterScan, keyUp: false);
            Check(enterVk == 0x0D && enterDown.u.ki.wScan != 0 && enterDown.u.ki.wScan == enterScan,
                $"Enter scan code must be populated (vk=0x{enterVk:X2}, wScan=0x{enterDown.u.ki.wScan:X2})");
        }
        finally
        {
            input.EndInput();
            cts.Cancel();
            await running;
        }
    }

    public static async Task RejectsInvalidAndInterleaved()
    {
        var invalidPayloads = new[]
        {
            new byte[6],
            new byte[8],
            new byte[] { 0, 0, 0, 0, 1, 0, 1 },
            new byte[] { 0, 0, 0, 1, 0, 0, 1 },
            new byte[] { 0, 0, 0, 1, 3, 0, 1 },
            new byte[] { 0, 0, 0, 1, 1, 0, 0 },
            new byte[] { 0, 0, 0, 1, 1, 4, 1 },
        };
        foreach (var payload in invalidPayloads)
        {
            await ExpectClosed(new[]
            {
                ProtocolFixtureTests.FrameBytes("hello"),
                new SppFrame(SppFrameType.KEY_ACTION, payload).ToBytes(),
            });
        }
        await ExpectClosed(new[] { ProtocolFixtureTests.FrameBytes("key_action_backspaces") });
        await ExpectClosed(new[]
        {
            ProtocolFixtureTests.FrameBytes("hello"),
            ProtocolFixtureTests.FrameBytes("begin"),
            ProtocolFixtureTests.FrameBytes("key_action_backspaces"),
        });
    }

    public static async Task NativeFailureClosesWithoutAck()
    {
        using var input = new ScriptedStream();
        using var output = new MemoryStream();
        using var cts = new CancellationTokenSource();
        var native = new TrackingInput(output.ToArray) { FailEditKey = true };
        var session = new SppSession(new DuplexStream(input, output),
            TimeSpan.FromMilliseconds(250), TimeSpan.FromMilliseconds(20), native);
        var running = session.RunAsync(cts.Token);
        try
        {
            input.Receive(ProtocolFixtureTests.FrameBytes("hello"));
            await TestWait.Until(() => output.ToArray().Length >= ProtocolFixtureTests.FrameBytes("welcome_windows").Length);
            input.Receive(ProtocolFixtureTests.FrameBytes("key_action_backspaces"));
            await TestWait.Until(() => running.IsCompleted);
            var nonPongs = DecodeAll(output.ToArray()).Where(f => f.Type != SppFrameType.PONG).ToList();
            Check(nonPongs.Count == 1 && nonPongs[0].Type == SppFrameType.WELCOME,
                "Native edit-key failure must retire session without KEY_ACTION_RESULT");
        }
        finally
        {
            input.EndInput();
            cts.Cancel();
            await running;
        }
    }

    public static async Task BlockedBeforeInjectionKeepsSessionOpen()
    {
        Check(BTyPortHelper.Inject.TextInjector.CreateSendInputFailure(0, 4, false, 5, "chunk")
            is BTyPortHelper.Inject.InputBlockedBeforeInjectionException,
            "Zero sent on first batch must be classified as blocked before injection");
        Check(BTyPortHelper.Inject.TextInjector.CreateSendInputFailure(0, 4, true, 5, "chunk")
            is not BTyPortHelper.Inject.InputBlockedBeforeInjectionException,
            "Zero sent after an earlier successful batch must remain an unknown partial failure");
        Check(BTyPortHelper.Inject.TextInjector.CreateSendInputFailure(2, 4, false, 5, "chunk")
            is not BTyPortHelper.Inject.InputBlockedBeforeInjectionException,
            "Partially accepted batch must remain an unknown failure");

        using var input = new ScriptedStream();
        using var output = new MemoryStream();
        using var cts = new CancellationTokenSource();
        var native = new TrackingInput(output.ToArray)
        {
            EditKeyException = new BTyPortHelper.Inject.InputBlockedBeforeInjectionException(5, "UIPI blocked"),
        };
        var session = new SppSession(new DuplexStream(input, output),
            TimeSpan.FromMilliseconds(250), TimeSpan.FromMilliseconds(20), native);
        var running = session.RunAsync(cts.Token);
        try
        {
            input.Receive(ProtocolFixtureTests.FrameBytes("hello"));
            await TestWait.Until(() => output.ToArray().Length >= ProtocolFixtureTests.FrameBytes("welcome_windows").Length);
            input.Receive(ProtocolFixtureTests.FrameBytes("key_action_backspaces"));
            await TestWait.Until(() => DecodeAll(output.ToArray()).Any(f => f.Type == SppFrameType.KEY_ACTION_RESULT));

            native.EditKeyException = null;
            var secondPayload = new byte[7];
            BinaryPrimitives.WriteUInt32BigEndian(secondPayload, 99u);
            secondPayload[4] = 2; // Enter
            BinaryPrimitives.WriteUInt16BigEndian(secondPayload.AsSpan(5), 1);
            input.Receive(new SppFrame(SppFrameType.KEY_ACTION, secondPayload).ToBytes());
            await TestWait.Until(() => DecodeAll(output.ToArray()).Count(f => f.Type == SppFrameType.KEY_ACTION_RESULT) == 2);

            var results = DecodeAll(output.ToArray()).Where(f => f.Type == SppFrameType.KEY_ACTION_RESULT).ToList();
            Check(results[0].Payload[4] == 1, "Pre-injection block must reply KEY_ACTION_RESULT status 1");
            Check(results[1].Payload[4] == 0 && BinaryPrimitives.ReadUInt32BigEndian(results[1].Payload) == 99u,
                "Preserved session must execute subsequent KEY_ACTION normally");
            Check(native.Events.SequenceEqual(["KEY:2:1"]), "Only the unblocked subsequent KEY_ACTION should record completion");
            Check(!running.IsCompleted, "Session must stay open after pre-injection UIPI block");
        }
        finally
        {
            input.EndInput();
            cts.Cancel();
            await running;
        }
    }

    private static async Task ExpectClosed(byte[][] inputs)
    {
        using var input = new ScriptedStream();
        using var output = new MemoryStream();
        using var cts = new CancellationTokenSource();
        var native = new TrackingInput(output.ToArray);
        var running = new SppSession(new DuplexStream(input, output),
            TimeSpan.FromMilliseconds(250), TimeSpan.FromMilliseconds(20), native).RunAsync(cts.Token);
        try
        {
            foreach (var frame in inputs) input.Receive(frame);
            await TestWait.Until(() => running.IsCompleted);
            Check(native.Events.Count == 0, "Invalid KEY_ACTION must never inject");
        }
        finally
        {
            input.EndInput();
            cts.Cancel();
            await running;
        }
    }

    private static void Check(bool condition, string message)
    {
        if (!condition) throw new Exception(message);
    }
}
