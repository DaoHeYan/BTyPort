package io.github.daoheyan.btyport.receiver

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import java.util.Locale

/**
 * Resolves strings against the active per-app locale independently of Activity/Service lifecycle.
 *
 * On API < 33, AppCompatDelegate's per-app locale only wraps AppCompatActivity contexts;
 * Service, InputMethodService, and applicationContext keep the system locale unless wrapped.
 */
object ReceiverLocales {
    private const val PREFS_NAME = "btyport_receiver_locale"
    private const val KEY_LANGUAGE_TAG = "language_tag"

    fun savePreferredTag(context: Context, tag: String) {
        savePreferredTag(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), tag)
    }

    internal fun savePreferredTag(prefs: SharedPreferences, tag: String) {
        if (prefs.getString(KEY_LANGUAGE_TAG, null).orEmpty() == tag) return
        prefs.edit()
            .putString(KEY_LANGUAGE_TAG, tag)
            .apply()
    }

    private fun loadPreferredTag(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LANGUAGE_TAG, null)
            .orEmpty()

    internal fun resolveLocaleTags(
        appLocales: LocaleListCompat,
        sdkInt: Int,
        savedTag: String,
    ): String = when {
        !appLocales.isEmpty -> appLocales.toLanguageTags()
        sdkInt < Build.VERSION_CODES.TIRAMISU -> savedTag
        else -> ""
    }

    fun localizedContext(base: Context): Context {
        val tags = resolveLocaleTags(
            appLocales = AppCompatDelegate.getApplicationLocales(),
            sdkInt = Build.VERSION.SDK_INT,
            savedTag = loadPreferredTag(base),
        )
        if (tags.isEmpty()) return base
        val config = Configuration(base.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags(tags))
        }
        return base.createConfigurationContext(config)
    }

    fun getString(base: Context, resId: Int): String =
        localizedContext(base).getString(resId)

    fun getString(base: Context, resId: Int, vararg formatArgs: Any?): String =
        localizedContext(base).getString(resId, *formatArgs)

    fun matchOptionIndex(appliedTag: String, optionTags: List<String>): Int {
        if (appliedTag.isEmpty()) return 0
        val exact = optionTags.indexOfFirst { it.equals(appliedTag, ignoreCase = true) }
        if (exact >= 0) return exact

        val locale = Locale.forLanguageTag(appliedTag.replace('_', '-'))
        val lang = normalizeLang(locale.language.lowercase(Locale.ROOT))
        if (lang.isEmpty()) return 0

        if (lang == "zh") {
            val script = locale.script
            val country = locale.country.uppercase(Locale.ROOT)
            val isSimplified = script.equals("Hans", ignoreCase = true) ||
                (!script.equals("Hant", ignoreCase = true) && country in setOf("CN", "SG", "MY"))
            val targetTag = if (isSimplified) "zh-CN" else "zh-TW"
            val zhMatch = optionTags.indexOfFirst { it.equals(targetTag, ignoreCase = true) }
            if (zhMatch >= 0) return zhMatch
        }

        val byLang = optionTags.indexOfFirst { t ->
            t.isNotEmpty() && normalizeLang(t.substringBefore('-').lowercase(Locale.ROOT)) == lang
        }
        return if (byLang >= 0) byLang else 0
    }

    fun normalizeLang(lang: String): String = when (lang) {
        "in" -> "id"
        "iw" -> "he"
        "ji" -> "yi"
        else -> lang
    }
}
