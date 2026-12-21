package io.github.daoheyan.btyport.input

import android.view.KeyEvent
import android.view.View
import org.junit.Assert.*
import org.junit.Test

/** Executes production text bookkeeping, not framework callbacks or a real IME. */
class InputCompositionHistoryTest {
    private class Editor {
        val output = StringBuilder()
        val connection = BTyPortInputConnection(View(), object : BTyPortInputConnection.Sink {
            override fun sendText(text: String) { output.append(text) }
            override fun sendBackspaces(count: Int) { output.delete(output.length - count, output.length) }
            override fun sendEnter() { output.append('\n') }
        })
        fun before() = connection.getTextBeforeCursor(10000, 0).toString()
    }

    @Test fun longAsciiComposeCommitDoesNotRepeatMirroredPrefix() {
        for (size in listOf(400, 401, 1000)) {
            val e = Editor()
            val text = "a".repeat(size)
            e.connection.setComposingText(text, 1)
            assertEquals(text, e.before())
            e.connection.commitText(text, 1)
            assertEquals(text, e.output.toString())
            assertEquals(if (size > 400) text.takeLast(200) else text, e.before())
        }
    }

    @Test fun longPendingUnicodeFinishFlushesTheWholeComposition() {
        val e = Editor()
        val text = "中".repeat(401)
        e.connection.setComposingText(text, 1)
        assertEquals("", e.output.toString())
        e.connection.finishComposingText()
        e.connection.finishComposingText()
        assertEquals(text, e.output.toString())
        assertEquals(text.takeLast(200), e.before())
    }

    @Test fun repeatedLongCompositionsUseTheCompleteDiff() {
        val e = Editor()
        e.connection.setComposingText("a".repeat(401), 1)
        e.connection.setComposingText("a".repeat(400) + "bc", 1)
        val corrected = "a".repeat(399) + "de"
        e.connection.setComposingText(corrected, 1)
        e.connection.commitText(corrected, 1)
        assertEquals(corrected, e.output.toString())
    }

    @Test fun switchingAsciiAndUnicodeDoesNotLoseMirroredOrPendingText() {
        val e = Editor()
        val ascii = "a".repeat(401)
        e.connection.setComposingText(ascii, 1)
        e.connection.setComposingText("中".repeat(401), 1)
        assertEquals("", e.output.toString())
        e.connection.setComposingText(ascii + "b", 1)
        e.connection.finishComposingText()
        assertEquals(ascii + "b", e.output.toString())
    }

    @Test fun historicalPrefixCanTrimWithoutChangingCompositionProgress() {
        val e = Editor()
        val history = "h".repeat(300)
        val composition = "a".repeat(401)
        e.connection.commitText(history, 1)
        e.connection.setComposingText(composition, 1)
        assertEquals(composition, e.before())
        e.connection.setComposingText(composition + "b", 1)
        e.connection.commitText(composition + "b", 1)
        assertEquals(history + composition + "b", e.output.toString())
        assertEquals((composition + "b").takeLast(200), e.before())
    }

    @Test fun deletionInsideLongMirroredCompositionDoesNotResendItsPrefix() {
        val e = Editor()
        e.connection.setComposingText("a".repeat(401), 1)
        e.connection.deleteSurroundingText(1, 0)
        assertEquals("a".repeat(400), e.output.toString())
        e.connection.setComposingText("b", 1)
        e.connection.finishComposingText()
        assertEquals("a".repeat(400) + "b", e.output.toString())
    }

    @Test fun committedHistoryStillTrimsAndCanBeEdited() {
        val e = Editor()
        e.connection.commitText("a".repeat(401), 1)
        assertEquals(200, e.before().length)
        e.connection.deleteSurroundingText(1, 0)
        e.connection.commitText("b", 1)
        assertEquals("a".repeat(400) + "b", e.output.toString())
    }

    @Test fun trimmingDoesNotSplitAHistoricalSurrogatePair() {
        val e = Editor()
        e.connection.commitText("a".repeat(200) + "😀" + "b".repeat(199), 1)
        assertEquals("😀" + "b".repeat(199), e.before())
    }

    @Test fun candidateReplacesMirroredDpWithDo() {
        val e = Editor()
        e.connection.setComposingText("d", 1)
        e.connection.setComposingText("dp", 1)
        assertEquals("dp", e.output.toString())
        e.connection.commitText("do", 1)
        assertEquals("do", e.output.toString())
        assertEquals("do", e.before())
    }

