using System.Runtime.InteropServices;
using System.Windows.Forms;
using Windows.Networking.Sockets;

namespace BTyPortHelper.App;

/// <summary>
/// 集中管理連入藍牙裝置的 MAC 驗證、信任提示與冷卻狀態。
/// 以單一鎖與 <see cref="PeerState"/> 維護同一 MAC 的冷卻、拒絕次數、進行中 prompt 與最新 socket，
/// 避免跨多個並行集合更新時出現競態。
/// </summary>
internal static class DeviceTrust
{
    private const uint MB_YESNO = 0x00000004;
    private const uint MB_ICONQUESTION = 0x00000020;
    private const uint MB_TOPMOST = 0x00040000;
    private const uint MB_SETFOREGROUND = 0x00010000;
    private const uint MB_DEFAULT_DESKTOP_ONLY = 0x00020000;
    private const int IDYES = 6;

    private static readonly TimeSpan CooldownDuration = TimeSpan.FromMinutes(5);
    private const int RejectsBeforeCooldown = 2;

    private sealed class PeerState
    {
        public DateTime? CooldownUntilUtc;
        public int RejectCount;
        public TaskCompletionSource<bool>? PendingPrompt;
        public StreamSocket? LatestSocket;
    }

    private static readonly object _gate = new();
    private static readonly Dictionary<string, PeerState> _peers = new();

