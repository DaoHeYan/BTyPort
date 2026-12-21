package io.github.daoheyan.btyport.input

import android.view.KeyEvent
import android.os.Build
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BTyPortInputConnectionTest {
    @Test fun canonicalNewlinesKeepFrameworkSelectionAndCompositionInSync() {
        val sink = RecordingSink()
        val connection = BTyPortInputConnection(
            View(InstrumentationRegistry.getInstrumentation().targetContext), sink,
        )
        connection.commitText("xy", 1)
        connection.setSelection(1, 1)
        connection.setComposingText("A\r\nB", 1)
        assertEquals("xA\nBy", connection.getEditable().toString())
        assertEquals(4, android.text.Selection.getSelectionStart(connection.getEditable()))
        assertEquals("xA\nB", connection.getTextBeforeCursor(20, 0).toString())
        assertEquals("y", connection.getTextAfterCursor(20, 0).toString())
        connection.commitText("C\rD", 1)
        assertEquals("xC\nDy", sink.output.toString())
        assertEquals("xC\nDy", connection.getEditable().toString())
        assertEquals(4, android.text.Selection.getSelectionEnd(connection.getEditable()))
    }

    @Test fun rangedSuggestionChangesDpToDoOnNewAndroid() {
        org.junit.Assume.assumeTrue(Build.VERSION.SDK_INT >= 34)
        val sink = RecordingSink()
        val connection = BTyPortInputConnection(
            View(InstrumentationRegistry.getInstrumentation().targetContext), sink,
        )
        connection.setComposingText("d", 1)
        connection.setComposingText("dp", 1)
        assertEquals("dp", sink.output.toString())
        assertTrue(connection.replaceText(0, 2, "do", 1, null))
        assertEquals("do", sink.output.toString())
        assertEquals("do", connection.getTextBeforeCursor(10, 0).toString())
    }

    @Test fun rangedSuggestionAcceptsReversedBoundsAndKeepsPrefix() {
        org.junit.Assume.assumeTrue(Build.VERSION.SDK_INT >= 34)
        val sink = RecordingSink()
        val connection = BTyPortInputConnection(
            View(InstrumentationRegistry.getInstrumentation().targetContext), sink,
        )
        connection.commitText("prefix dp", 1)
        assertTrue(connection.replaceText(9, 7, "do", 1, null))
        assertEquals("prefix do", sink.output.toString())
    }

    @Test fun rangedSuggestionDoesNotTrimItsCoordinatesDuringFinish() {
        org.junit.Assume.assumeTrue(Build.VERSION.SDK_INT >= 34)
        val sink = RecordingSink()
        val connection = BTyPortInputConnection(
            View(InstrumentationRegistry.getInstrumentation().targetContext), sink,
        )
        val prefix = "a".repeat(401)
        connection.setComposingText(prefix + "dp", 1)
        assertTrue(connection.replaceText(401, 403, "do", 1, null))
        assertEquals(prefix + "do", sink.output.toString())
        assertEquals(200, connection.getTextBeforeCursor(1000, 0).length)
    }

    @Test fun rangedSuggestionFlushesPendingUnicodeOnce() {
        org.junit.Assume.assumeTrue(Build.VERSION.SDK_INT >= 34)
        val sink = RecordingSink()
        val connection = BTyPortInputConnection(
            View(InstrumentationRegistry.getInstrumentation().targetContext), sink,
        )
        connection.setComposingText("中文", 1)
        assertEquals("", sink.output.toString())
        assertTrue(connection.replaceText(0, 2, "選字", 1, null))
        connection.finishComposingText()
        assertEquals("選字", sink.output.toString())
    }

    @Test fun dpCandidateChangesMirroredWordToDoOnFrameworkConnection() {
        val sink = RecordingSink()
        val connection = BTyPortInputConnection(
            View(InstrumentationRegistry.getInstrumentation().targetContext), sink,
        )
        connection.setComposingText("d", 1)
        connection.setComposingText("dp", 1)
        assertEquals("dp", sink.output.toString())
        connection.commitText("do", 1)
        assertEquals("do", sink.output.toString())
        assertEquals("do", connection.getTextBeforeCursor(10, 0).toString())
    }

    private class RecordingSink : BTyPortInputConnection.Sink {
        val output = StringBuilder()
        override fun sendText(text: String) { output.append(text) }
        override fun sendBackspaces(count: Int) { repeat(count) { output.deleteCharAt(output.lastIndex) } }
        override fun sendEnter() { output.append('\n') }
    }

    @Test fun longMirroredCompositionSurvivesCommitOnFrameworkConnection() {
        val sink = RecordingSink()
        val connection = BTyPortInputConnection(
            View(InstrumentationRegistry.getInstrumentation().targetContext), sink,
        )
        val text = "a".repeat(401)
        connection.setComposingText(text, 1)
        connection.commitText(text, 1)
        assertEquals(text, sink.output.toString())
        assertEquals(200, connection.getTextBeforeCursor(1000, 0).length)
    }

    @Test fun longPendingCompositionSurvivesFinishOnFrameworkConnection() {
        val sink = RecordingSink()
        val connection = BTyPortInputConnection(
            View(InstrumentationRegistry.getInstrumentation().targetContext), sink,
        )
        val text = "中".repeat(401)
        connection.setComposingText(text, 1)
        connection.finishComposingText()
        assertEquals(text, sink.output.toString())
    }

    @Test
    fun candidateCanExtendCommittedEnglishWord() {
        val sink = RecordingSink()
        val connection = BTyPortInputConnection(
            View(InstrumentationRegistry.getInstrumentation().targetContext), sink,
        )
        "app".forEach { connection.commitText(it.toString(), 1) }
        connection.commitText("le ", 1)
        assertEquals("apple ", sink.output.toString())
    }

    @Test
    fun consecutiveEnglishCandidatesAreAppended() {
        val sink = RecordingSink()
        val connection = BTyPortInputConnection(
            View(InstrumentationRegistry.getInstrumentation().targetContext), sink,
        )
        "app".forEach { connection.commitText(it.toString(), 1) }
        connection.commitText("le ", 1)
        connection.commitText("is ", 1)
        connection.commitText("great ", 1)
        assertEquals("apple is great ", sink.output.toString())
    }

    @Test
    fun candidateCanReplaceWordWhoseFirstLetterWasWrong() {
        val sink = RecordingSink()
        val connection = BTyPortInputConnection(
            View(InstrumentationRegistry.getInstrumentation().targetContext), sink,
        )
        connection.commitText("spple", 1)
        connection.deleteSurroundingText(5, 0)
        connection.commitText("apple ", 1)
        assertEquals("apple ", sink.output.toString())
    }

    @Test
    fun numericKeyPairsAreSentOnceAndRemainEditable() {
        val sink = RecordingSink()
        val connection = BTyPortInputConnection(
            View(InstrumentationRegistry.getInstrumentation().targetContext), sink,
        )
        for (key in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) {
            assertTrue(connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key)))
            assertTrue(connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key)))
        }
        assertEquals("0123456789", sink.output.toString())
        assertEquals("0123456789", connection.getTextBeforeCursor(20, 0).toString())
        connection.deleteSurroundingText(1, 0)
        assertEquals("012345678", sink.output.toString())
        assertFalse(connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT)))
    }

    @Test
    fun numericKeyAppendsToCompositionWithoutDuplicatingOrReplacingIt() {
        for (prefix in listOf("abc", "中文")) {
            val sink = RecordingSink()
            val connection = BTyPortInputConnection(
                View(InstrumentationRegistry.getInstrumentation().targetContext), sink,
            )
            connection.setComposingText(prefix, 1)
            connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_1))
            connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_1))
            assertEquals(prefix + "1", sink.output.toString())
            assertEquals(prefix + "1", connection.getTextBeforeCursor(20, 0).toString())
        }
    }
}
