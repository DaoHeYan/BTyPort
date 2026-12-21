using BTyPortHelper.App;

internal static class HelperLocalizationTests
{
    private static void Check(bool condition, string reason)
    {
        if (!condition) throw new Exception(reason);
    }

    internal static Task AllLocalesAndChineseVariants()
    {
        Check(HelperStrings.SupportedLanguages.Length == 14, "Expected 14 supported languages");
        foreach (var (tag, endonym) in HelperStrings.SupportedLanguages)
        {
            Check(!string.IsNullOrWhiteSpace(endonym), $"Missing endonym for {tag}");
            var text = HelperStrings.ForTag(tag);
            Check(!string.IsNullOrWhiteSpace(text.StatusListening), $"Empty StatusListening for {tag}");
            Check(string.Format(text.StatusPrefixFmt, "OK").Contains("OK"), $"Bad StatusPrefixFmt for {tag}");
            Check(string.Format(text.StatusConnectedFmt, "AA:BB").Contains("AA:BB"), $"Bad StatusConnectedFmt for {tag}");
            Check(string.Format(text.StatusWaitBtRetryFmt, 4, 2).Contains("4"), $"Bad StatusWaitBtRetryFmt for {tag}");
            Check(string.Format(text.NewDevicePromptBodyFmt, "AA:BB", 10).Contains("AA:BB"), $"Bad NewDevicePromptBodyFmt for {tag}");
        }

        Check(HelperStrings.ResolveTagString("zh-Hans-CN") == "zh-CN", "zh-Hans-CN should map to zh-CN");
        Check(HelperStrings.ResolveTagString("zh-SG") == "zh-CN", "zh-SG should map to zh-CN");
        Check(HelperStrings.ResolveTagString("zh-MY") == "zh-CN", "zh-MY should map to zh-CN");
        Check(HelperStrings.ResolveTagString("zh-Hant-HK") == "zh-TW", "zh-Hant-HK should map to zh-TW");
        Check(HelperStrings.ResolveTagString("zh-TW") == "zh-TW", "zh-TW should map to zh-TW");
        Check(HelperStrings.ResolveTagString("in-ID") == "id", "in-ID should map to id");
        Check(HelperStrings.ResolveTagString("pt-BR") == "pt", "pt-BR should map to pt");
        Check(HelperStrings.ResolveTagString("ar-SA") == "en", "Unsupported locale should fall back to en");

        Check(HelperStrings.MapInnoLanguage("chinesetraditional") == "zh-TW", "Inno chinesetraditional mapping failed");
        Check(HelperStrings.MapInnoLanguage("chinesesimplified") == "zh-CN", "Inno chinesesimplified mapping failed");
        Check(HelperStrings.MapInnoLanguage("brazilianportuguese") == "pt", "Inno brazilianportuguese mapping failed");
        return Task.CompletedTask;
    }
}
