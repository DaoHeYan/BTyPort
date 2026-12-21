package io.github.daoheyan.btyport.protocol

import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/**
 * SPP wire frame shared by Android sender and receiver.
 *
 * Layout: magic (1 byte), type (1 byte), payload length (2 bytes), payload and XOR checksum (1 byte).
 */
class SppFrame(val type: Byte, val payload: ByteArray) {
    fun toBytes(): ByteArray {
        require(payload.size <= MAX_PAYLOAD_SIZE) {
            "Payload too large: ${payload.size} > $MAX_PAYLOAD_SIZE"
        }
        val result = ByteArray(HEADER_SIZE + payload.size + CHECKSUM_SIZE)
        result[0] = MAGIC
        result[1] = type
        result[2] = ((payload.size ushr 8) and 0xFF).toByte()
        result[3] = (payload.size and 0xFF).toByte()
        payload.copyInto(result, destinationOffset = HEADER_SIZE)
        result[result.lastIndex] = payloadChecksum(payload)
        return result
    }

    override fun equals(other: Any?): Boolean =
        other is SppFrame && type == other.type && payload.contentEquals(other.payload)

    override fun hashCode(): Int = 31 * type + payload.contentHashCode()

    companion object {
        const val MAGIC: Byte = 0xAA.toByte()
        const val MAX_PAYLOAD_SIZE = 16 * 1024
        private const val HEADER_SIZE = 4
        private const val CHECKSUM_SIZE = 1

        /** Reads the next complete frame, skipping bytes before the frame magic. */
        fun readFrom(stream: InputStream): SppFrame {
            var current = stream.read()
            while (current != -1 && current.toByte() != MAGIC) current = stream.read()
            if (current == -1) throw EOFException("Stream closed before frame magic")

            val type = readRequired(stream, "type").toByte()
            val lengthHigh = readRequired(stream, "length high")
            val lengthLow = readRequired(stream, "length low")
            val length = (lengthHigh shl 8) or lengthLow
            if (length > MAX_PAYLOAD_SIZE) {
                throw IOException("Payload too large: $length > $MAX_PAYLOAD_SIZE")
            }

            val payload = ByteArray(length)
            var offset = 0
            while (offset < payload.size) {
                val count = stream.read(payload, offset, payload.size - offset)
                if (count == -1) throw EOFException("Stream closed in payload")
                if (count == 0) continue
                offset += count
            }

            val expectedChecksum = readRequired(stream, "checksum").toByte()
            if (expectedChecksum != payloadChecksum(payload)) throw IOException("Checksum mismatch")
            return SppFrame(type, payload)
        }

        private fun readRequired(stream: InputStream, field: String): Int =
            stream.read().also { if (it == -1) throw EOFException("Stream closed at $field") }

        private fun payloadChecksum(payload: ByteArray): Byte {
            var checksum = 0
            payload.forEach { checksum = checksum xor (it.toInt() and 0xFF) }
            return checksum.toByte()
        }
    }
}
