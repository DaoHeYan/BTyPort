package io.github.daoheyan.btyport.receiver.bluetooth

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import java.util.Locale

/** Separate from OS pairing: upgrades and new installations default to deny. */
class ReceiverAllowList internal constructor(private val preferences: SharedPreferences) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(
            "receiver_input_allowlist", Context.MODE_PRIVATE,
        ),
    )

    fun addresses(): Set<String> =
        preferences.getStringSet("addresses", emptySet()).orEmpty().toSet()

    fun contains(address: String): Boolean = addresses().contains(address.uppercase(Locale.ROOT))

    fun replace(addresses: Set<String>) {
        preferences.edit(commit = true) {
            putStringSet("addresses", addresses.map { it.uppercase(Locale.ROOT) }.toSet())
        }
    }
}
