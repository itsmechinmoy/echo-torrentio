package dev.brahmkshatriya.echo.extension

import dev.brahmkshatriya.echo.extension.torrent.bdecode
import dev.brahmkshatriya.echo.extension.torrent.bencode
import dev.brahmkshatriya.echo.extension.torrent.sha1
import kotlin.test.Test
import kotlin.test.assertEquals

class TorrentTest {
    @Test
    fun hashes() {
        assertEquals(
            "a9993e364706816aba3e25717850c26c9cd0d89d",
            sha1("abc".encodeToByteArray()).joinToString("") {
                (it.toInt() and 0xFF).toString(16).padStart(2, '0')
            },
        )
    }

    @Test
    fun encodesBencode() {
        val encoded = bencode(mapOf("b" to listOf(1, 2), "a" to "x")).decodeToString()

        assertEquals("d1:a1:x1:bli1ei2eee", encoded)
        assertEquals(setOf("a", "b"), (bdecode(encoded.encodeToByteArray()) as Map<*, *>).keys)
    }
}
