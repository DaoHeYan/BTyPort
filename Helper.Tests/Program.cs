using System.Text;
using System.Buffers.Binary;
using BTyPortHelper;
using BTyPortHelper.App;
using BTyPortHelper.Inject;
using BTyPortHelper.Spp;

var tests = new (string Name, Func<Task> Run)[]
{
    ("Memory ReadAsync forwards cancellation", () => ReadCancellation(false)),
    ("Array ReadAsync forwards cancellation", () => ReadCancellation(true)),
    ("WriteAsync forwards cancellation", WriteCancellation),
    ("Heartbeat releases idle session", () => SessionCancellation(false)),
    ("External shutdown releases idle session", () => SessionCancellation(true)),
    ("Heartbeat cancels a blocked PONG write", BlockedPong),
    ("Write timeout closes non-cancellable stream and releases inputs", WriteTimeoutClosesStreamAndReleasesInputs),
    ("External cancel closes non-cancellable blocked write and releases inputs", ExternalCancelClosesNonCancellableWriteAndReleasesInputs),
    ("Shared protocol wire vectors and malformed streams", ProtocolFixtureTests.Wire),
    ("Shared session scenarios", ProtocolFixtureTests.Sessions),
    ("Full advertised ASCII payload is preserved", FullPayload),
    ("Emoji across former 4096 boundary is preserved", EmojiBoundary),
    ("Control filter preserves allowed Unicode", ControlFilter),
    ("KEY_ACTION injects edit keys in order without layout switch and acknowledges after injection", KeyActionTests.InjectsAndAcknowledges),
    ("KEY_ACTION rejects pre-handshake, interleaved, and invalid payloads", KeyActionTests.RejectsInvalidAndInterleaved),
    ("KEY_ACTION native failure closes session without false acknowledgement", KeyActionTests.NativeFailureClosesWithoutAck),
    ("KEY_ACTION pre-injection block replies status 1 and keeps session open", KeyActionTests.BlockedBeforeInjectionKeepsSessionOpen),
    ("IMM32 preedit guard suspends and restores open IME without layout switch", ImmPreeditGuardTests.SuspendsAndRestoresOpenImeAndHandlesFallbacks),
    ("Supplementary format filtering preserves emoji tags and variation selectors", TextRejectionTests.ScalarFiltering),
    ("Supplementary format rejection keeps transport and accepts fresh emoji tags", TextRejectionTests.SupplementaryRejectionKeepsSession),
    ("Retired v1 TEXT is never injected or acknowledged", RejectedText),
    ("Negotiated rejection keeps transport and fresh ZWJ/ZWNJ Unicode works", TextRejectionTests.RejectionKeepsSessionAndFreshUnicodeWorks),
    ("Pre-injection UIPI block replies status 1 and keeps session open", TextRejectionTests.BlockedTextBeforeInjectionKeepsSession),
    ("UIPI-blocked touch emits pointer_fallback:hid CONTROL without closing session", TextRejectionTests.BlockedTouchEmitsPointerFallbackControl),
    ("Prior release UIPI error does not leak pointer_fallback:hid to next session", TextRejectionTests.PriorReleaseUipiErrorDoesNotLeakToNextSession),
    ("Native injection failure remains an unknown result", TextRejectionTests.NativeFailureIsNotReportedAsDefiniteRejection),
    ("Malformed UTF-8 is not a recoverable content rejection", TextRejectionTests.MalformedUtf8StillClosesNegotiatedSession),
    ("Staged text is injected once after complete COMMIT", StagedTextCommit),
    ("Incomplete staged text is never injected", IncompleteStagedText),
    ("Corrupted staged text is rejected before injection", CorruptStagedText),
    ("Peer replacement cancels injection and waits for release", PeerSessionTests.InjectionCleanup),
    ("Replacement chain and late cleanup retain the latest peer", PeerSessionTests.ReplacementChain),
    ("Different peers retain independent lifetimes", PeerSessionTests.DifferentPeers),
    ("Shutdown cancels active and queued peer work", PeerSessionTests.QueuedShutdown),
    ("Revoking trust disconnects active peer and releases inputs", PeerSessionTests.DisconnectActiveAndQueued),
    ("Partial mouse UP retains only the rejected button", MouseReleaseTests.PartialRelease),
    ("Failed touch UP survives disconnect and blocks replacement input", MouseReleaseTests.TouchRecovery),
    ("Expired touch contacts (87/21) clear pinch state and allow reconnect", MouseReleaseTests.ExpiredTouchContactsClearPinchAndAllowReconnect),
    ("Failed mouse UP survives disconnection and blocks fresh input", MouseReleaseTests.DisconnectedRecovery),
    ("Replacement keeps held buttons through queued shutdown", MouseReleaseTests.QueuedRecovery),
    ("Approval distinguishes failed persistence from saved trust", TrustPersistenceTests.Approval),
    ("AllowList detects external edits, prevents line gluing, and ignores invalid lines", TrustPersistenceTests.AllowListExternalEditsAndSanitization),
    ("Newest restart cancels stale queued requests", ListenerRestartTests.LatestQueuedRequest),
    ("Active restart cancellation waits for native cleanup", ListenerRestartTests.ActiveCancellation),
    ("Restart shutdown cancels queued work and prevents new starts", ListenerRestartTests.Shutdown),
    ("Restart fault propagates and releases its owner", ListenerRestartTests.FaultAndRecovery),
    ("Restart cancellation callback failure preserves the active barrier", ListenerRestartTests.CancellationCallbackFailure),
    ("Host status updates preserve connected peer and restore latest idle status", ListenerRestartTests.HostStatusPreservesConnectedPeer),
    ("Suspend/resume notifications coalesce within one wake", ResumeEvidenceTests.CoalescesDuplicateResumeEventsInSingleWake),
    ("Rapid <15s back-to-back standby cycles both rebuild", ResumeEvidenceTests.ShortBackToBackStandbyCyclesBothRebuild),
    ("Resume without Suspend recovers after duplicate window", ResumeEvidenceTests.ResumeWithoutSuspendRebuildsAfterDuplicateWindow),
    ("RadioTransitionGuard filters duplicate Off/On events", ResumeEvidenceTests.RadioTransitionGuardFiltersRedundantEvents),
    ("Negotiated heartbeat responds during staged injection", InputQueueTests.HeartbeatDuringInjection),
    ("Read EOF cancels injection and joins actual cleanup", InputQueueTests.DisconnectCancelsInjection),
    ("Input queue overload retires session without later input", InputQueueTests.QueueOverflow),
    ("Input byte budget includes the active injection", InputQueueTests.ByteOverflow),
    ("Responsive clients cannot use unsequenced text receipts", InputQueueTests.RejectResponsiveV1),
    ("Negotiated heartbeat still detects a silent peer", InputQueueTests.SilentPeer),
    ("Touchpad moves and clicks keep working during long text without disconnect", InputQueueTests.TouchpadDuringLongTextWorksWithoutDisconnect),
    ("Failed touch init keeps mouse/scroll working and clears pinch capability bit", InputQueueTests.FailedTouchInitKeepsMouseAndClearsPinchCap),
    ("Staged text injection timeout scales linearly with payload size up to 256 KiB", InputQueueTests.StagedTimeoutScalesUpToMaxBytes),
    ("Pre-HELLO frames and short repeated HELLO close session cleanly", InputQueueTests.PreHandshakeAndShortRepeatedHelloRejected),
    ("Malformed initial HELLO payloads are rejected before WELCOME", InputQueueTests.MalformedInitialHelloRejected),
    ("Touch queue overflow drops motion but retires on a state change", InputQueueTests.TouchOverflowDropsMotionButNeverAStateChange),
    ("Helper localization covers 14 languages and Chinese script resolution", HelperLocalizationTests.AllLocalesAndChineseVariants),
    ("LatestActivePeer tracks remaining connected peer across multi-device disconnects", PeerSessionTests.LatestActivePeerTracksRemainingAndEmptyState),
    ("Failed UpdatePinch keeps prior coordinates for EndPinch", MouseReleaseTests.FailedUpdatePinchKeepsPreviousCoordinates),
};
Check(string.IsNullOrEmpty(Logger.LogPath), "Logger must be disabled during tests");
var failures = 0;
foreach (var test in tests)
{
    try { await test.Run().WaitAsync(TimeSpan.FromSeconds(5)); Console.WriteLine($"PASS {test.Name}"); }
    catch (Exception ex) { failures++; Console.Error.WriteLine($"FAIL {test.Name}: {ex}"); }
}
Console.WriteLine($"{tests.Length - failures}/{tests.Length} passed");
return failures == 0 ? 0 : 1;

