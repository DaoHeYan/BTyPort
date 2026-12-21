package io.github.daoheyan.btyport

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

internal object KeepConnectionPreferences {
    private const val PREFS_NAME = "connection_retention"
    private const val KEY_KEEP_CONNECTION = "keep_connection_enabled"
    private const val KEY_BATTERY_OPT_PROMPTED = "battery_opt_prompted"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_KEEP_CONNECTION, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit { putBoolean(KEY_KEEP_CONNECTION, enabled) }
    }

    fun hasPromptedBatteryOptimization(context: Context): Boolean =
        prefs(context).getBoolean(KEY_BATTERY_OPT_PROMPTED, false)

    fun markBatteryOptimizationPrompted(context: Context) {
        prefs(context).edit { putBoolean(KEY_BATTERY_OPT_PROMPTED, true) }
    }

    fun registerListener(context: Context, onChanged: () -> Unit): AutoCloseable {
        val preferences = prefs(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == KEY_KEEP_CONNECTION) onChanged()
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        return AutoCloseable { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
}
