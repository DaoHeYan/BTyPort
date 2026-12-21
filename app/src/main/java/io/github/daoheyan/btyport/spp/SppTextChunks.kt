package io.github.daoheyan.btyport.spp

/** Respect both the negotiated UTF-8 byte limit and the existing Helper's UTF-16 limit. */
internal object SppTextChunks {
    fun split(text: String, maxBytes: Int): List<ByteArray> {
        require(maxBytes > 0)
        val chunks = mutableListOf<ByteArray>()
        var start = 0
        var end = 0
        var bytes = 0
        while (end < text.length) {
            val cp = text.codePointAt(end)
            val units = Character.charCount(cp)
            val size = when {
                cp <= 0x7f -> 1
                cp <= 0x7ff -> 2
                cp <= 0xffff -> 3
                else -> 4
            }
            require(size <= maxBytes) { "Peer payload limit cannot hold a Unicode character" }
            if (bytes + size > maxBytes || end - start + units > 4096) {
                chunks += text.substring(start, end).toByteArray(Charsets.UTF_8)
                start = end
                bytes = 0
            }
            bytes += size
            end += units
        }
        if (end > start) chunks += text.substring(start, end).toByteArray(Charsets.UTF_8)
        return chunks
    }
}
