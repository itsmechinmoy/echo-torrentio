package dev.brahmkshatriya.echo.extension.torrent

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsBytes
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.Datagram
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.core.buildPacket
import io.ktor.utils.io.core.writeFully
import io.ktor.utils.io.readByteArray
import io.ktor.utils.io.writeFully
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.io.readByteArray

internal class KtorNet(private val http: HttpClient) : TorrentNet {
    private val selector by lazy { SelectorManager(Dispatchers.Default) }

    override suspend fun tcp(peer: PeerAddress): TcpConnection {
        val socket = aSocket(selector).tcp().connect(peer.host, peer.port)
        val input = socket.openReadChannel()
        val output = socket.openWriteChannel(autoFlush = false)
        return object : TcpConnection {
            override suspend fun read(count: Int): ByteArray = input.readByteArray(count)
            override suspend fun write(data: ByteArray) {
                output.writeFully(data)
                output.flush()
            }
            override fun close() = socket.close()
        }
    }

    override suspend fun udp(): UdpConnection {
        val socket = aSocket(selector).udp().bind(InetSocketAddress("0.0.0.0", 0))
        return object : UdpConnection {
            override suspend fun send(data: ByteArray, to: PeerAddress) {
                socket.send(Datagram(buildPacket { writeFully(data) }, InetSocketAddress(to.host, to.port)))
            }
            override suspend fun receive(): ByteArray = socket.receive().packet.readByteArray()
            override fun close() = socket.close()
        }
    }

    override suspend fun httpGet(url: String): ByteArray? = try {
        val response = http.get(url)
        if (response.status.value in 200..299) response.bodyAsBytes() else null
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}
