package io.github.daoheyan.btyport.spp

/**
 * 觸控資料封包
 */
class TouchPacket {
    var timestamp: Int = 0
    var contactCount: Byte = 0
    val contacts = mutableListOf<Contact>()

    class Contact(
        var id: Byte,
        var state: Byte, // 0=down, 1=move, 2=up, 3=cancel
        var x: Short,    // 0-10000
        var y: Short,    // 0-10000
        var pressure: Byte = 128.toByte()
    )

    fun toByteArray(): ByteArray {
        // Timestamp (4) + ContactCount (1) + Contacts (7 * count)
        val actualContactCount = contacts.size
        require(actualContactCount <= 255) { "Too many contacts: $actualContactCount" }
        val size = 5 + (actualContactCount * 7)
        val result = ByteArray(size)
        
        result[0] = ((timestamp shr 24) and 0xFF).toByte()
        result[1] = ((timestamp shr 16) and 0xFF).toByte()
        result[2] = ((timestamp shr 8) and 0xFF).toByte()
        result[3] = (timestamp and 0xFF).toByte()
        contactCount = actualContactCount.toByte()
        result[4] = contactCount
        
        var offset = 5
        for (c in contacts) {
            result[offset++] = c.id
            result[offset++] = c.state
            result[offset++] = ((c.x.toInt() shr 8) and 0xFF).toByte()
            result[offset++] = (c.x.toInt() and 0xFF).toByte()
            result[offset++] = ((c.y.toInt() shr 8) and 0xFF).toByte()
            result[offset++] = (c.y.toInt() and 0xFF).toByte()
            result[offset++] = c.pressure
        }
        return result
    }
}
