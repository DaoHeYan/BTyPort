package io.github.daoheyan.btyport.spp

internal object ProtocolFixtures {
    data class Frame(val name: String, val kind: String, val type: Byte, val payload: ByteArray, val wire: ByteArray)
    fun rows(file: String): List<List<String>> = checkNotNull(javaClass.getResourceAsStream("/$file")) {
        "Missing shared protocol fixture: $file"
    }.bufferedReader(Charsets.UTF_8).useLines { lines ->
        lines.filter { it.isNotBlank() && !it.startsWith('#') }.map { it.split('\t') }.toList()
    }
    fun hex(value: String): ByteArray = if (value == "-") byteArrayOf() else
        value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    fun names(value: String): List<String> = if (value == "-") emptyList() else value.split(',')
    val frames: Map<String, Frame> = rows("frames.tsv").associate { row ->
        require(row.size == 5)
        row[0] to Frame(row[0], row[1], row[2].toInt(16).toByte(), hex(row[3]), hex(row[4]))
    }
    fun frame(name: String): Frame = frames.getValue(name)
}
