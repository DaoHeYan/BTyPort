package io.github.daoheyan.btyport

import io.github.daoheyan.btyport.input.InputMode
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class AppLocalesTest {
    private val options = listOf(
        "", "en", "zh-TW", "zh-CN", "ja", "ko", "es", "fr", "de", "pt", "it", "ru", "vi", "th", "id"
    )

    @Test fun matchesSimplifiedAndTraditionalChineseWithScriptAndRegionVariants() {
        val zhTwIdx = options.indexOf("zh-TW")
        val zhCnIdx = options.indexOf("zh-CN")

        assertEquals(zhCnIdx, AppLocales.matchOptionIndex("zh-CN", options))
        assertEquals(zhCnIdx, AppLocales.matchOptionIndex("zh-Hans-CN", options))
        assertEquals(zhCnIdx, AppLocales.matchOptionIndex("zh-Hans-SG", options))
        assertEquals(zhCnIdx, AppLocales.matchOptionIndex("zh-Hans", options))
        assertEquals(zhCnIdx, AppLocales.matchOptionIndex("zh-MY", options))

        assertEquals(zhTwIdx, AppLocales.matchOptionIndex("zh-TW", options))
        assertEquals(zhTwIdx, AppLocales.matchOptionIndex("zh-Hant-TW", options))
        assertEquals(zhTwIdx, AppLocales.matchOptionIndex("zh-Hant-HK", options))
        assertEquals(zhTwIdx, AppLocales.matchOptionIndex("zh-HK", options))
        assertEquals(zhTwIdx, AppLocales.matchOptionIndex("zh-MO", options))
    }

    @Test fun matchesIndonesianLegacyAliasAndRegionalVariants() {
        val idIdx = options.indexOf("id")
        assertEquals(idIdx, AppLocales.matchOptionIndex("id", options))
        assertEquals(idIdx, AppLocales.matchOptionIndex("in", options))
        assertEquals(idIdx, AppLocales.matchOptionIndex("in-ID", options))
        assertEquals(options.indexOf("pt"), AppLocales.matchOptionIndex("pt-BR", options))
        assertEquals(options.indexOf("es"), AppLocales.matchOptionIndex("es-419", options))
        assertEquals(0, AppLocales.matchOptionIndex("", options))
        assertEquals(0, AppLocales.matchOptionIndex("ar-SA", options))
    }

    @Test fun defaultInputModeRespectsChineseScriptAndRegion() {
        assertEquals(InputMode.GBK, InputMode.defaultForLocale(Locale.forLanguageTag("zh-Hans")))
        assertEquals(InputMode.GBK, InputMode.defaultForLocale(Locale.forLanguageTag("zh-Hans-CN")))
        assertEquals(InputMode.GBK, InputMode.defaultForLocale(Locale.forLanguageTag("zh-MY")))
        assertEquals(InputMode.BIG5, InputMode.defaultForLocale(Locale.forLanguageTag("zh-Hant-HK")))
        assertEquals(InputMode.BIG5, InputMode.defaultForLocale(Locale.forLanguageTag("zh-TW")))
        assertEquals(InputMode.SHIFT_JIS, InputMode.defaultForLocale(Locale.forLanguageTag("ja-JP")))
        assertEquals(InputMode.EUC_KR, InputMode.defaultForLocale(Locale.forLanguageTag("ko-KR")))
    }
}
