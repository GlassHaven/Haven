package sh.haven.core.tunnel

import android.content.Context
import android.net.Network
import android.net.ssl.SSLSockets
import android.os.Build
import android.security.KeyChain
import android.util.Log
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.jsse.BCSNIHostName
import org.bouncycastle.jsse.BCSSLSocket
import org.bouncycastle.jsse.provider.BouncyCastleJsseProvider
import org.bouncycastle.tls.TlsFatalAlert
import sh.haven.core.redact.LogRedact
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.util.Base64
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.KeyManager
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal

private const val TAG = "StunnelTunnel"

/**
 * Resolves a client private key and certificate chain from Android's system
 * `KeyChain` (or a test double in JVM unit tests) for mTLS stunnel auth (#954).
 */
fun interface StunnelKeyChainResolver {
    @Throws(Exception::class)
    fun resolve(alias: String): Pair<PrivateKey, Array<X509Certificate>>
}

/**
 * Result of probing a remote `stunnel` TLS endpoint from the tunnel editor (#937).
 */
data class StunnelProbeResult(
    val protocol: String,
    val cipherSuite: String,
    val sniSent: String,
    val leafSubject: String,
    /** Lowercase 64-hex SHA-256 of the leaf X.509 certificate DER. */
    val leafSha256: String,
    /** `pin-sha256:<base64>` SHA-256 of the leaf SubjectPublicKeyInfo DER. */
    val spkiPin: String,
    /** True when a follow-up TLS handshake resumed the cached TLS session. */
    val sessionResumed: Boolean,
    /** True when the server sent a TLS CertificateRequest during the probe handshake (#954). */
    val clientCertRequested: Boolean = false,
    /** True when Haven presented a configured client certificate in response (#954). */
    val clientCertSent: Boolean = false,
)

/**
 * Pure-Kotlin / BoringSSL client-mode `stunnel` [Tunnel] (#937).
 *
 * Features:
 *  - **Custom SNI** (`SSLParameters.serverNames = listOf(SNIHostName(...))`),
 *    decoupled from the TCP dial target so domain-fronted or IP-addressed
 *    `stunnel` listeners receive the expected `server_name` extension.
 *  - **TLS trust & pinning**:
 *      1. [StunnelTrustMode.SYSTEM_CA] — Android/JVM default CA store + RFC 6125
 *         SAN/CN hostname verification (+ optional [StunnelConfigBlob.pinnedSha256]).
 *      2. [StunnelTrustMode.CUSTOM_CA] — PEM bundle supporting private/self-signed
 *         CA roots/intermediates as well as directly pasted self-signed server leaf
 *         certificates, optional SAN/CN check, and optional SHA-256 pin.
 *      3. [StunnelTrustMode.PINNED_CERT] — leaf/chain SHA-256 DER fingerprint or
 *         `pin-sha256:<base64>` SPKI pin without requiring a CA chain.
 *  - **TLS 1.2 & 1.3 session resumption**: one shared [SSLContext] per tunnel
 *    (`clientSessionContext` cache size 64, timeout 3600 s) with consistent
 *    `(peerHost, port)` wrapping keys and Conscrypt session tickets enabled via
 *    `SSLSockets.setUseSessionTickets(socket, true)` on Android 10+.
 *  - **Local SOCKS5 + HTTP proxy listener** (`127.0.0.1:<localPort>`, exposed via
 *    [socksAddress] in [StunnelUpstreamMode.SOCKS5] and [StunnelUpstreamMode.HTTP_PROXY]
 *    modes, or raw TCP forwarder when `localPort > 0` in [StunnelUpstreamMode.RAW_TCP]
 *    mode): auto-detects SOCKS4/5 vs HTTP `CONNECT` / `GET http://...` on the
 *    first byte so one local port serves both SOCKS5 and HTTP proxy clients.
 */
