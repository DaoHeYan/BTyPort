package io.github.daoheyan.btyport.input

import io.github.daoheyan.btyport.protocol.SppProtocol
import io.github.daoheyan.btyport.spp.SppDeliveryResult
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class TextInputDispatcherTest {
    @Test fun sppEditKeyBlocksFollowingTextAndFailedBackspacesNeverFallback() = runBlocking {
        val reply = CompletableDeferred<SppDeliveryResult>()
        val events = mutableListOf<String>()
        val dispatcher = TextInputDispatcher(true, { events += "text:$it"; SppDeliveryResult.DELIVERED }, { error("No HID text") },
            { error("No HID fallback when SPP editKeys is negotiated") },
            { action, count -> events += "keyAction:$action:$count"; reply.await() })
        val sending = async(start = CoroutineStart.UNDISPATCHED) { dispatcher.sendText("a\nb") }
        assertEquals(listOf("text:a", "keyAction:${SppProtocol.KEY_ACTION_ENTER}:1"), events)
        assertFalse(sending.isCompleted)
        reply.complete(SppDeliveryResult.FAILED)
        assertEquals(SppDeliveryResult.FAILED, sending.await())
        assertEquals(SppDeliveryResult.FAILED, dispatcher.sendBackspaces(3))
        assertEquals(
            listOf("text:a", "keyAction:${SppProtocol.KEY_ACTION_ENTER}:1", "keyAction:${SppProtocol.KEY_ACTION_BACKSPACE}:3"),
            events,
        )
    }
    @Test fun failedTextDoesNotPoisonLaterCommands() = runBlocking {
        val events = mutableListOf<String>()
        var deliver = false
        val dispatcher = TextInputDispatcher(
            true,
            { events += "text:$it"; if (deliver) SppDeliveryResult.DELIVERED else SppDeliveryResult.FAILED },
            { true },
            { events += "key:$it"; true },
        )
        assertEquals(SppDeliveryResult.FAILED, dispatcher.sendText("failed"))
        deliver = true
        assertEquals(SppDeliveryResult.DELIVERED, dispatcher.sendText(""))
        assertEquals(SppDeliveryResult.DELIVERED, dispatcher.sendText("new\n"))
        dispatcher.sendEnter()
        dispatcher.sendBackspaces(1)
        assertEquals(listOf("text:failed", "text:new", "key:40", "key:40", "key:42"), events)
    }

    @Test fun newlineWaitsForPeerBeforeFollowingSingleAsciiUsesSpp() = runBlocking {
        val events = mutableListOf<String>()
        val confirmation = CompletableDeferred<SppDeliveryResult>()
        val dispatcher = TextInputDispatcher(
            useSpp = true,
            sendSpp = { events += "text:$it"; confirmation.await() },
            sendHid = { events += "hid:$it"; true },
            tapHid = { events += "key:$it"; true },
        )
        val sending = async(start = CoroutineStart.UNDISPATCHED) { dispatcher.sendText("中文\na") }
        assertEquals(listOf("text:中文"), events)
        assertFalse(sending.isCompleted)
        confirmation.complete(SppDeliveryResult.DELIVERED)
        assertEquals(SppDeliveryResult.DELIVERED, sending.await())
        assertEquals(listOf("text:中文", "key:40", "text:a"), events)
    }

    @Test fun everyPrintableAsciiUsesTheSameSppPathAsCandidateText() = runBlocking {
        val events = mutableListOf<String>()
        val dispatcher = TextInputDispatcher(
            useSpp = true,
            sendSpp = { events += "spp:$it"; SppDeliveryResult.DELIVERED },
            sendHid = { events += "hid:$it"; true },
            tapHid = { true },
        )

        for (text in (32..126).map { it.toChar().toString() }) {
            assertEquals(SppDeliveryResult.DELIVERED, dispatcher.sendText(text))
        }
        assertEquals(SppDeliveryResult.DELIVERED, dispatcher.sendText("apple"))
        assertEquals(SppDeliveryResult.DELIVERED, dispatcher.sendText("中文"))

        assertEquals(
            (32..126).map { "spp:${it.toChar()}" } + listOf("spp:apple", "spp:中文"),
            events,
        )
    }

    @Test fun failedDeliveryStopsRemainingPasteIncludingNewline() = runBlocking {
        val events = mutableListOf<String>()
        val dispatcher = TextInputDispatcher(true,
            { events += it; SppDeliveryResult.FAILED }, { error("Do not retry partially delivered text") },
            { error("Do not send the newline after failed text") })
        assertEquals(SppDeliveryResult.FAILED, dispatcher.sendText("first\nsecond"))
        assertEquals(listOf("first"), events)
    }

    @Test fun hidModeRetainsNewlinesIncludingBlankAndTrailingLines() = runBlocking {
        val events = mutableListOf<String>()
        val dispatcher = TextInputDispatcher(false, { error("HID only") },
            { events += "text:$it"; true }, { events += "key:$it"; true })
        assertEquals(SppDeliveryResult.DELIVERED, dispatcher.sendText("a\n\nb\n"))
        dispatcher.sendBackspaces(1)
        assertEquals(listOf("text:a", "key:40", "key:40", "text:b", "key:40", "key:42"), events)
    }

    @Test fun hidRejectionStopsPasteBeforeEnterOrFollowingText() = runBlocking {
        val events = mutableListOf<String>()
        val dispatcher = TextInputDispatcher(false, { error("Do not replay over SPP") },
            { events += "text:$it"; false }, { events += "key:$it"; true })
        assertEquals(SppDeliveryResult.FAILED, dispatcher.sendText("first\nsecond"))
        assertEquals(listOf("text:first"), events)
    }

    @Test fun rejectedEnterStopsFollowingText() = runBlocking {
        val events = mutableListOf<String>()
        val dispatcher = TextInputDispatcher(true, { events += "spp:$it"; SppDeliveryResult.DELIVERED },
            { events += "hid:$it"; true }, { events += "key:$it"; false })
        assertEquals(SppDeliveryResult.FAILED, dispatcher.sendText("first\nsecond"))
        assertEquals(listOf("spp:first", "key:40"), events)
    }

    @Test fun singleAsciiRejectionAndDeletionRejectionAreObservable() = runBlocking {
        var deletions = 0
        val dispatcher = TextInputDispatcher(true, { SppDeliveryResult.FAILED },
            { error("Rejected SPP text must not fall back to HID") }, { deletions++; false })
        assertEquals(SppDeliveryResult.FAILED, dispatcher.sendText("a"))
        assertEquals(SppDeliveryResult.FAILED, dispatcher.sendBackspaces(3))
        assertEquals(1, deletions)
    }

    @Test fun unsupportedHidEncodingRejectsBeforeSendingPrecedingLinesAndLeavesSessionUnlocked() = runBlocking {
        val events = mutableListOf<String>()
        val dispatcher = TextInputDispatcher(
            useSpp = false,
            sendSpp = { error("HID mode only") },
            sendHid = { events += "text:$it"; true },
            tapHid = { events += "key:$it"; true },
            canEncodeHid = { !it.contains("😀") },
        )
        assertEquals(SppDeliveryResult.UNSUPPORTED_ENCODING, dispatcher.sendText("first\n😀"))
        assertTrue("No prefix line or Enter may be typed when encoding fails", events.isEmpty())
        assertEquals(SppDeliveryResult.DELIVERED, dispatcher.sendText("ok"))
        assertEquals(listOf("text:ok"), events)
    }
}