static void Check(bool condition, string message)
{
    if (!condition) throw new Exception(message);
}

static async Task ExpectCancelled(Task pending, CancellationTokenSource cts)
{
    cts.Cancel();
    try { await pending.WaitAsync(TimeSpan.FromSeconds(1)); throw new Exception("Cancellation was ignored"); }
    catch (OperationCanceledException) when (cts.IsCancellationRequested) { }
}

static async Task ReadCancellation(bool arrayOverload)
{
    using var input = new ScriptedStream();
    using var duplex = new DuplexStream(input, new MemoryStream());
    using var cts = new CancellationTokenSource();
    var pending = arrayOverload ? duplex.ReadAsync(new byte[1], 0, 1, cts.Token)
        : duplex.ReadAsync(new byte[1].AsMemory(), cts.Token).AsTask();
    await input.ReadWaiting.Task;
    await ExpectCancelled(pending, cts);
    Check(input.SyncReads == 0, "Read fell back to blocking synchronous IO");
}

static async Task WriteCancellation()
{
    using var output = new ScriptedStream { BlockWrites = true };
    using var duplex = new DuplexStream(new MemoryStream(), output);
    using var cts = new CancellationTokenSource();
    var pending = duplex.WriteAsync(new byte[1].AsMemory(), cts.Token).AsTask();
    await output.WriteWaiting.Task;
    await ExpectCancelled(pending, cts);
}

