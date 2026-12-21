package io.github.daoheyan.btyport.receiver.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class IncomingTextSanitizerTest {
    @Test
    fun `rejects control and dangerous separator characters`() {
        val disallowed = listOf(
            "nul\u0000",
            "carriage\rreturn",
            "escape\u001B",
            "delete\u007F",
            "line\u2028separator",
            "paragraph\u2029separator",
            "bidi\u202Eoverride",
        )

        disallowed.forEach { text ->
            assertEquals(
                IncomingTextSanitizer.Result.Rejected(
                    IncomingTextSanitizer.RejectionReason.DISALLOWED_CODE_POINT,
                ),
                IncomingTextSanitizer.sanitize(text),
            )
        }
    }

    @Test
    fun `preserves CJK emoji ZWJ ZWNJ and variation selectors`() {
        val text = "中文 العربية \u200C👨\u200D👩\u200D👧 ❤️ 🏴󠁧󠁢󠁳󠁣󠁴󠁿"

        assertEquals(
            IncomingTextSanitizer.Result.Accepted(text),
            IncomingTextSanitizer.sanitize(text),
        )
    }

    @Test
    fun `line feed and tab are accepted, line feed for EditorPolicy to decide later`() {
        val text = "first\nsecond\tcolumn"

        assertEquals(
            IncomingTextSanitizer.Result.Accepted(text),
            IncomingTextSanitizer.sanitize(text),
        )
    }

    @Test
    fun `accepts exactly the UTF-16 limit without splitting emoji`() {
        val text = "a".repeat(IncomingTextSanitizer.MAX_UTF16_CODE_UNITS - 2) + "🙂"

        assertEquals(IncomingTextSanitizer.MAX_UTF16_CODE_UNITS, text.length)
        assertEquals(
            IncomingTextSanitizer.Result.Accepted(text),
            IncomingTextSanitizer.sanitize(text),
        )
    }

    @Test
    fun `rejects text above the UTF-16 limit`() {
        val text = "a".repeat(IncomingTextSanitizer.MAX_UTF16_CODE_UNITS + 1)

        assertEquals(
            IncomingTextSanitizer.Result.Rejected(
                IncomingTextSanitizer.RejectionReason.TOO_LONG,
            ),
            IncomingTextSanitizer.sanitize(text),
        )
    }

    @Test
    fun `rejects unpaired surrogate instead of emitting replacement text`() {
        val text = "before\uD83Dafter"

        assertEquals(
            IncomingTextSanitizer.Result.Rejected(
                IncomingTextSanitizer.RejectionReason.UNPAIRED_SURROGATE,
            ),
            IncomingTextSanitizer.sanitize(text),
        )
    }

    @Test
    fun `rejects empty input`() {
        val result = IncomingTextSanitizer.sanitize("")

        assertTrue(result is IncomingTextSanitizer.Result.Rejected)
        assertEquals(
            IncomingTextSanitizer.RejectionReason.EMPTY,
            (result as IncomingTextSanitizer.Result.Rejected).reason,
        )
    }
}
