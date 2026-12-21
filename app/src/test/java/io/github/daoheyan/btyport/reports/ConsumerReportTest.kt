package io.github.daoheyan.btyport.reports

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** [ConsumerReport] 的 2-byte little-endian 16-bit usage 排版。 */
class ConsumerReportTest {

    @Test
    fun default_isTwoZeroBytes() {
        val r = ConsumerReport()
        assertEquals(2, r.bytes.size)
        assertTrue(r.bytes.all { it == 0.toByte() })
    }

    @Test
    fun press_writesUsageLittleEndian() {
        // VOLUME_UP = 0x00E9 → [0xE9, 0x00]
        val r = ConsumerReport()
        r.press(ConsumerReport.VOLUME_UP)
        assertEquals(0xE9.toByte(), r.bytes[0])
        assertEquals(0x00.toByte(), r.bytes[1])
    }

    @Test
    fun press_writesHighByte() {
        // HOME = 0x0223 → low=0x23, high=0x02
        val r = ConsumerReport()
        r.press(ConsumerReport.HOME)
        assertEquals(0x23.toByte(), r.bytes[0])
        assertEquals(0x02.toByte(), r.bytes[1])
    }

    @Test
    fun release_zeroesEverything() {
        val r = ConsumerReport()
        r.press(ConsumerReport.HOME)
        r.release(ConsumerReport.HOME)
        assertTrue(r.bytes.all { it == 0.toByte() })
    }

    @Test
    fun release_ofOlderUsage_preservesLatestPress() {
        val r = ConsumerReport()
        r.press(ConsumerReport.VOLUME_UP)
        assertTrue(!r.release(ConsumerReport.VOLUME_DOWN))
        assertEquals(0xE9.toByte(), r.bytes[0])
    }
}