    [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern int MessageBoxTimeoutW(
        IntPtr hWnd, string text, string caption, uint type, ushort langId, uint milliseconds);

    private static PeerState GetOrCreateStateLocked(string mac)
    {
        if (!_peers.TryGetValue(mac, out var state))
        {
            state = new PeerState();
            _peers[mac] = state;
        }
        return state;
    }

    private static void PruneIfIdleLocked(string mac, PeerState state)
    {
        if (state.PendingPrompt == null &&
            state.LatestSocket == null &&
            state.RejectCount == 0 &&
            (state.CooldownUntilUtc == null || state.CooldownUntilUtc <= DateTime.UtcNow))
        {
            _peers.Remove(mac);
        }
    }

    /// <summary>
    /// 解析 remote MAC；無效時 dispose socket 並顯示警告對話框，回傳空字串。
    /// 回傳長度 12 的 hex 字串 → 繼續流程。
    /// </summary>
    internal static string TryParseMacOrReject(StreamSocket socket)
    {
        var canonical = socket.Information.RemoteHostName?.CanonicalName ?? "";
        var mac = AllowList.Normalize(canonical);
        Logger.Info($"連線請求: {canonical}");

        if (mac.Length != 12)
        {
            Logger.Warn($"無法解析 MAC，拒絕: {canonical}");
            var t = HelperStrings.Current;
            ShowErrorAsync(t.ConnRejectedTitle, string.Format(t.ConnRejectedInvalidMacFmt, canonical));
            try { socket.Dispose(); } catch { }
            return "";
        }
        return mac;
    }

    /// <summary>
    /// 信任 prompt 全流程：cooldown 檢查、displace 舊 retry socket、彈 prompt、
    /// 處理使用者決策、AllowList / cooldown 更新。
    ///
    /// 回 true → socket 已認領為「本 MAC 的最新且已獲同意」，呼叫端可繼續開 session。
    /// 回 false → socket 已被 dispose（被拒、cooldown、被新 retry 取代等），呼叫端應 return。
    /// </summary>
    internal static async Task<bool> EnsureTrustedAsync(string mac, StreamSocket socket, TrayApp? tray)
    {
        TaskCompletionSource<bool> tcs;
        bool weOwnPrompt;
        StreamSocket? displaced;

        lock (_gate)
        {
            if (IsInCooldown(mac, out var remainingSec))
            {
                Logger.Info($"冷卻中，silent reject: {mac}（剩 {remainingSec}s）");
                try { socket.Dispose(); } catch { }
                return false;
            }

            var state = GetOrCreateStateLocked(mac);
            if (state.PendingPrompt == null)
            {
                state.PendingPrompt = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
                tcs = state.PendingPrompt;
                weOwnPrompt = true;
            }
            else
            {
                tcs = state.PendingPrompt;
                weOwnPrompt = false;
            }

            displaced = ReferenceEquals(state.LatestSocket, socket) ? null : state.LatestSocket;
            state.LatestSocket = socket;
        }

        if (displaced != null)
        {
            try { displaced.Dispose(); } catch { }
        }

        if (weOwnPrompt)
        {
            var formattedMac = FormatMac(mac);
            tray?.SetStatus(t => string.Format(t.StatusWaitingTrustFmt, formattedMac), StatusTone.Busy);
            // AskTrust 內含同步對話框，丟到背景執行緒避免阻塞 WinRT callback thread。
            _ = Task.Run(() =>
            {
                try
                {
                    var ok = AskTrust(formattedMac);
                    tcs.TrySetResult(ok);
                }
                catch (Exception ex)
                {
                    Logger.Error($"TrustPrompt 例外: {ex.Message}");
                    tcs.TrySetResult(false);
                }
            });
        }
        else
        {
            Logger.Info($"已有 prompt 進行中，掛到既有決策上: {mac}");
        }

        bool trusted;
        try { trusted = await tcs.Task.ConfigureAwait(false); }
        catch { trusted = false; }

        if (weOwnPrompt)
        {
            try
            {
                if (!trusted)
                {
                    var count = RecordReject(mac);
                    if (count >= RejectsBeforeCooldown)
                    {
                        Logger.Warn($"使用者拒絕或逾時: {mac}（第 {count} 次），進入冷卻 {CooldownDuration.TotalMinutes} 分鐘");
                        EnterCooldown(mac, CooldownDuration);
                    }
                    else
                    {
                        Logger.Warn($"使用者拒絕或逾時: {mac}（第 {count} 次，再 {RejectsBeforeCooldown - count} 次後冷卻）");
                    }
                }
                else
                {
                    // 先寫入 AllowList 再清除 PendingPrompt，避免重試連線在寫入完成前重複彈窗。
                    var persisted = RecordApproval(mac);
                    var t = HelperStrings.Current;
                    var formatted = FormatMac(mac);
                    tray?.ShowBalloon("BTyPort Helper", persisted
                        ? string.Format(t.BalloonTrustedFmt, formatted)
                        : string.Format(t.BalloonTrustedNotSavedFmt, formatted));
                    tray?.RefreshTrusted();
                }
            }
            finally { EndPrompt(mac); }
        }

        if (!trusted)
        {
            RemoveSocketIfStillUs(mac, socket);
            if (weOwnPrompt) Program.RefreshStatus();
            try { socket.Dispose(); } catch { }
            return false;
        }

        if (!TryClaimAsCurrentSocket(mac, socket))
        {
            Logger.Info($"已有更新的 retry socket 接手: {mac}，本條 dispose");
            try { socket.Dispose(); } catch { }
            return false;
        }
        return true;
    }

    internal static bool IsInCooldown(string mac, out int remainingSeconds)
    {
        lock (_gate)
        {
            if (_peers.TryGetValue(mac, out var state) &&
                state.CooldownUntilUtc is DateTime until &&
                DateTime.UtcNow < until)
            {
                remainingSeconds = (int)(until - DateTime.UtcNow).TotalSeconds;
                return true;
            }
            remainingSeconds = 0;
            return false;
        }
    }

    internal static int RecordReject(string mac)
    {
        lock (_gate)
        {
            var state = GetOrCreateStateLocked(mac);
            return ++state.RejectCount;
        }
    }

    internal static void EnterCooldown(string mac, TimeSpan duration)
    {
        lock (_gate)
        {
            var state = GetOrCreateStateLocked(mac);
            state.CooldownUntilUtc = DateTime.UtcNow + duration;
        }
    }

    internal static void OnAccepted(string mac)
    {
        lock (_gate)
        {
            if (_peers.TryGetValue(mac, out var state))
            {
                state.CooldownUntilUtc = null;
                state.RejectCount = 0;
                PruneIfIdleLocked(mac, state);
            }
        }
    }

    // Approval clears rejection history even when persistence fails. The returned result is
    // only about saving trust; it must not turn this approved socket into a rejected one.
    internal static bool RecordApproval(string mac) => RecordApproval(mac, AllowList.DefaultStore);

    internal static bool RecordApproval(string mac, AllowListStore store)
    {
        var persisted = store.Add(mac);
        OnAccepted(mac);
        return persisted;
    }

    internal static void EndPrompt(string mac)
    {
        lock (_gate)
        {
            if (_peers.TryGetValue(mac, out var state))
            {
                state.PendingPrompt = null;
                PruneIfIdleLocked(mac, state);
            }
        }
    }

    internal static bool TryClaimAsCurrentSocket(string mac, StreamSocket socket)
    {
        lock (_gate)
        {
            if (!_peers.TryGetValue(mac, out var state) || !ReferenceEquals(state.LatestSocket, socket))
                return false;
            state.LatestSocket = null;
            PruneIfIdleLocked(mac, state);
            return true;
        }
    }

    internal static void RemoveSocketIfStillUs(string mac, StreamSocket socket)
    {
        TryClaimAsCurrentSocket(mac, socket);
    }

    internal static string FormatMac(string normalized)
    {
        if (normalized.Length != 12) return normalized;
        return string.Join(":",
            normalized[0..2], normalized[2..4], normalized[4..6],
            normalized[6..8], normalized[8..10], normalized[10..12]);
    }

    internal static bool AskTrust(string mac, int timeoutMs = 10_000)
    {
        var t = HelperStrings.Current;
        var caption = t.NewDevicePromptTitle;
        var text = string.Format(t.NewDevicePromptBodyFmt, mac, timeoutMs / 1000);

        return ModernDialogs.ShowTimedConfirm(caption, text, timeoutMs, () =>
        {
            var flags = MB_YESNO | MB_ICONQUESTION | MB_TOPMOST | MB_SETFOREGROUND | MB_DEFAULT_DESKTOP_ONLY;
            var result = MessageBoxTimeoutW(IntPtr.Zero, text, caption, flags, 0, (uint)timeoutMs);
            return result == IDYES;
        });
    }

    private static void ShowErrorAsync(string title, string text)
    {
        _ = Task.Run(() =>
        {
            try { ModernDialogs.ShowWarning(title, text); }
            catch { }
        });
    }
}
