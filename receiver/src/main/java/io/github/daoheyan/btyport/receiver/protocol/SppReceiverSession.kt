package io.github.daoheyan.btyport.receiver.protocol

import io.github.daoheyan.btyport.protocol.SppCapabilities
import io.github.daoheyan.btyport.protocol.SppFrame
import io.github.daoheyan.btyport.protocol.SppFrameType
import io.github.daoheyan.btyport.protocol.SppProtocol
import io.github.daoheyan.btyport.protocol.SppProtocolException
import io.github.daoheyan.btyport.protocol.StagedTextAssembler
import io.github.daoheyan.btyport.receiver.ime.DeliveryResult
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

class SppReceiverSession(
    private val input: InputStream,
    private val output: OutputStream,
    private val captureTextTarget: () -> ((String) -> DeliveryResult),
    private val captureEditTarget: () -> ((Byte, Int) -> DeliveryResult) = {
        { _, _ -> DeliveryResult.UNSUPPORTED_EDITOR }
    },
    private val observer: Observer = Observer.None,
    clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val capabilities: Int = SppReceiverProtocol.CAPABILITIES,
) {
    private var state = State.AWAIT_HELLO
    private val staged = StagedTextAssembler(clockMillis)
    private var stagedTextTarget: ((String) -> DeliveryResult)? = null

    fun run() {
        while (true) {
            val frame = try {
                SppFrame.readFrom(input)
            } catch (_: EOFException) {
                return
            }
            dispatch(frame)
        }
    }

    private fun dispatch(frame: SppFrame) {
        if (state == State.AWAIT_HELLO) {
            when (frame.type) {
                SppFrameType.PING -> writeFrame(SppFrame(SppFrameType.PONG, ByteArray(0)))
                SppFrameType.HELLO -> handleHello(frame)
                else -> throw SppProtocolException("Frame received before HELLO")
            }
            return
        }

        if (staged.expire()) stagedTextTarget = null
        observer.onEstablishedFrame()
        when (frame.type) {
            SppFrameType.TEXT -> throw SppProtocolException("v1 TEXT is below the protocol baseline")
            SppFrameType.TEXT_BEGIN -> {
                staged.begin(frame.payload)
                stagedTextTarget = captureTextTarget()
            }
            SppFrameType.TEXT_CHUNK -> staged.chunk(frame.payload)
            SppFrameType.TEXT_COMMIT -> handleCommit(frame)
            SppFrameType.KEY_ACTION -> handleKeyAction(frame)
            SppFrameType.PING -> writeFrame(SppFrame(SppFrameType.PONG, ByteArray(0)))
            SppFrameType.HELLO -> throw SppProtocolException("Duplicate HELLO")
            // Pointer and media input arrive over HID; this receiver only types text.
            else -> Unit
        }
    }

    private fun handleCommit(frame: SppFrame) {
        val (id, bytes) = staged.commit(frame.payload)
        val target = checkNotNull(stagedTextTarget)
        stagedTextTarget = null
        val status = toWireStatus(target(SppProtocol.decodeStrictUtf8(bytes)), "Staged text")
        writeFrame(SppFrame(SppFrameType.TEXT_RESULT, SppProtocol.textResult(id, status)))
    }

    private fun handleKeyAction(frame: SppFrame) {
        if (!SppCapabilities(capabilities.toShort()).editKeys) {
            throw SppProtocolException("KEY_ACTION requires negotiated editKeys")
        }
        if (staged.isActive) throw SppProtocolException("KEY_ACTION during active staged text")
        val parsed = SppProtocol.parseKeyAction(frame.payload)
        val status = toWireStatus(captureEditTarget()(parsed.action, parsed.count), "Key action")
        writeFrame(SppFrame(SppFrameType.KEY_ACTION_RESULT, SppProtocol.keyActionResult(parsed.id, status)))
    }

    private fun toWireStatus(result: DeliveryResult, kind: String): Int = when {
        result == DeliveryResult.ACCEPTED -> STATUS_TYPED
        result.definitelyNotTyped -> STATUS_NOT_TYPED
        // Status 1 promises nothing was modified, which a claimed operation cannot. Closing
        // leaves the sender correctly uncertain.
        else -> throw SppProtocolException("$kind delivery is indeterminate: $result")
    }

    private fun handleHello(frame: SppFrame) {
        SppProtocol.validateHello(frame.payload)
        writeFrame(SppFrame(SppFrameType.WELCOME, SppReceiverProtocol.welcomePayload(capabilities)))
        state = State.ESTABLISHED
        observer.onEstablished()
    }

    private fun writeFrame(frame: SppFrame) {
        observer.onWriteStarted()
        try {
            output.write(frame.toBytes())
            output.flush()
        } finally {
            observer.onWriteFinished()
        }
    }

    enum class State { AWAIT_HELLO, ESTABLISHED }

    private companion object {
        const val STATUS_TYPED = 0
        const val STATUS_NOT_TYPED = 1
    }

    interface Observer {
        fun onEstablished()
        fun onEstablishedFrame()
        fun onWriteStarted()
        fun onWriteFinished()

        object None : Observer {
            override fun onEstablished() = Unit
            override fun onEstablishedFrame() = Unit
            override fun onWriteStarted() = Unit
            override fun onWriteFinished() = Unit
        }
    }
}
