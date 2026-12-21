using Windows.Networking.Sockets;
using BTyPortHelper.App;
using BTyPortHelper.Inject;
using BTyPortHelper.Spp;

namespace BTyPortHelper;

internal static class Program
{
    private static TrayApp? _tray;
    private static readonly HostStatusState _hostStatus = new();
    private static ListenerHost? _host;
    private static readonly CancellationTokenSource _shutdown = new();

    // Count active work and queued replacements through their actual resource cleanup.
    // Same-peer sockets cancel/wait for old input; different peers keep their existing lifetimes.
    private static readonly PeerSessionCoordinator _sessions = new(Win32NativeInput.Instance);

    [STAThread]
    private static void Main(string[] args)
    {
        if (args.Length == 1 && args[0] == "--uninstall-cleanup")
        {
            Autostart.DisableForCurrentExecutable();
            return;
        }
        if (args.Length == 1 && args[0].StartsWith("--init-language=", StringComparison.Ordinal))
        {
            HelperStrings.InitFromInstallerName(args[0]["--init-language=".Length..]);
            return;
        }
        // 安裝程式勾選「開機啟動」時呼叫：建立工作排程任務（而非啟動資料夾捷徑，後者有 ~10 秒延遲）。
        if (args.Length == 1 && args[0] == "--enable-autostart")
        {
            Autostart.Enable();
            return;
        }
        // 單例：避免雙開搶綁 SPP service name
        using var mutex = new System.Threading.Mutex(true, "Local\\BTyPortHelper.SingleInstance", out var isNew);
        if (!isNew)
        {
            return;
        }

        // DPI 模式（PerMonitorV2）由 csproj 的 ApplicationHighDpiMode 經這裡設定。
        ApplicationConfiguration.Initialize();

        Logger.Info("=== BTyPort Helper 啟動 ===");
        // 漏網的例外仍會結束 process，但至少留下 stack trace，不再只能翻 Windows 事件記錄。
        AppDomain.CurrentDomain.UnhandledException += (_, e) =>
            Logger.Error($"未處理例外，程序即將結束: {e.ExceptionObject}");
        TaskScheduler.UnobservedTaskException += (_, e) =>
        {
            Logger.Error($"未觀察的 Task 例外: {e.Exception}");
            e.SetObserved();
        };

        if (!TouchInjector.Initialize())
        {
            Logger.Warn("Touch 注入無法初始化；雙指縮放與觸控停用，滑鼠移動／按鍵／滾輪仍可使用");
        }

        _tray = new TrayApp();
        _tray.SetStatus(t => t.StatusStarting);
        // 啟動時不彈主視窗，只待在系統匣（右下角）。需要時雙擊 tray 圖示或右鍵「開啟主視窗」。

        using var host = new ListenerHost(_tray, OnConnectionReceived, _shutdown.Token, _hostStatus, RefreshStatus);
        _host = host;
        host.Start();
        _ = Task.Run(() =>
        {
            if (Autostart.RepairOutdatedTask() == false)
                _tray?.ShowBalloon("BTyPort Helper", HelperStrings.Current.BalloonOutdatedAutostart);
        });

        Application.Run(_tray);
    }

    internal static void OnExit()
    {
        Logger.Info("關閉中...");
        _shutdown.Cancel();
        _host?.Stop();

        // Shutdown reaches both active sessions and queued replacements. Count falls only
        // after their socket/input cleanup returns; the process exit wait remains bounded.
        // 這裡是 UI thread 上的 sync method（從 TrayApp.ExitApp 呼叫），用 sleep poll 即可。
        var deadline = DateTime.UtcNow + TimeSpan.FromSeconds(2);
        while (_sessions.ActiveCount != 0 && DateTime.UtcNow < deadline)
            Thread.Sleep(50);
        if (_sessions.ActiveCount != 0)
            Logger.Warn($"OnExit 等候 session 收尾超時，仍有 {_sessions.ActiveCount} 條未結束");

        Logger.Info("已結束");
    }

    internal static void RefreshStatus()
    {
        _hostStatus.Refresh(
            () => _sessions.LatestActivePeer is string activePeer ? DeviceTrust.FormatMac(activePeer) : null,
            () => _sessions.ActiveCount,
            (provider, tone) => _tray?.SetStatus(provider, tone));
    }

    // 給 tray menu「重新啟動監聽」用。
    internal static Task RestartListenerAsync() => _host?.RestartAsync() ?? Task.CompletedTask;

    internal static void RevokeTrust(string mac)
    {
        AllowList.Remove(mac);
        _sessions.Disconnect(mac);
    }

    // WinRT event 入口；body 強制走 try/catch 兜底，async void 例外不能飛出去 crash process。
    // 真正的邏輯拆給三個 helper：MAC 解析 / 信任流程 / session 啟動，職責單一好讀。
    private static async void OnConnectionReceived(StreamSocketListener sender, StreamSocketListenerConnectionReceivedEventArgs args)
    {
        StreamSocket? socket = null;
        string mac = "";
        try
        {
            // args.Socket 本身就可能拋（連線在交付前已中止：COMException 0x800703E3），
            // 必須在 try 內取，否則 async void 例外會直接終結 process。
            socket = args.Socket;
            mac = DeviceTrust.TryParseMacOrReject(socket);
            if (mac.Length != 12) return;

            if (!AllowList.Contains(mac))
            {
                if (!await DeviceTrust.EnsureTrustedAsync(mac, socket, _tray).ConfigureAwait(false))
                    return;
            }

            StartSession(mac, socket);
        }
        catch (Exception ex)
        {
            Logger.Error($"OnConnectionReceived 例外（mac={mac}）: {ex.Message}");
            try { socket?.Dispose(); } catch { }
        }
    }

    /// <summary>
    /// 啟動 session async loop。把 socket 所有權轉給背景 task：socket / streams / session CTS
    /// 都在 body 結束時集中釋放；同 peer 的新工作等候此清理完成。
    /// </summary>
    private static void StartSession(string mac, StreamSocket socket)
    {
        var formatted = DeviceTrust.FormatMac(mac);
        Logger.Info($"📱 連入: {formatted}");
        _ = RunSessionAsync(mac, socket);
        RefreshStatus();
    }

    private static async Task RunSessionAsync(string mac, StreamSocket socket)
    {
        var bodyStarted = false;
        try
        {
            await _sessions.RunAsync(mac, async (ct, inputOwner) =>
            {
                bodyStarted = true;
                using (socket)
                {
                    ct.ThrowIfCancellationRequested();
                    using var input = socket.InputStream.AsStreamForRead();
                    using var output = socket.OutputStream.AsStreamForWrite();
                    using var stream = new DuplexStream(input, output);
                    await new SppSession(stream, Win32NativeInput.Instance, inputOwner).RunAsync(ct).ConfigureAwait(false);
                }
            }, _shutdown.Token).ConfigureAwait(false);
        }
        catch (OperationCanceledException) { /* Shutdown or a newer socket owns this peer. */ }
        catch (Exception ex) { Logger.Error($"Session 例外: {ex.Message}"); }
        finally
        {
            // A cancellation callback failure can prevent the queued body from starting.
            if (!bodyStarted)
            {
                try { socket.Dispose(); }
                catch (Exception ex) { Logger.Warn($"取消尚未啟動的 socket 清理失敗: {ex.Message}"); }
            }
            Logger.Info($"📴 斷線: {DeviceTrust.FormatMac(mac)}");
            RefreshStatus();
        }
    }
}
