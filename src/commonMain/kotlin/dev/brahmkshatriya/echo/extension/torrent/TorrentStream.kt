package dev.brahmkshatriya.echo.extension.torrent

import dev.brahmkshatriya.echo.models.ByteChunkReader
import dev.brahmkshatriya.echo.models.SeekableByteStream

/** Hands the downloading torrent to Echo's player, replacing the old local HTTP server. */
internal class TorrentStream(
    private val session: TorrentSession,
    override val contentLength: Long,
) : SeekableByteStream {
    override val seekable = true

    override suspend fun open(offset: Long, length: Long?): ByteChunkReader {
        val reader = session.openReader()
        val end = if (length == null) contentLength else minOf(contentLength, offset + length)
        return object : ByteChunkReader {
            private var position = offset

            override suspend fun read(maxBytes: Int): ByteArray? {
                if (position >= end) return null
                val max = minOf(maxBytes.toLong(), end - position).toInt()
                return session.read(reader, position, max).also { position += it.size }
            }

            override suspend fun close() = session.closeReader(reader)
        }
    }
}
