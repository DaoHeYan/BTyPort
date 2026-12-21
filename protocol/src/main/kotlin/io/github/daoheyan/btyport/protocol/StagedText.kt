package io.github.daoheyan.btyport.protocol

import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger

/** Wire format shared by Android, Windows Helper, IBus and Fcitx. */
object StagedText {
    const val MAX_BYTES = 256 * 1024
    private val nextId = AtomicInteger(SecureRandom().nextInt())

    fun id(): Int = nextNonZeroId(nextId)

    internal fun nextNonZeroId(counter: AtomicInteger): Int =
        counter.updateAndGet { current -> if (current == -1) 1 else current + 1 }

    // FNV-1a 64-bit detects accidental corruption across frames; RFCOMM pairing provides auth.
    fun hash(bytes: ByteArray): Long {
        var value = -3750763034362895579L
        for (byte in bytes) value = (value xor (byte.toLong() and 0xff)) * 1099511628211L
        return value
    }

    fun frames(id: Int, chunks: List<ByteArray>): List<SppFrame> {
        val length = chunks.sumOf { it.size }
        require(length in 1..MAX_BYTES)
        val bytes = ByteArray(length)
        var offset = 0
        chunks.forEach { chunk ->
            chunk.copyInto(bytes, offset)
            offset += chunk.size
        }
        val result = mutableListOf<SppFrame>()
        result += SppFrame(
            SppFrameType.TEXT_BEGIN,
            ByteBuffer.allocate(16).putInt(id).putInt(length).putLong(hash(bytes)).array(),
        )
        offset = 0
        chunks.forEach { chunk ->
            result += SppFrame(
                SppFrameType.TEXT_CHUNK,
                ByteBuffer.allocate(8 + chunk.size).putInt(id).putInt(offset).put(chunk).array(),
            )
            offset += chunk.size
        }
        result += SppFrame(SppFrameType.TEXT_COMMIT, ByteBuffer.allocate(4).putInt(id).array())
        return result
    }
}
