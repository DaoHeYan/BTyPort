package io.github.daoheyan.btyport.input

import android.view.View
import org.junit.Assert.*
import org.junit.Test

/** Uses the production editor; the sink models its canonical text operations. */
class InputNewlineTest {
    private class Editor {
        val output = StringBuilder()
        val connection = BTyPortInputConnection(View(), object : BTyPortInputConnection.Sink {
            override fun sendText(text: String) { output.append(text) }
            override fun sendBackspaces(count: Int) {
                val start = output.offsetByCodePoints(output.length, -count)
                output.delete(start, output.length)
            }
            override fun sendEnter() { output.append('\n') }
        })
        fun before() = connection.getTextBeforeCursor(1000, 0).toString()
        fun after() = connection.getTextAfterCursor(1000, 0).toString()
    }

    @Test fun mixedNewlinesBecomeCanonicalAndResetLocalHistory() {
        val e = Editor()
        assertTrue(e.connection.commitText("A\r\nB\rC\n", 1))
        assertEquals("A\nB\nC\n", e.output.toString())
        assertEquals("", e.before())
        assertEquals("", e.after())
    }

    @Test fun composingUsesCanonicalLengthAndCandidateReplacement() {
        val e = Editor()
        e.connection.commitText("xy", 1)
        e.connection.setSelection(1, 1)
        e.connection.setComposingText("A\r\nB", 1)
        assertEquals("xA\nB", e.before())
        assertEquals("y", e.after())
        e.connection.commitText("C\rD", 1)
        assertEquals("xC\nDy", e.output.toString())
        assertEquals("", e.before())
        assertEquals("", e.after())
    }

    @Test fun cursorBeforeInsertionAndReplaceTextKeepCanonicalCoordinates() {
        val e = Editor()
        e.connection.commitText("abcd", 1)
        e.connection.setSelection(1, 3)
        e.connection.commitText("A\r\nB", 0)
        assertEquals("aA\nBd", e.output.toString())
        assertEquals("", e.before())
        assertEquals("", e.after())
    }

    @Test fun commitNewlineClearsHistorySoLaterEditsDoNotSendCrossLineBackspaces() {
        val backspaces = mutableListOf<Int>()
        val sent = mutableListOf<String>()
        val connection = BTyPortInputConnection(View(), object : BTyPortInputConnection.Sink {
            override fun sendText(text: String) { sent += text }
            override fun sendBackspaces(count: Int) { backspaces += count }
            override fun sendEnter() { sent += "<ENTER>" }
        })
        assertTrue(connection.commitText("hello", 1))
        assertTrue(connection.commitText("\n", 1))
        assertEquals("", connection.getTextBeforeCursor(100, 0).toString())
        assertTrue(connection.commitText("world", 1))
        assertTrue(connection.deleteSurroundingText(1, 0))
        assertTrue(connection.commitText("!", 1))
        assertEquals(listOf("hello", "\n", "world", "!"), sent)
        assertEquals(listOf(1), backspaces)
    }
}
