package sh.haven.core.local.egress

import android.util.Log
import kotlinx.coroutines.runBlocking
import sh.haven.core.data.agent.AgentConsentManager
import sh.haven.core.data.agent.EgressDecision
import sh.haven.core.data.agent.EgressTarget
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

class EgressDeniedException(message: String) : SecurityException(message)

/**
 * On-device controlled-egress authorization gate and per-sandbox loopback HTTP
 * proxy (`127.0.0.1:<ephemeral>`).
 *
 * Used by:
 * 1. `web_fetch` (via [authorizeAndResolve]) for consent-gated, SSRF-checked
 *    HTTP(S) reads without booting a guest environment.
 * 2. `run_in_uml(network = "egress_consent")` and `run_in_proot(network = "egress_consent")`
 *    via [openSandboxProxy], which opens an ephemeral loopback HTTP/CONNECT
 *    proxy dedicated to that sandbox execution and closes it when the job ends.
 *
 * Every outbound destination passes through:
 * - Pre-consent hostname & IP-literal validation ([SsrfGuard.validateHostPreConsent])
 *   with zero DNS queries so denied or private targets never leak via DNS.
 * - Non-bypassable human approval ([AgentConsentManager.requestEgressConsent]:
 *   `Allow once` / `Allow session` / `Deny`). `SESSION` grants are memoised per
 *   `(sandboxId, host, port)` for up to [SESSION_TTL_MS].
 * - Post-consent DNS resolution + SSRF blocklist verification
 *   ([SsrfGuard.resolveAndValidatePublicAddresses]), dialing the pinned public
 *   [InetAddress] directly so DNS rebinding cannot pivot to `127.0.0.1` or LAN.
 */
