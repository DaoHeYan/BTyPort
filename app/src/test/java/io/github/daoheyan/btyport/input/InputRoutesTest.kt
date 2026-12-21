package io.github.daoheyan.btyport.input

import io.github.daoheyan.btyport.protocol.SppCapabilities
import org.junit.Assert.*
import org.junit.Test

class InputRoutesTest {
    @Test fun disconnectedNeverUsesEvenAnAdvertisedMouseOrMediaReceiver() {
        for (ptp in listOf(false, true))
            assertEquals(InputRoutes.UNAVAILABLE, InputRoutes.resolve(false, ptp, SppCapabilities(0x3ef)))
    }

    @Test fun linuxPtpAndPlainHidKeepTheirOwnPointerAndMediaPaths() {
        for (caps in listOf(null, SppCapabilities(0x21))) {
            val ptp = InputRoutes.resolve(true, true, caps)
            assertEquals(InputRoutes.Pointer.HID_PTP, ptp.pointer)
            assertEquals(InputRoutes.Media.HID_KEYBOARD, ptp.media)
            assertFalse(ptp.relativePointerAvailable)
            val combo = InputRoutes.resolve(true, false, caps)
            assertEquals(InputRoutes.Pointer.HID_MOUSE, combo.pointer)
            assertEquals(InputRoutes.Media.HID_CONSUMER, combo.media)
            assertTrue(combo.relativePointerAvailable)
        }
    }

    @Test fun windowsUsesHybridRoutesWithoutPtpAndFullSppWithPtp() {
        for (bitmap in listOf(0x12f, 0x1ef, 0x5ef, 0x19ef)) {
            val nonPtp = InputRoutes.resolve(true, false, SppCapabilities(bitmap.toShort()))
            assertEquals(InputRoutes.Pointer.HID_MOUSE, nonPtp.pointer)
            assertEquals(InputRoutes.Pointer.SPP_MOUSE, nonPtp.scroll)
            assertEquals(InputRoutes.Pointer.SPP_MOUSE, nonPtp.pinch)
            assertEquals(InputRoutes.Media.SPP_CONTROL, nonPtp.media)
            assertFalse(nonPtp.hidPtpDescriptor)
            assertTrue(nonPtp.relativePointerAvailable)

            val ptp = InputRoutes.resolve(true, true, SppCapabilities(bitmap.toShort()))
            assertEquals(InputRoutes.Pointer.SPP_MOUSE, ptp.pointer)
            assertEquals(InputRoutes.Pointer.SPP_MOUSE, ptp.scroll)
            assertEquals(InputRoutes.Pointer.SPP_MOUSE, ptp.pinch)
            assertEquals(InputRoutes.Media.SPP_CONTROL, ptp.media)
            assertTrue(ptp.hidPtpDescriptor)
        }

        val noPinch = InputRoutes.resolve(true, false, SppCapabilities(0x19e7))
        assertEquals(InputRoutes.Pointer.HID_MOUSE, noPinch.pointer)
        assertEquals(InputRoutes.Pointer.SPP_MOUSE, noPinch.scroll)
        assertEquals(InputRoutes.Pointer.UNAVAILABLE, noPinch.pinch)
    }

    @Test fun explicitTouchOnlyAndMediaOnlyPeersDoNotBorrowEachOthersCapability() {
        val touchOnly = InputRoutes.resolve(true, true, SppCapabilities(0x202))
        assertEquals(InputRoutes.Pointer.SPP_MOUSE, touchOnly.pointer)
        assertEquals(InputRoutes.Pointer.UNAVAILABLE, touchOnly.scroll)
        assertEquals(InputRoutes.Pointer.UNAVAILABLE, touchOnly.pinch)
        assertEquals(InputRoutes.Media.HID_KEYBOARD, touchOnly.media)
        val nonPtpTouchOnly = InputRoutes.resolve(true, false, SppCapabilities(0x202))
        assertEquals(InputRoutes.Pointer.HID_MOUSE, nonPtpTouchOnly.pointer)
        assertEquals(InputRoutes.Pointer.HID_MOUSE, nonPtpTouchOnly.scroll)
        assertEquals(InputRoutes.Pointer.UNAVAILABLE, nonPtpTouchOnly.pinch)
        val mediaOnly = InputRoutes.resolve(true, true, SppCapabilities(0x300))
        assertEquals(InputRoutes.Pointer.HID_PTP, mediaOnly.pointer)
        assertEquals(InputRoutes.Pointer.HID_PTP, mediaOnly.scroll)
        assertEquals(InputRoutes.Pointer.UNAVAILABLE, mediaOnly.pinch)
        assertEquals(InputRoutes.Media.SPP_CONTROL, mediaOnly.media)
        val neither = InputRoutes.resolve(true, false, SppCapabilities(0x200))
        assertEquals(InputRoutes.Pointer.HID_MOUSE, neither.pointer)
        assertEquals(InputRoutes.Pointer.HID_MOUSE, neither.scroll)
        assertEquals(InputRoutes.Pointer.UNAVAILABLE, neither.pinch)
        assertEquals(InputRoutes.Media.HID_CONSUMER, neither.media)
    }

    @Test fun preferHidPointerOverridesSppScrollAndPinchOnlyWithoutPtpDescriptor() {
        val windowsMouse = SppCapabilities(0x1ef)
        val fallback = InputRoutes.resolve(true, false, windowsMouse, preferHidPointer = true)
        assertEquals(InputRoutes.Pointer.HID_MOUSE, fallback.pointer)
        assertEquals(InputRoutes.Pointer.HID_MOUSE, fallback.scroll)
        assertEquals(InputRoutes.Pointer.UNAVAILABLE, fallback.pinch)
        assertEquals(InputRoutes.Media.SPP_CONTROL, fallback.media)

        val ptp = InputRoutes.resolve(true, true, windowsMouse, preferHidPointer = true)
        assertEquals(InputRoutes.Pointer.SPP_MOUSE, ptp.pointer)
        assertEquals(InputRoutes.Pointer.SPP_MOUSE, ptp.scroll)
        assertEquals(InputRoutes.Pointer.SPP_MOUSE, ptp.pinch)
    }
}