    @Test fun composingCandidateAndCommitDoNotDuplicateCorrection() {
        val e = Editor()
        e.connection.setComposingText("dp", 1)
        e.connection.setComposingText("do", 1)
        e.connection.commitText("do", 1)
        assertEquals("do", e.output.toString())
    }

    @Test fun candidateReopensCommittedWordWithoutChangingItsPrefix() {
        val e = Editor()
        e.connection.commitText("prefix dp", 1)
        e.connection.setComposingRegion(7, 9)
        e.connection.commitText("do", 1)
        assertEquals("prefix do", e.output.toString())
    }

    @Test fun reopeningCommittedNonAsciiRegionDoesNotDeleteRemoteText() {
        val e = Editor()
        e.connection.commitText("你好世界", 1)
        assertEquals("你好世界", e.output.toString())

        e.connection.setComposingRegion(0, 2)
        assertEquals("Reopening committed CJK text must not backspace it from PC", "你好世界", e.output.toString())

        e.connection.finishComposingText()
        assertEquals("你好世界", e.output.toString())

        e.connection.setComposingRegion(0, 2)
        assertEquals("你好世界", e.output.toString())
        e.connection.commitText("您好", 1)
        assertEquals("您好世界", e.output.toString())

        // Deleting inside a reopened region deletes only the removed character.
        e.connection.setComposingRegion(0, 2)
        e.connection.setSelection(2, 2)
        assertTrue(e.connection.deleteSurroundingText(1, 0))
        assertEquals("您世界", e.output.toString())

        // Starting new non-ASCII composition over a reopened region hides only the new composing text.
        e.connection.setComposingRegion(0, 1)
        assertEquals("您世界", e.output.toString())
        e.connection.setComposingText("ㄋ", 1)
        assertEquals("世界", e.output.toString())
        e.connection.commitText("你", 1)
        assertEquals("你世界", e.output.toString())
    }

    @Test fun zeroLengthDeleteAndDisjointSingleSideDeletePreservePendingComposition() {
        val e = Editor()
        e.connection.commitText("ab", 1)
        e.connection.setComposingText("ㄋㄧˇ", 1)
        assertEquals("ab", e.output.toString())

        // deleteSurroundingText(0, 0) while cursor is inside composition [2, 5) must not drop composition.
        e.connection.setSelection(3, 3)
        assertTrue(e.connection.deleteSurroundingText(0, 0))
        assertEquals("ab", e.output.toString())

        // Deleting strictly before the pending composition [2, 5) must preserve the pending composition.
        e.connection.setSelection(1, 1)
        assertTrue(e.connection.deleteSurroundingText(1, 0))
        assertEquals("b", e.output.toString())

        e.connection.finishComposingText()
        assertEquals("bㄋㄧˇ", e.output.toString())
    }

    @Test fun shrinkingComposingRegionWithinPendingNonAsciiKeepsRemainingPending() {
        val e = Editor()
        e.connection.setComposingText("ㄅㄆ", 1)
        assertEquals("Pending non-ASCII composition must stay unsent", "", e.output.toString())

        // Shrinking composing region to [1, 2) commits "ㄅ" while keeping "ㄆ" pending.
        assertTrue(e.connection.setComposingRegion(1, 2))
        assertEquals("ㄅ", e.output.toString())

        e.connection.finishComposingText()
        assertEquals("ㄅㄆ", e.output.toString())
    }

    @Test fun keyDelOnSelectionOverlappingPendingNonAsciiDoesNotFlushBeforeDelete() {
        val sent = mutableListOf<String>()
        val deleted = mutableListOf<Int>()
        val connection = BTyPortInputConnection(View(), object : BTyPortInputConnection.Sink {
            override fun sendText(text: String) { sent += text }
            override fun sendBackspaces(count: Int) { deleted += count }
            override fun sendEnter() = Unit
        })
        connection.commitText("ab", 1)
        connection.setComposingText("中文", 1)
        assertEquals(listOf("ab"), sent)

        // Selection "b中" [1, 3) overlaps pending composition "中文" [2, 4).
        // Deleting it must not flush "中文" to the remote sink before deleting "b中".
        connection.setSelection(1, 3)
        assertTrue(connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL)))
        assertEquals(listOf("ab", "文"), sent)
        assertEquals(listOf(1), deleted)
    }
}
