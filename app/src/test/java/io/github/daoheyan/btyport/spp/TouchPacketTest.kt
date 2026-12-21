package io.github.daoheyan.btyport.spp

import org.junit.Assert.assertEquals
import org.junit.Test

/** [TouchPacket] 序列化：timestamp(4) + contactCount(1) + 每個 contact 7 bytes。 */
class TouchPacketTest {

    @Test
    fun emptyPacket_isHeaderOnly() {
        val bytes = TouchPacket().apply { timestamp = 0x01020304 }.toByteArray()
        assertEquals(5, bytes.size)
        // timestamp big-endian
        assertEquals(0x01.toByte(), bytes[0])
        assertEquals(0x02.toByte(), bytes[1])
        assertEquals(0x03.toByte(), bytes[2])
        assertEquals(0x04.toByte(), bytes[3])
        assertEquals(0x00.toByte(), bytes[4]) // contactCount
    }

    @Test
    fun singleContact_layout() {
        val bytes = TouchPacket().apply {
            timestamp = 0
            contacts.add(
                TouchPacket.Contact(
                    id = 1,
                    state = 4,
                    x = 0x1234,
                    y = 0x5678,
                    pressure = 100,
                )
            )
        }.toByteArray()

        assertEquals(5 + 7, bytes.size)
        assertEquals(1.toByte(), bytes[4]) // contactCount 由 toByteArray 依 contacts.size 填入
        assertEquals(1.toByte(), bytes[5]) // id
        assertEquals(4.toByte(), bytes[6]) // state
        assertEquals(0x12.toByte(), bytes[7]) // x hi
        assertEquals(0x34.toByte(), bytes[8]) // x lo
        assertEquals(0x56.toByte(), bytes[9]) // y hi
        assertEquals(0x78.toByte(), bytes[10]) // y lo
        assertEquals(100.toByte(), bytes[11]) // pressure
    }

    @Test
    fun contactCount_reflectsListSize() {
        val bytes = TouchPacket().apply {
            repeat(3) { contacts.add(TouchPacket.Contact(id = it.toByte(), state = 4, x = 0, y = 0)) }
        }.toByteArray()
        assertEquals(5 + 3 * 7, bytes.size)
        assertEquals(3.toByte(), bytes[4])
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsMoreThan255Contacts() {
        TouchPacket().apply {
            repeat(256) { contacts.add(TouchPacket.Contact(id = 0, state = 4, x = 0, y = 0)) }
        }.toByteArray()
    }
}
