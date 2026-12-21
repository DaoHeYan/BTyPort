package io.github.daoheyan.btyport.reports

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [MouseReport] 的 4-byte 排版（byte0=buttons, 1=dx, 2=dy, 3=wheel）。 */
class MouseReportTest {

    @Test
    fun default_isFourZeroBytes() {
        val r = MouseReport()
        assertEquals(4, r.bytes.size)
        assertTrue(r.bytes.all { it == 0.toByte() })
    }

    @Test
    fun buttons_mapToByte0Bits() {
        assertEquals(0x01.toByte(), MouseReport().apply { leftButton = true }.bytes[0])
        assertEquals(0x02.toByte(), MouseReport().apply { rightButton = true }.bytes[0])

        val both = MouseReport().apply { leftButton = true; rightButton = true }
        assertEquals(0x03.toByte(), both.bytes[0])
        assertTrue(both.leftButton)
        assertTrue(both.rightButton)
    }

    @Test
    fun clearingOneButton_keepsOther() {
        val r = MouseReport().apply { leftButton = true; rightButton = true }
        r.leftButton = false
        assertEquals(0x02.toByte(), r.bytes[0])
        assertFalse(r.leftButton)
        assertTrue(r.rightButton)
    }

    @Test
    fun movementAndWheel_mapToBytes() {
        val r = MouseReport()
        r.dx = 12
        r.dy = (-5).toByte()
        r.wheel = 1
        assertEquals(12.toByte(), r.bytes[1])
        assertEquals((-5).toByte(), r.bytes[2])
        assertEquals(1.toByte(), r.bytes[3])
    }

    @Test
    fun reset_clearsAll() {
        val r = MouseReport().apply { leftButton = true; dx = 9; wheel = 2 }
        r.reset()
        assertTrue(r.bytes.all { it == 0.toByte() })
    }
}
