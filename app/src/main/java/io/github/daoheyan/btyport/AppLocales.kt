package io.github.daoheyan.btyport

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import androidx.appcompat.app.AppCompatDelegate
import java.util.Locale

/**
 * 依「目前已套用的 per-app locale」取字串，跟 Activity 生命週期與 Service context 脫鉤。
 *
 * 為什麼需要：AppCompatDelegate 的 per-app 語言在 **API < 33 只套用到 AppCompatActivity
 * 的 context**——Service / applicationContext 的 resources 仍是系統語系，直接 getString
 * 會讓通知與錯誤訊息跟 App 內選的語言不一致（同一個 dialog 標題一種語言、內文另一種）。
 * 另外切語言觸發 Activity 重建的瞬間，用「正在銷毀的舊 Activity」的 resources 也會慢一個
 * 語言。統一從這裡取就永遠是使用者剛選的語言；空 locale（跟隨系統）則原樣用系統語系。
 *
 * 適用點：BluetoothService 通知、BluetoothController / HidProfileBinder /
 * HidReconnectManager 的 fireProblem 訊息、InputModeController 的 SPP toast。
 */
object AppLocales {

    /** 把 [base] 包成「已套用 app locale」的 context；未設定 per-app 語言時原樣返回。 */
    fun localizedContext(base: Context): Context {
        val locales = AppCompatDelegate.getApplicationLocales()
        if (locales.isEmpty) return base
        val config = Configuration(base.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags(locales.toLanguageTags()))
        }
        return base.createConfigurationContext(config)
    }

    /** 目前實際生效的 App Locale（優先取 per-app locale，未設定則取系統設定）。 */
    fun currentLocale(base: Context): Locale {
        val appLocales = AppCompatDelegate.getApplicationLocales()
        if (!appLocales.isEmpty) {
            appLocales[0]?.let { return it }
        }
        val configLocales = base.resources.configuration.locales
        if (!configLocales.isEmpty) {
            return configLocales[0]
        }
        return Locale.getDefault()
    }

    fun getString(base: Context, resId: Int): String =
        localizedContext(base).getString(resId)

    fun getString(base: Context, resId: Int, vararg formatArgs: Any?): String =
        localizedContext(base).getString(resId, *formatArgs)

    /**
     * 將已套用的 BCP-47 [appliedTag] 對映至選單支援的 `optionTags`（index 0 為 "" 代表跟隨系統）。
     *
     * 特別處理：
     * - Android 13+ 系統語言設定常帶入 script 子標籤（如 `zh-Hans-CN`、`zh-Hans-SG`、`zh-Hant-HK`），
     *   若只比對主語言碼 `zh` 會把簡體中文誤對映到排在前面的 `zh-TW`。
     * - Java 舊語言碼別名（`in` ↔ `id`、`iw` ↔ `he`、`ji` ↔ `yi`）。
     */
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
        "in" -> "id"  // 印尼語：Java/Android 內部用舊碼 in，BCP-47 用 id
        "iw" -> "he"
        "ji" -> "yi"
        else -> lang
    }
}
