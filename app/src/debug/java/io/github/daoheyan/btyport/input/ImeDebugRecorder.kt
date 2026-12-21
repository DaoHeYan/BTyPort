package io.github.daoheyan.btyport.input

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Debug-only IME trace recorder. Compiled only into the `debug` source set; `release` uses a
 * no-op stub so typed text is never logged or written to disk in production APKs.
 */
internal object ImeDebugRecorder {
    private const val TAG = "BTyPortImeTrace"
    private const val FILE_NAME = "ime_debug.log"
    private const val MAX_BYTES = 256L * 1024L

    private val lock = Any()
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    @Volatile
    private var logFile: File? = null

    fun init(context: Context) {
        logFile = File(context.applicationContext.cacheDir, FILE_NAME)
        log("recorder_init file=${logFile?.absolutePath}")
    }

    fun log(message: String) {
        try {
            Log.d(TAG, message)
        } catch (_: Throwable) {
            // Unit tests without Android Log framework
        }
        val file = logFile ?: return
        synchronized(lock) {
            try {
                if (file.exists() && file.length() > MAX_BYTES) {
                    val backup = File(file.parentFile, "$FILE_NAME.1")
                    if (backup.exists()) backup.delete()
                    file.renameTo(backup)
                }
                val ts = timeFormat.format(Date())
                file.appendText("$ts $message\n", Charsets.UTF_8)
            } catch (_: Throwable) {
                // Best-effort debug trace only
            }
        }
    }

    fun quote(text: CharSequence?, maxLen: Int = 80): String {
        if (text == null) return "null"
        val s = text.toString()
        val clipped = if (s.length > maxLen) s.take(maxLen) + "...(${s.length})" else s
        return buildString(clipped.length + 2) {
            append('"')
            for (ch in clipped) {
                when (ch) {
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    else -> append(ch)
                }
            }
            append('"')
        }
    }
}
