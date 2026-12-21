package io.github.daoheyan.btyport.reports

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [KeyboardReport] 的 byte 排版（8-byte boot keyboard report）與多鍵緩衝行為。 */
class KeyboardReportTest {

    @Test
    fun default_isEightZeroBytes() {
        val r = KeyboardReport()
        assertEquals(8, r.bytes.size)
        assertTrue(r.bytes.all { it == 0.toByte() })
    }

    @Test
    fun modifierBits_mapToByte0() {
        // (setter, 期望 byte0 bit)
        assertEquals(0x01.toByte(), KeyboardReport().apply { leftControl = true }.bytes[0])
        assertEquals(0x02.toByte(), KeyboardReport().apply { leftShift = true }.bytes[0])
        assertEquals(0x04.toByte(), KeyboardReport().apply { leftAlt = true }.bytes[0])
        assertEquals(0x08.toByte(), KeyboardReport().apply { leftGui = true }.bytes[0])
        assertEquals(0x10.toByte(), KeyboardReport().apply { rightControl = true }.bytes[0])
        assertEquals(0x20.toByte(), KeyboardReport().apply { rightShift = true }.bytes[0])
        assertEquals(0x40.toByte(), KeyboardReport().apply { rightAlt = true }.bytes[0])
        assertEquals(0x80.toByte(), KeyboardReport().apply { rightGui = true }.bytes[0])
    }

    @Test
    fun modifierBits_combineWithOr_andClearIndependently() {
        val r = KeyboardReport()
        r.leftControl = true
        r.leftShift = true
        assertEquals(0x03.toByte(), r.bytes[0])
        assertTrue(r.leftControl)
        assertTrue(r.leftShift)

        // 關掉 shift 不應影響 ctrl
        r.leftShift = false
        assertEquals(0x01.toByte(), r.bytes[0])
        assertTrue(r.leftControl)
        assertFalse(r.leftShift)
    }

    @Test
    fun setKey_writesModifierAndKeyAndResetsRest() {
        val r = KeyboardReport()
        r.addKey(0x09) // 先塞一個鍵，確認 setKey 會清掉
        r.setKey(0x04, modifiers = 0x02)
        assertEquals(0x02.toByte(), r.bytes[0]) // modifier
        assertEquals(0x00.toByte(), r.bytes[1]) // reserved
        assertEquals(0x04.toByte(), r.bytes[2]) // keycode
        for (i in 3..7) assertEquals(0x00.toByte(), r.bytes[i])
    }

    @Test
    fun addKey_fillsIndices2To7() {
        val r = KeyboardReport()
        val keys = byteArrayOf(4, 5, 6, 7, 8, 9)
        keys.forEach { r.addKey(it) }
        for (i in 2..7) assertEquals(keys[i - 2], r.bytes[i])
    }

    @Test
    fun addKey_silentlyDropsSeventhKey() {
        val r = KeyboardReport()
        byteArrayOf(4, 5, 6, 7, 8, 9).forEach { r.addKey(it) }
        r.addKey(0x0A) // 第 7 個鍵：6 個 slot 已滿，應被丟棄且不丟例外
        assertFalse(r.bytes.any { it == 0x0A.toByte() })
        // 原本 6 鍵不變
        for (i in 2..7) assertEquals((i + 2).toByte(), r.bytes[i])
    }

    @Test
    fun reset_clearsAll() {
        val r = KeyboardReport()
        r.setKey(0x04, modifiers = 0x02)
        r.reset()
        assertTrue(r.bytes.all { it == 0.toByte() })
    }
}
