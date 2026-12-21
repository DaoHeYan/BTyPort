package io.github.daoheyan.btyport.input

import io.github.daoheyan.btyport.protocol.SppCapabilities

/** Capabilities choose a transport, never an inferred host OS. */
data class InputRoutes(
    val pointer: Pointer,
    val media: Media,
    val hidPtpDescriptor: Boolean,
    val scroll: Pointer = pointer,
    val pinch: Pointer = if (pointer == Pointer.SPP_MOUSE) Pointer.SPP_MOUSE else Pointer.UNAVAILABLE,
) {
    enum class Pointer { UNAVAILABLE, HID_MOUSE, SPP_MOUSE, HID_PTP }
    enum class Media { UNAVAILABLE, HID_CONSUMER, HID_KEYBOARD, SPP_CONTROL }
    val relativePointerAvailable get() = pointer == Pointer.HID_MOUSE || pointer == Pointer.SPP_MOUSE

    companion object {
        val UNAVAILABLE = InputRoutes(
            Pointer.UNAVAILABLE,
            Media.UNAVAILABLE,
            false,
            scroll = Pointer.UNAVAILABLE,
            pinch = Pointer.UNAVAILABLE,
        )
        fun resolve(
            connected: Boolean,
            ptpDescriptor: Boolean,
            spp: SppCapabilities?,
            preferHidPointer: Boolean = false,
        ): InputRoutes {
            if (!connected) return UNAVAILABLE
            val canUseSppTouch = spp?.touchInject == true
            val sppFallbackToHid = preferHidPointer && !ptpDescriptor
            val pointer = when {
                !ptpDescriptor -> Pointer.HID_MOUSE
                canUseSppTouch -> Pointer.SPP_MOUSE
                else -> Pointer.HID_PTP
            }
            val scroll = when {
                !ptpDescriptor -> if (!sppFallbackToHid && canUseSppTouch && spp?.scroll == true) {
                    Pointer.SPP_MOUSE
                } else {
                    Pointer.HID_MOUSE
                }
                canUseSppTouch -> if (spp?.scroll == true) Pointer.SPP_MOUSE else Pointer.UNAVAILABLE
                else -> Pointer.HID_PTP
            }
            val pinch = if (!sppFallbackToHid && canUseSppTouch && spp?.pinchZoom == true) {
                Pointer.SPP_MOUSE
            } else {
                Pointer.UNAVAILABLE
            }
            val media = when {
                spp?.mediaControl == true -> Media.SPP_CONTROL
                ptpDescriptor -> Media.HID_KEYBOARD
                else -> Media.HID_CONSUMER
            }
            return InputRoutes(pointer, media, ptpDescriptor, scroll = scroll, pinch = pinch)
        }
    }
}
