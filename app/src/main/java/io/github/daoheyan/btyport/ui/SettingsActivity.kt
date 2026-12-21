package io.github.daoheyan.btyport.ui

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.net.toUri
import androidx.core.os.LocaleListCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial
import io.github.daoheyan.btyport.AppLocales
import io.github.daoheyan.btyport.BluetoothService
import io.github.daoheyan.btyport.BuildConfig
import io.github.daoheyan.btyport.KeepConnectionPreferences
import io.github.daoheyan.btyport.R
import io.github.daoheyan.btyport.input.InputMode
import io.github.daoheyan.btyport.input.InputModePreferences
import org.xmlpull.v1.XmlPullParser
import java.util.Locale

/**
 * 設定頁。MainActivity 頂部齒輪 icon 進來。內容分三區：
 *  - 進階輸入模式：勾選要啟用的 HID 模式
 *  - 語言：App 顯示語言（per-app locale，立即生效）
 *  - 關於：版本、版權
 */
class SettingsActivity : AppCompatActivity() {

    // 語言選單：tag 清單以 locales_config.xml 為單一來源（同一份也宣告給 API 33+
    // 系統的 per-app 語言設定頁），runtime 解析後配上顯示標籤。新增語言只要改
    // locales_config + 補一個 lang_<tag> 標籤字串，這裡不用動、也不會兩邊漏改。
    // 空 tag = 跟隨系統。
    private var batteryOptDialog: AlertDialog? = null

    private val languageOptions: List<Pair<String, String>> by lazy {
        buildList {
            add("" to getString(R.string.settings_language_system))
            localeConfigTags().forEach { tag -> add(tag to languageLabel(tag)) }
        }
    }

