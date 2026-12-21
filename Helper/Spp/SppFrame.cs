using System.Threading;
using System.Threading.Tasks;

namespace BTyPortHelper.Spp;

/// <summary>
/// SPP frame：與 Android 端 SppFrame.kt 對應。
///
/// 格式：[Magic 0xAA] [Type 1B] [Length 2B big-endian] [Payload N B] [Checksum 1B]
/// Checksum = Payload 全部 byte 的 XOR。
/// </summary>
public sealed class SppFrame
{
    public const byte Magic = 0xAA;

    // Per-frame 上限：正常用途下沒有 frame 會超過幾百 byte（TEXT 通常 < 100、TOUCH < 200）。
    // 16KB 為保守上限，擋掉「對端送 64KB length 灌爆記憶體」這類 DoS / 異常封包。
    //
    // 型別為 ushort 而非 int：協定 length 欄位是 u16 big-endian，WELCOME 也用 u16 帶這個值
    // 給 Android。若日後想動到 > 65535，編譯就會擋下強制思考協定（須升 length 至 u32 或分片）。
    // 不再仰賴註解提醒「兩端要同步」——Helper 在 WELCOME 主動告知 Android 採用值。
    public const ushort MaxPayloadSize = 16 * 1024;

    public byte Type { get; }
    public byte[] Payload { get; }

    public SppFrame(byte type, byte[] payload)
    {
        Type = type;
        Payload = payload;
    }

    public byte[] ToBytes()
    {
        // 用 MaxPayloadSize 而非 65535：與 ReadFrom 對稱、避免本端送出對端會丟掉的 frame。
        if (Payload.Length > MaxPayloadSize)
            throw new InvalidOperationException($"Payload too large: {Payload.Length} > {MaxPayloadSize}");

        byte checksum = 0;
        foreach (var b in Payload) checksum ^= b;

        // Magic(1)+Type(1)+Length(2)+Payload+Checksum(1) = 5 + len。
        // （舊版曾誤配 5+len+1，尾端多送一顆未寫入的 0x00，逼對端 parser 當雜訊吃掉。）
        var buf = new byte[5 + Payload.Length];
        buf[0] = Magic;
        buf[1] = Type;
        buf[2] = (byte)((Payload.Length >> 8) & 0xFF);
        buf[3] = (byte)(Payload.Length & 0xFF);
        Buffer.BlockCopy(Payload, 0, buf, 4, Payload.Length);
        buf[4 + Payload.Length] = checksum;
        return buf;
    }

    /// <summary>從 stream 讀取下一個完整 frame；錯誤直接拋例外。</summary>
    public static SppFrame ReadFrom(Stream stream)
    {
        // 1. 對齊到 magic byte（容忍 stream 中的雜訊）
        int b;
        do
        {
            b = stream.ReadByte();
            if (b == -1) throw new EndOfStreamException("Stream closed");
        } while ((byte)b != Magic);

        // 2. Type
        int type = stream.ReadByte();
        if (type == -1) throw new EndOfStreamException("Stream closed at Type");

        // 3. Length (big-endian)
        int hi = stream.ReadByte();
        int lo = stream.ReadByte();
        if (hi == -1 || lo == -1) throw new EndOfStreamException("Stream closed at Length");
        int length = (hi << 8) | lo;

        // 安全網：不要信任對端的 length 直接配置 64KB。一個壞掉/惡意的對端可以每秒灌
        // 數萬個 64KB frame 把 Helper 記憶體吃光。超過上限視為協定錯誤，殺掉 session。
        if (length > MaxPayloadSize)
            throw new InvalidDataException($"Payload too large: {length} > {MaxPayloadSize}");

        // 4. Payload
        var payload = new byte[length];
        int read = 0;
        while (read < length)
        {
            int r = stream.Read(payload, read, length - read);
            if (r <= 0) throw new EndOfStreamException("Stream closed at Payload");
            read += r;
        }

        // 5. Checksum
        int checksum = stream.ReadByte();
        if (checksum == -1) throw new EndOfStreamException("Stream closed at Checksum");

        byte calc = 0;
        foreach (var p in payload) calc ^= p;
        if ((byte)checksum != calc)
            throw new InvalidDataException($"Checksum mismatch: expected {calc:X2}, got {checksum:X2}");

        return new SppFrame((byte)type, payload);
    }

    /// <summary>
    /// 非同步版本。語意與 [ReadFrom] 相同，但每處 IO 走 ReadAsync(ct)，
    /// session 不占 ThreadPool worker、shutdown 時 ct.Cancel() 即可解開 blocking read。
    /// </summary>
    public static async Task<SppFrame> ReadFromAsync(Stream stream, CancellationToken ct)
    {
        var oneByte = new byte[1];

        // 1. 對齊到 magic byte
        while (true)
        {
            await ReadExactAsync(stream, oneByte, 1, ct).ConfigureAwait(false);
            if (oneByte[0] == Magic) break;
        }

        // 2. Type
        await ReadExactAsync(stream, oneByte, 1, ct).ConfigureAwait(false);
        byte type = oneByte[0];

        // 3. Length (big-endian)
        var lenBuf = new byte[2];
        await ReadExactAsync(stream, lenBuf, 2, ct).ConfigureAwait(false);
        int length = (lenBuf[0] << 8) | lenBuf[1];

        if (length > MaxPayloadSize)
            throw new InvalidDataException($"Payload too large: {length} > {MaxPayloadSize}");

        // 4. Payload
        var payload = new byte[length];
        await ReadExactAsync(stream, payload, length, ct).ConfigureAwait(false);

        // 5. Checksum
        await ReadExactAsync(stream, oneByte, 1, ct).ConfigureAwait(false);
        byte checksum = oneByte[0];

        byte calc = 0;
        foreach (var p in payload) calc ^= p;
        if (checksum != calc)
            throw new InvalidDataException($"Checksum mismatch: expected {calc:X2}, got {checksum:X2}");

        return new SppFrame(type, payload);
    }

    private static async Task ReadExactAsync(Stream stream, byte[] buf, int count, CancellationToken ct)
    {
        int read = 0;
        while (read < count)
        {
            int r = await stream.ReadAsync(buf.AsMemory(read, count - read), ct).ConfigureAwait(false);
            if (r <= 0) throw new EndOfStreamException("Stream closed");
            read += r;
        }
    }
}
