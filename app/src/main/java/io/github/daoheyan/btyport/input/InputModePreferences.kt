package io.github.daoheyan.btyport.input

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import io.github.daoheyan.btyport.AppLocales

/**
 * HID 輸入模式偏好的單一真相，含：
 *
 *  - **enabled set**：使用者在設定頁勾選「常用」的 HID 模式。主畫面點 Switch 文字
 *    區會在 enabled 之間循環，沒勾的不出現。允許全空：此時保留目前偏好照常可用，
 *    只是文字區無從循環。
 *  - **preferredHid**：主畫面循環當下停在的那個。即主 HID fallback 模式。
 *  - 三層解析（per-device override 由 [Phase 8.4] 補上）：
 *    `per-device override > preferredHid（含 enabled set 約束） > locale 自動預設`
 *
 * 變更時用 [registerListener] 訂閱。SettingsActivity 寫入後，InputModeController 自動同步。
 */
object InputModePreferences {
    private const val PREFS_NAME = "input_mode"
    private const val KEY_PREFERRED_HID = "preferred_hid"
    private const val KEY_ENABLED_HIDS = "enabled_hids"
    private const val KEY_USER_SET = "user_has_set"

    const val PREF_KEY_PREFERRED_HID: String = KEY_PREFERRED_HID
    const val PREF_KEY_ENABLED_HIDS: String = KEY_ENABLED_HIDS

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getEnabledHids(ctx: Context): Set<InputMode> {
        val raw = prefs(ctx).getStringSet(KEY_ENABLED_HIDS, null)
        if (raw == null) {
            // 首次啟動：只啟用 locale 預設那個，其他都隱藏，避免主 UI 一上來就多選項干擾
            val seeded = setOf(InputMode.defaultForLocale(AppLocales.currentLocale(ctx)))
            seedEnabledHids(ctx, seeded)
            return seeded
        }
        // 容錯：舊資料 / enum 改名造成的孤兒項忽略，並過濾掉非 HID（SPP 不該在 enabled set）。
        // 允許空集合——使用者可在設定頁全部取消（不再強制至少一個）。消費端自行 guard 空。
        return raw.mapNotNull { name ->
            runCatching { InputMode.valueOf(name) }.getOrNull()?.takeIf { it.isHid }
        }.toSet()
    }

    /** 設定頁勾選變化時呼叫。允許空 set（使用者全部取消）。 */
    fun setEnabledHids(ctx: Context, modes: Set<InputMode>) {
        val sanitized = modes.filter { it.isHid }.toSet()
        prefs(ctx).edit {
            putStringSet(KEY_ENABLED_HIDS, sanitized.map { it.name }.toSet())
            putBoolean(KEY_USER_SET, true)
        }
        // preferred 不在新的 enabled set 且 set 非空 → 改選 enabled 第一個。
        // set 空時保留目前 preferred：主畫面仍可用該模式，只是 Switch 文字區無從循環。
        val current = getPreferredHid(ctx)
        if (sanitized.isNotEmpty() && current !in sanitized) setPreferredHid(ctx, sanitized.first())
    }

    private fun seedEnabledHids(ctx: Context, modes: Set<InputMode>) {
        prefs(ctx).edit {
            putStringSet(KEY_ENABLED_HIDS, modes.map { it.name }.toSet())
        }
    }

    fun getPreferredHid(ctx: Context): InputMode {
        val p = prefs(ctx)
        val stored = p.getString(KEY_PREFERRED_HID, null)
        if (stored != null) {
            return runCatching { InputMode.valueOf(stored) }
                .getOrNull()
                ?.takeIf { it.isHid }
                ?: InputMode.defaultForLocale(AppLocales.currentLocale(ctx))
        }
        val seeded = InputMode.defaultForLocale(AppLocales.currentLocale(ctx))
        p.edit { putString(KEY_PREFERRED_HID, seeded.name) }
        return seeded
    }

    fun setPreferredHid(ctx: Context, mode: InputMode) {
        require(mode.isHid) { "preferred HID must be a HID mode, got $mode" }
        prefs(ctx).edit { putString(KEY_PREFERRED_HID, mode.name) }
    }

    /** 主畫面點 Switch 文字區呼叫：在 enabled set 裡跳到下一個並寫回偏好。 */
    fun cycleToNextEnabled(ctx: Context): InputMode {
        val enabled = getEnabledHids(ctx).toList().sortedBy { it.ordinal }
        if (enabled.isEmpty()) return getPreferredHid(ctx) // 無啟用模式：保留目前偏好不動
        if (enabled.size == 1) return enabled.first().also { setPreferredHid(ctx, it) }
        val current = getPreferredHid(ctx)
        val idx = enabled.indexOf(current)
        val next = enabled[(idx + 1) % enabled.size]
        setPreferredHid(ctx, next)
        return next
    }

    fun isUserConfigured(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_USER_SET, false)

    fun registerListener(
        ctx: Context,
        listener: SharedPreferences.OnSharedPreferenceChangeListener,
    ) {
        prefs(ctx).registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterListener(
        ctx: Context,
        listener: SharedPreferences.OnSharedPreferenceChangeListener,
    ) {
        prefs(ctx).unregisterOnSharedPreferenceChangeListener(listener)
    }
}
