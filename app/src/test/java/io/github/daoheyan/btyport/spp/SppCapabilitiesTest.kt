package io.github.daoheyan.btyport.spp

import io.github.daoheyan.btyport.protocol.SppCapabilities
import org.junit.Assert.*
import org.junit.Test

class SppCapabilitiesTest {
    @Test fun baselineRequiresTextAndStagedText() {
        assertFalse(SppCapabilities(0x01).meetsBaseline)
        assertFalse(SppCapabilities(0x20).meetsBaseline)
        assertFalse(SppCapabilities(0x0f).meetsBaseline)
        assertTrue(SppCapabilities(0x21).meetsBaseline)
        assertTrue(SppCapabilities(0x5ef).meetsBaseline)
    }
    @Test fun hostBitsAreReadIndependently() {
        val legacy = SppCapabilities(0x21)
        assertFalse(legacy.heartbeatDuringText || legacy.definiteTextRejection || legacy.mediaControl || legacy.editKeys || legacy.fineScroll)
        assertTrue(SppCapabilities(0x40).heartbeatDuringText)
        assertTrue(SppCapabilities(0x80).definiteTextRejection)
        assertTrue(SppCapabilities(0x100).mediaControl)
        assertTrue(SppCapabilities(0x800).editKeys)
        assertTrue(SppCapabilities(0x1000).fineScroll)
        assertFalse("Retired bit 9 carries no meaning", SppCapabilities(0x200).mediaControl)
        assertFalse("Retired bit 10 carries no meaning", SppCapabilities(0x400).editKeys)
    }
    private fun packet(state: Byte, wheel: Byte = 0) = TouchPacket().apply {
        contacts.add(TouchPacket.Contact(0, state, 0, 0, wheel))
    }.toByteArray()
    @Test fun partialPeersRejectUnsupportedGestureKinds() {
        val touchOnly = SppCapabilities(2)
        assertTrue(touchOnly.supportsTouch(packet(4)))
        assertTrue(touchOnly.supportsTouch(packet(5)))
        assertFalse(touchOnly.supportsTouch(packet(4, 1)))
        assertFalse(touchOnly.supportsTouch(packet(6)))
        assertFalse(touchOnly.supportsTouch(packet(7)))
        assertFalse(touchOnly.supportsTouch(packet(8)))
        assertTrue(SppCapabilities(6).supportsTouch(packet(6)))
        assertFalse("state 7 requires fineScroll bit 12, not scroll bit 2", SppCapabilities(6).supportsTouch(packet(7)))
        assertFalse("Helper 1.0.7 (0x09EF) must not advertise fineScroll", SppCapabilities(0x09EF).supportsTouch(packet(7)))
        assertTrue(SppCapabilities(0x1002).supportsTouch(packet(7)))
        assertTrue(SppCapabilities(0x19EF).supportsTouch(packet(7)))
        assertTrue(SppCapabilities(10).supportsTouch(packet(10)))
        assertFalse(SppCapabilities(0).supportsTouch(packet(5)))
    }
    @Test fun malformedPacketsCannotBypassCapabilityChecks() {
        val all = SppCapabilities(0x2f)
        assertFalse(all.supportsTouch(byteArrayOf(1)))
        assertFalse(all.supportsTouch(packet(5).dropLast(1).toByteArray()))
        assertFalse(all.supportsTouch(packet(99)))
    }
}
