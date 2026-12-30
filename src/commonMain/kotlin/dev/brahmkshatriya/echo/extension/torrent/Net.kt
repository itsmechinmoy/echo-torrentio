package dev.brahmkshatriya.echo.extension.torrent

internal data class PeerAddress(val host: String, val port: Int)

internal interface TcpConnection {
    suspend fun read(count: Int): ByteArray
    suspend fun write(data: ByteArray)
    fun close()
}

internal interface UdpConnection {
    suspend fun send(data: ByteArray, to: PeerAddress)
    suspend fun receive(): ByteArray
    fun close()
}

internal interface TorrentNet {
    suspend fun tcp(peer: PeerAddress): TcpConnection
    suspend fun udp(): UdpConnection
    /** Returns the body of a successful GET, or null. */
    suspend fun httpGet(url: String): ByteArray?
}
