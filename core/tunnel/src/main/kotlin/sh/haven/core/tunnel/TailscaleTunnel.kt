package sh.haven.core.tunnel

import sh.haven.rclone.binding.tsbridge.Conn as NativeConn
import sh.haven.rclone.binding.tsbridge.Listener as NativeListener
import sh.haven.rclone.binding.tsbridge.Tsbridge
import sh.haven.rclone.binding.tsbridge.TunnelHandle as NativeHandle
import sh.haven.rclone.binding.tsbridge.UDPConn as NativeUDPConn
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

internal interface TsNativeDevice : AutoCloseable {
    fun dial(host: String, port: Long, timeoutMs: Long): TsNativeConn
    fun listenUdp(): TsNativeUdpConn
    fun startSocksListener(): Long
    fun listenTcp(port: Long): TsNativeListener
    fun localAddress(): String
}

internal interface TsNativeConn : AutoCloseable {
    fun read(size: Long): ByteArray?
    fun write(data: ByteArray)
    fun remoteAddrHost(): String
    fun setDeadlineMs(timeoutMs: Long) {}
    override fun close()
}

internal interface TsNativeListener : AutoCloseable {
    fun accept(): TsNativeConn
    override fun close()
}

internal class TsUdpPacket(
    val data: ByteArray?,
    val fromHost: String?,
    val fromPort: Int,
)

internal interface TsNativeUdpConn : AutoCloseable {
    fun readFrom(size: Long, timeoutMs: Long): TsUdpPacket?
    fun writeTo(data: ByteArray, host: String, port: Long)
    override fun close()
}

private object GomobileTsNative {
    fun start(authKey: String, stateDir: String, hostname: String, controlURL: String, exitNodeID: String): TsNativeDevice {
        val handle: NativeHandle = Tsbridge.startTunnel(authKey, stateDir, hostname, controlURL, exitNodeID)
        return object : TsNativeDevice {
            override fun dial(host: String, port: Long, timeoutMs: Long): TsNativeConn =
                TsConnBinding(handle.dial(host, port, timeoutMs))

            override fun listenUdp(): TsNativeUdpConn = TsUdpBinding(handle.listenUDP())

            override fun startSocksListener(): Long = handle.startSocksListener()

            override fun listenTcp(port: Long): TsNativeListener =
                TsListenerBinding(handle.listenTCP(port))

            override fun localAddress(): String = handle.localAddress()

            override fun close() {
                handle.close()
            }
        }
    }
}

private class TsConnBinding(private val conn: NativeConn) : TsNativeConn {
    override fun read(size: Long): ByteArray? = conn.read(size)
    override fun write(data: ByteArray) {
        conn.write(data)
    }
    override fun remoteAddrHost(): String = conn.remoteAddrHost()
    override fun setDeadlineMs(timeoutMs: Long) {
        conn.setDeadlineMs(timeoutMs)
    }
    override fun close() {
        conn.close()
    }
}

private class TsListenerBinding(private val ln: NativeListener) : TsNativeListener {
    override fun accept(): TsNativeConn = TsConnBinding(ln.accept())
    override fun close() {
        ln.close()
    }
}

private class TsUdpBinding(private val udp: NativeUDPConn) : TsNativeUdpConn {
    override fun readFrom(size: Long, timeoutMs: Long): TsUdpPacket? {
        val r = udp.readFrom(size, timeoutMs) ?: return null
        return TsUdpPacket(r.data, r.fromHost, r.fromPort.toInt())
    }
    override fun writeTo(data: ByteArray, host: String, port: Long) {
        udp.writeTo(data, host, port)
    }
    override fun close() {
        udp.close()
    }
}

/**
 * [Tunnel] implementation backed by Tailscale's `tsnet` library via the
 * gomobile-bound `tsbridge` package (co-located in rclone-android's Go
 * module alongside wgbridge + rcbridge — see
 * rclone-android/go/tsbridge/).
 *
 * Construction blocks until the tailnet connection is established (up to
 * 30 seconds enforced on the Go side) — call on a background dispatcher.
 *
 * Unlike WireGuard's config blob, Tailscale auth is an authkey that's
 * only consumed on first use; persistent node state lives in [stateDir]
 * and is reused on subsequent starts of the same [TunnelConfig], so the
 * authkey stays valid for its configured lifetime in the admin console.
 *
 * [controlURL] points at a self-hosted Headscale (or other compatible)
 * coordination server; empty keeps the default controlplane.tailscale.com.
 *
 * [exitNodeID] selects a tailnet exit node for the tunnel's non-tailnet
 * traffic (#985); empty routes direct. The Go side re-applies the
 * preference on every start (set or clear), so editing the field takes
 * effect on the next connect — there is no live reconfigure.
 */
