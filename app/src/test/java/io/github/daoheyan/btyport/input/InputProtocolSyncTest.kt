package io.github.daoheyan.btyport.input

import android.view.View
import org.junit.Assert.*
import org.junit.Test

class InputProtocolSyncTest {
    private data class SelState(val selStart: Int, val selEnd: Int, val compStart: Int, val compEnd: Int)

    private class Harness {
        val ops = mutableListOf<String>()
        val selections = mutableListOf<SelState>()
        val ic = BTyPortInputConnection(
            View(),
            object : BTyPortInputConnection.Sink {
                override fun sendText(text: String) { ops += "T:$text" }
                override fun sendBackspaces(count: Int) { ops += "BS:$count" }
                override fun sendEnter() { ops += "ENTER" }
            },
            onSelectionChanged = { s, e, cs, ce -> selections += SelState(s, e, cs, ce) },
        )
    }

    @Test fun batchEditDefersSyncAndPreventsIntermediateRewrites() {
        val h = Harness()
        h.ic.commitText("我知道怎麼抓了。是右邊「太空」「", 1)
        h.ops.clear()
        h.selections.clear()

        assertTrue(h.ic.beginBatchEdit())
        h.ic.setComposingRegion(0, 8)
        h.ic.commitText("我知道怎麼抓了。", 1)
        assertTrue("Must not emit intermediate backspaces/text inside batch edit", h.ops.isEmpty())
        assertTrue("Must not emit intermediate selection callbacks inside batch edit", h.selections.isEmpty())
        assertFalse(h.ic.endBatchEdit())

        assertTrue("No-op batch rewrite must emit zero remote ops, got $h.ops", h.ops.isEmpty())
        assertEquals(listOf(SelState(8, 8, -1, -1)), h.selections)
    }

    @Test fun nestedBatchEditFlushesOnlyWhenOutermostEnds() {
        val h = Harness()
        assertTrue(h.ic.beginBatchEdit())
        assertTrue(h.ic.beginBatchEdit())
        h.ic.setComposingText("ㄋㄧˇ", 1)
        assertTrue(h.ic.endBatchEdit())
        assertTrue("Inner endBatchEdit must not flush yet", h.ops.isEmpty())
        h.ic.commitText("你", 1)
        assertFalse(h.ic.endBatchEdit())
        assertEquals(listOf("T:你"), h.ops)
        assertEquals(listOf(SelState(1, 1, -1, -1)), h.selections)
    }

    @Test fun selectionCallbackTracksCommitComposeTrimAndEnterReset() {
        val h = Harness()
        h.ic.setComposingText("ㄋㄧˇ", 1)
        assertEquals(SelState(3, 3, 0, 3), h.selections.last())

        h.ic.commitText("你好", 1)
        assertEquals(SelState(2, 2, -1, -1), h.selections.last())

        // Trigger trimBuffer (>400 chars -> trimmed to 200)
        h.ic.commitText("字".repeat(400), 1)
        assertEquals(SelState(200, 200, -1, -1), h.selections.last())

        // Selection move and deletion must notify IME of exact updated coordinates
        h.ic.setSelection(50, 50)
        assertEquals(SelState(50, 50, -1, -1), h.selections.last())
        h.ic.deleteSurroundingText(50, 0)
        assertEquals(SelState(0, 0, -1, -1), h.selections.last())
    }
}
