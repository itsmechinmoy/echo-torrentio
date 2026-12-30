package dev.brahmkshatriya.echo.extension.torrent

internal fun ByteArray.int(offset: Int): Int =
    ((this[offset].toInt() and 0xFF) shl 24) or ((this[offset + 1].toInt() and 0xFF) shl 16) or
        ((this[offset + 2].toInt() and 0xFF) shl 8) or (this[offset + 3].toInt() and 0xFF)

internal fun Int.bytes(): ByteArray =
    byteArrayOf((this ushr 24).toByte(), (this ushr 16).toByte(), (this ushr 8).toByte(), toByte())

internal fun Long.bytes(): ByteArray = (this ushr 32).toInt().bytes() + toInt().bytes()

/** Parses compact 6-byte IPv4 peer entries. */
internal fun compactPeers(data: ByteArray, from: Int = 0): List<PeerAddress> =
    (from..data.size - 6 step 6).mapNotNull { i ->
        val host = (0..3).joinToString(".") { (data[i + it].toInt() and 0xFF).toString() }
        val port = ((data[i + 4].toInt() and 0xFF) shl 8) or (data[i + 5].toInt() and 0xFF)
        if (port == 0) null else PeerAddress(host, port)
    }

internal fun hexToBytes(hex: String): ByteArray {
    require(hex.length == 40) { "Invalid info hash" }
    return ByteArray(20) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

internal fun sha1(input: ByteArray): ByteArray {
    val h = intArrayOf(0x67452301, 0xEFCDAB89.toInt(), 0x98BADCFE.toInt(), 0x10325476, 0xC3D2E1F0.toInt())
    val padded = ByteArray(((input.size + 8) / 64 + 1) * 64)
    input.copyInto(padded)
    padded[input.size] = 0x80.toByte()
    (input.size * 8L).bytes().copyInto(padded, padded.size - 8)

    val w = IntArray(80)
    for (block in padded.indices step 64) {
        for (i in 0 until 16) w[i] = padded.int(block + i * 4)
        for (i in 16 until 80) w[i] = (w[i - 3] xor w[i - 8] xor w[i - 14] xor w[i - 16]).rotateLeft(1)
        var a = h[0]
        var b = h[1]
        var c = h[2]
        var d = h[3]
        var e = h[4]
        for (i in 0 until 80) {
            val f: Int
            val k: Int
            when {
                i < 20 -> { f = (b and c) or (b.inv() and d); k = 0x5A827999 }
                i < 40 -> { f = b xor c xor d; k = 0x6ED9EBA1 }
                i < 60 -> { f = (b and c) or (b and d) or (c and d); k = 0x8F1BBCDC.toInt() }
                else -> { f = b xor c xor d; k = 0xCA62C1D6.toInt() }
            }
            val t = a.rotateLeft(5) + f + e + k + w[i]
            e = d
            d = c
            c = b.rotateLeft(30)
            b = a
            a = t
        }
        h[0] += a
        h[1] += b
        h[2] += c
        h[3] += d
        h[4] += e
    }
    return h[0].bytes() + h[1].bytes() + h[2].bytes() + h[3].bytes() + h[4].bytes()
}
