using System.Runtime.InteropServices;
using BTyPortHelper.App;

namespace BTyPortHelper.Inject;

/// <summary>
/// 媒體鍵注入：SPP CONTROL "media_key" → SendInput 虛擬鍵 tap（down+up 單發）。
///
/// 為什麼存在：PTP 模式的 HID 描述符（鍵盤+PTP）為了壓進 Android SDP 上限砍掉了
/// Consumer collection，鍵盤頁音量鍵 (0x80/0x81) 在 Windows 又不可靠——雙系統
/// （Linux 開 PTP + Windows）機器上，這是 Windows 端唯一可靠的音量/媒體鍵路徑。
/// 手機端在「SPP 已連且對端宣告 touch 注入能力」時改走這條，其餘維持 HID。
///
/// 白名單對映，未知值記 log 後忽略（不讓對端任意指定 VK code）。
/// </summary>
public static class MediaKeyInjector
{
    public static void Tap(string key)
    {
        ushort vk = key switch
        {
            "volume_up"   => 0xAF, // VK_VOLUME_UP
            "volume_down" => 0xAE, // VK_VOLUME_DOWN
            "mute"        => 0xAD, // VK_VOLUME_MUTE
            "play_pause"  => 0xB3, // VK_MEDIA_PLAY_PAUSE
            _ => 0,
        };
        if (vk == 0)
        {
            Logger.Warn($"[MediaKey] 未知鍵: {key}");
            return;
        }

        var inputs = new[]
        {
            MakeVk(vk, keyUp: false),
            MakeVk(vk, keyUp: true),
        };
        var sent = NativeInput.SendInputs((uint)inputs.Length, inputs);
        if (sent != inputs.Length)
            Logger.Warn($"[MediaKey] SendInput 失敗 ({sent}/{inputs.Length}, Win32Err={Marshal.GetLastWin32Error()})");
    }

    private static NativeInput.INPUT MakeVk(ushort vk, bool keyUp) => new()
    {
        type = NativeInput.INPUT_KEYBOARD,
        u = new NativeInput.InputUnion
        {
            ki = new NativeInput.KEYBDINPUT
            {
                wVk = vk,
                wScan = 0,
                dwFlags = keyUp ? NativeInput.KEYEVENTF_KEYUP : 0u,
                time = 0,
                dwExtraInfo = IntPtr.Zero,
            }
        }
    };
}
