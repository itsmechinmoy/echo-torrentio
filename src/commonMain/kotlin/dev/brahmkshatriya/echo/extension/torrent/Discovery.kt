package dev.brahmkshatriya.echo.extension.torrent

import kotlin.random.Random
import kotlinx.coroutines.withTimeoutOrNull

/** Asks an HTTP or UDP tracker for peers. */
internal suspend fun announce(
    net: TorrentNet,
    tracker: String,
    infoHash: ByteArray,
    peerId: ByteArray,
): List<PeerAddress> = when {
    tracker.startsWith("udp://") -> announceUdp(net, tracker, infoHash, peerId)
    tracker.startsWith("http") -> {
        val separator = if ('?' in tracker) '&' else '?'
        val url = "$tracker${separator}info_hash=${percent(infoHash)}&peer_id=${percent(peerId)}" +
            "&port=6881&uploaded=0&downloaded=0&left=1&compact=1&numwant=100&event=started"
        val body = withTimeoutOrNull(10_000) { net.httpGet(url) }
        val peers = body?.let { (bdecode(it) as? Map<*, *>)?.get("peers") as? ByteArray }
        peers?.let { compactPeers(it) }.orEmpty()
    }
    else -> emptyList()
}

private fun percent(bytes: ByteArray): String = bytes.joinToString("") {
    "%" + (it.toInt() and 0xFF).toString(16).padStart(2, '0')
}

private suspend fun announceUdp(
    net: TorrentNet,
    tracker: String,
    infoHash: ByteArray,
    peerId: ByteArray,
): List<PeerAddress> {
    val authority = tracker.removePrefix("udp://").substringBefore('/')
    val port = authority.substringAfterLast(':').toIntOrNull() ?: return emptyList()
    val address = PeerAddress(authority.substringBeforeLast(':'), port)
    val socket = net.udp()
    try {
        return withTimeoutOrNull(10_000) {
            val transaction = Random.nextInt()
            socket.send(0x41727101980L.bytes() + 0.bytes() + transaction.bytes(), address)
            val connected = socket.receive()
            if (connected.size < 16 || connected.int(0) != 0 || connected.int(4) != transaction) {
                return@withTimeoutOrNull emptyList()
            }
            val request = connected.copyOfRange(8, 16) + 1.bytes() + transaction.bytes() +
                infoHash + peerId +
                0L.bytes() + 1L.bytes() + 0L.bytes() + // downloaded, left, uploaded
                2.bytes() + 0.bytes() + Random.nextInt().bytes() + (-1).bytes() +
                byteArrayOf(0x1A, 0xE1.toByte())
            socket.send(request, address)
            val response = socket.receive()
            if (response.size < 20 || response.int(0) != 1) emptyList()
            else compactPeers(response, from = 20)
        }.orEmpty()
    } finally {
        socket.close()
    }
}

/** A small iterative DHT get_peers lookup (BEP 5), for torrents whose trackers are dead. */
internal suspend fun dhtLookup(
    net: TorrentNet,
    bootstrap: List<PeerAddress>,
    infoHash: ByteArray,
    onPeers: suspend (List<PeerAddress>) -> Unit,
) {
    val id = Random.nextBytes(20)
    val pending = ArrayDeque(bootstrap)
    val seen = bootstrap.toMutableSet()
    val socket = net.udp()
    try {
        repeat(40) {
            if (pending.isEmpty()) return
            repeat(minOf(8, pending.size)) {
                val query = mapOf(
                    "t" to "gp",
                    "y" to "q",
                    "q" to "get_peers",
                    "a" to mapOf("id" to id, "info_hash" to infoHash),
                )
                runCatching { socket.send(bencode(query), pending.removeFirst()) }
            }
            while (true) {
                val packet = withTimeoutOrNull(1_500) { socket.receive() } ?: break
                val reply = runCatching { bdecode(packet) as Map<*, *> }.getOrNull() ?: continue
                val result = reply["r"] as? Map<*, *> ?: continue
                val values = (result["values"] as? List<*>)
                    ?.filterIsInstance<ByteArray>()
                    ?.flatMap { compactPeers(it) }
                if (!values.isNullOrEmpty()) onPeers(values)
                val nodes = result["nodes"] as? ByteArray ?: continue
                for (offset in 0..nodes.size - 26 step 26) {
                    val node = compactPeers(nodes.copyOfRange(offset + 20, offset + 26)).firstOrNull()
                    // Newest nodes first: they are closer to the hash than earlier ones.
                    if (node != null && seen.size < 1_000 && seen.add(node)) pending.addFirst(node)
                }
            }
        }
    } finally {
        socket.close()
    }
}