static SppSession Session(Stream stream, INativeInput? native = null) =>
    new(stream, TimeSpan.FromMilliseconds(150), TimeSpan.FromMilliseconds(20), native ?? new FakeNativeInput());

static async Task SessionCancellation(bool external)
{
    var down = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
    var released = 0;
    var native = new FakeNativeInput
    {
        OnSendMouseButtons = changes =>
        {
            if (changes.Any(c => c.IsDown)) down.TrySetResult();
            if (changes.Any(c => !c.IsDown)) Interlocked.Increment(ref released);
            return (uint)changes.Count;
        }
    };
    var hello = new SppFrame(SppFrameType.HELLO, [1, 0, 0]).ToBytes();
    var leftDown = new SppFrame(SppFrameType.TOUCH, [0, 0, 0, 0, 1, 0, 5, 0, 1, 0, 0, 0]).ToBytes();
    using var input = new ScriptedStream(hello.Concat(leftDown).ToArray());
    using var cts = new CancellationTokenSource();
    var running = Session(new DuplexStream(input, new MemoryStream()), native).RunAsync(cts.Token);
    await down.Task;
    await input.ReadWaiting.Task;
    if (external) cts.Cancel();
    await running;
    Check(Volatile.Read(ref released) == 1 && input.Disposed, "Session did not release inputs and close the stream");
}

static async Task BlockedPong()
{
    var released = 0;
    var native = new FakeNativeInput
    {
        OnSendMouseButtons = changes =>
        {
            if (changes.Any(c => !c.IsDown)) Interlocked.Increment(ref released);
            return (uint)changes.Count;
        }
    };
    var injector = new TouchInjector(native);
    injector.Inject(new TouchPacket { Contacts = [new TouchPacket.Contact { Id = 0, State = 5, X = 1, Y = 0, Pressure = 0 }] });
    using var input = new ScriptedStream(Frame(SppFrameType.PING));
    using var output = new ScriptedStream { BlockWrites = true };
    await new SppSession(new DuplexStream(input, output), TimeSpan.FromMilliseconds(150), TimeSpan.FromMilliseconds(20), native, injector)
        .RunAsync(CancellationToken.None);
    Check(output.WriteWaiting.Task.IsCompleted && output.Disposed, "Blocked write was not cancelled and closed");
    Check(Volatile.Read(ref released) == 1, "Inputs were not released");
}

