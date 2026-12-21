package io.github.daoheyan.btyport.receiver.bluetooth

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/** Persists whether automatic listening should recover; incoming text is never stored. */
@SuppressLint("ApplySharedPref")
class ReceiverListeningStore internal constructor(private val preferences: SharedPreferences) {
    constructor(context: Context) : this(
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE),
    )

    /** An absent key is first-time setup; a persisted false is an explicit Stop. */
    val automaticStartAllowed: Boolean
        get() = !preferences.contains(KEY_REQUESTED) || requested

    var requested: Boolean
        get() = preferences.getBoolean(KEY_REQUESTED, false)
        set(value) {
            // Updates are rare. Synchronous persistence prevents process death
            // immediately after the notification Stop action from reviving the listener.
            preferences.edit(commit = true) { putBoolean(KEY_REQUESTED, value) }
        }

    private companion object {
        const val PREFERENCES = "receiver_runtime"
        const val KEY_REQUESTED = "listening_requested"
    }
}
