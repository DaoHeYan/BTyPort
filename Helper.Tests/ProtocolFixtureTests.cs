using System.Reflection;
using System.Text;
using BTyPortHelper;
using BTyPortHelper.Inject;
using BTyPortHelper.Spp;

internal static class ProtocolFixtureTests
{
    private sealed record Vector(string Name, string Kind, byte Type, byte[] Payload, byte[] Wire);
    private static IEnumerable<string[]> Rows(string file) =>
        File.ReadLines(Path.Combine(AppContext.BaseDirectory, "Fixtures", file))
            .Where(line => !string.IsNullOrWhiteSpace(line) && !line.StartsWith('#'))
            .Select(line => line.Split('\t'));
    private static byte[] Hex(string value) => value == "-" ? [] : Convert.FromHexString(value);
    private static string[] Names(string value) => value == "-" ? [] : value.Split(',');
    private static readonly Dictionary<string, Vector> Frames = Rows("frames.tsv").ToDictionary(
        row => row[0], row => new Vector(row[0], row[1], Convert.ToByte(row[2], 16), Hex(row[3]), Hex(row[4])));
    public static byte[] FrameBytes(string name) => Frames[name].Wire;

    private static void Check(bool condition, string message)
    {
        if (!condition) throw new Exception(message);
    }

    public static async Task Wire()
    {
        foreach (var vector in Frames.Values)
        {
            var constant = typeof(SppFrameType).GetField(vector.Kind, BindingFlags.Public | BindingFlags.Static);
            Check(constant != null && (byte)constant.GetRawConstantValue()! == vector.Type, $"{vector.Name}: type changed");
            Check(new SppFrame(vector.Type, vector.Payload).ToBytes().SequenceEqual(vector.Wire), $"{vector.Name}: encoder differs");
            using var sync = new FragmentedStream(vector.Wire);
            CheckFrame(vector, SppFrame.ReadFrom(sync));
            Check(sync.Position == sync.Length, $"{vector.Name}: trailing bytes");
            using var asyncStream = new FragmentedStream(vector.Wire);
            CheckFrame(vector, await SppFrame.ReadFromAsync(asyncStream, CancellationToken.None));
            Check(asyncStream.Position == asyncStream.Length, $"{vector.Name}: async trailing bytes");
        }
        foreach (var row in Rows("wire-errors.tsv"))
        {
            using var sync = new FragmentedStream(Hex(row[1]));
            try { SppFrame.ReadFrom(sync); throw new Exception($"{row[0]}: sync accepted invalid wire"); }
            catch (Exception ex) when (ex is IOException or InvalidDataException) { }
            using var asyncStream = new FragmentedStream(Hex(row[1]));
            try { await SppFrame.ReadFromAsync(asyncStream, CancellationToken.None); throw new Exception($"{row[0]}: async accepted invalid wire"); }
            catch (Exception ex) when (ex is IOException or InvalidDataException) { }
        }
        Console.WriteLine($"  shared wire: {Frames.Count} vectors + {Rows("wire-errors.tsv").Count()} failures, sync/async fragmented reads");
    }

    private static void CheckFrame(Vector expected, SppFrame actual) =>
        Check(actual.Type == expected.Type && actual.Payload.SequenceEqual(expected.Payload), $"{expected.Name}: decoder differs");

    // PONG is answered by the reader as soon as PING arrives, independent of injection order.
    private static (byte[] Others, int Pongs) SplitPongs(byte[] wire)
    {
        using var stream = new MemoryStream(wire);
        using var others = new MemoryStream();
        var pongs = 0;
        try
        {
            while (stream.Position < stream.Length)
            {
                var frame = SppFrame.ReadFrom(stream);
                if (frame.Type == SppFrameType.PONG) pongs++;
                else others.Write(frame.ToBytes());
            }
        }
        catch (EndOfStreamException) { } // A concurrent snapshot may end inside a frame.
        return (others.ToArray(), pongs);
    }

    private static int Results(MemoryStream output)
    {
        var others = SplitPongs(output.ToArray()).Others;
        using var stream = new MemoryStream(others);
        var count = 0;
        while (stream.Position < stream.Length)
            if (SppFrame.ReadFrom(stream).Type == SppFrameType.TEXT_RESULT) count++;
        return count;
    }

    public static async Task Sessions()
    {
        var welcomeBytes = FrameBytes("welcome_windows");
        foreach (var row in Rows("sessions.tsv"))
        {
            Check(row.Length == 8, $"{row[0]}: invalid fixture row");
            var expectedText = Names(row[2]);
            var expected = SplitPongs(Names(row[3]).SelectMany(name => FrameBytes(name == "welcome" ? "welcome_windows" : name)).ToArray());
            var injected = new List<string>();
            using var input = new ScriptedStream();
            using var output = new MemoryStream();
            using var cts = new CancellationTokenSource();
            var native = new FakeNativeInput
            {
                OnInjectText = (text, _) =>
                {
                    // None of these scenarios may acknowledge the text before the injection call.
                    Check(SplitPongs(output.ToArray()).Others.SequenceEqual(welcomeBytes), $"{row[0]}: early receipt");
                    injected.Add(Convert.ToHexString(Encoding.UTF8.GetBytes(text)));
                }
            };
            var running = new SppSession(new DuplexStream(input, output),
                TimeSpan.FromMilliseconds(150), TimeSpan.FromMilliseconds(20), nativeInput: native).RunAsync(cts.Token);
            try
            {
                foreach (var name in Names(row[1]))
                {
                    if (running.IsCompleted) break;
                    var results = Results(output);
                    input.Receive(FrameBytes(name));
                    // Injection runs on its own worker; settle each commit before the next frame.
                    if (Frames[name].Kind == "TEXT_COMMIT")
                        await TestWait.Until(() => running.IsCompleted || Results(output) > results);
                }
                if (row[4] == "open")
                {
                    await TestWait.Until(() =>
                    {
                        var actual = SplitPongs(output.ToArray());
                        return actual.Others.Length >= expected.Others.Length && actual.Pongs >= expected.Pongs;
                    });
                    Check(!running.IsCompleted, $"{row[0]}: unexpectedly closed");
                }
                else
                {
                    Check(row[4] == "reject", $"{row[0]}: unknown outcome");
                    await running.WaitAsync(TimeSpan.FromSeconds(1));
                }
                var replies = SplitPongs(output.ToArray());
                Check(injected.SequenceEqual(expectedText), $"{row[0]}: wrong/partial/duplicate injection");
                Check(replies.Others.SequenceEqual(expected.Others) && replies.Pongs == expected.Pongs,
                    $"{row[0]}: wrong/early/trailing receipt");
            }
            finally { cts.Cancel(); await running; }
        }
        Console.WriteLine($"  shared sessions: {Rows("sessions.tsv").Count()} scenarios");
    }

    private sealed class FragmentedStream(byte[] bytes) : MemoryStream(bytes)
    {
        public override int Read(byte[] buffer, int offset, int count) => base.Read(buffer, offset, Math.Min(count, 2));
        public override int Read(Span<byte> buffer) => base.Read(buffer[..Math.Min(buffer.Length, 2)]);
        public override ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken ct = default)
        {
            ct.ThrowIfCancellationRequested();
            return ValueTask.FromResult(Read(buffer.Span));
        }
    }
}
