package io.github.daoheyan.btyport.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SppTextPolicyTest {
    @Test
    fun `allows printable ASCII newlines CJK ZWJ ZWNJ and emoji tag sequences`() {
        val allowed = "Abc 123\n中文\u200C👨\u200D👩🏴󠁧󠁢󠁳󠁣󠁴󠁿"
        allowed.codePoints().forEach { cp ->
            assertTrue("Expected allowed U+${cp.toString(16)}", SppTextPolicy.isAllowedCodePoint(cp, allowTab = false))
            assertTrue("Expected allowed U+${cp.toString(16)}", SppTextPolicy.isAllowedCodePoint(cp, allowTab = true))
        }
    }

    @Test
    fun `tab follows platform policy`() {
        assertTrue(SppTextPolicy.isAllowedCodePoint('\t'.code, allowTab = true))
        assertFalse(SppTextPolicy.isAllowedCodePoint('\t'.code, allowTab = false))
    }

    @Test
    fun `rejects C0 DEL BiDi format controls and line or paragraph separators`() {
        val disallowed = intArrayOf(
            0x0000,
            0x000D,
            0x001B,
            0x007F,
            0x009F,
            0x200E,
            0x200F,
            0x2028,
            0x2029,
            0x202A,
            0x202E,
            0x2066,
            0x2069,
        )
        disallowed.forEach { cp ->
            assertFalse("Expected rejected U+${cp.toString(16)}", SppTextPolicy.isAllowedCodePoint(cp, allowTab = true))
        }
    }
}
