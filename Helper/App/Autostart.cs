using System.ComponentModel;
using System.Diagnostics;
using System.Security.Principal;
using System.Text;
using System.Xml.Linq;

namespace BTyPortHelper.App;

/// <summary>
/// 開機自啟。優先用「工作排程器（Task Scheduler）登入時觸發」——Windows 對「啟動資料夾」
/// 與 Run 機碼的程式有 ~10 秒延遲，工作排程器的 onlogon 觸發沒有這個延遲，圖示能很快出現。
///
/// 注意：`/sc onlogon` 建的是「任何使用者登入」任務，一般權限會 Access denied；改用 XML 把觸發
/// 限定在目前使用者後通常免提權，失敗才透過 UAC 提權跑 schtasks。任務本身用 limited run level，
/// 登入時以一般權限執行，開機當下不會再跳 UAC。使用者若取消 UAC，退回「啟動資料夾捷徑」(有延遲但仍可用)。
/// </summary>
internal static class Autostart
{
    private const string TaskName = "BTyPortHelper";
    private const int UacCancelled = -2; // 使用者在 UAC 提示按了取消
    private static readonly string SchtasksPath = Path.Combine(Environment.SystemDirectory, "schtasks.exe");
    private const int SchtasksTimeoutMs = 15_000;

    private static string ShortcutPath =>
        Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.Startup),
            "BTyPort Helper.lnk");

    // 任一機制存在都算「已啟用」（涵蓋舊版用捷徑、退路用捷徑的情況）。
    public static bool IsEnabled() => TaskExists() || File.Exists(ShortcutPath);

    public static void Enable()
    {
        var exePath = Environment.ProcessPath;
        if (string.IsNullOrEmpty(exePath))
        {
            Logger.Warn("無法取得 ProcessPath，跳過建立開機自啟");
            return;
        }

        if (CreateLogonTask(exePath))
        {
            // 成功 → 把舊的啟動資料夾捷徑清掉，避免兩個機制重複啟動（單例 mutex 會擋，但仍多餘）。
            RemoveShortcut();
            Logger.Info("已建立開機自啟（工作排程器，登入時觸發）");
            return;
        }

        // 退路：工作排程器建立失敗或使用者取消 UAC → 退回啟動資料夾捷徑（會有 ~10s 延遲但仍可用）。
        Logger.Warn("工作排程器建立失敗 / 已取消，退回啟動資料夾捷徑");
        CreateShortcut(exePath);
    }

    public static void Disable()
    {
        DeleteLogonTask();
        RemoveShortcut();
    }

    // An uninstaller must not remove startup entries belonging to a different portable/install copy.
    internal static void DisableForCurrentExecutable()
    {
        var exe = Environment.ProcessPath;
        if (string.IsNullOrEmpty(exe)) return;
        try
        {
            if (QueryTaskXml() is { } task && TaskTargets(task, exe))
                DeleteLogonTask();
        }
        catch (Exception ex) { Logger.Warn($"解除安裝時檢查工作排程失敗: {ex.Message}"); }

        if (!File.Exists(ShortcutPath)) return;
        try
        {
            var shellType = Type.GetTypeFromProgID("WScript.Shell");
            if (shellType == null) return;
            dynamic shell = Activator.CreateInstance(shellType)!;
            dynamic shortcut = shell.CreateShortcut(ShortcutPath);
            if (SameExecutable((string)shortcut.TargetPath, exe)) RemoveShortcut();
        }
        catch (Exception ex) { Logger.Warn($"解除安裝時檢查啟動捷徑失敗: {ex.Message}"); }
    }

    private static bool SameExecutable(string candidate, string exe) =>
        string.Equals(Path.GetFullPath(Environment.ExpandEnvironmentVariables(candidate.Trim().Trim('"'))),
            Path.GetFullPath(exe), StringComparison.OrdinalIgnoreCase);

    // ---- 工作排程器（schtasks.exe，免額外相依）----

    /// <summary>
    /// 修復舊版用 <c>schtasks /sc onlogon</c> 建的任務。那種任務沿用排程器預設值：
    /// 用電池時不啟動、切到電池就被終止、執行滿 72 小時被強制結束——筆電上的症狀就是
    /// 「Helper 自己消失 / 開機沒跟著起來」，而且不留任何 crash 記錄。
    /// 回傳 null = 不需處理；true = 已修復；false = 需要使用者重新勾選（修復需 UAC）。
    /// </summary>
    internal static bool? RepairOutdatedTask()
    {
        try
        {
            var exe = Environment.ProcessPath;
            if (string.IsNullOrEmpty(exe) || QueryTaskXml() is not { } task) return null;
            // 屬於別的安裝副本的任務不動。
            if (!TaskTargets(task, exe)) return null;

            string? Setting(string name) =>
                task.Descendants().FirstOrDefault(e => e.Name.LocalName == name)?.Value;
            // 元素不存在時排程器套預設值（true / PT72H），所以「不是明確的安全值」都算舊版。
            if (Setting("DisallowStartIfOnBatteries") == "false"
                && Setting("StopIfGoingOnBatteries") == "false"
                && Setting("ExecutionTimeLimit") == "PT0S")
                return null;

            // 啟動時不跳 UAC；免提權覆蓋失敗就交給使用者在主視窗重新勾選。
            if (CreateLogonTask(exe, allowElevation: false))
            {
                Logger.Info("已修復舊版開機自啟工作排程（移除電池限制與 72 小時上限）");
                return true;
            }
            Logger.Warn("舊版開機自啟工作排程需提權才能修復，請使用者重新勾選開機自啟");
            return false;
        }
        catch (Exception ex)
        {
            Logger.Warn($"檢查開機自啟工作排程失敗: {ex.Message}");
            return null;
        }
    }

    private static XDocument? QueryTaskXml()
    {
        var psi = new ProcessStartInfo(SchtasksPath)
        {
            CreateNoWindow = true, UseShellExecute = false,
            RedirectStandardOutput = true, RedirectStandardError = true,
        };
        foreach (var arg in new[] { "/query", "/tn", TaskName, "/xml" }) psi.ArgumentList.Add(arg);
        using var process = Process.Start(psi);
        if (process == null) return null;
        var outTask = process.StandardOutput.ReadToEndAsync();
        var errTask = process.StandardError.ReadToEndAsync();
        if (!process.WaitForExit(SchtasksTimeoutMs))
        {
            try { process.Kill(entireProcessTree: true); } catch { }
            try { process.WaitForExit(2_000); } catch { }
            Logger.Warn("查詢工作排程 XML 超時，已終止 schtasks.exe");
            return null;
        }
        var xml = outTask.GetAwaiter().GetResult();
        _ = errTask.GetAwaiter().GetResult();
        return process.ExitCode == 0 ? XDocument.Parse(xml) : null;
    }

    private static bool TaskTargets(XDocument task, string exe) =>
        task.Descendants().Any(e => e.Name.LocalName == "Command" && SameExecutable(e.Value, exe));

    private static bool CreateLogonTask(string exePath, bool allowElevation = true)
    {
        // 用 XML 而非 /sc onlogon 參數：只有 XML 能關掉電池限制與執行時間上限（見 RepairOutdatedTask）。
        // 觸發條件限定「目前使用者」登入——這種任務一般權限就能建立，多數情況不必跳 UAC。
        // RunLevel=LeastPrivilege：任務以一般權限執行（觸控注入實測在一般權限下可運作）。
        var xmlPath = Path.Combine(Path.GetTempPath(), $"BTyPortHelper-task-{Guid.NewGuid():N}.xml");
        try
        {
            // schtasks /xml 要求 UTF-16。
            File.WriteAllText(xmlPath, BuildTaskXml(exePath), Encoding.Unicode);
            var args = new[] { "/create", "/tn", TaskName, "/xml", xmlPath, "/f" };
            if (RunSchtasks(elevated: false, args) == 0) return true;
            return allowElevation && RunSchtasks(elevated: true, args) == 0;
        }
        catch (Exception ex)
        {
            Logger.Error($"建立工作排程 XML 失敗: {ex.Message}");
            return false;
        }
        finally
        {
            try { File.Delete(xmlPath); } catch { }
        }
    }

    private static string BuildTaskXml(string exePath)
    {
        XNamespace ns = "http://schemas.microsoft.com/windows/2004/02/mit/task";
        XElement E(string name, params object[] content) => new(ns + name, content);
        var user = WindowsIdentity.GetCurrent().Name;
        var task = E("Task", new XAttribute("version", "1.2"),
            E("RegistrationInfo", E("Description", "BTyPort Helper")),
            E("Triggers", E("LogonTrigger", E("Enabled", "true"), E("UserId", user))),
            E("Principals", E("Principal", new XAttribute("id", "Author"),
                E("UserId", user), E("LogonType", "InteractiveToken"), E("RunLevel", "LeastPrivilege"))),
            E("Settings",
                E("MultipleInstancesPolicy", "IgnoreNew"),
                E("DisallowStartIfOnBatteries", "false"),
                E("StopIfGoingOnBatteries", "false"),
                E("ExecutionTimeLimit", "PT0S"),
                E("IdleSettings", E("StopOnIdleEnd", "false"), E("RestartOnIdle", "false")),
                // 預設 7 = BELOW_NORMAL；輸入注入程式用一般優先權。
                E("Priority", "5")),
            E("Actions", new XAttribute("Context", "Author"),
                E("Exec", E("Command", $"\"{exePath}\""), E("WorkingDirectory", Path.GetDirectoryName(exePath)!))));
        return "<?xml version=\"1.0\" encoding=\"UTF-16\"?>\r\n" + task;
    }

    // /query 是唯讀，一般權限即可查。
    private static bool TaskExists() => RunSchtasks(elevated: false, "/query", "/tn", TaskName) == 0;

    private static void DeleteLogonTask()
    {
        if (!TaskExists()) return;
        var args = new[] { "/delete", "/tn", TaskName, "/f" };
        // 先試免提權（這條路不經 UAC，不可能回 UacCancelled），失敗再提權
        // （任務是提權建立的，刪除多半也要提權）。
        var rc = RunSchtasks(elevated: false, args);
        if (rc != 0) rc = RunSchtasks(elevated: true, args);
        Logger.Info(rc == 0 ? "已移除開機自啟工作排程" : "移除開機自啟工作排程失敗 / 已取消");
    }

    /// <summary>
    /// 跑 schtasks。elevated=true 時透過 UAC 提權（無法重導輸出）。
    /// 回傳 exit code；使用者取消 UAC 回 <see cref="UacCancelled"/>；其他例外回 -1。
    /// </summary>
    private static int RunSchtasks(bool elevated, params string[] args)
    {
        try
        {
            var psi = new ProcessStartInfo(SchtasksPath) { CreateNoWindow = true };
            foreach (var a in args) psi.ArgumentList.Add(a);

            if (elevated)
            {
                psi.UseShellExecute = true;   // runas 需要 shell execute
                psi.Verb = "runas";
                psi.WindowStyle = ProcessWindowStyle.Hidden;
            }
            else
            {
                psi.UseShellExecute = false;
                psi.RedirectStandardOutput = true;
                psi.RedirectStandardError = true;
            }

            using var p = Process.Start(psi);
            if (p == null) return -1;
            Task<string>? outTask = null;
            Task<string>? errTask = null;
            if (!elevated)
            {
                // 平行讀掉輸出避免 pipe 緩衝塞滿死鎖。
                outTask = p.StandardOutput.ReadToEndAsync();
                errTask = p.StandardError.ReadToEndAsync();
            }
            if (!p.WaitForExit(SchtasksTimeoutMs))
            {
                try { p.Kill(entireProcessTree: true); } catch { }
                try { p.WaitForExit(2_000); } catch { }
                Logger.Warn("執行 schtasks.exe 超時，已終止行程");
                return -1;
            }
            if (!elevated)
            {
                _ = outTask!.GetAwaiter().GetResult();
                _ = errTask!.GetAwaiter().GetResult();
            }
            return p.ExitCode;
        }
        catch (Win32Exception ex) when (ex.NativeErrorCode == 1223) // ERROR_CANCELLED
        {
            Logger.Warn("使用者取消了開機自啟的權限提示 (UAC)");
            return UacCancelled;
        }
        catch (Exception ex)
        {
            Logger.Error($"執行 schtasks 失敗: {ex.Message}");
            return -1;
        }
    }

    // ---- 啟動資料夾捷徑（退路 / 相容舊版）----

    private static void CreateShortcut(string exePath)
    {
        try
        {
            var shellType = Type.GetTypeFromProgID("WScript.Shell")
                ?? throw new InvalidOperationException("WScript.Shell 不可用");
            dynamic shell = Activator.CreateInstance(shellType)!;
            dynamic shortcut = shell.CreateShortcut(ShortcutPath);
            shortcut.TargetPath = exePath;
            shortcut.WorkingDirectory = Path.GetDirectoryName(exePath);
            shortcut.IconLocation = exePath;
            shortcut.Description = "BTyPort Helper";
            shortcut.WindowStyle = 7; // minimized
            shortcut.Save();
            Logger.Info($"已建立開機捷徑: {ShortcutPath}");
        }
        catch (Exception ex)
        {
            Logger.Error($"建立開機捷徑失敗: {ex.Message}");
        }
    }

    private static void RemoveShortcut()
    {
        try
        {
            if (File.Exists(ShortcutPath))
            {
                File.Delete(ShortcutPath);
                Logger.Info("已移除開機捷徑");
            }
        }
        catch (Exception ex)
        {
            Logger.Error($"移除開機捷徑失敗: {ex.Message}");
        }
    }
}