@Singleton
class EgressGateProxy(
    private val consentManager: AgentConsentManager,
    private val dnsResolver: (String) -> List<InetAddress>,
    private val clockMs: () -> Long,
) {
    @Inject
    constructor(consentManager: AgentConsentManager) : this(
        consentManager = consentManager,
        dnsResolver = { host -> InetAddress.getAllByName(host).toList() },
        clockMs = System::currentTimeMillis,
    )

    private data class SessionGrantKey(
        val sandboxId: String,
        val host: String,
        val port: Int,
    )

    private val sessionGrants = ConcurrentHashMap<SessionGrantKey, Long>()

    private val proxyExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "haven-egress-gate").apply { isDaemon = true }
    }

    fun clearSessionGrants() {
        sessionGrants.clear()
    }

    /**
     * Validate [rawHost]:[port], obtain or verify user egress consent, and
     * return pinned public [InetAddress] records safe to dial directly.
     *
     * Throws [SsrfBlockedException] on local/private/reserved targets and
     * [EgressDeniedException] when the user denies or times out the prompt.
     */
    suspend fun authorizeAndResolve(
        sandboxId: String,
        clientHint: String?,
        rawHost: String,
        port: Int,
        scheme: String,
        reason: String,
        timeoutMs: Long = DEFAULT_CONSENT_TIMEOUT_MS,
    ): List<InetAddress> {
        if (port !in 1..65535) {
            throw SsrfBlockedException("Invalid target port: $port")
        }
        val normalizedScheme = scheme.lowercase(Locale.ROOT)
        if (normalizedScheme != "https" && normalizedScheme != "http") {
            throw SsrfBlockedException("Unsupported egress scheme: $scheme")
        }

        // 1. Pre-consent check (zero DNS I/O).
        val host = SsrfGuard.validateHostPreConsent(rawHost)

        // 2. Human egress consent (or active SESSION grant for this sandboxId).
        val grantKey = SessionGrantKey(sandboxId, host, port)
        val now = clockMs()
        val cachedExpiry = sessionGrants[grantKey]
        val hasValidSessionGrant = cachedExpiry != null && cachedExpiry > now && !consentManager.isPromptSuppressionActive
        if (!hasValidSessionGrant) {
            if (cachedExpiry != null) {
                sessionGrants.remove(grantKey, cachedExpiry)
            }
            val target = EgressTarget(
                requestId = UUID.randomUUID().toString(),
                sandboxId = sandboxId,
                host = host,
                port = port,
                scheme = normalizedScheme,
                reason = reason,
            )
            val decision = consentManager.requestEgressConsent(
                target = target,
                clientHint = clientHint,
                timeoutMs = timeoutMs,
            )
            when (decision) {
                EgressDecision.ONCE -> Unit
                EgressDecision.SESSION -> sessionGrants[grantKey] = clockMs() + SESSION_TTL_MS
                EgressDecision.DENY -> throw EgressDeniedException("Egress to $host:$port denied")
            }
        }

        // 3. Post-consent DNS resolution + SSRF verification (pinned IPs).
        return SsrfGuard.resolveAndValidatePublicAddresses(host, dnsResolver)
    }

    /**
     * Start an ephemeral loopback (`127.0.0.1`) HTTP/CONNECT proxy bound for a
     * single sandbox run (`proot-sandbox` or `uml-sandbox`). Closing the
     * returned [SandboxProxyHandle] tears down the listener and any live
     * client/upstream sockets.
     */
    fun openSandboxProxy(
        sandboxId: String,
        clientHint: String?,
        consentTimeoutMs: Long = DEFAULT_CONSENT_TIMEOUT_MS,
    ): SandboxProxyHandle {
        val server = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        val closed = AtomicBoolean(false)
        val liveSockets = ConcurrentHashMap.newKeySet<Socket>()

        val handle = SandboxProxyHandle(
            port = server.localPort,
            isClosedProvider = { closed.get() && server.isClosed },
            onClose = {
                if (closed.compareAndSet(false, true)) {
                    runCatching { server.close() }
                    for (s in liveSockets) {
                        runCatching { s.close() }
                    }
                    liveSockets.clear()
                }
            },
        )

        proxyExecutor.execute {
            while (!closed.get()) {
                val client = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                if (closed.get()) {
                    runCatching { client.close() }
                    break
                }
                liveSockets.add(client)
                proxyExecutor.execute {
                    try {
                        handleProxyClient(
                            client = client,
                            sandboxId = sandboxId,
                            clientHint = clientHint,
                            consentTimeoutMs = consentTimeoutMs,
                            liveSockets = liveSockets,
                            closed = closed,
                        )
                    } catch (e: Exception) {
                        Log.d(TAG, "Proxy client closed ($sandboxId): ${e.message}")
                    } finally {
                        liveSockets.remove(client)
                        runCatching { client.close() }
                    }
                }
            }
        }
        return handle
    }

    class SandboxProxyHandle internal constructor(
        val port: Int,
        private val isClosedProvider: () -> Boolean = { false },
        private val onClose: () -> Unit,
    ) : Closeable {
        val isClosed: Boolean get() = isClosedProvider()
        val loopbackProxyUrl: String get() = "http://127.0.0.1:$port"
        /** `169.254.2.2` is passt's local-mode gateway address inside UML. */
        val umlGuestProxyUrl: String get() = "http://169.254.2.2:$port"

        fun proxyEnvVars(proxyUrl: String = loopbackProxyUrl): Map<String, String> = linkedMapOf(
            "HTTP_PROXY" to proxyUrl,
            "HTTPS_PROXY" to proxyUrl,
            "ALL_PROXY" to proxyUrl,
            "http_proxy" to proxyUrl,
            "https_proxy" to proxyUrl,
            "all_proxy" to proxyUrl,
            "NO_PROXY" to "localhost,127.0.0.1,::1",
            "no_proxy" to "localhost,127.0.0.1,::1",
        )

        override fun close() = onClose()
    }

    private fun handleProxyClient(
        client: Socket,
        sandboxId: String,
        clientHint: String?,
        consentTimeoutMs: Long,
        liveSockets: MutableSet<Socket>,
        closed: AtomicBoolean,
    ) {
        client.soTimeout = HEADER_READ_TIMEOUT_MS
        val input = BufferedInputStream(client.getInputStream())
        val output = client.getOutputStream()

        val requestLine = readHttpLine(input, MAX_LINE_BYTES) ?: return
        if (requestLine.isBlank()) return
        val parts = requestLine.trim().split(Regex("\\s+"), limit = 3)
        if (parts.size < 2) {
            writeProxyError(output, 400, "Bad Request", "Malformed proxy request line")
            return
        }
        val method = parts[0].uppercase(Locale.ROOT)
        val rawTarget = parts[1]
        val httpVersion = if (parts.size >= 3) parts[2] else "HTTP/1.1"

        val headers = mutableListOf<Pair<String, String>>()
        while (true) {
            val line = readHttpLine(input, MAX_LINE_BYTES)
                ?: throw IOException("Unexpected EOF while reading proxy headers")
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers += line.substring(0, colon).trim() to line.substring(colon + 1).trim()
            }
            if (headers.size > MAX_HEADER_COUNT) {
                writeProxyError(output, 431, "Request Header Fields Too Large", "Too many headers")
                return
            }
        }

        if (method == "CONNECT") {
            val (host, port) = try {
                parseConnectAuthority(rawTarget)
            } catch (e: IllegalArgumentException) {
                writeProxyError(output, 400, "Bad Request", e.message ?: "Invalid CONNECT authority")
                return
            }
            val addresses = try {
                runBlocking {
                    authorizeAndResolve(
                        sandboxId = sandboxId,
                        clientHint = clientHint,
                        rawHost = host,
                        port = port,
                        scheme = if (port == 80) "http" else "https",
                        reason = "$sandboxId CONNECT $host:$port",
                        timeoutMs = consentTimeoutMs,
                    )
                }
            } catch (e: SsrfBlockedException) {
                writeProxyError(output, 403, "Forbidden", e.message ?: "Blocked destination")
                return
            } catch (e: EgressDeniedException) {
                writeProxyError(output, 403, "Forbidden", e.message ?: "Egress denied")
                return
            }

            val upstream = try {
                dialPinned(addresses, port)
            } catch (e: IOException) {
                writeProxyError(output, 502, "Bad Gateway", "Upstream connect failed: ${e.message}")
                return
            }
            liveSockets.add(upstream)
            try {
                client.soTimeout = STREAM_IDLE_TIMEOUT_MS
                upstream.soTimeout = STREAM_IDLE_TIMEOUT_MS
                output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                output.flush()
                relayBidirectional(
                    clientIn = input,
                    clientOut = output,
                    upstream = upstream,
                    closed = closed,
                )
            } finally {
                liveSockets.remove(upstream)
                runCatching { upstream.close() }
            }
            return
        }

        // Plain HTTP proxy request (`GET http://host[:port]/path HTTP/1.1`)
        val uri = try {
            URI(rawTarget)
        } catch (_: Exception) {
            writeProxyError(output, 400, "Bad Request", "Invalid proxy target URI")
            return
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http") {
            writeProxyError(output, 400, "Bad Request", "Plain HTTP proxy requests require http:// URI (use CONNECT for TLS)")
            return
        }
        val rawHost = uri.host ?: extractAuthorityHostFallback(uri.rawAuthority) ?: run {
            writeProxyError(output, 400, "Bad Request", "Missing host in proxy URI")
            return
        }
        val port = if (uri.port > 0) uri.port else 80
        val addresses = try {
            runBlocking {
                authorizeAndResolve(
                    sandboxId = sandboxId,
                    clientHint = clientHint,
                    rawHost = rawHost,
                    port = port,
                    scheme = "http",
                    reason = "$sandboxId $method $rawHost:$port",
                    timeoutMs = consentTimeoutMs,
                )
            }
        } catch (e: SsrfBlockedException) {
            writeProxyError(output, 403, "Forbidden", e.message ?: "Blocked destination")
            return
        } catch (e: EgressDeniedException) {
            writeProxyError(output, 403, "Forbidden", e.message ?: "Egress denied")
            return
        }

        val upstream = try {
            dialPinned(addresses, port)
        } catch (e: IOException) {
            writeProxyError(output, 502, "Bad Gateway", "Upstream connect failed: ${e.message}")
            return
        }
        liveSockets.add(upstream)
        try {
            client.soTimeout = STREAM_IDLE_TIMEOUT_MS
            upstream.soTimeout = STREAM_IDLE_TIMEOUT_MS
            val originPath = buildString {
                val p = uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
                append(p)
                uri.rawQuery?.takeIf { it.isNotEmpty() }?.let { append('?').append(it) }
            }
            val outReq = buildString {
                append("$method $originPath $httpVersion\r\n")
                var sawHost = false
                for ((k, v) in headers) {
                    val lk = k.lowercase(Locale.ROOT)
                    if (lk == "proxy-connection" || lk == "proxy-authorization" || lk == "connection") {
                        continue
                    }
                    if (lk == "host") sawHost = true
                    append("$k: $v\r\n")
                }
                if (!sawHost) {
                    val hostHeader = if (port == 80) rawHost else "$rawHost:$port"
                    append("Host: $hostHeader\r\n")
                }
                append("Connection: close\r\n\r\n")
            }
            val upOut = upstream.getOutputStream()
            upOut.write(outReq.toByteArray(StandardCharsets.ISO_8859_1))
            // Forward any request body bytes already buffered or sent with Content-Length.
            val contentLen = headers.firstOrNull { it.first.equals("Content-Length", ignoreCase = true) }
                ?.second?.toLongOrNull() ?: 0L
            if (contentLen > 0L) {
                copyBounded(input, upOut, contentLen)
            }
            upOut.flush()
            upstream.getInputStream().copyTo(output)
            output.flush()
        } finally {
            liveSockets.remove(upstream)
            runCatching { upstream.close() }
        }
    }

    private fun dialPinned(addresses: List<InetAddress>, port: Int): Socket {
        var lastError: IOException? = null
        for (addr in addresses) {
            val sock = Socket()
            try {
                sock.tcpNoDelay = true
                sock.connect(InetSocketAddress(addr, port), UPSTREAM_CONNECT_TIMEOUT_MS)
                return sock
            } catch (e: IOException) {
                runCatching { sock.close() }
                lastError = e
            }
        }
        throw lastError ?: IOException("No reachable addresses")
    }

    private fun relayBidirectional(
        clientIn: InputStream,
        clientOut: OutputStream,
        upstream: Socket,
        closed: AtomicBoolean,
    ) {
        val upIn = upstream.getInputStream()
        val upOut = upstream.getOutputStream()
        val upstreamToClient = proxyExecutor.submit {
            try {
                val buf = ByteArray(16 * 1024)
                while (!closed.get()) {
                    val n = upIn.read(buf)
                    if (n < 0) break
                    clientOut.write(buf, 0, n)
                    clientOut.flush()
                }
            } catch (_: IOException) {
            } finally {
                runCatching { upstream.shutdownOutput() }
            }
        }
        try {
            val buf = ByteArray(16 * 1024)
            while (!closed.get()) {
                val n = clientIn.read(buf)
                if (n < 0) break
                upOut.write(buf, 0, n)
                upOut.flush()
            }
            runCatching { upstream.shutdownOutput() }
            runCatching { upstreamToClient.get() }
        } catch (_: IOException) {
        } finally {
            upstreamToClient.cancel(true)
        }
    }

    private fun copyBounded(input: InputStream, output: OutputStream, maxBytes: Long) {
        var remaining = maxBytes
        val buf = ByteArray(8192)
        while (remaining > 0L) {
            val toRead = minOf(buf.size.toLong(), remaining).toInt()
            val n = input.read(buf, 0, toRead)
            if (n < 0) break
            output.write(buf, 0, n)
            remaining -= n
        }
    }

    private fun readHttpLine(input: InputStream, maxBytes: Int): String? {
        val sb = StringBuilder()
        var sawByte = false
        while (sb.length < maxBytes) {
            val b = input.read()
            if (b < 0) {
                return if (sawByte) sb.toString().trimEnd('\r') else null
            }
            sawByte = true
            if (b == '\n'.code) {
                return sb.toString().trimEnd('\r')
            }
            sb.append(b.toChar())
        }
        throw IOException("HTTP line exceeded $maxBytes bytes")
    }

    private fun writeProxyError(output: OutputStream, status: Int, statusText: String, detail: String) {
        val safeDetail = detail.replace("\r", " ").replace("\n", " ").take(300)
        val body = "$status $statusText: $safeDetail\n".toByteArray(StandardCharsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 $status $statusText\r\n")
            append("Content-Type: text/plain; charset=utf-8\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray(StandardCharsets.ISO_8859_1)
        runCatching {
            output.write(header)
            output.write(body)
            output.flush()
        }
    }

    companion object {
        private const val TAG = "EgressGateProxy"
        const val DEFAULT_CONSENT_TIMEOUT_MS = 55_000L
        const val SESSION_TTL_MS = 8 * 60 * 60_000L
        private const val HEADER_READ_TIMEOUT_MS = 15_000
        private const val UPSTREAM_CONNECT_TIMEOUT_MS = 15_000
        private const val STREAM_IDLE_TIMEOUT_MS = 120_000
        private const val MAX_LINE_BYTES = 8192
        private const val MAX_HEADER_COUNT = 128

        internal fun parseConnectAuthority(raw: String): Pair<String, Int> {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) throw IllegalArgumentException("Empty CONNECT target")
            if (trimmed.startsWith("[")) {
                val close = trimmed.indexOf(']')
                if (close <= 1) throw IllegalArgumentException("Malformed IPv6 CONNECT target")
                val host = trimmed.substring(1, close)
                val rest = trimmed.substring(close + 1)
                val port = if (rest.isEmpty()) {
                    443
                } else if (rest.startsWith(":")) {
                    rest.substring(1).toIntOrNull()
                        ?: throw IllegalArgumentException("Invalid CONNECT port")
                } else {
                    throw IllegalArgumentException("Malformed IPv6 CONNECT authority")
                }
                if (port !in 1..65535) throw IllegalArgumentException("CONNECT port out of range")
                return host to port
            }
            val colon = trimmed.lastIndexOf(':')
            if (colon <= 0 || trimmed.indexOf(':') != colon) {
                throw IllegalArgumentException("CONNECT authority requires host:port")
            }
            val host = trimmed.substring(0, colon)
            val port = trimmed.substring(colon + 1).toIntOrNull()
                ?: throw IllegalArgumentException("Invalid CONNECT port")
            if (port !in 1..65535) throw IllegalArgumentException("CONNECT port out of range")
            return host to port
        }

        private fun extractAuthorityHostFallback(rawAuthority: String?): String? {
            if (rawAuthority.isNullOrBlank()) return null
            if ('@' in rawAuthority) return null
            if (rawAuthority.startsWith("[")) {
                val close = rawAuthority.indexOf(']')
                return if (close > 1) rawAuthority.substring(1, close) else null
            }
            return rawAuthority.substringBefore(':')
        }
    }
}
