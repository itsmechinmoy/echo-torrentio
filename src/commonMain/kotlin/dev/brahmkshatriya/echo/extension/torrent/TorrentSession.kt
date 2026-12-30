package dev.brahmkshatriya.echo.extension.torrent

import kotlin.random.Random
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

internal class TorrentFile(val name: String, val offset: Long, val length: Long)

private class Meta(val pieceLength: Int, val hashes: ByteArray, val files: List<TorrentFile>) {
    val pieceCount = hashes.size / 20
    val totalLength = files.sumOf { it.length }
    fun pieceSize(index: Int): Int =
        minOf(pieceLength.toLong(), totalLength - index.toLong() * pieceLength).toInt()
}

private const val BLOCK = 16 * 1024
private const val PIPELINE = 24
private const val WORKERS = 40

/**
 * Downloads one file of a torrent, in playback order, keeping pieces in memory.
 * Download only: it does not seed, and has no encryption or uTP.
 */
internal class TorrentSession(
    val infoHash: ByteArray,
    private val fileIndex: Int?,
    private val trackers: List<String>,
    private val net: TorrentNet,
    private val dhtBootstrap: List<PeerAddress>,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val cacheBytes: Long = 96L * 1024 * 1024,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val peerId = "-EC0100-".encodeToByteArray() + Random.nextBytes(12)
    private val peers = Channel<PeerAddress>(Channel.UNLIMITED)
    private val knownPeers = mutableSetOf<PeerAddress>()
    private val meta = CompletableDeferred<Meta>()

    private val mutex = Mutex()
    private val pieces = mutableMapOf<Int, ByteArray>()
    private val claims = mutableMapOf<Int, Int>()
    private val cursors = mutableMapOf<Int, Int>() // reader id -> piece it needs next
    private val changes = MutableStateFlow(0)
    private var nextReader = 0

    fun start() {
        scope.launch {
            while (true) {
                trackers.forEach { tracker ->
                    launch {
                        runCatching { addPeers(announce(net, tracker, infoHash, peerId)) }
                    }
                }
                launch { runCatching { dhtLookup(net, dhtBootstrap, infoHash, ::addPeers) } }
                delay(60_000)
                mutex.withLock { knownPeers.clear() } // let failed peers be retried
            }
        }
        repeat(WORKERS) {
            scope.launch { for (peer in peers) runCatching { talkTo(peer) } }
        }
    }

    fun stop() {
        scope.cancel()
        peers.close()
    }

    private suspend fun addPeers(found: List<PeerAddress>) {
        mutex.withLock { found.filter { knownPeers.add(it) } }.forEach { peers.trySend(it) }
    }

    /** Waits for the metadata and returns the file that will be played. */
    suspend fun file(): TorrentFile = selected(meta.await())

    private fun selected(info: Meta): TorrentFile =
        fileIndex?.let { info.files.getOrNull(it) } ?: info.files.maxBy { it.length }

    // ---- reading ----

    suspend fun openReader(): Int = mutex.withLock { nextReader++ }

    suspend fun closeReader(reader: Int) {
        mutex.withLock { cursors.remove(reader) }
    }

    /** Returns up to [max] bytes at [position] of the selected file, waiting for the download. */
    suspend fun read(reader: Int, position: Long, max: Int): ByteArray {
        val info = meta.await()
        val absolute = selected(info).offset + position
        val piece = (absolute / info.pieceLength).toInt()
        val start = (absolute % info.pieceLength).toInt()
        return withTimeoutOrNull(120_000) {
            var result: ByteArray? = null
            while (result == null) {
                val version = changes.value
                val data = mutex.withLock {
                    cursors[reader] = piece
                    pieces[piece]
                }
                if (data != null) result = data.copyOfRange(start, minOf(data.size, start + max))
                else changes.first { it != version }
            }
            result
        } ?: error("Torrent stalled: no peer sent the needed data")
    }

    // ---- piece selection ----

    private fun windows(info: Meta): Set<Int> {
        val file = selected(info)
        val first = (file.offset / info.pieceLength).toInt()
        val last = ((file.offset + file.length - 1) / info.pieceLength).toInt()
        val window = maxOf(4, (24 * 1024 * 1024) / info.pieceLength)
        val heads = cursors.values.toList().ifEmpty { listOf(first) }
        return buildSet {
            heads.forEach { add(it) }
            add(first)
            add(last) // containers often keep their index at the end
            for (step in 1 until window) heads.forEach { if (it + step <= last) add(it + step) }
        }
    }

    private suspend fun claim(info: Meta, has: (Int) -> Boolean): Int? = mutex.withLock {
        val urgent = cursors.values.flatMap { listOf(it, it + 1) }.toSet()
        val wanted = windows(info).filter { it < info.pieceCount && it !in pieces && has(it) }
        // Urgent pieces may be fetched from several peers so that one slow peer cannot stall playback.
        val choice = wanted.firstOrNull { it in urgent && (claims[it] ?: 0) < 3 }
            ?: wanted.firstOrNull { it !in claims }
        choice?.also { claims[it] = (claims[it] ?: 0) + 1 }
    }

    private suspend fun release(piece: Int) = mutex.withLock {
        val count = (claims[piece] ?: 1) - 1
        if (count <= 0) claims.remove(piece) else claims[piece] = count
        Unit
    }

    private suspend fun store(info: Meta, index: Int, data: ByteArray): Boolean {
        val expected = info.hashes.copyOfRange(index * 20, index * 20 + 20)
        if (!sha1(data).contentEquals(expected)) return false
        mutex.withLock {
            pieces[index] = data
            val limit = maxOf(8L, cacheBytes / info.pieceLength).toInt()
            if (pieces.size > limit) {
                val keep = windows(info)
                pieces.keys.filter { it !in keep }.take(pieces.size - limit).forEach(pieces::remove)
            }
        }
        changes.value++
        return true
    }

    // ---- peer wire protocol ----

    private suspend fun talkTo(address: PeerAddress) {
        val connection = withTimeoutOrNull(7_000) { net.tcp(address) } ?: return
        var current: Int? = null
        try {
            coroutineScope {
                val reserved = ByteArray(8).also { it[5] = 0x10 } // extension protocol
                connection.write(
                    byteArrayOf(19) + "BitTorrent protocol".encodeToByteArray() +
                        reserved + infoHash + peerId
                )
                val reply = withTimeoutOrNull(10_000) { connection.read(68) } ?: error("No handshake")
                require(reply.copyOfRange(28, 48).contentEquals(infoHash)) { "Wrong torrent" }
                if (reply[25].toInt() and 0x10 != 0) {
                    connection.message(20, byteArrayOf(0) + bencode(mapOf("m" to mapOf("ut_metadata" to 1))))
                }

                val inbox = Channel<ByteArray>(8)
                val reader = launch {
                    try {
                        while (true) {
                            val length = connection.read(4).int(0)
                            require(length in 0..(2 * 1024 * 1024)) { "Bad message length" }
                            if (length > 0) inbox.send(connection.read(length))
                        }
                    } catch (e: Exception) {
                        inbox.close(e)
                    }
                }

                var choked = true
                var interested = false
                var bitfield = ByteArray(0)
                val haves = mutableSetOf<Int>()
                var metadata = ByteArray(0)
                var metadataSize = 0
                var utMetadata = 0
                var buffer = ByteArray(0)
                var requested = 0
                var received = mutableSetOf<Int>()
                var lastData = TimeSource.Monotonic.markNow()

                fun has(i: Int) = i in haves ||
                    (i / 8 < bitfield.size && bitfield[i / 8].toInt() and (0x80 ushr (i % 8)) != 0)

                suspend fun drop() {
                    current?.let { release(it) }
                    current = null
                }

                suspend fun request(info: Meta) {
                    val piece = current ?: return
                    val size = info.pieceSize(piece)
                    while (requested < size && requested / BLOCK - received.size < PIPELINE) {
                        connection.message(
                            6,
                            piece.bytes() + requested.bytes() + minOf(BLOCK, size - requested).bytes(),
                        )
                        requested += BLOCK
                    }
                }

                while (true) {
                    val result = withTimeoutOrNull(1_000) { inbox.receiveCatching() }
                    if (result != null) {
                        val message = result.getOrNull() ?: break
                        val body = message.copyOfRange(1, message.size)
                        when (message[0].toInt()) {
                            0 -> { choked = true; drop() }
                            1 -> { choked = false; lastData = TimeSource.Monotonic.markNow() }
                            4 -> haves.add(body.int(0))
                            5 -> bitfield = body
                            7 -> {
                                val info = meta.await()
                                val piece = body.int(0)
                                val begin = body.int(4)
                                val length = body.size - 8
                                if (piece == current && begin >= 0 && length > 0 &&
                                    begin + length <= buffer.size && received.add(begin)
                                ) {
                                    body.copyInto(buffer, begin, 8)
                                    lastData = TimeSource.Monotonic.markNow()
                                    if (received.size == (buffer.size + BLOCK - 1) / BLOCK) {
                                        val valid = store(info, piece, buffer)
                                        drop()
                                        require(valid) { "Peer sent corrupt data" }
                                    } else request(info)
                                }
                            }
                            20 -> if (body.isNotEmpty()) {
                                val decoder = BDecoder(body.copyOfRange(1, body.size))
                                val header = decoder.decode() as Map<*, *>
                                if (body[0].toInt() == 0) {
                                    val id = (header["m"] as? Map<*, *>)?.get("ut_metadata") as? Long
                                    val size = (header["metadata_size"] as? Long)?.toInt() ?: 0
                                    if (!meta.isCompleted && id != null && size in 1..(8 * 1024 * 1024)) {
                                        metadataSize = size
                                        connection.message(
                                            20,
                                            byteArrayOf(id.toByte()) + bencode(mapOf("msg_type" to 0, "piece" to 0)),
                                        )
                                        utMetadata = id.toInt()
                                        metadata = ByteArray(0)
                                    }
                                } else if (header["msg_type"] == 1L && metadataSize > 0 && !meta.isCompleted) {
                                    metadata += body.copyOfRange(1 + decoder.position, body.size)
                                    if (metadata.size < metadataSize) {
                                        val next = metadata.size / BLOCK
                                        connection.message(
                                            20,
                                            byteArrayOf(utMetadata.toByte()) +
                                                bencode(mapOf("msg_type" to 0, "piece" to next)),
                                        )
                                    } else {
                                        require(sha1(metadata).contentEquals(infoHash)) { "Bad metadata" }
                                        meta.complete(parseMeta(metadata))
                                        changes.value++
                                    }
                                }
                            }
                        }
                    }

                    if (meta.isCompleted) {
                        val info = meta.await()
                        if (!interested) {
                            connection.message(2)
                            interested = true
                        }
                        // Another peer may have finished an urgent piece first.
                        if (current != null && mutex.withLock { current in pieces }) drop()
                        if (current == null && !choked) {
                            current = claim(info, ::has)
                            current?.let {
                                buffer = ByteArray(info.pieceSize(it))
                                requested = 0
                                received = mutableSetOf()
                                lastData = TimeSource.Monotonic.markNow()
                                request(info)
                            }
                        }
                    }

                    val idle = lastData.elapsedNow().inWholeSeconds
                    val needsData = current != null || !meta.isCompleted || choked
                    if (needsData && idle > 20) break
                }
                reader.cancel()
                connection.close()
            }
        } finally {
            connection.close()
            current?.let { release(it) }
        }
    }

    private suspend fun TcpConnection.message(id: Int, payload: ByteArray = ByteArray(0)) =
        write((payload.size + 1).bytes() + byteArrayOf(id.toByte()) + payload)

    private fun parseMeta(data: ByteArray): Meta {
        val info = bdecode(data) as Map<*, *>
        val name = (info["name"] as ByteArray).decodeToString()
        var offset = 0L
        val files = (info["files"] as? List<*>)?.map { entry ->
            entry as Map<*, *>
            val path = (entry["path"] as List<*>).joinToString("/") { (it as ByteArray).decodeToString() }
            val length = entry["length"] as Long
            TorrentFile(path, offset, length).also { offset += length }
        } ?: listOf(TorrentFile(name, 0, info["length"] as Long))
        val pieceLength = (info["piece length"] as Long).toInt()
        val hashes = info["pieces"] as ByteArray
        require(pieceLength in BLOCK..(32 * 1024 * 1024) && hashes.size % 20 == 0 && files.isNotEmpty())
        return Meta(pieceLength, hashes, files)
    }
}
