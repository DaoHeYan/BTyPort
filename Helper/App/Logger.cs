using System.Text;

namespace BTyPortHelper.App;

internal static class Logger
{
    private static readonly object _lock = new();
    private static readonly string _logPath;
    private const long MaxBytes = 1 * 1024 * 1024;

    static Logger()
    {
        if (AppContext.TryGetSwitch("BTyPort.DisableFileLog", out var disabled) && disabled)
        {
            _logPath = string.Empty;
            return;
        }
        var dir = Paths.AppDataDir;
        try { Directory.CreateDirectory(dir); } catch { }
        _logPath = Path.Combine(dir, "helper.log");
    }

    public static string LogPath => _logPath;

    public static void Info(string msg) => Write("INFO", msg);
    public static void Warn(string msg) => Write("WARN", msg);
    public static void Error(string msg) => Write("ERROR", msg);

    private static void Write(string level, string msg)
    {
        if (string.IsNullOrEmpty(_logPath)) return;
        // 多個寫入點直接把對端可控字串（deviceName / CONTROL value / frame parse 錯誤訊息）
        // 帶進 msg，如果不過濾 \r\n 攻擊者可以注入假的 log 行偽造記錄。
        // 也順便處理其他控制字元，避免 log 解析工具被破壞。
        if (!string.IsNullOrEmpty(msg))
            msg = SanitizeForLog(msg);
        var line = $"{DateTime.Now:yyyy-MM-dd HH:mm:ss.fff} [{level}] {msg}{Environment.NewLine}";
        lock (_lock)
        {
            try
            {
                if (File.Exists(_logPath) && new FileInfo(_logPath).Length > MaxBytes)
                {
                    var bak = _logPath + ".1";
                    if (File.Exists(bak)) File.Delete(bak);
                    File.Move(_logPath, bak);
                }
                File.AppendAllText(_logPath, line, Encoding.UTF8);
            }
            catch { }
        }
    }

    // 把控制字元換成字面字串，避免攻擊者藉 \r\n 注入假行、藉 \x1B 破壞終端機顏色。
    // Tab 視為一般可印字元保留（log 內含 tab 很常見）。
    //
    // \n 特別處理：轉成「換行 + 4 空格縮排」而非 "\\n"。這樣：
    //   - 自己 log 的多行訊息（例如未來 ex.ToString() 的 stack trace）仍是多行可讀。
    //   - 對端字串若注入 \r\n 想偽造 log 行，續行會被縮排，視覺上立刻可辨非真行
    //     （真 log 行開頭一定是 "yyyy-MM-dd HH:mm:ss.fff [LEVEL] "，不會以 4 空格起頭）。
    // 單獨的 \r 仍轉字面 \\r（自然訊息不會單獨用 CR；單獨出現幾乎必然是攻擊或壞資料）。
    //
    // Fast-path：絕大多數 log message 沒有任何控制字元，先掃一遍若全乾淨就原樣返回。
    private static string SanitizeForLog(string s)
    {
        bool needsClean = false;
        foreach (var c in s)
        {
            if (c != '\t' && c < 0x20) { needsClean = true; break; }
        }
        if (!needsClean) return s;

        var sb = new StringBuilder(s.Length);
        foreach (var c in s)
        {
            if (c == '\t' || c >= 0x20) { sb.Append(c); continue; }
            sb.Append(c switch
            {
                '\n' => "\n    ",
                '\r' => "\\r",
                _ => $"\\x{(int)c:X2}",
            });
        }
        return sb.ToString();
    }
}

internal static class Paths
{
    public static string AppDataDir =>
        Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "BTyPort");

    public static string AllowedFile => Path.Combine(AppDataDir, "allowed.txt");

    public static string LanguageFile => Path.Combine(AppDataDir, "language.txt");
}
