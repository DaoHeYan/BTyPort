package io.github.daoheyan.btyport.util

import org.junit.Assert.assertEquals
import org.junit.Test

/** [KeyboardUtil.getHidCode] 的字元→(keycode, modifier) 對應與 numpad 對照。 */
class KeyboardUtilTest {

    @Test
    fun lowercaseLetter_noModifier() {
        assertEquals(0x04.toByte() to 0.toByte(), KeyboardUtil.getHidCode('a'))
    }

    @Test
    fun uppercaseLetter_addsShift() {
        assertEquals(0x04.toByte() to KeyboardUtil.MOD_LEFT_SHIFT, KeyboardUtil.getHidCode('A'))
    }

    @Test
    fun digit_noModifier() {
        assertEquals(0x1E.toByte() to 0.toByte(), KeyboardUtil.getHidCode('1'))
    }

    @Test
    fun shiftSymbol_mapsToBaseKeyWithShift() {
        // '!' 與 '1' 同鍵 → keycode 0x1E + Shift
        assertEquals(0x1E.toByte() to KeyboardUtil.MOD_LEFT_SHIFT, KeyboardUtil.getHidCode('!'))
        // '@' 與 '2' 同鍵
        assertEquals(0x1F.toByte() to KeyboardUtil.MOD_LEFT_SHIFT, KeyboardUtil.getHidCode('@'))
    }

    @Test
    fun space_mapsToSpaceKey() {
        assertEquals(0x2C.toByte() to 0.toByte(), KeyboardUtil.getHidCode(' '))
    }

    @Test
    fun unknownChar_returnsZeroPair() {
        assertEquals(0.toByte() to 0.toByte(), KeyboardUtil.getHidCode('€'))
    }

    @Test
    fun numpadCode_mapsDigits() {
        assertEquals(0x59.toByte(), KeyboardUtil.getNumpadCode('1'))
        assertEquals(0x62.toByte(), KeyboardUtil.getNumpadCode('0'))
    }

    @Test
    fun numpadCode_nonDigitIsZero() {
        assertEquals(0.toByte(), KeyboardUtil.getNumpadCode('x'))
    }
}
