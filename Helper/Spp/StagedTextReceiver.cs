using System.Buffers.Binary;

namespace BTyPortHelper.Spp;

internal sealed class StagedTextReceiver
{
    internal const int MaxBytes = 256 * 1024;
    private const long FnvOffset = unchecked((long)14695981039346656037UL);
    private const long FnvPrime = 1099511628211L;
    private uint _id;
    private byte[]? _bytes;
    private int _received;
    private ulong _hash;
    private long _deadline;
    public bool IsActive => _bytes != null;

    public void Expire()
    {
        if (_bytes != null && Environment.TickCount64 >= _deadline) _bytes = null;
    }

    public void Begin(byte[] payload)
    {
        if (payload.Length != 16 || _bytes != null) throw new InvalidDataException("Invalid TEXT_BEGIN");
        var length = BinaryPrimitives.ReadUInt32BigEndian(payload.AsSpan(4));
        if (length == 0 || length > MaxBytes) throw new InvalidDataException("Invalid staged text length");
        _id = BinaryPrimitives.ReadUInt32BigEndian(payload);
        _hash = BinaryPrimitives.ReadUInt64BigEndian(payload.AsSpan(8));
        _bytes = new byte[length];
        _received = 0;
        _deadline = Environment.TickCount64 + 15_000;
    }

    public void Chunk(byte[] payload)
    {
        if (_bytes == null || payload.Length <= 8 ||
            BinaryPrimitives.ReadUInt32BigEndian(payload) != _id ||
            BinaryPrimitives.ReadUInt32BigEndian(payload.AsSpan(4)) != _received ||
            payload.Length - 8 > _bytes.Length - _received)
            throw new InvalidDataException("Invalid TEXT_CHUNK");
        payload.AsSpan(8).CopyTo(_bytes.AsSpan(_received));
        _received += payload.Length - 8;
        _deadline = Environment.TickCount64 + 15_000;
    }

    public (uint Id, byte[] Bytes) Commit(byte[] payload)
    {
        if (_bytes == null || payload.Length != 4 ||
            BinaryPrimitives.ReadUInt32BigEndian(payload) != _id || _received != _bytes.Length)
            throw new InvalidDataException("Invalid TEXT_COMMIT");
        var bytes = _bytes;
        _bytes = null;
        ulong value = unchecked((ulong)FnvOffset);
        foreach (var b in bytes) value = unchecked((value ^ b) * (ulong)FnvPrime);
        if (value != _hash) throw new InvalidDataException("Staged text hash mismatch");
        return (_id, bytes);
    }
}
