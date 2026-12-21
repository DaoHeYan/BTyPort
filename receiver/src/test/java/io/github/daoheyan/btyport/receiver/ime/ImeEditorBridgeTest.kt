package io.github.daoheyan.btyport.receiver.ime

import android.view.inputmethod.InputConnection
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.reflect.Proxy

class ImeEditorBridgeTest {
    private val endpoints = mutableListOf<TestEndpoint>()

    @After
    fun detachEndpoints() {
        endpoints.forEach(ImeEditorBridge::detach)
    }

    @Test
    fun `captured target rejects focus changes before delivery`() {
        val endpoint = attachEndpoint()
        val target = ImeEditorBridge.captureTarget()
        endpoint.epoch++

        assertEquals(DeliveryResult.STALE_EDITOR, target("old field text"))
        assertEquals(0, endpoint.commits)
    }

    @Test
    fun `replacement IME with the same epoch cannot receive the old transaction`() {
        val original = attachEndpoint()
        val target = ImeEditorBridge.captureTarget()
        val replacement = attachEndpoint()

        assertEquals(DeliveryResult.STALE_EDITOR, target("old IME text"))
        assertEquals(0, original.commits)
        assertEquals(0, replacement.commits)
    }

    @Test
    fun `transaction started without an IME cannot be replayed after attaching one`() {
        val target = ImeEditorBridge.captureTarget()
        val endpoint = attachEndpoint()

        assertEquals(DeliveryResult.BRIDGE_UNAVAILABLE, target("previous text"))
        assertEquals(0, endpoint.commits)
    }

    @Test
    fun `revoked peer authorization rejects an already captured target`() {
        val endpoint = attachEndpoint()
        var authorized = true
        val target = ImeEditorBridge.captureTarget { authorized }
        authorized = false

        assertEquals(DeliveryResult.STALE_EDITOR, target("revoked peer text"))
        assertEquals(0, endpoint.commits)
    }

    @Test
    fun `captured edit target enforces focus authorization and replacement barriers`() {
        val original = attachEndpoint()
        var authorized = true
        val target = ImeEditorBridge.captureEditTarget { authorized }

        original.epoch++
        assertEquals(DeliveryResult.STALE_EDITOR, target(1, 2))

        val replacement = attachEndpoint()
        val replacementTarget = ImeEditorBridge.captureEditTarget { authorized }
        authorized = false
        assertEquals(DeliveryResult.STALE_EDITOR, replacementTarget(2, 1))
        assertEquals(0, original.commits)
        assertEquals(0, replacement.commits)
    }

    private fun attachEndpoint(): TestEndpoint = TestEndpoint().also {
        endpoints += it
        ImeEditorBridge.attach(it)
    }

    private class TestEndpoint : ImeEditorBridge.Endpoint {
        var epoch = 1L
        var commits = 0

        override fun currentEpoch(): Long = epoch

        override fun invalidateEpoch(expectedEpoch: Long) {
            if (epoch == expectedEpoch) epoch++
        }

        override fun deliverOnMain(
            text: String,
            expectedEpoch: Long,
            attempt: DeliveryAttempt,
        ): DeliveryResult {
            commits++
            error("Rejected transactions must not reach the editor")
        }
    }

    @Test
    fun `backspace clears selected text before deleting surrounding code points`() {
        val log = mutableListOf<String>()
        var selected: CharSequence? = "abc"
        val ic = Proxy.newProxyInstance(
            InputConnection::class.java.classLoader,
            arrayOf(InputConnection::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getSelectedText" -> selected
                "commitText" -> {
                    val text = args[0] as CharSequence
                    log += "commit:$text"
                    selected = null
                    true
                }
                "deleteSurroundingTextInCodePoints" -> {
                    log += "del:${args[0]},${args[1]}"
                    true
                }
                else -> error("Unexpected InputConnection call: ${method.name}")
            }
        } as InputConnection

        assertEquals(DeliveryResult.ACCEPTED, BTyPortReceiverImeService.deliverBackspace(ic, 1))
        assertEquals(listOf("commit:"), log)

        log.clear()
        selected = "xy"
        assertEquals(DeliveryResult.ACCEPTED, BTyPortReceiverImeService.deliverBackspace(ic, 3))
        assertEquals(listOf("commit:", "del:2,0"), log)

        log.clear()
        assertEquals(DeliveryResult.ACCEPTED, BTyPortReceiverImeService.deliverBackspace(ic, 2))
        assertEquals(listOf("del:2,0"), log)
    }
}