class StunnelTunnel(
    val config: StunnelConfigBlob,
    private val carrierSocksAddr: InetSocketAddress? = null,
    private val underlayNetworkHandle: Long = 0L,
    /** Optional custom base trust manager for JVM unit tests exercising `SYSTEM_CA`. */
    private val systemTrustManagerOverride: X509TrustManager? = null,
    /** Optional JVM unit-test hook to restrict primary `SSLSocket` signature schemes to Android BoringSSL's set. */
    private val primarySocketCustomizer: ((SSLSocket) -> Unit)? = null,
    /** Resolver for Android `KeyChain` mTLS client certificates (#954). */
    private val keyChainResolver: StunnelKeyChainResolver? = null,
) : Tunnel {

    private val closed = AtomicBoolean(false)
    private val initialPreferBc = shouldPreferBcJsseInitially(config)
    private val preferBcJsse = AtomicBoolean(initialPreferBc)
    private val firstHandshakeSettled = AtomicBoolean(initialPreferBc)
    private val firstHandshakeLock = Any()

    @Volatile
    private var primarySslContext: SSLContext? = if (initialPreferBc) {
        null
    } else {
        buildSslContext(
            config = config,
            systemTrustManagerOverride = systemTrustManagerOverride,
            useBcJsse = false,
            keyChainResolver = keyChainResolver,
        )
    }
    private val primarySslContextLock = Any()

    @Volatile
    private var bcSslContext: SSLContext? = if (initialPreferBc) {
        buildSslContext(
            config = config,
            systemTrustManagerOverride = systemTrustManagerOverride,
            useBcJsse = true,
            keyChainResolver = keyChainResolver,
        )
    } else {
        null
    }
    private val bcSslContextLock = Any()
    private val activeConnections = CopyOnWriteArraySet<Closeable>()
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "haven-stunnel").apply { isDaemon = true }
    }

    @Volatile
    private var localServer: ServerSocket? = null

    @Volatile
    private var boundLocalAddress: InetSocketAddress? = null

    init {
        if (config.upstreamMode != StunnelUpstreamMode.RAW_TCP || config.localPort > 0) {
            ensureLocalListener()
        }
    }

    /** Bound `127.0.0.1:<port>` listener address (for SOCKS5/HTTP proxy or raw TCP `localPort > 0`). */
    fun localListenAddress(): InetSocketAddress? = boundLocalAddress

    override fun socksAddress(): InetSocketAddress? {
        if (config.upstreamMode == StunnelUpstreamMode.RAW_TCP) return null
        return ensureLocalListener()
    }

    override fun dial(host: String, port: Int, timeoutMs: Int): TunneledConnection {
        if (closed.get()) throw IOException("stunnel tunnel is closed")
        val effectiveTimeout = if (timeoutMs > 0) timeoutMs else DEFAULT_TIMEOUT_MS
        val sslSocket = openTlsSocket(effectiveTimeout)
        var ok = false
        try {
            sslSocket.soTimeout = effectiveTimeout
            when (config.upstreamMode) {
                StunnelUpstreamMode.RAW_TCP -> {
                    // Server-side stunnel forwards directly to a fixed backend.
                }
                StunnelUpstreamMode.SOCKS5 -> {
                    performSocks5Handshake(
                        ins = sslSocket.inputStream,
                        out = sslSocket.outputStream,
                        targetHost = host,
                        targetPort = port,
                        proxyUser = config.proxyUsername.takeIf { it.isNotEmpty() },
                        proxyPassword = config.proxyPassword,
                    )
                }
                StunnelUpstreamMode.HTTP_PROXY -> {
                    performHttpConnectHandshake(
                        ins = sslSocket.inputStream,
                        out = sslSocket.outputStream,
                        targetHost = host,
                        targetPort = port,
                        proxyUser = config.proxyUsername.takeIf { it.isNotEmpty() },
                        proxyPassword = config.proxyPassword,
                    )
                }
            }
            sslSocket.soTimeout = 0
            val conn = SslTunneledConnection(sslSocket) { activeConnections.remove(it) }
            activeConnections.add(conn)
            if (closed.get()) {
                conn.close()
                throw IOException("stunnel tunnel is closed")
            }
            ok = true
            return conn
        } finally {
            if (!ok) runCatching { sslSocket.close() }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { localServer?.close() }
        localServer = null
        boundLocalAddress = null
        activeConnections.toList().forEach { runCatching { it.close() } }
        activeConnections.clear()
        executor.shutdownNow()
    }

    @Synchronized
    private fun ensureLocalListener(): InetSocketAddress {
        boundLocalAddress?.let { return it }
        if (closed.get()) throw IOException("stunnel tunnel is closed")
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), config.localPort), 128)
        val addr = InetSocketAddress("127.0.0.1", ss.localPort)
        localServer = ss
        boundLocalAddress = addr
        Log.i(
            TAG,
            "stunnel local listener bound on 127.0.0.1:${ss.localPort} (mode=${config.upstreamMode}, remote=${LogRedact.host(config.host, config.port)})",
        )
        executor.execute { acceptLoop(ss) }
        return addr
    }

    /**
     * Dispatch an accepted `-D` (`DYNAMIC`) proxy client socket onto this
     * tunnel's dual-protocol SOCKS4/5 + HTTP proxy handler (#937).
     */
    internal fun dispatchProxyClient(client: Socket) {
        if (closed.get()) {
            runCatching { client.close() }
            return
        }
        val clientHandle = Closeable { runCatching { client.close() } }
        activeConnections.add(clientHandle)
        executor.execute {
            try {
                handleLocalClient(client)
            } catch (e: Throwable) {
                if (!closed.get()) {
                    Log.d(TAG, "stunnel dynamic-forward stream ended: ${e.message}")
                }
            } finally {
                activeConnections.remove(clientHandle)
                runCatching { client.close() }
            }
        }
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (!closed.get() && !ss.isClosed) {
            val client = try {
                ss.accept()
            } catch (_: IOException) {
                break
            }
            if (closed.get()) {
                runCatching { client.close() }
                break
            }
            val clientHandle = Closeable { runCatching { client.close() } }
            activeConnections.add(clientHandle)
            executor.execute {
                try {
                    handleLocalClient(client)
                } catch (e: Throwable) {
                    if (!closed.get()) {
                        Log.d(TAG, "stunnel client stream ended: ${e.message}")
                    }
                } finally {
                    activeConnections.remove(clientHandle)
                    runCatching { client.close() }
                }
            }
        }
    }

    private fun handleLocalClient(client: Socket) {
        client.tcpNoDelay = true
        // Wait with no read timeout until the local client actually sends data so idle
        // preconnected sockets neither trigger premature upstream TLS tunnels nor churn
        // every 30 s (#937). `client` is tracked in `activeConnections`, so `close()`
        // unblocks this read immediately when the tunnel stops.
        client.soTimeout = 0

        if (config.upstreamMode == StunnelUpstreamMode.RAW_TCP) {
            val clientIn = client.getInputStream()
            val initialBuf = ByteArray(16 * 1024)
            val initialLen = try {
                clientIn.read(initialBuf)
            } catch (_: IOException) {
                return
            }
            if (initialLen <= 0) return

            val tlsSocket = openTlsSocket(DEFAULT_TIMEOUT_MS)
            val tlsHandle = Closeable { runCatching { tlsSocket.close() } }
            activeConnections.add(tlsHandle)
            try {
                tlsSocket.soTimeout = DEFAULT_TIMEOUT_MS
                tlsSocket.outputStream.write(initialBuf, 0, initialLen)
                tlsSocket.outputStream.flush()
                client.soTimeout = 0
                tlsSocket.soTimeout = 0
                bridgeStreams(
                    client = client,
                    clientIn = clientIn,
                    clientOut = client.getOutputStream(),
                    tlsSocket = tlsSocket,
                    tlsIn = tlsSocket.inputStream,
                    tlsOut = tlsSocket.outputStream,
                )
            } finally {
                activeConnections.remove(tlsHandle)
                runCatching { tlsSocket.close() }
            }
            return
        }

        val pushback = PushbackInputStream(BufferedInputStream(client.getInputStream(), 16 * 1024), 16)
        val first = try {
            pushback.read()
        } catch (_: IOException) {
            return
        }
        if (first < 0) return
        client.soTimeout = DEFAULT_TIMEOUT_MS

        when (config.upstreamMode) {
            StunnelUpstreamMode.SOCKS5 -> {
                if (first == 0x04 && config.proxyUsername.isEmpty()) {
                    // SOCKS4/4a sends its CONNECT destination in the very first packet.
                    pushback.unread(first)
                    val tlsSocket = openTlsSocket(DEFAULT_TIMEOUT_MS)
                    val tlsHandle = Closeable { runCatching { tlsSocket.close() } }
                    activeConnections.add(tlsHandle)
                    try {
                        client.soTimeout = 0
                        tlsSocket.soTimeout = 0
                        bridgeStreams(
                            client = client,
                            clientIn = pushback,
                            clientOut = client.getOutputStream(),
                            tlsSocket = tlsSocket,
                            tlsIn = tlsSocket.inputStream,
                            tlsOut = tlsSocket.outputStream,
                        )
                    } finally {
                        activeConnections.remove(tlsHandle)
                        runCatching { tlsSocket.close() }
                    }
                } else if (first == 0x05) {
                    pushback.unread(first)
                    handleLocalSocks5ViaDial(client, pushback, client.getOutputStream())
                } else {
                    pushback.unread(first)
                    handleLocalHttpProxyViaDial(client, pushback, client.getOutputStream())
                }
            }
            StunnelUpstreamMode.HTTP_PROXY -> {
                if (first == 0x05) {
                    pushback.unread(first)
                    handleLocalSocks5ViaDial(client, pushback, client.getOutputStream())
                } else {
                    pushback.unread(first)
                    handleHttpProxyPassthrough(client, pushback)
                }
            }
            StunnelUpstreamMode.RAW_TCP -> Unit
        }
    }

    private fun handleLocalSocks5ViaDial(client: Socket, ins: InputStream, out: OutputStream) {
        val ver = readExactByte(ins)
        if (ver != 0x05) return
        val nmethods = readExactByte(ins)
        val methods = ByteArray(nmethods)
        readFullyExact(ins, methods)
        if (methods.none { it.toInt() == 0x00 }) {
            out.write(byteArrayOf(0x05, 0xFF.toByte()))
            out.flush()
            return
        }
        out.write(byteArrayOf(0x05, 0x00))
        out.flush()

        val reqVer = readExactByte(ins)
        val cmd = readExactByte(ins)
        readExactByte(ins) // RSV
        val atyp = readExactByte(ins)
        if (reqVer != 0x05 || cmd != 0x01) {
            writeSocks5Reply(out, 0x07)
            return
        }
        val destHost = when (atyp) {
            0x01 -> {
                val raw = ByteArray(4)
                readFullyExact(ins, raw)
                InetAddress.getByAddress(raw).hostAddress ?: "0.0.0.0"
            }
            0x03 -> {
                val len = readExactByte(ins)
                val raw = ByteArray(len)
                readFullyExact(ins, raw)
                String(raw, Charsets.UTF_8)
            }
            0x04 -> {
                val raw = ByteArray(16)
                readFullyExact(ins, raw)
                InetAddress.getByAddress(raw).hostAddress ?: "::"
            }
            else -> {
                writeSocks5Reply(out, 0x08)
                return
            }
        }
        val destPort = (readExactByte(ins) shl 8) or readExactByte(ins)
        val remote = try {
            dial(destHost, destPort, DEFAULT_TIMEOUT_MS) as SslTunneledConnection
        } catch (e: Throwable) {
            val rep = when {
                e.message?.contains("refused", ignoreCase = true) == true -> 0x05
                e.message?.contains("unreachable", ignoreCase = true) == true -> 0x03
                else -> 0x01
            }
            writeSocks5Reply(out, rep)
            return
        }
        try {
            writeSocks5Reply(out, 0x00)
            client.soTimeout = 0
            bridgeStreams(
                client = client,
                clientIn = ins,
                clientOut = out,
                tlsSocket = remote.sslSocket,
                tlsIn = remote.inputStream,
                tlsOut = remote.outputStream,
            )
        } finally {
            remote.close()
        }
    }

    private fun handleLocalHttpProxyViaDial(client: Socket, ins: InputStream, out: OutputStream) {
        val requestLine = readHttpLine(ins) ?: return
        val parts = requestLine.split(' ')
        if (parts.size < 3) {
            writeHttpError(out, 400, "Bad Request")
            return
        }
        val method = parts[0]
        val target = parts[1]
        val version = parts[2]
        val headers = mutableListOf<String>()
        var hostHeader: String? = null
        while (true) {
            val line = readHttpLine(ins) ?: break
            if (line.isEmpty()) break
            if (line.startsWith("Host:", ignoreCase = true)) {
                hostHeader = line.substringAfter(':').trim()
            }
            headers.add(line)
        }

        if (method.equals("CONNECT", ignoreCase = true)) {
            val parsed = StunnelConfigBlob.parseEndpoint(target, defaultPort = 443)
            if (parsed == null) {
                writeHttpError(out, 400, "Bad Request")
                return
            }
            val remote = try {
                dial(parsed.first, parsed.second, DEFAULT_TIMEOUT_MS) as SslTunneledConnection
            } catch (_: Throwable) {
                writeHttpError(out, 502, "Bad Gateway")
                return
            }
            try {
                out.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                out.flush()
                client.soTimeout = 0
                bridgeStreams(
                    client = client,
                    clientIn = ins,
                    clientOut = out,
                    tlsSocket = remote.sslSocket,
                    tlsIn = remote.inputStream,
                    tlsOut = remote.outputStream,
                )
            } finally {
                remote.close()
            }
            return
        }

        // Plain HTTP proxy request (e.g. `GET http://example.com:8080/path?x=1 HTTP/1.1`).
        val resolved = parsePlainHttpProxyTarget(target, hostHeader)
        if (resolved == null) {
            writeHttpError(out, 400, "Bad Request")
            return
        }
        val (destHost, destPort, originPath) = resolved
        val remote = try {
            dial(destHost, destPort, DEFAULT_TIMEOUT_MS) as SslTunneledConnection
        } catch (_: Throwable) {
            writeHttpError(out, 502, "Bad Gateway")
            return
        }
        try {
            val rewritten = buildString {
                append(method).append(' ').append(originPath).append(' ').append(version).append("\r\n")
                var sawConnection = false
                for (h in headers) {
                    if (h.startsWith("Proxy-Connection:", ignoreCase = true) ||
                        h.startsWith("Proxy-Authorization:", ignoreCase = true)
                    ) {
                        continue
                    }
                    if (h.startsWith("Connection:", ignoreCase = true)) {
                        sawConnection = true
                        append("Connection: close\r\n")
                    } else {
                        append(h).append("\r\n")
                    }
                }
                if (!sawConnection) append("Connection: close\r\n")
                append("\r\n")
            }
            remote.outputStream.write(rewritten.toByteArray(Charsets.ISO_8859_1))
            remote.outputStream.flush()
            client.soTimeout = 0
            bridgeStreams(
                client = client,
                clientIn = ins,
                clientOut = out,
                tlsSocket = remote.sslSocket,
                tlsIn = remote.inputStream,
                tlsOut = remote.outputStream,
            )
        } finally {
            remote.close()
        }
    }

    private fun handleHttpProxyPassthrough(client: Socket, ins: InputStream) {
        val requestLine = readHttpLine(ins) ?: return
        val headers = mutableListOf<String>()
        var hasProxyAuth = false
        while (true) {
            val line = readHttpLine(ins) ?: return
            if (line.isEmpty()) break
            if (line.startsWith("Proxy-Authorization:", ignoreCase = true)) {
                hasProxyAuth = true
            }
            headers.add(line)
        }
        val tlsSocket = openTlsSocket(DEFAULT_TIMEOUT_MS)
        val tlsHandle = Closeable { runCatching { tlsSocket.close() } }
        activeConnections.add(tlsHandle)
        try {
            val payload = buildString {
                append(requestLine).append("\r\n")
                for (h in headers) append(h).append("\r\n")
                if (!hasProxyAuth && config.proxyUsername.isNotEmpty()) {
                    val token = Base64.getEncoder().encodeToString(
                        "${config.proxyUsername}:${config.proxyPassword}".toByteArray(Charsets.UTF_8),
                    )
                    append("Proxy-Authorization: Basic ").append(token).append("\r\n")
                }
                append("\r\n")
            }
            tlsSocket.outputStream.write(payload.toByteArray(Charsets.ISO_8859_1))
            tlsSocket.outputStream.flush()
            client.soTimeout = 0
            tlsSocket.soTimeout = 0
            bridgeStreams(
                client = client,
                clientIn = ins,
                clientOut = client.getOutputStream(),
                tlsSocket = tlsSocket,
                tlsIn = tlsSocket.inputStream,
                tlsOut = tlsSocket.outputStream,
            )
        } finally {
            activeConnections.remove(tlsHandle)
            runCatching { tlsSocket.close() }
        }
    }

    private fun bridgeStreams(
        client: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
        tlsSocket: SSLSocket,
        tlsIn: InputStream,
        tlsOut: OutputStream,
    ) {
        val upFuture = executor.submit {
            try {
                val buf = ByteArray(16 * 1024)
                while (!closed.get()) {
                    val n = clientIn.read(buf)
                    if (n < 0) break
                    if (n > 0) {
                        tlsOut.write(buf, 0, n)
                        tlsOut.flush()
                    }
                }
            } catch (_: Throwable) {
                // Stream closed by peer or shutdown.
            } finally {
                // SSLSocket does not support TCP half-close (`shutdownOutput`);
                // arm a brief drain timeout so any in-flight server response can
                // finish flushing to `clientOut` without leaking idle sockets.
                runCatching { tlsSocket.soTimeout = HALF_CLOSE_DRAIN_MS }
            }
        }
        try {
            val buf = ByteArray(16 * 1024)
            while (!closed.get()) {
                val n = try {
                    tlsIn.read(buf)
                } catch (_: SocketTimeoutException) {
                    break
                }
                if (n < 0) break
                if (n > 0) {
                    clientOut.write(buf, 0, n)
                    clientOut.flush()
                }
            }
        } catch (_: Throwable) {
            // Stream closed by peer or shutdown.
        } finally {
            runCatching { client.shutdownOutput() }
            runCatching { tlsSocket.close() }
            runCatching { client.close() }
            runCatching { upFuture.cancel(true) }
        }
    }

    private fun ensurePrimarySslContext(): SSLContext {
        primarySslContext?.let { return it }
        synchronized(primarySslContextLock) {
            primarySslContext?.let { return it }
            return buildSslContext(
                config = config,
                systemTrustManagerOverride = systemTrustManagerOverride,
                useBcJsse = false,
                keyChainResolver = keyChainResolver,
            ).also {
                primarySslContext = it
            }
        }
    }

    private fun ensureBcSslContext(): SSLContext {
        bcSslContext?.let { return it }
        synchronized(bcSslContextLock) {
            bcSslContext?.let { return it }
            return buildSslContext(
                config = config,
                systemTrustManagerOverride = systemTrustManagerOverride,
                useBcJsse = true,
                keyChainResolver = keyChainResolver,
            ).also {
                bcSslContext = it
            }
        }
    }

    internal fun openTlsSocket(timeoutMs: Int): SSLSocket {
        if (preferBcJsse.get() || firstHandshakeSettled.get()) {
            return openTlsSocketOnce(timeoutMs)
        }
        // Serialize only the cold first handshake on an uncached endpoint so concurrent
        // initial streams neither trigger parallel Conscrypt signature-algorithm rejections
        // (#937) nor race full handshakes before a session ticket is cached.
        synchronized(firstHandshakeLock) {
            return openTlsSocketOnce(timeoutMs)
        }
    }

    private fun openTlsSocketOnce(timeoutMs: Int): SSLSocket {
        if (preferBcJsse.get()) {
            return openTlsSocketWithContext(
                ctx = ensureBcSslContext(),
                isPrimary = false,
                timeoutMs = timeoutMs,
            ).also {
                firstHandshakeSettled.set(true)
            }
        }
        policyRejectedOnCurrentThread.set(false)
        try {
            return openTlsSocketWithContext(
                ctx = ensurePrimarySslContext(),
                isPrimary = true,
                timeoutMs = timeoutMs,
            ).also {
                firstHandshakeSettled.set(true)
            }
        } catch (e: SSLException) {
            val rejectedByPolicy = policyRejectedOnCurrentThread.get() == true
            policyRejectedOnCurrentThread.remove()
            if (rejectedByPolicy || closed.get()) throw e
            Log.i(
                TAG,
                "Primary TLS handshake rejected (${e.message}); retrying with BouncyCastle JSSE fallback for ${LogRedact.host(config.host, config.port)}",
            )
            val fallbackSocket = try {
                openTlsSocketWithContext(
                    ctx = ensureBcSslContext(),
                    isPrimary = false,
                    timeoutMs = timeoutMs,
                )
            } catch (fallbackErr: Throwable) {
                // Android KeyChain keys are often opaque hardware-backed keys that
                // BouncyCastle JSSE cannot sign with directly; surface the primary
                // Conscrypt TLS error rather than masking it with a provider error.
                if (config.clientAuthMode == StunnelClientAuthMode.KEYCHAIN) {
                    throw e
                }
                throw fallbackErr
            }
            preferBcJsse.set(true)
            rememberBcJsseEndpoint(config)
            firstHandshakeSettled.set(true)
            return fallbackSocket
        } finally {
            policyRejectedOnCurrentThread.remove()
        }
    }

    private fun openTlsSocketWithContext(
        ctx: SSLContext,
        isPrimary: Boolean,
        timeoutMs: Int,
    ): SSLSocket {
        val rawSocket = connectUnderlyingTcp(timeoutMs)
        var ok = false
        try {
            rawSocket.tcpNoDelay = true
            rawSocket.soTimeout = timeoutMs
            val sniHost = config.effectiveSniHost()
            val peerHostForCache = sniHost.ifEmpty { config.host }
            val sslSocket = ctx.socketFactory.createSocket(
                rawSocket,
                peerHostForCache,
                config.port,
                true,
            ) as SSLSocket

            configureTlsSocket(sslSocket, config)
            if (isPrimary) {
                primarySocketCustomizer?.invoke(sslSocket)
            }
            startHandshakeNormalized(sslSocket)

            val shouldVerifyHost = when (config.trustMode) {
                StunnelTrustMode.SYSTEM_CA -> true
                StunnelTrustMode.CUSTOM_CA -> config.verifyHostname
                StunnelTrustMode.PINNED_CERT -> false
            }
            if (shouldVerifyHost) {
                val peerCert = sslSocket.session.peerCertificates.firstOrNull() as? X509Certificate
                    ?: run {
                        policyRejectedOnCurrentThread.set(true)
                        throw SSLHandshakeException("stunnel peer did not present an X.509 certificate")
                    }
                val expectedHost = config.effectiveVerifyHost()
                if (!verifyCertificateHostname(expectedHost, peerCert)) {
                    policyRejectedOnCurrentThread.set(true)
                    throw SSLHandshakeException(
                        "Certificate subject '${peerCert.subjectX500Principal.name}' does not match '$expectedHost'",
                    )
                }
            }
            ok = true
            return sslSocket
        } finally {
            if (!ok) runCatching { rawSocket.close() }
        }
    }

    private fun connectUnderlyingTcp(timeoutMs: Int): Socket {
        if (carrierSocksAddr != null) {
            return ProxySocketFactory(
                proxyType = "SOCKS5",
                proxyHost = carrierSocksAddr.hostString,
                proxyPort = carrierSocksAddr.port,
                connectTimeoutMs = timeoutMs,
            ).createSocket(config.host, config.port)
        }
        if (underlayNetworkHandle > 0L && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val network = Network.fromNetworkHandle(underlayNetworkHandle)
            val resolved = network.getByName(config.host)
            val s = network.socketFactory.createSocket()
            var ok = false
            try {
                s.connect(InetSocketAddress(resolved, config.port), timeoutMs)
                ok = true
                return s
            } finally {
                if (!ok) runCatching { s.close() }
            }
        }
        val s = Socket()
        var ok = false
        try {
            s.connect(InetSocketAddress(config.host, config.port), timeoutMs)
            ok = true
            return s
        } finally {
            if (!ok) runCatching { s.close() }
        }
    }

    private class SslTunneledConnection(
        val sslSocket: SSLSocket,
        private val onClose: (Closeable) -> Unit,
    ) : TunneledConnection, Closeable {
        private val closed = AtomicBoolean(false)

        override val inputStream: InputStream = sslSocket.inputStream
        override val outputStream: OutputStream = sslSocket.outputStream
        override val remoteAddress: String?
            get() = sslSocket.inetAddress?.hostAddress

        override fun setSoTimeoutMs(timeoutMs: Int) {
            sslSocket.soTimeout = maxOf(0, timeoutMs)
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            onClose(this)
            runCatching { sslSocket.close() }
        }
    }

    companion object {
        private const val DEFAULT_TIMEOUT_MS = 30_000
        private const val HALF_CLOSE_DRAIN_MS = 1_500
        private const val SESSION_CACHE_SIZE = 64
        private const val SESSION_TIMEOUT_SECONDS = 3_600
        private const val MAX_BCJSSE_ENDPOINT_CACHE = 256

        private data class BcJsseEndpointKey(
            val host: String,
            val port: Int,
            val sni: String,
        )

        private val bcJssePreferredEndpoints =
            object : LinkedHashMap<BcJsseEndpointKey, Boolean>(64, 0.75f, true) {
                override fun removeEldestEntry(
                    eldest: MutableMap.MutableEntry<BcJsseEndpointKey, Boolean>?,
                ): Boolean = size > MAX_BCJSSE_ENDPOINT_CACHE
            }

        private val bcOnlyOids = setOf(
            "1.3.101.112", // Ed25519
            "1.3.101.113", // Ed448
            "1.2.840.113549.1.1.10", // RSASSA-PSS
        )

        private fun bcEndpointKey(config: StunnelConfigBlob): BcJsseEndpointKey =
            BcJsseEndpointKey(
                host = config.host.trim().lowercase(Locale.ROOT),
                port = config.port,
                sni = config.effectiveSniHost().lowercase(Locale.ROOT),
            )

        private fun isBcJsseCachedForEndpoint(config: StunnelConfigBlob): Boolean =
            synchronized(bcJssePreferredEndpoints) {
                bcJssePreferredEndpoints[bcEndpointKey(config)] == true
            }

        private fun rememberBcJsseEndpoint(config: StunnelConfigBlob) {
            if (config.clientAuthMode == StunnelClientAuthMode.KEYCHAIN) return
            synchronized(bcJssePreferredEndpoints) {
                bcJssePreferredEndpoints[bcEndpointKey(config)] = true
            }
        }

        /**
         * True when [cert] uses a public-key or signature algorithm omitted from
         * Android Conscrypt/BoringSSL's `ClientHello.signature_algorithms`
         * (`Ed25519`, `Ed448`, `ECDSA P-521`, `RSASSA-PSS`), allowing Haven to
         * select `BCJSSE` before dialing and avoid triggering OpenSSL
         * `error:0A000076: no suitable signature algorithm` on server-side `stunnel` (#937).
         */
        internal fun certificateRequiresBcJsse(cert: X509Certificate): Boolean {
            val keyAlg = cert.publicKey.algorithm.uppercase(Locale.ROOT)
            if (keyAlg == "ED25519" ||
                keyAlg == "ED448" ||
                keyAlg == "EDDSA" ||
                keyAlg == "RSASSA-PSS" ||
                keyAlg in bcOnlyOids
            ) {
                return true
            }
            val sigAlg = cert.sigAlgName.uppercase(Locale.ROOT)
            if (sigAlg.contains("ED25519") ||
                sigAlg.contains("ED448") ||
                sigAlg.contains("EDDSA") ||
                sigAlg.contains("PSS") ||
                cert.sigAlgOID in bcOnlyOids
            ) {
                return true
            }
            val ecKey = cert.publicKey as? ECPublicKey
            if (ecKey != null && ecKey.params.curve.field.fieldSize > 384) {
                return true
            }
            return false
        }

        internal fun shouldPreferBcJsseInitially(config: StunnelConfigBlob): Boolean {
            // Android KeyChain keys may be hardware-backed opaque references that only
            // platform Conscrypt can sign with; always try primary first for KEYCHAIN.
            if (config.clientAuthMode == StunnelClientAuthMode.KEYCHAIN) return false
            if (isBcJsseCachedForEndpoint(config)) return true
            if (config.trustMode == StunnelTrustMode.CUSTOM_CA) {
                val customRequiresBc = runCatching {
                    parsePemCertificates(config.caPem).any(::certificateRequiresBcJsse)
                }.getOrDefault(false)
                if (customRequiresBc) return true
            }
            if (config.clientAuthMode == StunnelClientAuthMode.PKCS12) {
                val p12RequiresBc = runCatching {
                    loadPkcs12Identity(config.clientP12Base64, config.clientP12Password)
                        .second
                        .any(::certificateRequiresBcJsse)
                }.getOrDefault(false)
                if (p12RequiresBc) return true
            }
            return false
        }

        private val bcCryptoProvider: BouncyCastleProvider by lazy { BouncyCastleProvider() }
        private val bcJsseProvider: BouncyCastleJsseProvider by lazy {
            BouncyCastleJsseProvider(false, bcCryptoProvider)
        }
        private val policyRejectedOnCurrentThread = ThreadLocal<Boolean>()

        private fun startHandshakeNormalized(sslSocket: SSLSocket) {
            try {
                sslSocket.startHandshake()
            } catch (alert: TlsFatalAlert) {
                val root = alert.cause
                val msg = root?.message?.takeIf { it.isNotBlank() }
                    ?: alert.message
                    ?: "TLS handshake failed"
                throw SSLHandshakeException(msg).apply { initCause(root ?: alert) }
            }
        }

        /** Maximum accepted decoded PKCS#12 bundle size (256 KiB). */
        const val MAX_PKCS12_BYTES = 256 * 1024

        /**
         * Build a [StunnelKeyChainResolver] backed by Android's [KeyChain] API.
         * Must be invoked off the main thread (Android's `KeyChain.getPrivateKey`
         * and `getCertificateChain` bind to the KeyChain service synchronously).
         */
        fun androidKeyChainResolver(context: Context): StunnelKeyChainResolver =
            StunnelKeyChainResolver { alias ->
                val trimmed = alias.trim()
                if (trimmed.isEmpty()) {
                    throw IOException("Android KeyChain client certificate alias is blank")
                }
                val privateKey = KeyChain.getPrivateKey(context, trimmed)
                    ?: throw IOException(
                        "Android KeyChain private key '$trimmed' is unavailable — re-select the certificate in tunnel settings",
                    )
                val chain = KeyChain.getCertificateChain(context, trimmed)
                if (chain.isNullOrEmpty()) {
                    throw IOException(
                        "Android KeyChain certificate chain for '$trimmed' is empty — re-select the certificate",
                    )
                }
                privateKey to chain
            }

        /**
         * Parse and validate a Base64-encoded PKCS#12 (`.p12`/`.pfx`) bundle and
         * return the leaf X.509 certificate subject string (RFC 2253), throwing
         * [IOException] if the bundle is malformed, too large, missing a private
         * key, or the password is wrong (#954).
         */
        fun validatePkcs12(p12Base64: String, password: String): String {
            val (_, chain) = loadPkcs12Identity(p12Base64, password)
            return chain[0].subjectX500Principal.getName(X500Principal.RFC2253)
        }

        internal fun loadPkcs12Identity(
            p12Base64: String,
            password: String,
        ): Pair<PrivateKey, Array<X509Certificate>> {
            val trimmed = p12Base64.trim()
            if (trimmed.isEmpty()) {
                throw IOException("PKCS#12 client certificate bundle is empty")
            }
            val rawBytes = try {
                Base64.getDecoder().decode(trimmed)
            } catch (e: IllegalArgumentException) {
                throw IOException("Invalid Base64 in PKCS#12 client certificate: ${e.message}", e)
            }
            if (rawBytes.isEmpty()) {
                throw IOException("PKCS#12 client certificate bundle is empty")
            }
            if (rawBytes.size > MAX_PKCS12_BYTES) {
                throw IOException("PKCS#12 client certificate exceeds ${MAX_PKCS12_BYTES / 1024} KiB limit")
            }
            val pwdChars = password.toCharArray()
            val keyStore = try {
                // Prefer BouncyCastle's PKCS12 implementation so modern OpenSSL 3
                // PBES2 / AES-256-CBC .p12 files load cleanly on all Android APIs.
                KeyStore.getInstance("PKCS12", bcCryptoProvider).apply {
                    load(ByteArrayInputStream(rawBytes), pwdChars)
                }
            } catch (bcErr: Exception) {
                try {
                    KeyStore.getInstance("PKCS12").apply {
                        load(ByteArrayInputStream(rawBytes), pwdChars)
                    }
                } catch (platformErr: Exception) {
                    throw IOException(
                        "Could not open PKCS#12 client certificate (check password or file): ${bcErr.message ?: platformErr.message}",
                        bcErr,
                    )
                }
            }

            val aliases = keyStore.aliases()
            while (aliases.hasMoreElements()) {
                val alias = aliases.nextElement()
                if (!keyStore.isKeyEntry(alias)) continue
                val key = try {
                    keyStore.getKey(alias, pwdChars) as? PrivateKey
                } catch (e: Exception) {
                    throw IOException("Could not unlock private key in PKCS#12 bundle: ${e.message}", e)
                } ?: continue
                val chain = keyStore.getCertificateChain(alias)
                    ?.filterIsInstance<X509Certificate>()
                    ?.toTypedArray()
                if (!chain.isNullOrEmpty()) {
                    return key to chain
                }
            }
            throw IOException("PKCS#12 bundle does not contain a private key and X.509 certificate chain")
        }

        private class SingleIdentityKeyManager(
            private val alias: String,
            private val privateKey: PrivateKey,
            private val chain: Array<X509Certificate>,
        ) : X509ExtendedKeyManager() {
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
                arrayOf(alias)

            override fun chooseClientAlias(
                keyType: Array<out String>?,
                issuers: Array<out Principal>?,
                socket: Socket?,
            ): String = alias

            override fun chooseEngineClientAlias(
                keyType: Array<out String>?,
                issuers: Array<out Principal>?,
                engine: SSLEngine?,
            ): String = alias

            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null

            override fun chooseServerAlias(
                keyType: String?,
                issuers: Array<out Principal>?,
                socket: Socket?,
            ): String? = null

            override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
                if (alias == this.alias) chain else null

            override fun getPrivateKey(alias: String?): PrivateKey? =
                if (alias == this.alias) privateKey else null
        }

        private class ObservingKeyManager(
            private val delegate: X509ExtendedKeyManager?,
            private val certRequested: AtomicBoolean,
            private val certSent: AtomicBoolean,
        ) : X509ExtendedKeyManager() {
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
                delegate?.getClientAliases(keyType, issuers)

            override fun chooseClientAlias(
                keyType: Array<out String>?,
                issuers: Array<out Principal>?,
                socket: Socket?,
            ): String? {
                certRequested.set(true)
                val chosen = delegate?.chooseClientAlias(keyType, issuers, socket)
                if (chosen != null) certSent.set(true)
                return chosen
            }

            override fun chooseEngineClientAlias(
                keyType: Array<out String>?,
                issuers: Array<out Principal>?,
                engine: SSLEngine?,
            ): String? {
                certRequested.set(true)
                val chosen = delegate?.chooseEngineClientAlias(keyType, issuers, engine)
                if (chosen != null) certSent.set(true)
                return chosen
            }

            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null

            override fun chooseServerAlias(
                keyType: String?,
                issuers: Array<out Principal>?,
                socket: Socket?,
            ): String? = null

            override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
                delegate?.getCertificateChain(alias)

            override fun getPrivateKey(alias: String?): PrivateKey? =
                delegate?.getPrivateKey(alias)
        }

        internal fun buildClientKeyManager(
            config: StunnelConfigBlob,
            keyChainResolver: StunnelKeyChainResolver? = null,
        ): X509ExtendedKeyManager? = when (config.clientAuthMode) {
            StunnelClientAuthMode.NONE -> null
            StunnelClientAuthMode.KEYCHAIN -> {
                val alias = config.clientKeyChainAlias.trim()
                if (alias.isEmpty()) {
                    throw IOException("Android KeyChain client certificate mode requires a selected certificate alias")
                }
                val resolver = keyChainResolver
                    ?: throw IOException("Android KeyChain client certificate '$alias' is unavailable in this environment")
                val (privateKey, chain) = try {
                    resolver.resolve(alias)
                } catch (e: IOException) {
                    throw e
                } catch (e: Exception) {
                    throw IOException("Failed to load Android KeyChain certificate '$alias': ${e.message}", e)
                }
                SingleIdentityKeyManager(alias, privateKey, chain)
            }
            StunnelClientAuthMode.PKCS12 -> {
                val (privateKey, chain) = loadPkcs12Identity(config.clientP12Base64, config.clientP12Password)
                SingleIdentityKeyManager("pkcs12-client", privateKey, chain)
            }
        }

        private fun createProbeSslContext(
            config: StunnelConfigBlob,
            verifyTrust: Boolean,
            systemTrustManagerOverride: X509TrustManager?,
            useBcJsse: Boolean,
            keyChainResolver: StunnelKeyChainResolver?,
            certRequested: AtomicBoolean,
            certSent: AtomicBoolean,
        ): SSLContext {
            val baseKm = buildClientKeyManager(config, keyChainResolver)
            val observingKm: Array<KeyManager> = arrayOf(
                ObservingKeyManager(baseKm, certRequested, certSent),
            )
            if (verifyTrust) {
                val tm = buildTrustManager(config, systemTrustManagerOverride, useBcJsse = useBcJsse)
                val ctx = if (useBcJsse) {
                    SSLContext.getInstance("TLS", bcJsseProvider)
                } else {
                    SSLContext.getInstance("TLS")
                }
                return ctx.apply {
                    init(observingKm, arrayOf<TrustManager>(tm), SecureRandom())
                    clientSessionContext?.let { sc ->
                        sc.sessionCacheSize = SESSION_CACHE_SIZE
                        sc.sessionTimeout = SESSION_TIMEOUT_SECONDS
                    }
                }
            }
            val ctx = if (useBcJsse) {
                SSLContext.getInstance("TLS", bcJsseProvider)
            } else {
                SSLContext.getInstance("TLS")
            }
            return ctx.apply {
                init(
                    observingKm,
                    arrayOf<TrustManager>(
                        object : X509TrustManager {
                            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                                if (chain.isNullOrEmpty()) {
                                    policyRejectedOnCurrentThread.set(true)
                                    throw CertificateException("Empty server certificate chain")
                                }
                            }
                            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                        },
                    ),
                    SecureRandom(),
                )
                clientSessionContext?.let { sc ->
                    sc.sessionCacheSize = SESSION_CACHE_SIZE
                    sc.sessionTimeout = SESSION_TIMEOUT_SECONDS
                }
            }
        }

        /**
         * Probe a `stunnel` TLS endpoint to test the configured trust settings or
         * fetch the remote server's SHA-256 certificate pin (#937).
         *
         * When [verifyTrust] is false, accepts any X.509 certificate during the
         * probe handshake so the user can inspect and pin a self-signed server's
         * fingerprint before saving. Performs two back-to-back handshakes against
         * the same [SSLContext] when [checkResumption] is true to report whether
         * the server supports TLS session resumption.
         */
        fun probeServer(
            config: StunnelConfigBlob,
            verifyTrust: Boolean = true,
            checkResumption: Boolean = true,
            timeoutMs: Int = 10_000,
            carrierSocksAddr: InetSocketAddress? = null,
            systemTrustManagerOverride: X509TrustManager? = null,
            primarySocketCustomizer: ((SSLSocket) -> Unit)? = null,
            keyChainResolver: StunnelKeyChainResolver? = null,
        ): StunnelProbeResult {
            var usingBcJsse = shouldPreferBcJsseInitially(config)
            val certRequested = AtomicBoolean(false)
            val certSent = AtomicBoolean(false)
            var probeSslContext = createProbeSslContext(
                config = config,
                verifyTrust = verifyTrust,
                systemTrustManagerOverride = systemTrustManagerOverride,
                useBcJsse = usingBcJsse,
                keyChainResolver = keyChainResolver,
                certRequested = certRequested,
                certSent = certSent,
            )

            fun dialWithContext(ctx: SSLContext, isPrimary: Boolean): SSLSocket {
                val raw = if (carrierSocksAddr != null) {
                    ProxySocketFactory(
                        proxyType = "SOCKS5",
                        proxyHost = carrierSocksAddr.hostString,
                        proxyPort = carrierSocksAddr.port,
                        connectTimeoutMs = timeoutMs,
                    ).createSocket(config.host, config.port)
                } else {
                    Socket().apply { connect(InetSocketAddress(config.host, config.port), timeoutMs) }
                }
                var ok = false
                try {
                    raw.tcpNoDelay = true
                    raw.soTimeout = timeoutMs
                    val sniHost = config.effectiveSniHost()
                    val peerHost = sniHost.ifEmpty { config.host }
                    val ssl = ctx.socketFactory.createSocket(raw, peerHost, config.port, true) as SSLSocket
                    configureTlsSocket(ssl, config)
                    if (isPrimary) {
                        primarySocketCustomizer?.invoke(ssl)
                    }
                    startHandshakeNormalized(ssl)
                    if (verifyTrust) {
                        val shouldVerifyHost = when (config.trustMode) {
                            StunnelTrustMode.SYSTEM_CA -> true
                            StunnelTrustMode.CUSTOM_CA -> config.verifyHostname
                            StunnelTrustMode.PINNED_CERT -> false
                        }
                        if (shouldVerifyHost) {
                            val cert = ssl.session.peerCertificates.firstOrNull() as? X509Certificate
                                ?: run {
                                    policyRejectedOnCurrentThread.set(true)
                                    throw SSLHandshakeException("stunnel peer did not present an X.509 certificate")
                                }
                            val expectedHost = config.effectiveVerifyHost()
                            if (!verifyCertificateHostname(expectedHost, cert)) {
                                policyRejectedOnCurrentThread.set(true)
                                throw SSLHandshakeException(
                                    "Certificate subject '${cert.subjectX500Principal.name}' does not match '$expectedHost'",
                                )
                            }
                        }
                    }
                    ok = true
                    return ssl
                } finally {
                    if (!ok) runCatching { raw.close() }
                }
            }

            fun dialOne(): SSLSocket {
                if (usingBcJsse) {
                    return dialWithContext(probeSslContext, isPrimary = false)
                }
                policyRejectedOnCurrentThread.set(false)
                try {
                    return dialWithContext(probeSslContext, isPrimary = true)
                } catch (e: SSLException) {
                    val rejectedByPolicy = policyRejectedOnCurrentThread.get() == true
                    policyRejectedOnCurrentThread.remove()
                    if (rejectedByPolicy) throw e
                    val bcCtx = try {
                        createProbeSslContext(
                            config = config,
                            verifyTrust = verifyTrust,
                            systemTrustManagerOverride = systemTrustManagerOverride,
                            useBcJsse = true,
                            keyChainResolver = keyChainResolver,
                            certRequested = certRequested,
                            certSent = certSent,
                        )
                    } catch (_: Throwable) {
                        throw e
                    }
                    val fallback = try {
                        dialWithContext(bcCtx, isPrimary = false)
                    } catch (fallbackErr: Throwable) {
                        if (config.clientAuthMode == StunnelClientAuthMode.KEYCHAIN) {
                            throw e
                        }
                        throw fallbackErr
                    }
                    probeSslContext = bcCtx
                    usingBcJsse = true
                    rememberBcJsseEndpoint(config)
                    return fallback
                } finally {
                    policyRejectedOnCurrentThread.remove()
                }
            }

            val first = dialOne()
            val protocol: String
            val cipherSuite: String
            val leafCert: X509Certificate
            val firstId: ByteArray
            val firstCreationTime: Long
            try {
                val sess = first.session
                protocol = sess.protocol
                cipherSuite = sess.cipherSuite
                leafCert = sess.peerCertificates.firstOrNull() as? X509Certificate
                    ?: throw SSLHandshakeException("stunnel peer did not present an X.509 certificate")
                firstId = sess.id ?: ByteArray(0)
                firstCreationTime = sess.creationTime
                // In TLS 1.3, both NewSessionTicket and server-side client-cert
                // rejection alerts (certificate_required / bad_certificate) arrive
                // post-handshake on the first read opportunity. Briefly peek so
                // tickets land in clientSessionContext and mTLS fatal alerts surface
                // instead of falsely succeeding (#954).
                if (protocol == "TLSv1.3") {
                    try {
                        first.soTimeout = 250
                        first.inputStream.read()
                    } catch (_: SocketTimeoutException) {
                        // Server accepted the TLS 1.3 handshake and is idle.
                    } catch (sslErr: SSLException) {
                        throw sslErr
                    } catch (_: IOException) {
                        // Non-TLS disconnect from an upstream that closes idle probes.
                    }
                }
            } finally {
                runCatching { first.close() }
            }

            var resumed = false
            if (checkResumption) {
                runCatching {
                    dialOne().use { second ->
                        val s2 = second.session
                        val id2 = s2.id ?: ByteArray(0)
                        resumed = (firstId.isNotEmpty() && firstId.contentEquals(id2)) ||
                            s2.creationTime == firstCreationTime
                    }
                }
            }

            return StunnelProbeResult(
                protocol = protocol,
                cipherSuite = cipherSuite,
                sniSent = config.effectiveSniHost(),
                leafSubject = leafCert.subjectX500Principal.getName(X500Principal.RFC2253),
                leafSha256 = sha256Hex(leafCert.encoded),
                spkiPin = spkiPinOf(leafCert),
                sessionResumed = resumed,
                clientCertRequested = certRequested.get(),
                clientCertSent = certSent.get(),
            )
        }

        internal fun buildSslContext(
            config: StunnelConfigBlob,
            systemTrustManagerOverride: X509TrustManager? = null,
            useBcJsse: Boolean = false,
            keyChainResolver: StunnelKeyChainResolver? = null,
        ): SSLContext {
            val tm = buildTrustManager(config, systemTrustManagerOverride, useBcJsse = useBcJsse)
            val km = buildClientKeyManager(config, keyChainResolver)?.let { arrayOf<KeyManager>(it) }
            val ctx = if (useBcJsse) {
                SSLContext.getInstance("TLS", bcJsseProvider)
            } else {
                SSLContext.getInstance("TLS")
            }
            return ctx.apply {
                init(km, arrayOf<TrustManager>(tm), SecureRandom())
                clientSessionContext?.let { sc ->
                    sc.sessionCacheSize = SESSION_CACHE_SIZE
                    sc.sessionTimeout = SESSION_TIMEOUT_SECONDS
                }
            }
        }

        internal fun configureTlsSocket(sslSocket: SSLSocket, config: StunnelConfigBlob) {
            val supported = sslSocket.supportedProtocols
            val modern = supported.filter { it == "TLSv1.3" || it == "TLSv1.2" }
            if (modern.isNotEmpty()) {
                sslSocket.enabledProtocols = modern.toTypedArray()
            }
            val sniHost = config.effectiveSniHost()
            if (sslSocket is BCSSLSocket) {
                val bcParams = sslSocket.parameters
                bcParams.serverNames = if (sniHost.isNotEmpty()) {
                    try {
                        listOf(BCSNIHostName(sniHost))
                    } catch (e: IllegalArgumentException) {
                        throw IOException("Invalid SNI hostname '$sniHost': ${e.message}", e)
                    }
                } else {
                    emptyList()
                }
                sslSocket.parameters = bcParams
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching {
                    if (SSLSockets.isSupportedSocket(sslSocket)) {
                        SSLSockets.setUseSessionTickets(sslSocket, true)
                    }
                }
            }
            if (sniHost.isNotEmpty()) {
                val params = sslSocket.sslParameters
                val sniName = try {
                    SNIHostName(sniHost)
                } catch (e: IllegalArgumentException) {
                    throw IOException("Invalid SNI hostname '$sniHost': ${e.message}", e)
                }
                params.serverNames = listOf(sniName)
                sslSocket.sslParameters = params
            }
        }

        internal fun buildTrustManager(
            config: StunnelConfigBlob,
            systemTrustManagerOverride: X509TrustManager? = null,
            useBcJsse: Boolean = false,
        ): X509TrustManager {
            val normalizedPin = config.pinnedSha256.trim().takeIf { it.isNotEmpty() }?.let {
                StunnelConfigBlob.normalizePin(it)
                    ?: throw IOException("Invalid certificate SHA-256 pin '$it'")
            }

            return when (config.trustMode) {
                StunnelTrustMode.SYSTEM_CA -> {
                    val sysTm = systemTrustManagerOverride ?: defaultSystemTrustManager()
                    object : X509TrustManager {
                        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
                            sysTm.checkClientTrusted(chain, authType)

                        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                            try {
                                if (chain.isNullOrEmpty()) throw CertificateException("Empty server certificate chain")
                                sysTm.checkServerTrusted(chain, authType)
                                if (normalizedPin != null) {
                                    verifyPin(chain, normalizedPin)
                                }
                            } catch (e: CertificateException) {
                                policyRejectedOnCurrentThread.set(true)
                                throw e
                            }
                        }

                        override fun getAcceptedIssuers(): Array<X509Certificate> = sysTm.acceptedIssuers
                    }
                }
                StunnelTrustMode.CUSTOM_CA -> {
                    val pemCerts = parsePemCertificates(config.caPem)
                    if (pemCerts.isEmpty()) {
                        throw IOException("Custom CA mode requires at least one PEM certificate")
                    }
                    val pkixTm = buildCustomCaPkixTrustManager(pemCerts, preferBc = useBcJsse)
                    val directLeafHashes = pemCerts.mapTo(HashSet()) { sha256Hex(it.encoded) }

                    object : X509TrustManager {
                        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

                        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                            try {
                                if (chain.isNullOrEmpty()) throw CertificateException("Empty server certificate chain")
                                try {
                                    pkixTm.checkServerTrusted(chain, authType)
                                } catch (pkixErr: CertificateException) {
                                    // Also allow a directly pasted self-signed server leaf certificate
                                    // whose BasicConstraints lacks CA:TRUE (which PKIX/Conscrypt can
                                    // reject as a TrustAnchor), provided its DER matches and it is
                                    // within its validity window.
                                    val leaf = chain[0]
                                    if (sha256Hex(leaf.encoded) in directLeafHashes) {
                                        leaf.checkValidity()
                                    } else {
                                        throw pkixErr
                                    }
                                }
                                if (normalizedPin != null) {
                                    verifyPin(chain, normalizedPin)
                                }
                            } catch (e: CertificateException) {
                                policyRejectedOnCurrentThread.set(true)
                                throw e
                            }
                        }

                        override fun getAcceptedIssuers(): Array<X509Certificate> = pemCerts.toTypedArray()
                    }
                }
                StunnelTrustMode.PINNED_CERT -> {
                    val requiredPin = normalizedPin
                        ?: throw IOException("Certificate pinning mode requires a SHA-256 certificate pin")
                    object : X509TrustManager {
                        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

                        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                            try {
                                if (chain.isNullOrEmpty()) throw CertificateException("Empty server certificate chain")
                                verifyPin(chain, requiredPin)
                            } catch (e: CertificateException) {
                                policyRejectedOnCurrentThread.set(true)
                                throw e
                            }
                        }

                        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                    }
                }
            }
        }

        private fun buildCustomCaPkixTrustManager(
            pemCerts: List<X509Certificate>,
            preferBc: Boolean,
        ): X509TrustManager {
            if (!preferBc) {
                runCatching {
                    val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                        load(null, null)
                        pemCerts.forEachIndexed { idx, cert ->
                            setCertificateEntry("custom-$idx", cert)
                        }
                    }
                    val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                        init(ks)
                    }
                    tmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
                }.getOrNull()?.let { return it }
            }
            // Use bundled BouncyCastle 1.87 PKCS12 KeyStore + PKIX TrustManagerFactory so
            // Ed25519, Ed448, ECDSA P-521, and RSASSA-PSS CA roots/intermediates work on
            // Android versions whose platform BKS KeyStore omits those key algorithms (#937).
            val bcKs = KeyStore.getInstance("PKCS12", bcCryptoProvider).apply {
                load(null, null)
                pemCerts.forEachIndexed { idx, cert ->
                    setCertificateEntry("custom-$idx", cert)
                }
            }
            val bcTmf = TrustManagerFactory.getInstance("PKIX", bcJsseProvider).apply {
                init(bcKs)
            }
            return bcTmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
                ?: throw IOException("No X509TrustManager available for custom CA store")
        }

        fun parsePemCertificates(pem: String): List<X509Certificate> {
            val trimmed = pem.trim()
            if (trimmed.isEmpty()) return emptyList()
            return try {
                val cf = runCatching { CertificateFactory.getInstance("X.509", bcCryptoProvider) }
                    .getOrElse { CertificateFactory.getInstance("X.509") }
                cf.generateCertificates(trimmed.byteInputStream(Charsets.UTF_8))
                    .filterIsInstance<X509Certificate>()
            } catch (e: Exception) {
                throw IOException("Failed to parse PEM certificate(s): ${e.message}", e)
            }
        }

        private fun defaultSystemTrustManager(): X509TrustManager {
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(null as KeyStore?)
            return tmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
                ?: throw IOException("No system X509TrustManager available")
        }

        internal fun pinMatchesLeaf(chain: Array<out X509Certificate>, normalizedPin: String): Boolean =
            if (normalizedPin.startsWith("pin-sha256:")) {
                spkiPinOf(chain[0]) == normalizedPin
            } else {
                sha256Hex(chain[0].encoded) == normalizedPin
            }

        private fun verifyPin(chain: Array<out X509Certificate>, normalizedPin: String) {
            val matched = pinMatchesLeaf(chain, normalizedPin)
            if (!matched) {
                val presentedLeaf = sha256Hex(chain[0].encoded)
                throw CertificateException(
                    "Server certificate SHA-256 ($presentedLeaf) does not match configured pin ($normalizedPin)",
                )
            }
        }

        internal fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }

        internal fun spkiPinOf(cert: X509Certificate): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(cert.publicKey.encoded)
            return "pin-sha256:${Base64.getEncoder().encodeToString(digest)}"
        }

        /**
         * RFC 6125 / RFC 2818 hostname and IP SAN verification without relying
         * on `javax.naming` (unavailable on Android).
         */
        internal fun verifyCertificateHostname(expectedHost: String, cert: X509Certificate): Boolean {
            val cleanExpected = expectedHost.trim().removeSurrounding("[", "]").trimEnd('.')
            if (cleanExpected.isEmpty()) return false

            val dnsSans = mutableListOf<String>()
            val ipSans = mutableListOf<String>()
            runCatching { cert.subjectAlternativeNames }.getOrNull()?.forEach { entry ->
                val type = entry.getOrNull(0) as? Int ?: return@forEach
                val value = entry.getOrNull(1)?.toString()?.trim() ?: return@forEach
                when (type) {
                    2 -> if (value.isNotEmpty()) dnsSans.add(value)
                    7 -> if (value.isNotEmpty()) ipSans.add(value)
                }
            }

            if (StunnelConfigBlob.isIpLiteral(cleanExpected)) {
                val targetBytes = runCatching { InetAddress.getByName(cleanExpected).address }.getOrNull()
                    ?: return false
                if (ipSans.isNotEmpty()) {
                    return ipSans.any { san ->
                        val sanBytes = runCatching { InetAddress.getByName(san).address }.getOrNull()
                        sanBytes != null && sanBytes.contentEquals(targetBytes)
                    }
                }
                if (dnsSans.isNotEmpty()) return false
                val cn = extractCommonName(cert.subjectX500Principal) ?: return false
                val cnBytes = runCatching {
                    if (StunnelConfigBlob.isIpLiteral(cn)) InetAddress.getByName(cn).address else null
                }.getOrNull()
                return cnBytes != null && cnBytes.contentEquals(targetBytes)
            }

            val hostLower = cleanExpected.lowercase(Locale.ROOT)
            if (dnsSans.isNotEmpty()) {
                return dnsSans.any { matchesDnsPattern(hostLower, it.trimEnd('.').lowercase(Locale.ROOT)) }
            }
            if (ipSans.isNotEmpty()) return false
            val cn = extractCommonName(cert.subjectX500Principal)?.trimEnd('.')?.lowercase(Locale.ROOT)
                ?: return false
            return matchesDnsPattern(hostLower, cn)
        }

        private fun matchesDnsPattern(hostname: String, pattern: String): Boolean {
            if (pattern.isEmpty() || hostname.isEmpty()) return false
            if (!pattern.contains('*')) return hostname == pattern
            // RFC 6125 single-label leftmost wildcard `*.example.com`.
            if (!pattern.startsWith("*.")) return false
            val suffix = pattern.substring(1) // ".example.com"
            // Require at least two labels in the wildcard base domain.
            if (suffix.count { it == '.' } < 2) return false
            if (!hostname.endsWith(suffix)) return false
            val prefix = hostname.substring(0, hostname.length - suffix.length)
            return prefix.isNotEmpty() && !prefix.contains('.')
        }

        /** Extract the most-specific (first in RFC 2253 order) `CN=` attribute without `javax.naming`. */
        internal fun extractCommonName(principal: X500Principal): String? {
            val rfc2253 = principal.getName(X500Principal.RFC2253)
            if (rfc2253.isEmpty()) return null
            var i = 0
            while (i < rfc2253.length) {
                while (i < rfc2253.length && (rfc2253[i] == ' ' || rfc2253[i] == ',' || rfc2253[i] == '+')) i++
                val eq = rfc2253.indexOf('=', i)
                if (eq < 0) break
                val attr = rfc2253.substring(i, eq).trim()
                i = eq + 1
                val valBuf = StringBuilder()
                if (i < rfc2253.length && rfc2253[i] == '"') {
                    i++
                    while (i < rfc2253.length && rfc2253[i] != '"') {
                        if (rfc2253[i] == '\\' && i + 1 < rfc2253.length) i++
                        valBuf.append(rfc2253[i])
                        i++
                    }
                    if (i < rfc2253.length && rfc2253[i] == '"') i++
                } else {
                    while (i < rfc2253.length && rfc2253[i] != ',' && rfc2253[i] != '+') {
                        if (rfc2253[i] == '\\' && i + 1 < rfc2253.length) i++
                        valBuf.append(rfc2253[i])
                        i++
                    }
                }
                if (attr.equals("CN", ignoreCase = true) || attr == "2.5.4.3") {
                    return valBuf.toString().trim().takeIf { it.isNotEmpty() }
                }
            }
            return null
        }

        internal fun performSocks5Handshake(
            ins: InputStream,
            out: OutputStream,
            targetHost: String,
            targetPort: Int,
            proxyUser: String?,
            proxyPassword: String?,
        ) {
            val greeting = if (!proxyUser.isNullOrEmpty()) {
                byteArrayOf(0x05, 0x02, 0x00, 0x02)
            } else {
                byteArrayOf(0x05, 0x01, 0x00)
            }
            out.write(greeting)
            out.flush()
            val ver = readExactByte(ins)
            if (ver != 0x05) throw IOException("Remote stunnel SOCKS5 bad version 0x${ver.toString(16)}")
            when (val method = readExactByte(ins)) {
                0x00 -> Unit
                0x02 -> {
                    if (proxyUser.isNullOrEmpty()) {
                        throw IOException("Remote stunnel SOCKS5 proxy requested authentication, but no credentials are configured")
                    }
                    val u = proxyUser.toByteArray(Charsets.UTF_8)
                    val p = (proxyPassword ?: "").toByteArray(Charsets.UTF_8)
                    if (u.size > 255 || p.size > 255) {
                        throw IOException("SOCKS5 proxy credentials exceed 255 bytes")
                    }
                    val auth = ByteArrayOutputStream()
                    auth.write(0x01)
                    auth.write(u.size)
                    auth.write(u)
                    auth.write(p.size)
                    auth.write(p)
                    out.write(auth.toByteArray())
                    out.flush()
                    readExactByte(ins)
                    if (readExactByte(ins) != 0x00) {
                        throw IOException("Remote stunnel SOCKS5 authentication failed")
                    }
                }
                0xFF -> throw IOException("Remote stunnel SOCKS5 rejected offered auth methods")
                else -> throw IOException("Remote stunnel SOCKS5 unsupported auth method 0x${method.toString(16)}")
            }

            val req = ByteArrayOutputStream()
            req.write(0x05)
            req.write(0x01)
            req.write(0x00)
            ProxySocketFactory.writeSocks5Destination(req, targetHost)
            req.write((targetPort ushr 8) and 0xFF)
            req.write(targetPort and 0xFF)
            out.write(req.toByteArray())
            out.flush()

            if (readExactByte(ins) != 0x05) throw IOException("Remote stunnel SOCKS5 bad reply version")
            val rep = readExactByte(ins)
            if (rep != 0x00) {
                throw IOException("Remote stunnel SOCKS5 CONNECT failed (reply code $rep)")
            }
            readExactByte(ins) // RSV
            when (val atyp = readExactByte(ins)) {
                0x01 -> skipBytesExact(ins, 4 + 2)
                0x03 -> skipBytesExact(ins, readExactByte(ins) + 2)
                0x04 -> skipBytesExact(ins, 16 + 2)
                else -> throw IOException("Remote stunnel SOCKS5 bad reply ATYP 0x${atyp.toString(16)}")
            }
        }

        internal fun performHttpConnectHandshake(
            ins: InputStream,
            out: OutputStream,
            targetHost: String,
            targetPort: Int,
            proxyUser: String?,
            proxyPassword: String?,
        ) {
            val formattedHost = if (targetHost.contains(':') && !targetHost.startsWith("[")) {
                "[$targetHost]"
            } else {
                targetHost
            }
            val authority = "$formattedHost:$targetPort"
            val req = buildString {
                append("CONNECT ").append(authority).append(" HTTP/1.1\r\n")
                append("Host: ").append(authority).append("\r\n")
                if (!proxyUser.isNullOrEmpty()) {
                    val token = Base64.getEncoder().encodeToString(
                        "$proxyUser:${proxyPassword ?: ""}".toByteArray(Charsets.UTF_8),
                    )
                    append("Proxy-Authorization: Basic ").append(token).append("\r\n")
                }
                append("Proxy-Connection: keep-alive\r\n\r\n")
            }
            out.write(req.toByteArray(Charsets.ISO_8859_1))
            out.flush()

            val statusLine = readHttpLine(ins)
                ?: throw IOException("Remote stunnel HTTP proxy closed connection before CONNECT reply")
            val code = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
            if (code != 200) {
                throw IOException("Remote stunnel HTTP CONNECT failed: $statusLine")
            }
            while (true) {
                val line = readHttpLine(ins) ?: break
                if (line.isEmpty()) break
            }
        }

        private fun parsePlainHttpProxyTarget(
            requestTarget: String,
            hostHeader: String?,
        ): Triple<String, Int, String>? {
            if (requestTarget.startsWith("http://", ignoreCase = true)) {
                val uri = runCatching { URI(requestTarget) }.getOrNull() ?: return null
                val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
                val port = if (uri.port in 1..65535) uri.port else 80
                val rawPath = uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
                val fullPath = if (uri.rawQuery != null) "$rawPath?${uri.rawQuery}" else rawPath
                return Triple(host.removeSurrounding("[", "]"), port, fullPath)
            }
            if (requestTarget.startsWith("/") && !hostHeader.isNullOrBlank()) {
                val hp = StunnelConfigBlob.parseEndpoint(hostHeader, defaultPort = 80) ?: return null
                return Triple(hp.first, hp.second, requestTarget)
            }
            return null
        }

        private fun writeSocks5Reply(out: OutputStream, rep: Int) {
            out.write(
                byteArrayOf(
                    0x05,
                    rep.toByte(),
                    0x00,
                    0x01,
                    0x00,
                    0x00,
                    0x00,
                    0x00,
                    0x00,
                    0x00,
                ),
            )
            out.flush()
        }

        private fun writeHttpError(out: OutputStream, status: Int, reason: String) {
            val resp = "HTTP/1.1 $status $reason\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            runCatching {
                out.write(resp.toByteArray(Charsets.ISO_8859_1))
                out.flush()
            }
        }

        private fun readExactByte(ins: InputStream): Int {
            val b = ins.read()
            if (b < 0) throw IOException("Unexpected EOF during proxy handshake")
            return b and 0xFF
        }

        private fun readFullyExact(ins: InputStream, buf: ByteArray) {
            var off = 0
            while (off < buf.size) {
                val n = ins.read(buf, off, buf.size - off)
                if (n < 0) throw IOException("Unexpected EOF during proxy handshake")
                off += n
            }
        }

        private fun skipBytesExact(ins: InputStream, count: Int) {
            val buf = ByteArray(count)
            readFullyExact(ins, buf)
        }

        private fun readHttpLine(ins: InputStream): String? {
            val buf = ByteArrayOutputStream()
            var sawAny = false
            while (true) {
                val b = ins.read()
                if (b < 0) return if (sawAny) buf.toString("ISO-8859-1") else null
                sawAny = true
                if (b == '\n'.code) break
                if (b != '\r'.code) buf.write(b)
                if (buf.size() > 16 * 1024) throw IOException("HTTP proxy header line exceeds 16 KiB")
            }
            return buf.toString("ISO-8859-1")
        }
    }
}