static async Task WriteTimeoutClosesStreamAndReleasesInputs()
{
    var released = 0;
    var native = new FakeNativeInput
    {
        OnSendMouseButtons = changes =>
        {
            if (changes.Any(c => !c.IsDown)) Interlocked.Increment(ref released);
            return (uint)changes.Count;
        }
    };
    var injector = new TouchInjector(native);
    injector.Inject(new TouchPacket { Contacts = [new TouchPacket.Contact { Id = 0, State = 5, X = 1, Y = 0, Pressure = 0 }] });
    using var input = new ScriptedStream(Frame(SppFrameType.PING));
    using var output = new ScriptedStream { BlockWrites = true, IgnoreWriteCancellation = true };
    // Heartbeat is far longer than writeTimeout so only the write timeout can end the session.
    var session = new SppSession(
        new DuplexStream(input, output),
        TimeSpan.FromSeconds(10),
        TimeSpan.FromSeconds(5),
        native,
        injector,
        TimeSpan.FromMilliseconds(120));
    await session.RunAsync(CancellationToken.None);
    Check(output.WriteWaiting.Task.IsCompleted && output.DisposeCount == 1, "Write timeout did not close stream exactly once");
    Check(Volatile.Read(ref released) == 1, "Inputs were not released after write timeout");
}

static async Task ExternalCancelClosesNonCancellableWriteAndReleasesInputs()
{
    var released = 0;
    var native = new FakeNativeInput
    {
        OnSendMouseButtons = changes =>
        {
            if (changes.Any(c => !c.IsDown)) Interlocked.Increment(ref released);
            return (uint)changes.Count;
        }
    };
    var injector = new TouchInjector(native);
    injector.Inject(new TouchPacket { Contacts = [new TouchPacket.Contact { Id = 0, State = 5, X = 1, Y = 0, Pressure = 0 }] });
    using var input = new ScriptedStream(Frame(SppFrameType.PING));
    using var output = new ScriptedStream { BlockWrites = true, IgnoreWriteCancellation = true };
    using var cts = new CancellationTokenSource();
    var session = new SppSession(
        new DuplexStream(input, output),
        TimeSpan.FromSeconds(10),
        TimeSpan.FromSeconds(5),
        native,
        injector,
        TimeSpan.FromSeconds(10));
    var running = session.RunAsync(cts.Token);
    await output.WriteWaiting.Task;
    cts.Cancel();
    await running;
    Check(output.DisposeCount == 1, "External cancel did not close non-cancellable stream exactly once");
    Check(Volatile.Read(ref released) == 1, "Inputs were not released after external cancel");
}

static byte[] Frame(byte type, string text = "") => new SppFrame(type, Encoding.UTF8.GetBytes(text)).ToBytes();

static Task FullPayload()
{
    var text = new string('A', SppFrame.MaxPayloadSize);
    var frame = SppFrame.ReadFrom(new MemoryStream(Frame(SppFrameType.TEXT, text)));
    Check(SppSession.SanitizeTextForInjection(Encoding.UTF8.GetString(frame.Payload)) == text, "Advertised payload was truncated");
    return Task.CompletedTask;
}

static Task EmojiBoundary()
{
    var text = new string('a', 4095) + "🎉👨‍👩‍👧‍👦中文";
    Check(SppSession.SanitizeTextForInjection(text) == text, "Emoji was damaged");
    return Task.CompletedTask;
}

static Task ControlFilter()
{
    Check(SppSession.SanitizeTextForInjection("A\r\t\0\u202eB\n❤️‍中") == "AB\n❤️‍中", "Filtering changed");
    return Task.CompletedTask;
}

