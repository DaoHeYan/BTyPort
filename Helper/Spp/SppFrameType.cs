namespace BTyPortHelper.Spp;

/// <summary>
/// 與 Android 端 SppFrameType.kt 對應。
/// </summary>
public static class SppFrameType
{
    public const byte TEXT     = 0x01;
    public const byte TOUCH    = 0x02;
    public const byte CONTROL  = 0x03;
    public const byte RESPONSE = 0x04;
    public const byte PING     = 0x05;
    public const byte PONG     = 0x06;
    public const byte HELLO    = 0x07;
    public const byte WELCOME  = 0x08;
    public const byte TEXT_BEGIN = 0x09;
    public const byte TEXT_CHUNK = 0x0A;
    public const byte TEXT_COMMIT = 0x0B;
    public const byte TEXT_RESULT = 0x0C;
    public const byte KEY_ACTION = 0x0F;
    public const byte KEY_ACTION_RESULT = 0x10;
}
