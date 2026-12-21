using System.Buffers.Binary;
using System.Text;
using BTyPortHelper;
using BTyPortHelper.Inject;
using BTyPortHelper.Spp;

internal static class TextRejectionTests
{
    private const string TaggedFlag = "\U0001F3F4\U000E0067\U000E0062\U000E0065\U000E006E\U000E0067\U000E007F";

    internal static Task ScalarFiltering()
    {
        var allowed = "中👩‍💻\u200c❤️" + TaggedFlag + "漢\U000E0100\U0001D11E\n";
        if (SppSession.SanitizeTextForInjection(allowed) != allowed)
            throw new Exception("Legal supplementary Unicode or emoji tags were changed");
        // Musical BEGIN BEAM and LANGUAGE TAG are Cf outside the BMP, unlike emoji tags.
        var refused = "A\U0001D173B\U000E0001C\u202eD";
        if (SppSession.SanitizeTextForInjection(refused) != "ABCD")
            throw new Exception("Supplementary and BMP format policy diverged");
        return Task.CompletedTask;
    }

    internal static async Task SupplementaryRejectionKeepsSession()
    {
        var injected = new List<string>();
        var native = new FakeNativeInput { OnInjectText = (text, _) => injected.Add(text) };
        using var input = new ScriptedStream(new SppFrame(SppFrameType.HELLO, [1, 0, 0]).ToBytes()
            .Concat(Transaction(1, "before\U0001D173after")).ToArray());
        using var output = new MemoryStream();
        using var stop = new CancellationTokenSource();
        var run = new SppSession(new DuplexStream(input, output), TimeSpan.FromSeconds(2), TimeSpan.FromMilliseconds(50), nativeInput: native).RunAsync(stop.Token);
        try
        {
            await TestWait.Until(() => output.Length >= 21);
            if (run.IsCompleted || injected.Count != 0) throw new Exception("Refusal closed transport or injected partial text");
            using (var replies = new MemoryStream(output.ToArray()))
            {
                SppFrame.ReadFrom(replies);
                var refused = SppFrame.ReadFrom(replies);
                if (refused.Type != SppFrameType.TEXT_RESULT || refused.Payload[4] != 1 ||
                    BinaryPrimitives.ReadUInt32BigEndian(refused.Payload) != 1)
                    throw new Exception("Supplementary format did not get its definite refusal");
            }
            var fresh = "fresh" + TaggedFlag;
            input.Receive(Transaction(2, fresh));
            await TestWait.Until(() => output.Length >= 31);
            if (injected.Count != 1 || injected[0] != fresh || run.IsCompleted)
                throw new Exception("Fresh tagged emoji did not survive the same session");
        }
        finally { stop.Cancel(); await run; }
    }

    internal static byte[] Transaction(uint id, string text) => Transaction(id, Encoding.UTF8.GetBytes(text));
    private static byte[] Transaction(uint id, byte[] bytes)
    {
        var begin = new byte[16];
        BinaryPrimitives.WriteUInt32BigEndian(begin, id);
        BinaryPrimitives.WriteUInt32BigEndian(begin.AsSpan(4), (uint)bytes.Length);
        ulong hash = 14695981039346656037UL;
        foreach (var value in bytes) hash = unchecked((hash ^ value) * 1099511628211UL);
        BinaryPrimitives.WriteUInt64BigEndian(begin.AsSpan(8), hash);
        var chunk = new byte[8 + bytes.Length];
        BinaryPrimitives.WriteUInt32BigEndian(chunk, id);
        bytes.CopyTo(chunk, 8);
        var commit = new byte[4];
        BinaryPrimitives.WriteUInt32BigEndian(commit, id);
        return new SppFrame(SppFrameType.TEXT_BEGIN, begin).ToBytes()
            .Concat(new SppFrame(SppFrameType.TEXT_CHUNK, chunk).ToBytes())
            .Concat(new SppFrame(SppFrameType.TEXT_COMMIT, commit).ToBytes()).ToArray();
    }