static async Task RejectedText()
{
    var injected = false;
    var native = new FakeNativeInput { OnInjectText = (_, _) => injected = true };
    using var input = new ScriptedStream(new SppFrame(SppFrameType.HELLO, [1, 0, 0]).ToBytes()
        .Concat(Frame(SppFrameType.TEXT, "A\rB")).Concat(Frame(SppFrameType.PING)).ToArray());
    using var output = new MemoryStream();
    await Session(new DuplexStream(input, output), native).RunAsync(CancellationToken.None);
    Check(!injected && output.ToArray().Length == 11, "Rejected TEXT was injected or acknowledged");
}

static byte[] StagedBegin(uint id, byte[] data)
{
    var payload = new byte[16];
    BinaryPrimitives.WriteUInt32BigEndian(payload, id);
    BinaryPrimitives.WriteUInt32BigEndian(payload.AsSpan(4), (uint)data.Length);
    ulong hash = 14695981039346656037UL;
    foreach (var b in data) hash = unchecked((hash ^ b) * 1099511628211UL);
    BinaryPrimitives.WriteUInt64BigEndian(payload.AsSpan(8), hash);
    return new SppFrame(SppFrameType.TEXT_BEGIN, payload).ToBytes();
}

static byte[] StagedChunk(uint id, uint offset, byte[] data)
{
    var payload = new byte[8 + data.Length];
    BinaryPrimitives.WriteUInt32BigEndian(payload, id);
    BinaryPrimitives.WriteUInt32BigEndian(payload.AsSpan(4), offset);
    data.CopyTo(payload.AsSpan(8));
    return new SppFrame(SppFrameType.TEXT_CHUNK, payload).ToBytes();
}

static byte[] StagedCommit(uint id)
{
    var payload = new byte[4];
    BinaryPrimitives.WriteUInt32BigEndian(payload, id);
    return new SppFrame(SppFrameType.TEXT_COMMIT, payload).ToBytes();
}

static async Task StagedTextCommit()
{
    var text = new string('中', 6000);
    var data = Encoding.UTF8.GetBytes(text);
    var received = new List<string>();
    var native = new FakeNativeInput { OnInjectText = (value, _) => received.Add(value) };
    var inputBytes = new SppFrame(SppFrameType.HELLO, [1, 0, 0]).ToBytes()
        .Concat(StagedBegin(7, data))
        .Concat(StagedChunk(7, 0, data[..9000]))
        .Concat(StagedChunk(7, 9000, data[9000..]))
        .Concat(StagedCommit(7)).ToArray();
    using var input = new ScriptedStream(inputBytes);
    using var output = new MemoryStream();
    using var cts = new CancellationTokenSource();
    var running = Session(new DuplexStream(input, output), native).RunAsync(cts.Token);
    await input.ReadWaiting.Task;
    await TestWait.Until(() => output.Length >= 21);
    Check(received.Count == 1 && received[0] == text, "Staged text was not injected exactly once");
    using var replies = new MemoryStream(output.ToArray());
    _ = SppFrame.ReadFrom(replies); // WELCOME
    var result = SppFrame.ReadFrom(replies);
    Check(result.Type == SppFrameType.TEXT_RESULT && result.Payload.Length == 5 &&
          BinaryPrimitives.ReadUInt32BigEndian(result.Payload) == 7 && result.Payload[4] == 0,
          "Missing matching staged result");
    cts.Cancel();
    await running;
}

static async Task IncompleteStagedText()
{
    var injected = false;
    var native = new FakeNativeInput { OnInjectText = (_, _) => injected = true };
    var data = Encoding.UTF8.GetBytes("not committed");
    using var input = new ScriptedStream(new SppFrame(SppFrameType.HELLO, [1, 0, 0]).ToBytes()
        .Concat(StagedBegin(8, data)).Concat(StagedChunk(8, 0, data)).ToArray());
    using var output = new MemoryStream();
    using var cts = new CancellationTokenSource();
    var running = Session(new DuplexStream(input, output), native).RunAsync(cts.Token);
    await input.ReadWaiting.Task;
    await TestWait.Until(() => output.Length >= 11);
    Check(!injected && output.Length == 11, "Text was injected or confirmed before COMMIT");
    cts.Cancel();
    await running;
}

