using System.Runtime.InteropServices;
using BTyPortHelper.App;

namespace BTyPortHelper.Inject;

/// <summary>
/// Raised when the very first native SendInput call in an injection accepts zero events (e.g. UIPI
/// blocking an elevated target window), leaving remote editor state untouched.
/// </summary>
internal sealed class InputBlockedBeforeInjectionException(int error, string message)
    : System.ComponentModel.Win32Exception(error, message);

/// <summary>
/// 文字注入：用 SendInput + KEYEVENTF_UNICODE 直接注入字元。
///
/// 優點：
/// - 不佔用使用者剪貼簿（Win11 截圖 Ctrl+V 工作流不受影響）
/// - 短字串（1-3 字）延遲較低，不需等 App 的 Ctrl+V handler
/// - 不會被 IME 攔截
///
/// 限制：
/// - 長字串（>50 字）逐字注入會比 clipboard 慢
/// - Surrogate pair（emoji 等 BMP 外字元）依賴 App 正確處理連續兩個 KEYEVENTF_UNICODE
///   事件；多數現代 App OK，舊 App 偶有相容性問題
///
/// 若日後遇到無法注入的 App，可切換到剪貼簿模式 — 程式碼保留在檔案底部註解區。
/// </summary>
public static class TextInjector
{
    // 分批的字元數。一次太大筆送：
    //   - Win11 新版 Notepad（WinUI/UWP message pump）佇列會被壓垮，
    //     觀察到的症狀是「掉字 + 某幾個字被卡住重複」，例如 "Give )))))" / "II uuuu..."
    //   - 大型 Chromium 系（VSCode / Chrome）泵得快，看似正常，但有極端負載風險
    // 分成小批 + 批間 Sleep(1) 給目標 App 的 message loop 喘氣，對快速 App 影響可忽略，
    // 對 Notepad 這類慢 pump 是必需的。
    private const int ChunkChars = 8;
    private const ushort VkBack = 0x08;
    private const ushort VkReturn = 0x0D;
    private const ushort ScanBack = 0x0E;
    private const ushort ScanReturn = 0x1C;

    internal static (ushort Vk, ushort ScanCode) ResolveEditKey(byte action)
    {
        var (vk, fallbackScan) = action switch
        {
            1 => (VkBack, ScanBack),
            2 => (VkReturn, ScanReturn),
            _ => throw new ArgumentOutOfRangeException(nameof(action), action, "不支援的編輯鍵動作"),
        };
        var mapped = NativeInput.MapVirtualKey(vk, NativeInput.MAPVK_VK_TO_VSC);
        return (vk, mapped != 0 ? (ushort)mapped : fallbackScan);
    }

    public static void InjectEditKey(byte action, int count, CancellationToken cancellationToken = default)
    {
        var (vk, scanCode) = ResolveEditKey(action);
        if (count <= 0) return;

        using var timer = count > ChunkChars ? HighResTimerScope.TryEnter() : default;
        var anySent = false;
        var inputs = new NativeInput.INPUT[ChunkChars * 2];
        var remaining = count;
        while (remaining > 0)
        {
            cancellationToken.ThrowIfCancellationRequested();
            var batch = Math.Min(ChunkChars, remaining);
            var idx = 0;
            for (var i = 0; i < batch; i++)
            {
                inputs[idx++] = MakeVirtualKey(vk, scanCode, keyUp: false);
                inputs[idx++] = MakeVirtualKey(vk, scanCode, keyUp: true);
            }

            SendCheckedBatch(inputs, idx, ref anySent, $"vk 0x{vk:X2}");

            remaining -= batch;
            if (remaining > 0) Thread.Sleep(1);
        }
    }