    internal static async Task RejectionKeepsSessionAndFreshUnicodeWorks()
    {
        var injected = new List<string>();
        var native = new FakeNativeInput { OnInjectText = (text, _) => injected.Add(text) };
        using var input = new ScriptedStream(new SppFrame(SppFrameType.HELLO, [1, 0, 0]).ToBytes()
            .Concat(Transaction(1, "A\tB")).ToArray());
        using var output = new MemoryStream();
        using var stop = new CancellationTokenSource();
        var run = new SppSession(new DuplexStream(input, output), TimeSpan.FromSeconds(2), TimeSpan.FromMilliseconds(50), nativeInput: native).RunAsync(stop.Token);
        try
        {
            await TestWait.Until(() => output.Length >= 21);
            if (run.IsCompleted || injected.Count != 0) throw new Exception("Rejection injected text or closed the transport");
            using (var replies = new MemoryStream(output.ToArray()))
            {
                var welcome = SppFrame.ReadFrom(replies);
                if (welcome.Payload[3] != 0xef) throw new Exception("Failure-result capability was not negotiated");
                var result = SppFrame.ReadFrom(replies);
                if (result.Type != SppFrameType.TEXT_RESULT || result.Payload[4] != 1 ||
                    BinaryPrimitives.ReadUInt32BigEndian(result.Payload) != 1) throw new Exception("Wrong rejection receipt");
            }
            input.Receive(Transaction(2, "👩‍💻👨‍👩‍👧🏳️‍🌈❤️‍🔥\u200c中\nZ"));
            await TestWait.Until(() => output.Length >= 31);
            if (injected.Count != 1 || injected[0] != "👩‍💻👨‍👩‍👧🏳️‍🌈❤️‍🔥\u200c中\nZ")
                throw new Exception("Fresh Unicode was changed or not injected once");
            input.Receive(new SppFrame(SppFrameType.PING, []).ToBytes());
            await TestWait.Until(() => output.Length >= 36);
            if (run.IsCompleted) throw new Exception("Rejected transaction poisoned the session");
        }
        finally { stop.Cancel(); await run; }
    }

    internal static async Task BlockedTextBeforeInjectionKeepsSession()
    {
        var attempts = 0;
        var injected = new List<string>();
        var native = new FakeNativeInput
        {
            OnInjectText = (text, _) =>
            {
                if (attempts++ == 0)
                    throw new InputBlockedBeforeInjectionException(5, "UIPI blocked");
                injected.Add(text);
            }
        };
        using var input = new ScriptedStream(new SppFrame(SppFrameType.HELLO, [1, 0, 0]).ToBytes()
            .Concat(Transaction(1, "blocked")).ToArray());
        using var output = new MemoryStream();
        using var stop = new CancellationTokenSource();
        var run = new SppSession(new DuplexStream(input, output), TimeSpan.FromSeconds(2), TimeSpan.FromMilliseconds(50), nativeInput: native).RunAsync(stop.Token);
        try
        {
            await TestWait.Until(() => output.Length >= 46);
            using (var replies = new MemoryStream(output.ToArray()))
            {
                _ = SppFrame.ReadFrom(replies); // WELCOME
                var ack = SppFrame.ReadFrom(replies);
                if (ack.Type != SppFrameType.TEXT_RESULT || BinaryPrimitives.ReadUInt32BigEndian(ack.Payload) != 1u || ack.Payload[4] != 1)
                    throw new Exception("Expected status 1 TEXT_RESULT when target rejects before injection");
                var control = SppFrame.ReadFrom(replies);
                if (control.Type != SppFrameType.CONTROL || Encoding.UTF8.GetString(control.Payload) != "pointer_fallback:hid")
                    throw new Exception("Expected pointer_fallback:hid CONTROL when Win32 error 5 blocks text");
            }
            input.Receive(Transaction(2, "allowed"));
            await TestWait.Until(() => injected.Count == 1);
            if (injected[0] != "allowed") throw new Exception("Expected fresh text on same preserved session");
            input.Receive(new SppFrame(SppFrameType.PING, []).ToBytes());
            await TestWait.Until(() => output.Length >= 61);
            if (run.IsCompleted) throw new Exception("Pre-injection UIPI block closed the session");
        }
        finally { stop.Cancel(); await run; }
    }