static async Task CorruptStagedText()
{
    var injected = false;
    var native = new FakeNativeInput { OnInjectText = (_, _) => injected = true };
    var data = Encoding.UTF8.GetBytes("safe");
    using var input = new ScriptedStream(new SppFrame(SppFrameType.HELLO, [1, 0, 0]).ToBytes()
        .Concat(StagedBegin(9, data))
        .Concat(StagedChunk(9, 0, Encoding.UTF8.GetBytes("evil")))
        .Concat(StagedCommit(9)).ToArray());
    using var output = new MemoryStream();
    await Session(new DuplexStream(input, output), native).RunAsync(CancellationToken.None);
    Check(!injected && output.ToArray().Length == 11, "Corrupted staged text was injected or acknowledged");
}

sealed class ScriptedStream(byte[]? prefix = null) : Stream
{
    private MemoryStream _prefix = new(prefix ?? []);
    private readonly System.Threading.Channels.Channel<byte[]> _incoming = System.Threading.Channels.Channel.CreateUnbounded<byte[]>();
    public void Receive(byte[] bytes) => _incoming.Writer.TryWrite(bytes);
    public void EndInput() => _incoming.Writer.TryComplete();
    public readonly TaskCompletionSource ReadWaiting = new(TaskCreationOptions.RunContinuationsAsynchronously);
    public readonly TaskCompletionSource WriteWaiting = new(TaskCreationOptions.RunContinuationsAsynchronously);
    public bool BlockWrites { get; init; }
    public bool IgnoreWriteCancellation { get; init; }
    public bool Disposed => _disposeCount > 0;
    public int DisposeCount => Volatile.Read(ref _disposeCount);
    private int _disposeCount;
    private readonly TaskCompletionSource _closed = new(TaskCreationOptions.RunContinuationsAsynchronously);
    public int SyncReads { get; private set; }
    public override bool CanRead => true;
    public override bool CanWrite => true;
    public override bool CanSeek => false;
    public override long Length => throw new NotSupportedException();
    public override long Position { get => throw new NotSupportedException(); set => throw new NotSupportedException(); }
    public override int Read(byte[] buffer, int offset, int count) { SyncReads++; throw new Exception("Synchronous read used"); }
    public override Task<int> ReadAsync(byte[] buffer, int offset, int count, CancellationToken ct) =>
        ReadAsync(buffer.AsMemory(offset, count), ct).AsTask();
    public override async ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken ct = default)
    {
        ct.ThrowIfCancellationRequested();
        if (_prefix.Position < _prefix.Length) return _prefix.Read(buffer.Span);
        ReadWaiting.TrySetResult();
        if (!await _incoming.Reader.WaitToReadAsync(ct)) return 0;
        _prefix = new MemoryStream(await _incoming.Reader.ReadAsync(ct));
        return _prefix.Read(buffer.Span);
    }
    public override void Write(byte[] buffer, int offset, int count) => throw new Exception("Synchronous write used");
    public override async ValueTask WriteAsync(ReadOnlyMemory<byte> buffer, CancellationToken ct = default)
    {
        WriteWaiting.TrySetResult();
        if (!BlockWrites) return;
        if (IgnoreWriteCancellation)
        {
            await _closed.Task;
            throw new ObjectDisposedException(nameof(ScriptedStream));
        }
        await Task.Delay(Timeout.Infinite, ct);
    }
    public override void Flush() { }
    public override Task FlushAsync(CancellationToken ct) => Task.CompletedTask;
    public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
    public override void SetLength(long value) => throw new NotSupportedException();
    protected override void Dispose(bool disposing)
    {
        Interlocked.Increment(ref _disposeCount);
        _closed.TrySetResult();
        base.Dispose(disposing);
    }
}
