namespace BTyPortHelper.App;

internal sealed class AllowListStore
{
    private readonly string _allowedFilePath;
    private readonly object _lock = new();
    private HashSet<string>? _cache;
    private (bool Exists, DateTime LastWriteUtc, long Length)? _cacheStamp;

    internal AllowListStore(string allowedFilePath)
    {
        _allowedFilePath = allowedFilePath;
    }

    private (bool Exists, DateTime LastWriteUtc, long Length)? ReadFileStamp()
    {
        try
        {
            var info = new FileInfo(_allowedFilePath);
            if (!info.Exists) return (false, DateTime.MinValue, 0L);
            return (true, info.LastWriteTimeUtc, info.Length);
        }
        catch
        {
            return null;
        }
    }

    // 內部使用：必須在持有 _lock 時呼叫，回傳的 HashSet 也只能在 lock 內讀取，
    // 否則 Add() 並發寫入會在 HashSet 內部結構改寫期間被 reader 撞到 → InvalidOperationException。
    private HashSet<string> GetCacheNoLock()
    {
        var stamp = ReadFileStamp();
        if (_cache == null || stamp == null || _cacheStamp == null || stamp != _cacheStamp)
        {
            var loadedSet = LoadFromDisk(out var loaded);
            if (loaded || _cache == null) _cache = loadedSet;
            _cacheStamp = loaded ? stamp : null;
        }
        return _cache;
    }

    private HashSet<string> LoadFromDisk(out bool loaded)
    {
        var set = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        try
        {
            if (!File.Exists(_allowedFilePath))
            {
                loaded = true;
                return set;
            }
            foreach (var raw in File.ReadAllLines(_allowedFilePath))
            {
                var line = raw.Trim();
                if (line.Length == 0 || line.StartsWith("#")) continue;
                var norm = AllowList.Normalize(line);
                if (norm.Length == 12) set.Add(norm);
            }
            loaded = true;
        }
        catch (Exception ex)
        {
            Logger.Error($"AllowList load 失敗: {ex.Message}");
            loaded = false;
        }
        return set;
    }

    private void WriteLinesAtomicNoLock(IEnumerable<string> lines)
    {
        if (Directory.Exists(_allowedFilePath))
            throw new IOException("AllowList target path is a directory.");
        var tmpPath = _allowedFilePath + ".tmp." + Guid.NewGuid().ToString("N");
        try
        {
            File.WriteAllLines(tmpPath, lines);
            File.Move(tmpPath, _allowedFilePath, overwrite: true);
        }
        finally
        {
            try { if (File.Exists(tmpPath)) File.Delete(tmpPath); } catch { }
        }
    }

    // true means the trust is persisted (or was already present), not merely approved once.
    public bool Add(string mac)
    {
        lock (_lock)
        {
            var norm = AllowList.Normalize(mac);
            if (norm.Length != 12) throw new ArgumentException("Invalid Bluetooth address", nameof(mac));
            var existing = GetCacheNoLock();
            if (existing.Contains(norm)) return true;
            try
            {
                var dir = Path.GetDirectoryName(_allowedFilePath);
                if (!string.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
                var lines = File.Exists(_allowedFilePath)
                    ? File.ReadAllLines(_allowedFilePath).ToList()
                    : new List<string>();
                lines.Add(norm);
                WriteLinesAtomicNoLock(lines);
                _cache = null;
                _cacheStamp = null;
                Logger.Info($"已信任裝置 {norm}");
                return true;
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                Logger.Error($"AllowList add 失敗: {ex.Message}");
                return false;
            }
        }
    }

    public bool Contains(string mac)
    {
        var norm = AllowList.Normalize(mac);
        if (norm.Length != 12) return false;
        lock (_lock)
        {
            return GetCacheNoLock().Contains(norm);
        }
    }

    public List<string> LoadList()
    {
        lock (_lock)
        {
            return GetCacheNoLock().OrderBy(x => x).ToList();
        }
    }

    public void Reload()
    {
        lock (_lock)
        {
            _cache = null;
            _cacheStamp = null;
            GetCacheNoLock();
        }
    }

    public void Remove(string mac)
    {
        var norm = AllowList.Normalize(mac);
        if (norm.Length != 12) return;
        lock (_lock)
        {
            try
            {
                if (!File.Exists(_allowedFilePath))
                {
                    _cache = null;
                    _cacheStamp = null;
                    return;
                }
                var kept = new List<string>();
                foreach (var raw in File.ReadAllLines(_allowedFilePath))
                {
                    var line = raw.Trim();
                    if (line.Length == 0 || line.StartsWith("#")) { kept.Add(raw); continue; }
                    if (AllowList.Normalize(line) == norm) continue;
                    kept.Add(raw);
                }
                WriteLinesAtomicNoLock(kept);
                _cache = null;
                _cacheStamp = null;
                Logger.Info($"已移除信任 {norm}");
            }
            catch (Exception ex)
            {
                Logger.Error($"AllowList remove 失敗: {ex.Message}");
            }
        }
    }
}

internal static class AllowList
{
    internal static readonly AllowListStore DefaultStore = new(Paths.AllowedFile);

    public static bool Add(string mac) => DefaultStore.Add(mac);
    public static bool Contains(string mac) => DefaultStore.Contains(mac);
    public static List<string> LoadList() => DefaultStore.LoadList();
    public static void Reload() => DefaultStore.Reload();
    public static void Remove(string mac) => DefaultStore.Remove(mac);

    public static string Normalize(string mac)
    {
        if (string.IsNullOrEmpty(mac)) return "";
        var sb = new System.Text.StringBuilder(12);
        foreach (var c in mac)
        {
            if ((c >= '0' && c <= '9') || (c >= 'A' && c <= 'F') || (c >= 'a' && c <= 'f'))
                sb.Append(char.ToUpperInvariant(c));
        }
        var hex = sb.ToString();
        return hex.Length == 12 ? hex : "";
    }

    public static string Format(string normalized)
    {
        if (normalized.Length != 12) return normalized;
        return string.Join(":",
            normalized[0..2], normalized[2..4], normalized[4..6],
            normalized[6..8], normalized[8..10], normalized[10..12]);
    }
}
