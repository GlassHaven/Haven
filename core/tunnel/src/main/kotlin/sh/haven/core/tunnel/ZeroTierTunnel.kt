package sh.haven.core.tunnel

import sh.haven.core.zerotier.ZeroTierNode
import sh.haven.core.zerotier.ZeroTierStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.Executors

/** The adapter owns only Haven-facing contracts. No kernel socket ever dials an overlay peer. */
internal class ZeroTierTunnel(private val node: ZeroTierNode) : ProcessBoundTunnel {
    private var proxy: LocalProxy? = null
    private var closed = false
    override val isDead get() = node.isDead
    override fun localAddress(): String = node.localAddress
    override fun dial(host: String, port: Int, timeoutMs: Int): TunneledConnection =
        Connection(node.dial(host, port, timeoutMs))

    private class Connection(val stream: ZeroTierStream) : TunneledConnection {
        override val inputStream get() = stream.inputStream
        override val outputStream get() = stream.outputStream
        override val remoteAddress get() = stream.remoteAddress
        override fun setSoTimeoutMs(timeoutMs: Int) { stream.timeoutMs = timeoutMs }
        override fun close() = stream.close()
    }

    override fun listenTcp(port: Int): TunneledServerSocket = object : TunneledServerSocket {
        private val listener = node.listen(port)
        override fun accept(): TunneledConnection = Connection(listener.accept())
        override fun close() = listener.close()
    }

    override fun listenUdp(): TunneledDatagramSocket = object : TunneledDatagramSocket {
        private val socket = node.datagrams()
        override fun send(data: ByteArray, host: String, port: Int) = socket.send(data, host, port)
        override fun receive(buf: ByteArray, timeoutMs: Int): ReceivedPacket? =
            socket.receive(buf, timeoutMs)?.let { ReceivedPacket(it.length, it.host, it.port) }
        override fun close() = socket.close()
    }

    @Synchronized
    override fun socksAddress(): InetSocketAddress {
        if (closed) throw SocketException("ZeroTier tunnel closed")
        return (proxy ?: LocalProxy().also { proxy = it }).address
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try {
            proxy?.close()
        } finally {
            node.close()
        }
    }

    /** Only FFI clients need an OS socket. Bound the number of local clients and
     * close even those still waiting for their first handshake byte on teardown. */
    private inner class LocalProxy {
        private val server = ServerSocket(0, 16, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        val address = server.localSocketAddress as InetSocketAddress
        private val clients = mutableSetOf<Socket>()
        private val workers = Executors.newCachedThreadPool { task ->
            Thread(task, "ZeroTier-SOCKS").apply { isDaemon = true }
        }

        init {
            workers.execute {
                while (!server.isClosed) {
                    val client = try { server.accept() } catch (_: IOException) { break }
                    synchronized(clients) {
                        if (server.isClosed || clients.size >= 16) {
                            client.close()
                        } else {
                            clients.add(client)
                            workers.execute { serve(client) }
                        }
                    }
                }
            }
        }

        private fun serve(client: Socket) {
            try {
                client.use {
                    it.soTimeout = 10_000
                    val input = it.getInputStream()
                    val output = it.getOutputStream()
                    serveSocks5Connect(it, input, output, { host, port -> Connection(node.dial(host, port, 30_000)) }, allowDomainNames = false, bridge = { remote ->
                        synchronized(clients) {
                            if (server.isClosed) return@serveSocks5Connect
                            workers.execute {
                                try {
                                    input.copyTo(remote.outputStream)
                                    // A client may send FIN and still be waiting for its reply.
                                    remote.stream.shutdownOutput()
                                } catch (_: IOException) {
                                    remote.close()
                                }
                            }
                        }
                        remote.inputStream.copyTo(output)
                    })
                }
            } catch (_: IOException) {
                // A disconnected client or failed tunnel affects this relay only.
            } finally {
                synchronized(clients) { clients.remove(client) }
            }
        }

        fun close() {
            server.close()
            synchronized(clients) {
                clients.forEach { it.close() }
            }
            workers.shutdownNow()
        }
    }
}
