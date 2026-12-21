package io.github.daoheyan.btyport.input

import android.content.Context

/** Release build: compile-time no-op so typed text is never logged or persisted. */
internal object ImeDebugRecorder {
    fun init(context: Context) = Unit
    fun log(message: String) = Unit
    fun quote(text: CharSequence?): String = ""
}
