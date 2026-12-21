package io.github.daoheyan.btyport.receiver

import android.content.SharedPreferences
import androidx.core.os.LocaleListCompat
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Test

class ReceiverLocalesTest {
    private val options = listOf(
        "", "en", "zh-TW", "zh-CN", "ja", "ko", "es", "fr", "de", "pt", "it", "ru", "vi", "th", "id"
    )

    @Test fun matchesSimplifiedAndTraditionalChineseCorrectly() {
        assertEquals(options.indexOf("zh-CN"), ReceiverLocales.matchOptionIndex("zh-Hans-CN", options))
        assertEquals(options.indexOf("zh-CN"), ReceiverLocales.matchOptionIndex("zh-Hans-SG", options))
        assertEquals(options.indexOf("zh-CN"), ReceiverLocales.matchOptionIndex("zh-MY", options))
        assertEquals(options.indexOf("zh-TW"), ReceiverLocales.matchOptionIndex("zh-Hant-HK", options))
        assertEquals(options.indexOf("zh-TW"), ReceiverLocales.matchOptionIndex("zh-TW", options))
        assertEquals(options.indexOf("id"), ReceiverLocales.matchOptionIndex("in-ID", options))
    }

    @Test fun resolvesSavedTagOnPreApi33ColdStart() {
        assertEquals(
            "zh-TW",
            ReceiverLocales.resolveLocaleTags(
                appLocales = LocaleListCompat.getEmptyLocaleList(),
                sdkInt = 31,
                savedTag = "zh-TW",
            ),
        )
        assertEquals(
            "",
            ReceiverLocales.resolveLocaleTags(
                appLocales = LocaleListCompat.getEmptyLocaleList(),
                sdkInt = 33,
                savedTag = "zh-TW",
            ),
        )
        assertEquals(
            "ja",
            ReceiverLocales.resolveLocaleTags(
                appLocales = LocaleListCompat.forLanguageTags("ja"),
                sdkInt = 31,
                savedTag = "zh-TW",
            ),
        )
    }

    @Test fun savePreferredTagBackfillsOnceAndSkipsRedundantWrites() {
        var saved: String? = null
        var pending: String? = null
        var commits = 0
        val editor = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "putString" -> { pending = args!![1] as String?; proxy }
                "apply" -> { saved = pending; commits++; null }
                else -> error("Unexpected editor call: ${method.name}")
            }
        } as SharedPreferences.Editor
        val prefs = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getString" -> saved ?: (args!![1] as String?)
                "edit" -> editor
                else -> error("Unexpected prefs call: ${method.name}")
            }
        } as SharedPreferences
        ReceiverLocales.savePreferredTag(prefs, "")
        assertEquals(0, commits)
        ReceiverLocales.savePreferredTag(prefs, "zh-TW")
        assertEquals(1, commits)
        assertEquals("zh-TW", saved)
        ReceiverLocales.savePreferredTag(prefs, "zh-TW")
        assertEquals(1, commits)
    }
}
