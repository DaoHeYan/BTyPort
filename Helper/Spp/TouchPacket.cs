namespace BTyPortHelper.Spp;

/// <summary>
/// 解析 TOUCH frame 的 payload。與 Android TouchPacket.kt 對應。
///
/// payload = [Timestamp 4B] [ContactCount 1B] [Contact * N]
/// Contact = [Id 1B] [State 1B] [X 2B] [Y 2B] [Pressure 1B]
/// X, Y 都是 normalized 0-10000；State 0..3 為早期絕對觸控（已無發送端）。
/// State 4/5/6 為滑鼠語意（見 TouchInjector.Inject）；8/9 為 pinch begin/update
/// （一個 packet 兩個 contact，各帶一指的正規化座標）、10 為 pinch end。
/// </summary>
public sealed class TouchPacket
{
    public uint Timestamp { get; init; }
    public List<Contact> Contacts { get; init; } = new();

    public sealed class Contact
    {
        public byte Id { get; init; }
        public byte State { get; init; }
        public ushort X { get; init; }
        public ushort Y { get; init; }
        public byte Pressure { get; init; }
    }

    public static TouchPacket Parse(byte[] payload)
    {
        if (payload.Length < 5)
            throw new InvalidDataException("TouchPacket too short");

        uint ts = ((uint)payload[0] << 24) | ((uint)payload[1] << 16) |
                  ((uint)payload[2] << 8)  |  (uint)payload[3];
        int count = payload[4];

        var contacts = new List<Contact>(count);
        int offset = 5;
        for (int i = 0; i < count; i++)
        {
            if (offset + 7 > payload.Length)
                throw new InvalidDataException($"TouchPacket truncated at contact {i}");

            contacts.Add(new Contact
            {
                Id       = payload[offset + 0],
                State    = payload[offset + 1],
                X        = (ushort)((payload[offset + 2] << 8) | payload[offset + 3]),
                Y        = (ushort)((payload[offset + 4] << 8) | payload[offset + 5]),
                Pressure = payload[offset + 6],
            });
            offset += 7;
        }

        return new TouchPacket { Timestamp = ts, Contacts = contacts };
    }
}
