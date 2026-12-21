package io.github.daoheyan.btyport.protocol

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

object SppProtocol {
    const val PROTOCOL_MAJOR: Byte = 1
    const val PROTOCOL_MINOR: Byte = 0
    const val MAX_HELLO_NAME_BYTES = 64

    /** Same ceiling as the sender's StagedText.MAX_BYTES. */
    const val MAX_STAGED_TEXT_BYTES = StagedText.MAX_BYTES

    fun validateHello(payload: ByteArray): String? {
        if (payload.size < 3) throw SppProtocolException("HELLO is too short")
        val major = payload[0]
        val minor = payload[1]
        val nameLength = payload[2].toInt() and 0xFF
        if (major != PROTOCOL_MAJOR || minor != PROTOCOL_MINOR) {
            throw SppProtocolException("Unsupported protocol version")
        }
        if (nameLength > MAX_HELLO_NAME_BYTES || payload.size != 3 + nameLength) {
            throw SppProtocolException("Invalid HELLO device name length")
        }
        if (nameLength == 0) return null
        return decodeStrictUtf8(payload.copyOfRange(3, payload.size))
    }

    /** HELLO = [major, minor, nameLength, name...]; [deviceName] is encoded as strict UTF-8. */
    fun helloPayload(deviceName: String? = null): ByteArray {
        val name = deviceName?.takeIf { it.isNotEmpty() }?.let(::encodeStrictUtf8) ?: ByteArray(0)
        require(name.size <= MAX_HELLO_NAME_BYTES) {
            "HELLO device name exceeds $MAX_HELLO_NAME_BYTES bytes: ${name.size}"
        }
        return byteArrayOf(PROTOCOL_MAJOR, PROTOCOL_MINOR, name.size.toByte()) + name
    }

    /** Receiver side of [parseWelcome]: [major, minor, caps_hi, caps_lo, maxRecv_hi, maxRecv_lo]. */
    fun welcomePayload(capabilities: Int, maxRecvBytes: Int = SppFrame.MAX_PAYLOAD_SIZE): ByteArray {
        require(capabilities in 0..0xFFFF) { "Capabilities must fit 16 bits: $capabilities" }
        require(maxRecvBytes in 1..0xFFFF) { "max recv must fit 16 bits and be positive: $maxRecvBytes" }
        return byteArrayOf(
            PROTOCOL_MAJOR,
            PROTOCOL_MINOR,
            (capabilities ushr 8).toByte(),
            capabilities.toByte(),
            (maxRecvBytes ushr 8).toByte(),
            maxRecvBytes.toByte(),
        )
    }

    /**
     * WELCOME = [major, minor, caps_hi, caps_lo, (maxRecv_hi, maxRecv_lo)].
     *
     * A peer whose version or baseline capabilities cannot serve this sender is reported as
     * [SppIncompatiblePeerException], distinct from transport or framing failures. A missing,
     * zero or oversized receive limit falls back to [localMaxPayloadBytes].
     */
    fun parseWelcome(payload: ByteArray, localMaxPayloadBytes: Int = SppFrame.MAX_PAYLOAD_SIZE): WelcomeInfo {
        if (payload.size < 4) throw SppIncompatiblePeerException("Invalid WELCOME payload")
        val major = payload[0].toInt() and 0xFF
        val minor = payload[1].toInt() and 0xFF
        if (major != PROTOCOL_MAJOR.toInt()) {
            throw SppIncompatiblePeerException("Unsupported SPP protocol v$major.$minor")
        }
        val bitmap = ((payload[2].toInt() and 0xFF) shl 8) or (payload[3].toInt() and 0xFF)
        val capabilities = SppCapabilities(bitmap.toShort())
        if (!capabilities.meetsBaseline) {
            throw SppIncompatiblePeerException("Peer is below the SPP protocol baseline")
        }
        val maxRecvBytes = if (payload.size >= 6) {
            val negotiated = ((payload[4].toInt() and 0xFF) shl 8) or (payload[5].toInt() and 0xFF)
            if (negotiated in 1..localMaxPayloadBytes) negotiated else localMaxPayloadBytes
        } else {
            localMaxPayloadBytes
        }
        return WelcomeInfo(major, minor, capabilities, maxRecvBytes)
    }

    /** Sender → receiver CONTROL asking the host to tap a media key. */
    const val CONTROL_MEDIA_KEY_PREFIX = "media_key:"
    /** Receiver → sender CONTROL: the host blocked injection, so pointer input should use HID briefly. */
    const val CONTROL_POINTER_FALLBACK_HID = "pointer_fallback:hid"

    fun mediaKeyControlPayload(key: String): ByteArray =
        (CONTROL_MEDIA_KEY_PREFIX + key).toByteArray(StandardCharsets.UTF_8)

    fun isPointerFallbackHidControl(payload: ByteArray): Boolean =
        payload.contentEquals(POINTER_FALLBACK_HID_BYTES)

    private val POINTER_FALLBACK_HID_BYTES = CONTROL_POINTER_FALLBACK_HID.toByteArray(StandardCharsets.UTF_8)

