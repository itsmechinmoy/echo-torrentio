package dev.brahmkshatriya.echo.extension.torrent

/** Strings are bytes; dictionary keys are decoded as text. */
internal class BDecoder(private val data: ByteArray) {
    var position = 0
        private set

    fun decode(depth: Int = 0): Any {
        require(depth < 32) { "Bencode nested too deeply" }
        return when (data[position].toInt().toChar()) {
            'i' -> {
                position++
                readUntil('e').toLong()
            }
            'l' -> {
                position++
                buildList { while (!atEnd()) add(decode(depth + 1)) }.also { position++ }
            }
            'd' -> {
                position++
                buildMap {
                    while (!atEnd()) {
                        val key = bytes().decodeToString()
                        put(key, decode(depth + 1))
                    }
                }.also { position++ }
            }
            else -> bytes()
        }
    }

    private fun atEnd() = data[position].toInt().toChar() == 'e'

    private fun bytes(): ByteArray {
        val length = readUntil(':').toInt()
        require(length >= 0 && position + length <= data.size) { "Bad string length" }
        return data.copyOfRange(position, position + length).also { position += length }
    }

    private fun readUntil(end: Char): String {
        val start = position
        while (data[position].toInt().toChar() != end) position++
        return data.decodeToString(start, position++)
    }
}

internal fun bdecode(data: ByteArray): Any = BDecoder(data).decode()

internal fun bencode(value: Any): ByteArray = when (value) {
    is Int, is Long -> "i${value}e".encodeToByteArray()
    is String -> bencode(value.encodeToByteArray())
    is ByteArray -> "${value.size}:".encodeToByteArray() + value
    is List<*> -> value.fold("l".encodeToByteArray()) { out, item -> out + bencode(item!!) } +
        "e".encodeToByteArray()
    is Map<*, *> -> value.entries.sortedBy { it.key as String }
        .fold("d".encodeToByteArray()) { out, (k, v) -> out + bencode(k as String) + bencode(v!!) } +
        "e".encodeToByteArray()
    else -> error("Cannot bencode $value")
}
