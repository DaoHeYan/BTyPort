package io.github.daoheyan.btyport.receiver.ime

import android.view.inputmethod.InputConnection
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BTyPortReceiverImeServiceTextDeliveryTest {
    @Test
    fun singleChunkDoesNotOpenBatchEdit() {
        val text = "a".repeat(BTyPortReceiverImeService.MAX_COMMIT_CHUNK_UTF16)
        val events = mutableListOf<String>()
        val committed = mutableListOf<String>()
        val ic = recordingInputConnection(events, committed)

        val result = BTyPortReceiverImeService.deliverText(ic, text)

        assertEquals(DeliveryResult.ACCEPTED, result)
        assertEquals(listOf(text), committed)
        assertEquals(listOf("commitText"), events)
    }

    @Test
    fun large256KiBTextSplitsIntoEightChunksInsideBatchEdit() {
        val text = buildString(262_144) {
            repeat(262_144) { i -> append(('a' + (i % 26))) }
        }
        val events = mutableListOf<String>()
        val committed = mutableListOf<String>()
        val ic = recordingInputConnection(events, committed)

        val result = BTyPortReceiverImeService.deliverText(ic, text)

        assertEquals(DeliveryResult.ACCEPTED, result)
        assertEquals(8, committed.size)
        assertTrue(committed.all { it.length == BTyPortReceiverImeService.MAX_COMMIT_CHUNK_UTF16 })
        assertEquals(text, committed.joinToString(""))
        assertEquals("beginBatchEdit", events.first())
        assertEquals("endBatchEdit", events.last())
        assertEquals(10, events.size)
    }

    @Test
    fun splitNeverCutsSurrogatePairAtChunkBoundary() {
        val max = BTyPortReceiverImeService.MAX_COMMIT_CHUNK_UTF16
        val emoji = "\uD83D\uDE00" // 2 UTF-16 code units (surrogate pair)
        val text = "x".repeat(max - 1) + emoji + "y"

        val chunks = BTyPortReceiverImeService.splitTextChunks(text)

        assertEquals(2, chunks.size)
        assertEquals(max - 1, chunks[0].length)
        assertFalse(Character.isHighSurrogate(chunks[0].last()))
        assertTrue(chunks[1].startsWith(emoji))
        assertEquals(text, chunks.joinToString(""))
    }

    @Test
    fun rejectedChunkStopsImmediatelyAndEndsBatchEdit() {
        val text = "a".repeat(BTyPortReceiverImeService.MAX_COMMIT_CHUNK_UTF16 * 3)
        val events = mutableListOf<String>()
        val committed = mutableListOf<String>()
        val ic = recordingInputConnection(events, committed, rejectAtCall = 2)

        val result = BTyPortReceiverImeService.deliverText(ic, text)

        assertEquals(DeliveryResult.INPUT_CONNECTION_REJECTED, result)
        assertEquals(2, committed.size)
        assertEquals(listOf("beginBatchEdit", "commitText", "commitText", "endBatchEdit"), events)
    }

    private fun recordingInputConnection(
        events: MutableList<String>,
        committed: MutableList<String>,
        rejectAtCall: Int? = null,
    ): InputConnection {
        var commitCalls = 0
        return Proxy.newProxyInstance(
            InputConnection::class.java.classLoader,
            arrayOf(InputConnection::class.java),
        ) { _, method, args ->
            when (method.name) {
                "beginBatchEdit" -> {
                    events.add("beginBatchEdit")
                    true
                }
                "endBatchEdit" -> {
                    events.add("endBatchEdit")
                    true
                }
                "commitText" -> {
                    commitCalls += 1
                    events.add("commitText")
                    committed.add((args!![0] as CharSequence).toString())
                    commitCalls != rejectAtCall
                }
                else -> error("Unexpected InputConnection call: ${method.name}")
            }
        } as InputConnection
    }
}
