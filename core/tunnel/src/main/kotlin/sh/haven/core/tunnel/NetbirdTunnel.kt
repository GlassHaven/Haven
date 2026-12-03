package sh.haven.core.tunnel

import sh.haven.rclone.binding.nbbridge.Conn as NativeConn
import sh.haven.rclone.binding.nbbridge.Listener as NativeListener
import sh.haven.rclone.binding.nbbridge.Nbbridge
import sh.haven.rclone.binding.nbbridge.TunnelHandle as NativeHandle
import sh.haven.rclone.binding.nbbridge.UDPConn as NativeUDPConn
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/**
 * [Tunnel] implementation backed by NetBird's `client/embed` library via
 * the gomobile-bound `nbbridge` package (rclone-android/go/nbbridge/).
 *
 * Construction blocks until the client has joined the network (up to 60
 * seconds on the Go side: a management handshake, a signal connection and
 * the first peer sync) — call on a background dispatcher.
 *
 * Auth is a setup key, consumed on first join; the peer's device identity
 * lives in [stateDir] (`config.json` + `state.json`) and is reused on
 * subsequent starts, so the key is not re-consumed. [managementURL]
 * points at a self-hosted NetBird management server; empty keeps the
 * hosted default. [rosenpass] enables NetBird's post-quantum Rosenpass
 * key exchange for this tunnel (#662); the bridge merges it into the
 * persisted config.json before the client starts.
 */
class NetbirdTunnel internal constructor(
    setupKey: String,
    stateDir: File,
    hostname: String,
    managementURL: String = "",
    rosenpass: Boolean = false,
    carrierSocksProxy: String? = null,
) : Tunnel {

    private val native: NativeHandle = try {
        val socks = carrierSocksProxy?.trim().orEmpty()
        if (socks.isNotEmpty()) {
            Nbbridge.startTunnelWithProxy(setupKey, stateDir.absolutePath, hostname, managementURL, socks, rosenpass)
        } else {
            Nbbridge.startTunnel(setupKey, stateDir.absolutePath, hostname, managementURL, rosenpass)
        }
    } catch (e: Exception) {
        throw IOException(netbirdStartFailureMessage(e.message, managementURL), e)
    }

    @Volatile
    private var socksCached: InetSocketAddress? = null

    override fun dial(host: String, port: Int, timeoutMs: Int): TunneledConnection {
        val conn = try {
            native.dial(host, port.toLong(), timeoutMs.toLong())
        } catch (e: Exception) {
            throw IOException("NetBird dial $host:$port failed: ${e.message}", e)
        }
        return NetbirdConnection(conn)
    }

    override fun listenUdp(): TunneledDatagramSocket? {
        val udp = try {
            native.listenUDP()
        } catch (e: Exception) {
            throw IOException("NetBird listenUDP failed: ${e.message}", e)
        }
        return NetbirdDatagramSocket(udp)
    }

    override fun socksAddress(): InetSocketAddress? {
        socksCached?.let { return it }
        return synchronized(this) {
            socksCached?.let { return@synchronized it }
            val port = try {
                native.startSocksListener().toInt()
            } catch (e: Exception) {
                throw IOException("NetBird SOCKS5 listener failed: ${e.message}", e)
            }
            InetSocketAddress("127.0.0.1", port).also { socksCached = it }
        }
    }

    override fun listenTcp(port: Int): TunneledServerSocket? {
        val ln = try {
            native.listenTCP(port.toLong())
        } catch (e: Exception) {
            throw IOException("NetBird listenTCP $port failed: ${e.message}", e)
        }
        return NetbirdTunneledServerSocket(ln)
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

    /**
     * Begin the NetBird SSH JWT OIDC device flow (#875). Returns the browser
     * verification URI and user code; open the URI, then call [waitSshAuth]
     * with the device code. The resulting JWT is the SSH password for a
     * NetBird SSH server.
     */
    fun startSshAuth(hint: String = "", timeoutMs: Int = 30_000): SshAuthInfo {
        val info = try {
            native.startSSHAuth(hint, timeoutMs.toLong())
        } catch (e: Exception) {
            throw IOException("NetBird SSH auth start failed: ${e.message}", e)
        }
        return SshAuthInfo(
            verificationUri = info.verificationURI,
            verificationUriComplete = info.verificationURIComplete,
            userCode = info.userCode,
            deviceCode = info.deviceCode,
            expiresIn = info.expiresIn,
        )
    }

    /** Block until the user completes the browser auth, returning the JWT. */
    fun waitSshAuth(deviceCode: String, timeoutMs: Int = 300_000): String =
        try {
            native.waitSSHAuth(deviceCode, timeoutMs.toLong())
        } catch (e: Exception) {
            throw IOException("NetBird SSH auth wait failed: ${e.message}", e)
        }

    /** A still-valid JWT from a prior [waitSshAuth], or empty. */
    fun cachedSshJwt(): String =
        runCatching { native.cachedSSHJWT() }.getOrDefault("")
}

/** The OIDC device-flow details for NetBird SSH JWT auth (#875). */
data class SshAuthInfo(
    val verificationUri: String,
    val verificationUriComplete: String,
    val userCode: String,
    val deviceCode: String,
    val expiresIn: Long,
)

/**
 * Wraps a native [NativeConn] as [TunneledConnection]. Same gomobile
 * copy-out-of-fresh-slice pattern as the Tailscale/WireGuard wrappers.
 * nbbridge's `Conn` exposes no remote-address accessor, so
 * [remoteAddress] stays null (the interface default).
 */
private class NetbirdConnection(
    private val conn: NativeConn,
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
                    throw SocketTimeoutException(e.message ?: "NetBird read timed out")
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
                throw IOException("NetBird write failed: ${e.message}", e)
            }
        }
    }

    override fun close() {
        try {
            conn.close()
        } catch (_: Throwable) { /* idempotent */ }
    }
}

