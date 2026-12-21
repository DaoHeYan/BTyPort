package io.github.daoheyan.btyport.connection

import io.github.daoheyan.btyport.spp.SppDeliveryResult
import io.github.daoheyan.btyport.state.SppSessionId

/** The HID link an input was accepted for; a later link or generation is another host. */
data class HidDestination(val address: String, val generation: Long)

/** The SPP capability an input needs; it selects which session may carry it. */
enum class SppNeed { TEXT, TOUCH, MEDIA, EDIT_KEYS }

/**
 * One accepted input destination. Three independent guards are re-checked on every send, so queued
 * work never reaches a replacement:
 *  - binding lifetime: [bindingGeneration] of [BtServiceBinding] (a rebind to the same process-wide
 *    [ConnectionCommands] still retires this destination);
 *  - HID link: [hid] (address and HidLinkSession generation);
 *  - SPP session: [spp], when the input needs a capability of that session.
 * Equality compares all of them, which lets callers detect that a destination changed.
 */
data class InputDestination internal constructor(
    private val binding: BtServiceBinding,
    private val commands: ConnectionCommands,
    private val bindingGeneration: Long,
    val hid: HidDestination,
    internal val spp: SppSessionId?,
) {
    private val bound: Boolean get() = binding.isSameBinding(commands, bindingGeneration)

    fun isCurrent(): Boolean = bound && commands.isCurrent(hid)

    /** The result confirms local platform acceptance, not host input delivery. */
    fun sendHidReport(reportId: Int, data: ByteArray): Boolean =
        isCurrent() && commands.sendHidReportTo(hid, reportId, data)

    suspend fun sendText(text: String): SppDeliveryResult =
        if (bound && spp != null) commands.sppSendText(text, hid, spp) else SppDeliveryResult.FAILED

    suspend fun sendKeyAction(action: Byte, count: Int): SppDeliveryResult =
        if (bound && spp != null) commands.sppSendKeyAction(hid, spp, action, count)
        else SppDeliveryResult.FAILED

    fun sendMedia(key: String): Boolean = bound && spp != null && commands.sendMediaTo(hid, spp, key)

    companion object {
        /** Captures the binding's current destination; [need] also requires a matching SPP session. */
        fun capture(binding: BtServiceBinding, need: SppNeed? = null): InputDestination? {
            val endpoint = binding.captureEndpoint() ?: return null
            val (hid, spp) = endpoint.commands.captureDestination(need) ?: return null
            return InputDestination(binding, endpoint.commands, endpoint.generation, hid, spp)
        }
    }
}
