package io.github.daoheyan.btyport

/** Joins actual SPP/HID completion; a deadline is never a resource completion signal. */
internal class BluetoothCleanupCompletion(private val onComplete: (Boolean) -> Unit) {
    private val lock = Any()
    private var sppResult: Boolean? = null
    private var hidResult: Boolean? = null
    private var completed = false

    fun sppFinished(clean: Boolean) = record(spp = true, clean = clean)
    fun hidFinished(clean: Boolean) = record(spp = false, clean = clean)

    private fun record(spp: Boolean, clean: Boolean) {
        val result = synchronized(lock) {
            if (completed) return
            if (spp) {
                if (sppResult != null) return
                sppResult = clean
            } else {
                if (hidResult != null) return
                hidResult = clean
            }
            val sppClean = sppResult ?: return
            val hidClean = hidResult ?: return
            completed = true
            sppClean && hidClean
        }
        onComplete(result)
    }
}