    /** 解析 res/xml/locales_config.xml 的 <locale android:name> 清單（宣告順序）。 */
    private fun localeConfigTags(): List<String> {
        val parser = resources.getXml(R.xml.locales_config)
        val tags = mutableListOf<String>()
        try {
            while (parser.eventType != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.START_TAG && parser.name == "locale") {
                    parser.getAttributeValue(ANDROID_NS, "name")?.let(tags::add)
                }
                parser.next()
            }
        } finally {
            parser.close()
        }
        return tags
    }

    /**
     * tag 的顯示標籤（endonym，刻意不隨 App 語言翻譯——使用者找母語時認的是母語寫法）。
     * 優先用命名慣例 lang_<tag>（- 換 _、小寫）的精選字串（如 zh-TW 的「繁體中文」，
     * ICU 只會給「中文（台灣）」）；沒提供時退回 ICU endonym，首字母依該語言大寫。
     */
    @SuppressLint("DiscouragedApi")
    private fun languageLabel(tag: String): String {
        val resName = "lang_" + tag.lowercase(Locale.ROOT).replace('-', '_')
        val id = resources.getIdentifier(resName, "string", packageName)
        if (id != 0) return getString(id)
        val locale = Locale.forLanguageTag(tag)
        return locale.getDisplayName(locale).replaceFirstChar { it.titlecase(locale) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }

        findViewById<TextView>(R.id.textVersion).text = getString(
            R.string.settings_version_format,
            BuildConfig.VERSION_NAME,
            BuildConfig.VERSION_CODE,
        )

        setupInputModeSection()
        setupKeepConnection()
        setupLanguageSection()
        setupAboutLinks()
        if (savedInstanceState?.getBoolean(STATE_BATTERY_DIALOG_SHOWING, false) == true &&
            !isIgnoringBatteryOptimizations()) {
            promptBatteryOptimization()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_BATTERY_DIALOG_SHOWING, batteryOptDialog?.isShowing == true)
    }

    override fun onDestroy() {
        batteryOptDialog?.setOnDismissListener(null)
        batteryOptDialog?.dismiss()
        batteryOptDialog = null
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        refreshBatteryOptimizationButton()
    }

    private fun setupKeepConnection() {
        findViewById<MaterialButton>(R.id.btnBatteryOptimization).setOnClickListener {
            KeepConnectionPreferences.markBatteryOptimizationPrompted(this)
            openBatteryOptimizationRequest()
        }
        refreshBatteryOptimizationButton()

        findViewById<SwitchMaterial>(R.id.switchKeepConnection).apply {
            // Preferences are the source of truth after Activity recreation.
            isSaveEnabled = false
            isChecked = KeepConnectionPreferences.isEnabled(this@SettingsActivity)
            setOnCheckedChangeListener { _, enabled ->
                KeepConnectionPreferences.setEnabled(this@SettingsActivity, enabled)
                if (enabled && !isIgnoringBatteryOptimizations() &&
                    !KeepConnectionPreferences.hasPromptedBatteryOptimization(this@SettingsActivity)) {
                    promptBatteryOptimization()
                }
            }
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun refreshBatteryOptimizationButton() {
        val btn = findViewById<MaterialButton>(R.id.btnBatteryOptimization) ?: return
        val exempted = isIgnoringBatteryOptimizations()
        btn.isEnabled = !exempted
        btn.setText(
            if (exempted) R.string.settings_battery_opt_exempted
            else R.string.settings_battery_opt_action
        )
    }

    private fun promptBatteryOptimization() {
        if (batteryOptDialog?.isShowing == true || isFinishing || isDestroyed) return
        batteryOptDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_keep_connection)
            .setMessage(R.string.settings_battery_opt_dlg_msg)
            .setPositiveButton(R.string.action_go_settings) { _, _ ->
                KeepConnectionPreferences.markBatteryOptimizationPrompted(this)
                openBatteryOptimizationRequest()
            }
            .setNegativeButton(R.string.action_cancel) { _, _ ->
                KeepConnectionPreferences.markBatteryOptimizationPrompted(this)
            }
            .setOnCancelListener {
                KeepConnectionPreferences.markBatteryOptimizationPrompted(this)
            }
            .setOnDismissListener { batteryOptDialog = null }
            .show()
    }

    @SuppressLint("BatteryLife")
    private fun openBatteryOptimizationRequest() {
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = "package:$packageName".toUri()
            })
        } catch (e: ActivityNotFoundException) {
            Log.w("SettingsActivity", "系統沒有省電白名單設定入口", e)
        } catch (e: SecurityException) {
            Log.w("SettingsActivity", "無法開啟省電白名單設定", e)
        }
    }

    private fun setupInputModeSection() {
        val container = findViewById<LinearLayout>(R.id.inputModeContainer)
        val hint = findViewById<TextView>(R.id.textInputModeHint)
        val userConfigured = InputModePreferences.isUserConfigured(this)
        val enabled = InputModePreferences.getEnabledHids(this)
        val current = InputModePreferences.getPreferredHid(this)

        hint.text = if (userConfigured) {
            getString(R.string.settings_input_mode_hint_configured)
        } else {
            getString(R.string.settings_input_mode_hint_default, current.shortName)
        }

        val inflater = layoutInflater
        val hidModes = InputMode.values().filter { it.isHid }
        val checkboxes = mutableMapOf<InputMode, CheckBox>()

        hidModes.forEach { mode ->
            val row = inflater.inflate(R.layout.item_input_mode, container, false)
            val cb = row.findViewById<CheckBox>(R.id.checkbox).apply {
                text = mode.displayNameRes?.let { getString(it) } ?: mode.displayName
                isChecked = mode in enabled
                // 每列都用同一個 @id/checkbox，重建時 view 狀態還原會互相覆蓋並誤觸 listener
                // （換語言時把勾選洗掉）。停用狀態保存，狀態一律由上面 prefs 驅動的 isChecked 決定。
                isSaveEnabled = false
            }
            row.findViewById<TextView>(R.id.description).apply {
                // Unicode 兩模式跟 App 語言走（descriptionRes）；其餘維持各自語系的 literal。
                text = mode.descriptionRes?.let { getString(it) } ?: mode.description
            }

            // 點整列直接切換 CheckBox 狀態
            row.setOnClickListener {
                cb.isChecked = !cb.isChecked
            }

            cb.setOnCheckedChangeListener { _, _ ->
                // 允許全部取消（不再強制至少一個）。
                InputModePreferences.setEnabledHids(this, checkboxes.filterValues { it.isChecked }.keys)
            }

            container.addView(row)
            checkboxes[mode] = cb
        }
    }

    private fun setupLanguageSection() {
        val spinner = findViewById<Spinner>(R.id.spinnerLanguage)
        val labels = languageOptions.map { (_, label) -> label }
        spinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, labels
        )

        // 目前已套用的語言 → 對到 Spinner 位置。空 = 跟隨系統。
        spinner.setSelection(indexForTag(currentAppliedTag()), false)

        // 不用「跳過第一次回呼」那種旗標——當目前是「跟隨系統」(position 0) 時，
        // setSelection(0) 與預設值相同不會觸發初始回呼，會把使用者第一次點選誤吞。
        // 改成「選到的語言與目前已套用的不同才套用」，無論初始回呼有沒有來都正確。
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (position != indexForTag(currentAppliedTag())) {
                    applyLanguage(languageOptions[position].first)
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    /** 目前已套用的 per-app locale 的 BCP-47 tag；空字串 = 跟隨系統。 */
    private fun currentAppliedTag(): String =
        AppCompatDelegate.getApplicationLocales()
            .takeUnless { it.isEmpty }?.get(0)?.toLanguageTag() ?: ""

    /** 把已套用語言的 tag 對到 Spinner 位置；找不到（如系統指定但不在清單）時回「跟隨系統」。 */
    private fun indexForTag(tag: String): Int =
        AppLocales.matchOptionIndex(tag, languageOptions.map { it.first })

    private fun applyLanguage(tag: String) {
        val locales = if (tag.isEmpty()) {
            LocaleListCompat.getEmptyLocaleList()
        } else {
            LocaleListCompat.forLanguageTags(tag)
        }
        AppCompatDelegate.setApplicationLocales(locales)
        BluetoothService.refreshNotificationLocale()
    }

    private fun setupAboutLinks() {
        val btnGithub = findViewById<MaterialButton>(R.id.btnGithub)
        val btnSponsor = findViewById<MaterialButton>(R.id.btnSponsor)
        btnGithub.setOnClickListener { openExternalUrl(getString(R.string.url_github)) }
        if (BuildConfig.SHOW_SPONSOR_LINK) {
            btnSponsor.setOnClickListener { openExternalUrl(getString(R.string.url_sponsor)) }
        } else {
            btnSponsor.visibility = View.GONE
            (btnGithub.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.marginEnd = 0
                btnGithub.layoutParams = lp
            }
        }
    }

    private fun openExternalUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
        } catch (e: ActivityNotFoundException) {
            Log.w("SettingsActivity", "系統沒有瀏覽器可開啟連結: $url", e)
            Toast.makeText(this, getString(R.string.toast_no_browser, url), Toast.LENGTH_LONG).show()
        }
    }

    private companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
        const val STATE_BATTERY_DIALOG_SHOWING = "battery_dialog_showing"
    }
}
