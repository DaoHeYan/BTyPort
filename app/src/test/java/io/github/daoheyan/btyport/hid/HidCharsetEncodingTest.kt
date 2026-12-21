package io.github.daoheyan.btyport.hid

import io.github.daoheyan.btyport.input.InputMode
import io.github.daoheyan.btyport.util.KeyboardUtil
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class HidCharsetEncodingTest {
    @Test fun knownCjkCharactersRetainTheirSeparateDbcsCodes() {
        assertEquals(listOf("42148", "42213"), HidKeyboardSender.charsetAltCodes("中文", "Big5"))
        assertEquals(listOf("54992"), HidKeyboardSender.charsetAltCodes("中", "GBK"))
        assertEquals(listOf("37510"), HidKeyboardSender.charsetAltCodes("中", "Shift_JIS"))
        assertEquals(listOf("45217"), HidKeyboardSender.charsetAltCodes("가", "EUC-KR"))
    }

    @Test fun shiftJisSingleBytesAreSeparateAnsiCodesRatherThanAPair() {
        assertEquals(listOf("0182", "0183", "37510"), HidKeyboardSender.charsetAltCodes("ｶｷ中", "Shift_JIS"))
        assertEquals(listOf("0182", "37510", "0183"), HidKeyboardSender.charsetAltCodes("ｶ中ｷ", "Shift_JIS"))
    }

    @Test fun unencodableAndMalformedTextIsRejectedWithoutReplacement() {
        for (charset in listOf("Big5", "GBK", "Shift_JIS", "EUC-KR")) {
            for (text in listOf("😀中", "中😀", "a中😀", "\uD800", "中\uDC00"))
                assertNull("$charset must reject $text", HidKeyboardSender.charsetAltCodes(text, charset))
        }
        assertNull(HidKeyboardSender.charsetAltCodes("中", "not-a-real-charset"))
        assertNull(HidKeyboardSender.charsetAltCodes("中", "["))
        assertNull(HidKeyboardSender.charsetAltCodes("a\n", "Big5"))
    }

    @Test fun printableAsciiIsLeftToTheOrdinaryHidPath() {
        assertEquals(emptyList<String>(), HidKeyboardSender.charsetAltCodes("hello ?", "Big5"))
        assertEquals(listOf("42148"), HidKeyboardSender.charsetAltCodes("a中?", "Big5"))
    }

    @Test fun invalidWholeTextDoesNotSendAsciiOrAltDownOrReplayToSpp() = runBlocking {
        for (mode in listOf(InputMode.BIG5, InputMode.GBK, InputMode.SHIFT_JIS, InputMode.EUC_KR)) {
            val reports = mutableListOf<ByteArray>()
            val sender = HidKeyboardSender(this, object : HidReportSink {
                override fun send(reportId: Int, data: ByteArray): Boolean { reports += data.copyOf(); return true }
            }, { mode }, { error("Never replay invalid DBCS to SPP") })
            assertFalse(sender.suspendSendString("ASCII中😀"))
            assertTrue(reports.all { it.all { byte -> byte == 0.toByte() } })
        }
    }

    @Test fun realSenderKeepsShiftJisSingleAndDoubleByteReportsInOrder() = runBlocking {
        val codes = mutableListOf<String>()
        var digits = StringBuilder()
        val sender = HidKeyboardSender(this, object : HidReportSink {
            override fun send(reportId: Int, data: ByteArray): Boolean {
                if (data[0] == KeyboardUtil.MOD_LEFT_ALT && data[2] != 0.toByte())
                    digits.append(('0'..'9').single { KeyboardUtil.getNumpadCode(it) == data[2] })
                if (data[0] == 0.toByte() && digits.isNotEmpty()) {
                    codes += digits.toString()
                    digits = StringBuilder()
                }
                return true
            }
        }, { InputMode.SHIFT_JIS }, { error("Must use captured HID mode") })
        assertTrue(sender.suspendSendString("ｶ中ｷ"))
        assertEquals(listOf("0182", "37510", "0183"), codes)
    }
}