    internal static async Task BlockedTouchEmitsPointerFallbackControl()
    {
        var blocked = true;
        var native = new FakeNativeInput
        {
            OnSendRelativeMouseError = (_, _, _, _) =>
            {
                if (!blocked) return 0;
                blocked = false;
                return NativeInput.ERROR_ACCESS_DENIED;
            },
        };
        var touchPayload = new byte[] { 0, 0, 0, 1, 1, 0, 4, 0, 5, 0, 0, 0 };
        using var input = new ScriptedStream(new SppFrame(SppFrameType.HELLO, [1, 0, 0]).ToBytes()
            .Concat(new SppFrame(SppFrameType.TOUCH, touchPayload).ToBytes()).ToArray());
        using var output = new MemoryStream();
        using var stop = new CancellationTokenSource();
        var run = new SppSession(new DuplexStream(input, output), TimeSpan.FromSeconds(2), TimeSpan.FromMilliseconds(50), nativeInput: native).RunAsync(stop.Token);
        try
        {
            await TestWait.Until(() => output.Length >= 36);
            using var replies = new MemoryStream(output.ToArray());
            _ = SppFrame.ReadFrom(replies); // WELCOME
            var control = SppFrame.ReadFrom(replies);
            if (control.Type != SppFrameType.CONTROL || Encoding.UTF8.GetString(control.Payload) != "pointer_fallback:hid")
                throw new Exception("Expected pointer_fallback:hid CONTROL after UIPI-blocked touch");
            if (run.IsCompleted) throw new Exception("UIPI-blocked touch closed the session");
        }
        finally { stop.Cancel(); await run; }
    }

    internal static async Task PriorReleaseUipiErrorDoesNotLeakToNextSession()
    {
        var native = new FakeNativeInput();
        var injector = new TouchInjector(native);
        injector.Inject(new TouchPacket
        {
            Contacts = [new TouchPacket.Contact { Id = 0, State = 5, X = 1, Y = 0, Pressure = 0 }]
        });
        // Simulate UIPI blocking mouse UP during previous session teardown, then clearing before next session.
        var failUp = true;
        native.OnSendMouseButtons = changes => failUp ? 0u : (uint)changes.Count;
        native.OnSendMouseButtonsError = _ => NativeInput.ERROR_ACCESS_DENIED;
        injector.ReleaseAll();
        failUp = false;

        var touchPayload = new byte[] { 0, 0, 0, 1, 1, 0, 4, 0, 5, 0, 0, 0 };
        using var input = new ScriptedStream(new SppFrame(SppFrameType.HELLO, [1, 0, 0]).ToBytes()
            .Concat(new SppFrame(SppFrameType.TOUCH, touchPayload).ToBytes())
            .Concat(new SppFrame(SppFrameType.PING, []).ToBytes()).ToArray());
        using var output = new MemoryStream();
        using var stop = new CancellationTokenSource();
        var session = new SppSession(new DuplexStream(input, output), TimeSpan.FromSeconds(2), TimeSpan.FromMilliseconds(50), native, injector);
        var run = session.RunAsync(stop.Token);
        try
        {
            await TestWait.Until(() => output.Length >= 15);
            using var replies = new MemoryStream(output.ToArray());
            var welcome = SppFrame.ReadFrom(replies);
            if (welcome.Type != SppFrameType.WELCOME) throw new Exception("Expected WELCOME");
            var next = SppFrame.ReadFrom(replies);
            if (next.Type != SppFrameType.PONG)
                throw new Exception($"Expected PONG without stale pointer_fallback CONTROL, got {next.Type}");
        }
        finally { stop.Cancel(); await run; }
    }

    internal static async Task NativeFailureIsNotReportedAsDefiniteRejection()
    {
        var native = new FakeNativeInput { OnInjectText = (_, _) => throw new IOException("Native partial injection is unknown") };
        using var input = new ScriptedStream(new SppFrame(SppFrameType.HELLO, [1, 0, 0]).ToBytes()
            .Concat(Transaction(1, "valid")).ToArray());
        using var output = new MemoryStream();
        await new SppSession(new DuplexStream(input, output), TimeSpan.FromSeconds(2), TimeSpan.FromMilliseconds(50), nativeInput: native).RunAsync(CancellationToken.None);
        if (output.ToArray().Length != 11 || !input.Disposed) throw new Exception("Native failure was acknowledged or left admission open");
    }

    internal static async Task MalformedUtf8StillClosesNegotiatedSession()
    {
        var native = new FakeNativeInput { OnInjectText = (_, _) => throw new Exception("Invalid UTF-8 reached native input") };
        using var input = new ScriptedStream(new SppFrame(SppFrameType.HELLO, [1, 0, 0]).ToBytes()
            .Concat(Transaction(1, new byte[] { 0xc0, 0x80 })).ToArray());
        using var output = new MemoryStream();
        await new SppSession(new DuplexStream(input, output), TimeSpan.FromSeconds(2), TimeSpan.FromMilliseconds(50), nativeInput: native).RunAsync(CancellationToken.None);
        if (output.ToArray().Length != 11 || !input.Disposed) throw new Exception("Malformed encoding was treated as recoverable content");
    }
}