    public static void Inject(string text, CancellationToken cancellationToken = default)
    {
        if (string.IsNullOrEmpty(text)) return;
        cancellationToken.ThrowIfCancellationRequested();

        using var imeGuard = ImmPreeditGuard.TrySuspendForForegroundWindow();
        using var timer = text.Length > ChunkChars ? HighResTimerScope.TryEnter() : default;
        // 一個 chunk 最後若剛好是 high surrogate，會把下一個 low surrogate 一起帶進
        // 同一批，因此最壞會有 ChunkChars + 1 個 UTF-16 code unit。
        var anySent = false;
        var inputs = new NativeInput.INPUT[(ChunkChars + 1) * 2];

        int i = 0;
        while (i < text.Length)
        {
            cancellationToken.ThrowIfCancellationRequested();
            int chunkLen = Math.Min(ChunkChars, text.Length - i);
            // chunk 邊界若切在 surrogate pair 中間，就把 low surrogate 一起納入本批。
            // 必須在進入 for 前調整長度；若在迴圈內手動加入 low surrogate 又增加
            // chunkLen，下一輪 j 仍會再處理同一個 low surrogate，造成重複注入。
            if (chunkLen == ChunkChars
                && i + chunkLen < text.Length
                && char.IsHighSurrogate(text[i + chunkLen - 1])
                && char.IsLowSurrogate(text[i + chunkLen]))
            {
                chunkLen++;
            }

            int idx = 0;
            for (int j = 0; j < chunkLen; j++)
            {
                // foreach 對 string 會逐個 char 跑，surrogate pair 自然拆成 high + low 兩次，
                // 同一批 SendInput 內 Windows 會正確組合為單一字元。
                char ch = text[i + j];
                inputs[idx++] = MakeUnicodeKey(ch, keyUp: false);
                inputs[idx++] = MakeUnicodeKey(ch, keyUp: true);
            }

            SendCheckedBatch(inputs, idx, ref anySent, "chunk");
            imeGuard.MarkInputSent();

            i += chunkLen;
            if (i < text.Length) Thread.Sleep(1);
        }
    }

    private static void SendCheckedBatch(NativeInput.INPUT[] inputs, int count, ref bool anySent, string context)
    {
        var sent = NativeInput.SendInputs((uint)count, inputs);
        if (sent == count)
        {
            anySent = true;
            return;
        }
        throw CreateSendInputFailure(sent, count, anySent, Marshal.GetLastWin32Error(), context);
    }

    internal static Exception CreateSendInputFailure(uint sent, int expected, bool anySent, int win32Error, string context) =>
        !anySent && sent == 0
            ? new InputBlockedBeforeInjectionException(win32Error,
                $"SendInput 注入前被阻擋 ({context}: {sent}/{expected})")
            : new System.ComponentModel.Win32Exception(win32Error,
                $"SendInput 部分失敗 ({context}: {sent}/{expected})");

    private readonly struct HighResTimerScope : IDisposable
    {
        private readonly bool _active;
        private HighResTimerScope(bool active) => _active = active;

        public static HighResTimerScope TryEnter()
        {
            try { return new HighResTimerScope(NativeInput.timeBeginPeriod(1) == 0); }
            catch { return default; }
        }

        public void Dispose()
        {
            if (!_active) return;
            try { NativeInput.timeEndPeriod(1); } catch { }
        }
    }

    internal static NativeInput.INPUT MakeVirtualKey(ushort vk, ushort scanCode, bool keyUp) => new()
    {
        type = NativeInput.INPUT_KEYBOARD,
        u = new NativeInput.InputUnion
        {
            ki = new NativeInput.KEYBDINPUT
            {
                wVk = vk,
                wScan = scanCode,
                dwFlags = keyUp ? NativeInput.KEYEVENTF_KEYUP : 0u,
                time = 0,
                dwExtraInfo = IntPtr.Zero,
            }
        }
    };

    private static NativeInput.INPUT MakeUnicodeKey(char ch, bool keyUp) => new()
    {
        type = NativeInput.INPUT_KEYBOARD,
        u = new NativeInput.InputUnion
        {
            ki = new NativeInput.KEYBDINPUT
            {
                wVk = 0,                   // 必須為 0，wScan 才會被當 Unicode
                wScan = ch,
                dwFlags = NativeInput.KEYEVENTF_UNICODE | (keyUp ? NativeInput.KEYEVENTF_KEYUP : 0u),
                time = 0,
                dwExtraInfo = IntPtr.Zero,
            }
        }
    };
}