/**
 * Wraps a native [NativeUDPConn] as [TunneledDatagramSocket]. Same
 * timeout-translation contract as the other wrappers: Go's "i/o timeout"
 * / "deadline exceeded" becomes a null [TunneledDatagramSocket.receive]
 * return, which the Mosh receive loop requires.
 */
private class NetbirdDatagramSocket(
    private val udp: NativeUDPConn,
) : TunneledDatagramSocket {

    override fun send(data: ByteArray, host: String, port: Int) {
        try {
            udp.writeTo(data, host, port.toLong())
        } catch (e: Exception) {
            throw IOException("NetBird UDP writeTo $host:$port failed: ${e.message}", e)
        }
    }

    override fun receive(buf: ByteArray, timeoutMs: Int): ReceivedPacket? {
        val result = try {
            udp.readFrom(buf.size.toLong(), timeoutMs.toLong())
        } catch (e: Exception) {
            if (isTimeoutException(e)) return null
            throw IOException("NetBird UDP readFrom failed: ${e.message}", e)
        }
        if (result == null) return null
        val bytes = result.data ?: return null
        val n = minOf(bytes.size, buf.size)
        System.arraycopy(bytes, 0, buf, 0, n)
        return ReceivedPacket(
            length = n,
            srcHost = result.fromHost,
            srcPort = result.fromPort.toInt(),
        )
    }

    override fun close() {
        try {
            udp.close()
        } catch (_: Throwable) { /* idempotent */ }
    }

    private fun isTimeoutException(e: Throwable): Boolean {
        if (e is InterruptedIOException) return true
        val msg = e.message ?: return false
        return msg.contains("i/o timeout", ignoreCase = true) ||
            msg.contains("deadline exceeded", ignoreCase = true)
    }
}

/** Wraps a native [NativeListener] as [TunneledServerSocket]. */
private class NetbirdTunneledServerSocket(
    private val ln: NativeListener,
) : TunneledServerSocket {

    override fun accept(): TunneledConnection {
        val conn = try {
            ln.accept()
        } catch (e: Exception) {
            throw IOException("NetBird accept failed: ${e.message}", e)
        }
        return NetbirdConnection(conn)
    }

    override fun close() {
        try {
            ln.close()
        } catch (_: Throwable) { /* idempotent */ }
    }
}

/**
 * #876: wrap the native start failure. A management dial timeout is
 * usually an unreachable underlay, not a NetBird fault: a LAN-only
 * management/relay address cannot be reached from a remote phone, because
 * Haven's per-connection tunnels do not carry the tunnel's own underlay
 * sockets. Name that case instead of leaving the user with a bare
 * "context deadline exceeded".
 */
internal fun netbirdStartFailureMessage(raw: String?, managementURL: String): String {
    val base = "Failed to start NetBird tunnel: ${raw ?: "unknown error"}"
    if (raw == null || !raw.contains("dial context: context deadline exceeded")) return base
    return if (managementURL.isNotBlank()) {
        "$base. The management server ($managementURL) did not respond within the dial timeout. " +
            "A LAN-only management address is unreachable from a remote network. Connect the phone " +
            "to that LAN or a VPN that routes to it, then retry. Haven's per-connection tunnels do " +
            "not carry the tunnel's own underlay traffic."
    } else {
        "$base. The hosted NetBird management server did not respond within the dial timeout; " +
            "check the phone's network connectivity and retry."
    }
}