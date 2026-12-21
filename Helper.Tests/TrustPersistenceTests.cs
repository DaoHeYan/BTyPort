using BTyPortHelper.App;

internal static class TrustPersistenceTests
{
    private static void Check(bool value, string reason) { if (!value) throw new Exception(reason); }

    internal static Task Approval()
    {
        // Use isolated AllowListStore targets rather than mutating global Paths. Never touch the real allowlist.
        var testRoot = Path.GetFullPath(".codex-temp");
        var directory = Path.Combine(testRoot, "trust-tests-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(directory);
        var failingStore = new AllowListStore(directory); // Existing directory triggers a real write failure.
        var allowedFile = Path.Combine(directory, "allowed-devices.txt");
        var savingStore = new AllowListStore(allowedFile);
        const string mac = "001122334455";
        try
        {
            DeviceTrust.RecordReject(mac);
            DeviceTrust.EnterCooldown(mac, TimeSpan.FromMinutes(5));
            Check(!DeviceTrust.RecordApproval(mac, failingStore), "Persistence failure reported saved trust");
            Check(!failingStore.Contains(mac) && failingStore.LoadList().Count == 0, "Failed write changed trusted cache");
            Check(!DeviceTrust.IsInCooldown(mac, out _), "Approval retained rejection cooldown");
            Check(DeviceTrust.RecordReject(mac) == 1, "Approval failed to clear previous rejections");
            DeviceTrust.OnAccepted(mac);
            Check(!failingStore.Add(mac), "Repeated failure was reported as saved");

            Check(DeviceTrust.RecordApproval(mac, savingStore), "Recovered file writer did not report persisted trust");
            Check(savingStore.Contains("00:11:22:33:44:55"), "Saved trust was missing from cache");
            var saved = File.ReadAllText(allowedFile);
            Check(saved == mac + Environment.NewLine, "Saved trust did not reach disk");
            Check(savingStore.Add(mac) && File.ReadAllText(allowedFile) == saved, "Duplicate trust was rewritten");
            try { savingStore.Add("invalid"); throw new Exception("Invalid address was accepted"); }
            catch (ArgumentException) { }
        }
        finally
        {
            // Validate the exact absolute target before recursive removal of our unique fixture.
            if (!Path.GetFullPath(directory).StartsWith(testRoot + Path.DirectorySeparatorChar, StringComparison.OrdinalIgnoreCase))
                throw new Exception("Fixture escaped test root");
            Directory.Delete(directory, recursive: true);
        }
        return Task.CompletedTask;
    }

    internal static Task AllowListExternalEditsAndSanitization()
    {
        var testRoot = Path.GetFullPath(".codex-temp");
        var directory = Path.Combine(testRoot, "allowlist-tests-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(directory);
        var allowedFile = Path.Combine(directory, "allowed-devices.txt");
        try
        {
            const string macA = "AABBCCDDEEFF";
            const string macB = "112233445566";
            // Missing trailing newline must not glue the next added MAC onto the same line.
            File.WriteAllText(allowedFile, macA);
            var store = new AllowListStore(allowedFile);
            Check(store.Contains(macA), "Initial load missed first MAC");
            Check(store.Add(macB), "Add failed after file without trailing newline");
            Check(store.Contains(macA) && store.Contains(macB), "Add glued MACs when trailing newline was missing");
            Check(store.LoadList().SequenceEqual([macB, macA]), "Unexpected list after add");

            // External edit removing macA and introducing invalid/comment lines must reload automatically.
            File.WriteAllLines(allowedFile, ["# trusted devices", "not-a-valid-mac", "", macB]);
            Check(!store.Contains(macA), "External removal was ignored due to stale AllowList cache");
            Check(!store.Contains("invalid"), "Corrupted line polluted AllowList cache with empty string");
            Check(store.Contains(macB), "Valid MAC was lost on reload");
            Check(store.LoadList().SequenceEqual([macB]), "Unexpected list after external edit");

            store.Remove(macB);
            Check(!store.Contains(macB) && store.LoadList().Count == 0, "Remove failed");
            var diskLines = File.ReadAllLines(allowedFile);
            Check(diskLines.Contains("# trusted devices"), "Remove dropped comment line");

            // Add() invalidates cache so external edits afterwards are never masked (BUG-47).
            Check(store.Add(macA), "Re-add macA failed");
            var beforeInvalidRemove = File.ReadAllText(allowedFile);
            store.Remove("invalid");
            Check(File.ReadAllText(allowedFile) == beforeInvalidRemove && store.Contains(macA),
                "Invalid Remove altered allowlist");

            // Load failure sentinel must not collide with !Exists so deleting the file revokes cached MACs (BUG-47).
            var transientFile = Path.Combine(directory, "transient-lock.txt");
            var transientStore = new AllowListStore(transientFile);
            File.WriteAllText(transientFile, macA + Environment.NewLine);
            Check(transientStore.Contains(macA), "Expected initial load of macA");
            using (var lockStream = new FileStream(transientFile, FileMode.Open, FileAccess.ReadWrite, FileShare.None))
            {
                lockStream.Seek(0, SeekOrigin.End);
                lockStream.WriteByte((byte)'\n'); // Ensure stamp changes so reload is attempted while locked.
                lockStream.Flush();
                Check(transientStore.Contains(macA), "Transient load failure should keep prior cache");
            }
            File.Delete(transientFile);
            Check(!transientStore.Contains(macA), "Deleting file after load failure did not invalidate cache");

            // Remove when file is missing clears cache (BUG-47).
            File.WriteAllText(transientFile, macA + Environment.NewLine);
            Check(transientStore.Contains(macA), "Expected reload of macA");
            File.Delete(transientFile);
            transientStore.Remove(macA);
            Check(!transientStore.Contains(macA), "Remove when missing failed to clear cache");
        }
        finally
        {
            if (!Path.GetFullPath(directory).StartsWith(testRoot + Path.DirectorySeparatorChar, StringComparison.OrdinalIgnoreCase))
                throw new Exception("Fixture escaped test root");
            Directory.Delete(directory, recursive: true);
        }
        return Task.CompletedTask;
    }
}
