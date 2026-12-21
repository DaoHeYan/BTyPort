package io.github.daoheyan.btyport.spp

import org.junit.Assert.*
import org.junit.Test

class SppTextChunksTest {
    private fun checkRoundTrip(text: String, limit: Int) {
        val chunks = SppTextChunks.split(text, limit)
        val decoded = chunks.map { it.toString(Charsets.UTF_8) }
        assertEquals(text, decoded.joinToString(""))
        assertTrue(chunks.all { it.isNotEmpty() && it.size <= limit })
        assertTrue(decoded.all { it.length <= 4096 && !Character.isHighSurrogate(it.last()) })
    }

    @Test fun longChinesePasteRespectsHelpersCharacterLimit() {
        val text = "中".repeat(5000)
        checkRoundTrip(text, 16384)
        assertEquals(listOf(4096, 904), SppTextChunks.split(text, 16384).map { it.toString(Charsets.UTF_8).length })
    }

    @Test fun longAsciiPasteExceedingFrameSizeIsSplit() = checkRoundTrip("a".repeat(40000), 16384)
    @Test fun emojiAtCharacterBoundaryRemainsIntact() = checkRoundTrip("a".repeat(4095) + "🎉中文", 16384)
    @Test fun negotiatedByteLimitIsRespected() = checkRoundTrip("a中🎉".repeat(100), 7)
    @Test fun emptyTextProducesNoFrames() { assertTrue(SppTextChunks.split("", 16384).isEmpty()) }
    @Test(expected = IllegalArgumentException::class)
    fun impossiblePeerLimitRejectsWholeInput() { SppTextChunks.split("abc🎉", 3) }
}