class TailscaleTunnel internal constructor(
    private val native: TsNativeDevice,
) : Tunnel {

    internal constructor(
        authKey: String,
        stateDir: File,
        hostname: String,
        controlURL: String = "",
        exitNodeID: String = "",
    ) : this(
        native = try {
            GomobileTsNative.start(authKey, stateDir.absolutePath, hostname, controlURL, exitNodeID)
        } catch (e: Exception) {
            throw IOException("Failed to start Tailscale tunnel: ${e.message}", e)
        },
    )

    @Volatile
    private var socksCached: InetSocketAddress? = null

    override fun dial(host: String, port: Int, timeoutMs: Int): TunneledConnection {
        val conn = try {
            native.dial(host, port.toLong(), timeoutMs.toLong())
        } catch (e: Exception) {
            throw IOException("Tailscale dial $host:$port failed: ${e.message}", e)
        }
        return TailscaleConnection(conn)
    }

    override fun listenUdp(): TunneledDatagramSocket? {
        val udp = try {
            native.listenUdp()
        } catch (e: Exception) {
            throw IOException("Tailscale listenUDP failed: ${e.message}", e)
        }
        return TailscaleDatagramSocket(udp)
    }

    override fun socksAddress(): InetSocketAddress? {
        socksCached?.let { return it }
        return synchronized(this) {
            socksCached?.let { return@synchronized it }
            val port = try {
                native.startSocksListener().toInt()
            } catch (e: Exception) {
                throw IOException("Tailscale SOCKS5 listener failed: ${e.message}", e)
            }
            InetSocketAddress("127.0.0.1", port).also { socksCached = it }
        }
    }

    override fun listenTcp(port: Int): TunneledServerSocket? {
        val ln = try {
            native.listenTcp(port.toLong())
        } catch (e: Exception) {
            throw IOException("Tailscale listenTCP $port failed: ${e.message}", e)
        }
        return TailscaleTunneledServerSocket(ln)
    }

    override fun localAddress(): String? =
        runCatching { native.localAddress() }.getOrNull()?.takeIf { it.isNotBlank() }

    override fun close() {
        try {
            native.close()
        } catch (_: Throwable) {
            // Best-effort teardown.
        }
    }
}

private class TailscaleTunneledServerSocket(
    private val ln: TsNativeListener,
) : TunneledServerSocket {

    override fun accept(): TunneledConnection {
        val conn = try {
            ln.accept()
        } catch (e: Exception) {
            throw IOException("Tailscale accept failed: ${e.message}", e)
        }
        return TailscaleConnection(conn)
    }

    override fun close() {
        try {
            ln.close()
        } catch (_: Throwable) { /* idempotent */ }
    }
}

/**
 * Wraps a native [TsNativeConn] as [TunneledConnection]. Mirrors the
 * WireGuard wrapper — gomobile copies `[]byte` across the JNI boundary,
 * so `Conn.read(size)` returns a fresh slice each call and we copy into
 * the caller's buffer in the [InputStream] shim.
 */
private class TailscaleConnection(
    private val conn: TsNativeConn,
) : TunneledConnection {

    override val remoteAddress: String?
        get() = runCatching { conn.remoteAddrHost() }.getOrNull()?.takeIf { it.isNotBlank() }

    override fun setSoTimeoutMs(timeoutMs: Int) {
        runCatching { conn.setDeadlineMs(timeoutMs.toLong()) }
    }

    override val inputStream: InputStream = object : InputStream() {
        private var eof = false

        override fun read(): Int {
            val single = ByteArray(1)
            val n = read(single, 0, 1)
            return if (n == -1) -1 else single[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (eof) return -1
            if (len == 0) return 0
            val bytes = try {
                conn.read(len.toLong())
            } catch (e: Exception) {
                if (isTunnelTimeoutException(e)) {
                    throw SocketTimeoutException(e.message ?: "Tailscale read timed out")
                }
                eof = true
                return -1
            }
            if (bytes == null || bytes.isEmpty()) {
                eof = true
                return -1
            }
            val n = minOf(bytes.size, len)
            System.arraycopy(bytes, 0, b, off, n)
            return n
        }
    }

    override val outputStream: OutputStream = object : OutputStream() {
        override fun write(b: Int) {
            write(byteArrayOf((b and 0xFF).toByte()), 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            val slice = if (off == 0 && len == b.size) b else b.copyOfRange(off, off + len)
            try {
                conn.write(slice)
            } catch (e: Exception) {
                throw IOException("Tailscale write failed: ${e.message}", e)
            }
        }
    }

    override fun close() {
        try {
            conn.close()
        } catch (_: Throwable) { /* idempotent */ }
    }
}

private class TailscaleDatagramSocket(
    private val udp: TsNativeUdpConn,
) : TunneledDatagramSocket {

    override fun send(data: ByteArray, host: String, port: Int) {
        try {
            udp.writeTo(data, host, port.toLong())
        } catch (e: Exception) {
            throw IOException("Tailscale UDP writeTo $host:$port failed: ${e.message}", e)
        }
    }

    override fun receive(buf: ByteArray, timeoutMs: Int): ReceivedPacket? {
        val result = try {
            udp.readFrom(buf.size.toLong(), timeoutMs.toLong())
        } catch (e: Exception) {
            if (isTunnelTimeoutException(e)) return null
            throw IOException("Tailscale UDP readFrom failed: ${e.message}", e)
        }
        if (result == null) return null
        val bytes = result.data ?: return null
        val n = minOf(bytes.size, buf.size)
        System.arraycopy(bytes, 0, buf, 0, n)
        return ReceivedPacket(
            length = n,
            srcHost = result.fromHost ?: "",
            srcPort = result.fromPort,
        )
    }

    override fun close() {
        try {
            udp.close()
        } catch (_: Throwable) { /* idempotent */ }
    }
}