    private fun encodeStrictUtf8(text: String): ByteArray = try {
        val buffer = StandardCharsets.UTF_8.newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .encode(java.nio.CharBuffer.wrap(text))
        ByteArray(buffer.remaining()).also(buffer::get)
    } catch (error: Exception) {
        throw IllegalArgumentException("Device name is not valid UTF-16 text", error)
    }

    fun decodeStrictUtf8(bytes: ByteArray): String = try {
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (error: Exception) {
        throw SppProtocolException("Invalid UTF-8 payload", error)
    }

    fun textResult(id: Int, status: Int): ByteArray =
        ByteBuffer.allocate(5).putInt(id).put(status.toByte()).array()

    const val KEY_ACTION_BACKSPACE: Byte = 0x01
    const val KEY_ACTION_ENTER: Byte = 0x02
    const val MAX_KEY_ACTION_COUNT = 1024

    fun keyActionPayload(id: Int, action: Byte, count: Int): ByteArray {
        require(id != 0) { "Key action id must be non-zero" }
        require(isValidKeyAction(action)) { "Unsupported key action: $action" }
        require(count in 1..MAX_KEY_ACTION_COUNT) { "Key action count out of range: $count" }
        return ByteBuffer.allocate(7)
            .putInt(id)
            .put(action)
            .putShort(count.toShort())
            .array()
    }

    fun parseKeyAction(payload: ByteArray): KeyAction {
        if (payload.size != 7) throw SppProtocolException("Invalid KEY_ACTION length")
        val buffer = ByteBuffer.wrap(payload)
        val id = buffer.int
        val action = buffer.get()
        val count = buffer.short.toInt() and 0xFFFF
        if (id == 0 || !isValidKeyAction(action) || count !in 1..MAX_KEY_ACTION_COUNT) {
            throw SppProtocolException("Invalid KEY_ACTION payload")
        }
        return KeyAction(id = id, action = action, count = count)
    }

    fun keyActionResult(id: Int, status: Int): ByteArray = textResult(id, status)

    private fun isValidKeyAction(action: Byte): Boolean =
        action == KEY_ACTION_BACKSPACE || action == KEY_ACTION_ENTER
}

data class KeyAction(val id: Int, val action: Byte, val count: Int)

/** Parsed WELCOME. [maxRecvBytes] is already bounded by the local payload ceiling. */
data class WelcomeInfo(
    val major: Int,
    val minor: Int,
    val capabilities: SppCapabilities,
    val maxRecvBytes: Int,
)

/**
 * One staged text transaction: BEGIN(id, length, FNV-1a 64), ordered CHUNKs, COMMIT(id).
 * Any violation throws and the caller closes the session, so a broken transaction is
 * never partly delivered.
 */
class StagedTextAssembler(private val clockMillis: () -> Long) {
    private var id: Int? = null
    private var length = 0
    private var hash = 0L
    private var data = ByteArrayOutputStream()
    private var lastProgressAtMs = 0L

    val isActive: Boolean get() = id != null

    /** PING and other non-text frames must not extend a staged transaction's lifetime. */
    fun expire(): Boolean {
        if (id == null || clockMillis() - lastProgressAtMs < STAGED_TIMEOUT_MS) return false
        clear()
        return true
    }

    fun begin(payload: ByteArray) {
        if (payload.size != 16 || id != null) throw SppProtocolException("Invalid TEXT_BEGIN")
        val buffer = ByteBuffer.wrap(payload)
        val beginId = buffer.int
        val beginLength = buffer.int
        if (beginLength !in 1..SppProtocol.MAX_STAGED_TEXT_BYTES) {
            throw SppProtocolException("Invalid staged text length")
        }
        id = beginId
        length = beginLength
        hash = buffer.long
        data = ByteArrayOutputStream(beginLength)
        lastProgressAtMs = clockMillis()
    }

    fun chunk(payload: ByteArray) {
        val current = id
        if (payload.size <= 8 || current == null) throw SppProtocolException("Invalid TEXT_CHUNK")
        val buffer = ByteBuffer.wrap(payload)
        if (buffer.int != current || buffer.int != data.size() || data.size() + payload.size - 8 > length) {
            throw SppProtocolException("Out-of-order or oversized TEXT_CHUNK")
        }
        data.write(payload, 8, payload.size - 8)
        lastProgressAtMs = clockMillis()
    }

    /** Returns the transaction ID and its verified bytes. */
    fun commit(payload: ByteArray): Pair<Int, ByteArray> {
        val current = id
        if (payload.size != 4 || current == null || ByteBuffer.wrap(payload).int != current ||
            data.size() != length
        ) {
            throw SppProtocolException("Invalid TEXT_COMMIT")
        }
        val bytes = data.toByteArray()
        if (StagedText.hash(bytes) != hash) throw SppProtocolException("Staged text hash mismatch")
        clear()
        return current to bytes
    }

    private fun clear() {
        id = null
        length = 0
        hash = 0L
        data = ByteArrayOutputStream()
    }

    private companion object {
        const val STAGED_TIMEOUT_MS = 15_000L
    }
}

open class SppProtocolException(message: String, cause: Throwable? = null) :
    java.io.IOException(message, cause)

/** The peer's protocol version or baseline capabilities cannot serve this side; retrying cannot help. */
class SppIncompatiblePeerException(message: String) : SppProtocolException(message)
