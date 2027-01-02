package sh.haven.core.ssh.server

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import sh.haven.core.security.SftpServerHostKey
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Authorized client SSH public key for [EmbeddedSftpServer] (#1014).
 *
 * Supports `ssh-ed25519`, `ecdsa-sha2-nistp256`, `ecdsa-sha2-nistp384`,
 * `ecdsa-sha2-nistp521`, and `ssh-rsa` (authenticated exclusively with
 * `rsa-sha2-256` or `rsa-sha2-512` signatures — legacy SHA-1 `ssh-rsa`
 * signatures are rejected).
 */
data class SftpAuthorizedClientKey(
    val keyType: String,
    val publicKeyBlob: ByteArray,
    val fingerprintSha256: String,
    val comment: String,
    val allowWrite: Boolean = true,
) {
    override fun equals(other: Any?): Boolean =
        other is SftpAuthorizedClientKey &&
            fingerprintSha256 == other.fingerprintSha256 &&
            allowWrite == other.allowWrite &&
            comment == other.comment

    override fun hashCode(): Int = fingerprintSha256.hashCode()

    fun verifySignature(signatureAlgorithm: String, signedData: ByteArray, signatureBlob: ByteArray): Boolean {
        val sigBuf = SshReader(signatureBlob)
        val blobAlg = sigBuf.readString()
        val rawSig = sigBuf.readBytes()
        if (sigBuf.remaining() != 0 || blobAlg != signatureAlgorithm) return false

        return when (keyType) {
            "ssh-ed25519" -> {
                if (signatureAlgorithm != "ssh-ed25519" || rawSig.size != 64) return false
                val keyBuf = SshReader(publicKeyBlob)
                if (keyBuf.readString() != "ssh-ed25519") return false
                val pubBytes = keyBuf.readBytes()
                if (pubBytes.size != 32) return false
                val verifier = Ed25519Signer()
                verifier.init(false, Ed25519PublicKeyParameters(pubBytes, 0))
                verifier.update(signedData, 0, signedData.size)
                verifier.verifySignature(rawSig)
            }
            "ecdsa-sha2-nistp256", "ecdsa-sha2-nistp384", "ecdsa-sha2-nistp521" -> {
                if (signatureAlgorithm != keyType) return false
                val (curveStdName, jcaSigAlg) = when (keyType) {
                    "ecdsa-sha2-nistp256" -> "secp256r1" to "SHA256withECDSA"
                    "ecdsa-sha2-nistp384" -> "secp384r1" to "SHA384withECDSA"
                    else -> "secp521r1" to "SHA512withECDSA"
                }
                val pubKey = decodeEcdsaPublicKey(publicKeyBlob, keyType, curveStdName) ?: return false
                val derSig = sshEcdsaBlobToDer(rawSig) ?: return false
                val verifier = Signature.getInstance(jcaSigAlg)
                verifier.initVerify(pubKey)
                verifier.update(signedData)
                verifier.verify(derSig)
            }
            "ssh-rsa" -> {
                // Reject legacy SHA-1 "ssh-rsa" signature algorithm; accept only RFC 8332 SHA-2.
                val jcaSigAlg = when (signatureAlgorithm) {
                    "rsa-sha2-256" -> "SHA256withRSA"
                    "rsa-sha2-512" -> "SHA512withRSA"
                    else -> return false
                }
                val pubKey = decodeRsaPublicKey(publicKeyBlob) ?: return false
                val verifier = Signature.getInstance(jcaSigAlg)
                verifier.initVerify(pubKey)
                verifier.update(signedData)
                verifier.verify(rawSig)
            }
            else -> false
        }
    }

    companion object {
        private val SUPPORTED_KEY_TYPES = setOf(
            "ssh-ed25519",
            "ecdsa-sha2-nistp256",
            "ecdsa-sha2-nistp384",
            "ecdsa-sha2-nistp521",
            "ssh-rsa",
        )

        fun fingerprintOf(publicKeyBlob: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(publicKeyBlob)
            return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
        }

        /**
         * Parses a single OpenSSH `authorized_keys` line (`<type> <base64> [comment]`,
         * optionally preceded by `authorized_keys` options).
         */
        fun parse(line: String, allowWrite: Boolean = true): SftpAuthorizedClientKey {
            val trimmed = line.trim()
            require(trimmed.isNotEmpty() && !trimmed.startsWith("#")) { "Empty or comment public key line" }
            val tokens = trimmed.split(Regex("\\s+"))
            val typeIdx = tokens.indexOfFirst { it in SUPPORTED_KEY_TYPES }
            require(typeIdx >= 0 && typeIdx + 1 < tokens.size) {
                "Unsupported or malformed SSH public key (expected one of $SUPPORTED_KEY_TYPES)"
            }
            val expectedType = tokens[typeIdx]
            val blob = try {
                Base64.getDecoder().decode(tokens[typeIdx + 1])
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("Invalid Base64 in SSH public key", e)
            }
            val reader = SshReader(blob)
            val embeddedType = reader.readString()
            require(embeddedType == expectedType) {
                "Public key header '$expectedType' does not match encoded key type '$embeddedType'"
            }
            // Validate structural fields per key type up front
            when (expectedType) {
                "ssh-ed25519" -> {
                    val pub = reader.readBytes()
                    require(pub.size == 32 && reader.remaining() == 0) { "Invalid ssh-ed25519 public key length" }
                }
                "ecdsa-sha2-nistp256", "ecdsa-sha2-nistp384", "ecdsa-sha2-nistp521" -> {
                    val curveName = expectedType.removePrefix("ecdsa-sha2-")
                    require(reader.readString() == curveName) { "ECDSA curve mismatch" }
                    val q = reader.readBytes()
                    require(q.isNotEmpty() && q[0] == 0x04.toByte() && reader.remaining() == 0) {
                        "Unsupported ECDSA point encoding (expected uncompressed 0x04)"
                    }
                }
                "ssh-rsa" -> {
                    val e = BigInteger(reader.readBytes())
                    val n = BigInteger(reader.readBytes())
                    require(e > BigInteger.ONE && n.bitLength() >= 2048 && reader.remaining() == 0) {
                        "RSA public key must be at least 2048 bits"
                    }
                }
            }
            val comment = if (typeIdx + 2 < tokens.size) {
                tokens.subList(typeIdx + 2, tokens.size).joinToString(" ")
            } else {
                ""
            }
            return SftpAuthorizedClientKey(
                keyType = expectedType,
                publicKeyBlob = blob,
                fingerprintSha256 = fingerprintOf(blob),
                comment = comment,
                allowWrite = allowWrite,
            )
        }

        private fun decodeRsaPublicKey(blob: ByteArray): PublicKey? = runCatching {
            val r = SshReader(blob)
            if (r.readString() != "ssh-rsa") return null
            val e = BigInteger(r.readBytes())
            val n = BigInteger(r.readBytes())
            if (e <= BigInteger.ONE || n.bitLength() < 2048) return null
            KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(n, e))
        }.getOrNull()

        private fun decodeEcdsaPublicKey(blob: ByteArray, expectedType: String, stdCurve: String): PublicKey? = runCatching {
            val r = SshReader(blob)
            if (r.readString() != expectedType) return null
            r.readString() // identifier (nistp256/384/521)
            val q = r.readBytes()
            if (q.isEmpty() || q[0] != 0x04.toByte() || (q.size - 1) % 2 != 0) return null
            val coordLen = (q.size - 1) / 2
            val x = BigInteger(1, q.copyOfRange(1, 1 + coordLen))
            val y = BigInteger(1, q.copyOfRange(1 + coordLen, q.size))
            val params = AlgorithmParameters.getInstance("EC").apply {
                init(ECGenParameterSpec(stdCurve))
            }.getParameterSpec(ECParameterSpec::class.java)
            KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), params))
        }.getOrNull()

        /** Converts SSH ECDSA `mpint r || mpint s` signature blob into ASN.1 DER `SEQUENCE { INTEGER r, INTEGER s }`. */
        internal fun sshEcdsaBlobToDer(sshBlob: ByteArray): ByteArray? = runCatching {
            val reader = SshReader(sshBlob)
            val r = BigInteger(reader.readBytes())
            val s = BigInteger(reader.readBytes())
            if (reader.remaining() != 0 || r.signum() <= 0 || s.signum() <= 0) return null
            val rBytes = r.toByteArray()
            val sBytes = s.toByteArray()
            val seqContent = ByteArrayOutputStream()
            writeDerTagAndBytes(seqContent, 0x02, rBytes)
            writeDerTagAndBytes(seqContent, 0x02, sBytes)
            val out = ByteArrayOutputStream()
            writeDerTagAndBytes(out, 0x30, seqContent.toByteArray())
            out.toByteArray()
        }.getOrNull()

        private fun writeDerTagAndBytes(out: ByteArrayOutputStream, tag: Int, content: ByteArray) {
            out.write(tag)
            val len = content.size
            when {
                len < 0x80 -> out.write(len)
                len <= 0xFF -> {
                    out.write(0x81)
                    out.write(len)
                }
                else -> {
                    out.write(0x82)
                    out.write((len ushr 8) and 0xFF)
                    out.write(len and 0xFF)
                }
            }
            out.write(content)
        }
    }
}

/** Snapshot of an authenticated client currently connected to [EmbeddedSftpServer] (#1014). */
data class SftpActiveClientSession(
    val sessionId: String,
    val remoteAddress: String,
    val username: String,
    val clientBanner: String,
    val keyFingerprintSha256: String,
    val keyComment: String,
    val writable: Boolean,
    val connectedAtEpochMs: Long,
    val bytesRead: Long,
    val bytesWritten: Long,
)

/**
 * In-process, SFTP-only SSHv2 server (#1014).
 *
 * Security invariants:
 * - Never binds to `0.0.0.0` by accident: callers pass an explicit [bindAddress]
 *   (defaulting to `127.0.0.1`).
 * - `publickey` authentication only (`password`, `keyboard-interactive`, and `none`
 *   are rejected).
 * - Disables interactive shells, command execution (`exec`), PTY allocation, X11,
 *   agent forwarding, and TCP port forwarding (`direct-tcpip` / `tcpip-forward`);
 *   only `subsystem "sftp"` (SFTPv3 + `posix-rename@openssh.com` +
 *   `statvfs@openssh.com`) is served.
 * - Supports live client key revocation ([revokeClientKey]) which atomically removes
 *   the key from the authorized set and immediately closes active sockets using it.
 */
class EmbeddedSftpServer(
    private val bindAddress: InetAddress = InetAddress.getLoopbackAddress(),
    private val requestedPort: Int = 0,
    val hostKey: SftpServerHostKey,
    private val backend: SftpShareBackend,
    val requiredUsername: String? = "haven",
    initialAuthorizedKeys: Collection<SftpAuthorizedClientKey> = emptyList(),
    private val handshakeTimeoutMs: Int = 30_000,
    private val idleSessionTimeoutMs: Int = 300_000,
    private val onShareUnavailable: ((String) -> Unit)? = null,
    private val onUnexpectedExit: ((String) -> Unit)? = null,
) : Closeable {

    private val authorizedKeys = ConcurrentHashMap<String, SftpAuthorizedClientKey>().apply {
        for (key in initialAuthorizedKeys) {
            put(key.fingerprintSha256, key)
        }
    }

    private val liveConnections = ConcurrentHashMap<String, ActiveConnectionHandle>()
    private val openClientSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val _activeSessions = MutableStateFlow<List<SftpActiveClientSession>>(emptyList())
    val activeSessionsFlow: StateFlow<List<SftpActiveClientSession>> = _activeSessions.asStateFlow()

    private val running = AtomicBoolean(false)
    private val shareRevokedNotified = AtomicBoolean(false)
    private val executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "haven-sftp-server").apply { isDaemon = true }
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    val isRunning: Boolean get() = running.get()

    val boundPort: Int
        get() = serverSocket?.localPort ?: error("EmbeddedSftpServer is not started")

    val boundAddress: InetAddress
        get() = serverSocket?.inetAddress ?: bindAddress

    @Synchronized
    fun start() {
        if (running.get()) return
        if (!backend.isAvailable()) {
            throw IOException(backend.unavailableReason() ?: "Share folder is not accessible")
        }
        val sock = ServerSocket()
        sock.reuseAddress = true
        sock.bind(InetSocketAddress(bindAddress, requestedPort), 32)
        serverSocket = sock
        running.set(true)
        executor.execute { acceptLoop(sock) }
    }

    @Synchronized
    fun stop() {
        if (!running.getAndSet(false)) return
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        closeAllAcceptedSockets()
        publishActiveSessions()
        executor.shutdownNow()
    }

    override fun close() = stop()

    private fun closeAllAcceptedSockets() {
        for (conn in liveConnections.values) {
            conn.closeQuietly()
        }
        liveConnections.clear()
        for (sock in openClientSockets) {
            try {
                sock.close()
            } catch (_: Exception) {
            }
        }
        openClientSockets.clear()
    }

    /** Closes the underlying [ServerSocket] and any open client sockets without marking [running] false, simulating an unexpected OS socket reset in tests. */
    internal fun simulateUnexpectedListenerCloseForTest() {
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        for (sock in openClientSockets) {
            try {
                sock.close()
            } catch (_: Exception) {
            }
        }
    }

    fun listAuthorizedKeys(): List<SftpAuthorizedClientKey> =
        authorizedKeys.values.sortedBy { it.fingerprintSha256 }

    fun authorizeClientKey(key: SftpAuthorizedClientKey) {
        authorizedKeys[key.fingerprintSha256] = key
    }

    fun authorizeClientKey(publicKeyLine: String, allowWrite: Boolean = true): SftpAuthorizedClientKey {
        val parsed = SftpAuthorizedClientKey.parse(publicKeyLine, allowWrite)
        authorizeClientKey(parsed)
        return parsed
    }

    /**
     * Removes [fingerprintSha256] from the authorized key set and immediately disconnects
     * any active client sessions authenticated with that key.
     *
     * @return number of active sessions terminated.
     */
    fun revokeClientKey(fingerprintSha256: String): Int {
        authorizedKeys.remove(fingerprintSha256)
        var disconnected = 0
        for ((id, handle) in liveConnections) {
            if (handle.keyFingerprintSha256 == fingerprintSha256) {
                if (liveConnections.remove(id, handle)) {
                    handle.closeQuietly()
                    disconnected++
                }
            }
        }
        publishActiveSessions()
        return disconnected
    }

    /** Immediately disconnects a single active client session by [sessionId]. */
    fun disconnectSession(sessionId: String): Boolean {
        val handle = liveConnections.remove(sessionId) ?: return false
        handle.closeQuietly()
        publishActiveSessions()
        return true
    }

    fun activeSessions(): List<SftpActiveClientSession> =
        liveConnections.values.map { it.snapshot() }.sortedBy { it.connectedAtEpochMs }

    private fun publishActiveSessions() {
        _activeSessions.value = activeSessions()
    }

    internal fun notifyBackendUnavailableIfNeeded(reason: String) {
        if (shareRevokedNotified.compareAndSet(false, true)) {
            onShareUnavailable?.invoke(reason)
            // Tear down all active client sockets immediately when Android revokes folder access.
            for ((id, handle) in liveConnections) {
                if (liveConnections.remove(id, handle)) {
                    handle.closeQuietly()
                }
            }
            publishActiveSessions()
        }
    }

    private fun acceptLoop(sock: ServerSocket) {
        while (running.get()) {
            val client = try {
                sock.accept()
            } catch (e: SocketException) {
                if (running.getAndSet(false)) {
                    tearDownUnexpectedly(e.message ?: "Listener socket closed unexpectedly")
                }
                break
            } catch (e: IOException) {
                if (!running.get()) break
                if (sock.isClosed) {
                    if (running.getAndSet(false)) {
                        tearDownUnexpectedly(e.message ?: "Listener I/O failure")
                    }
                    break
                }
                continue
            }
            openClientSockets.add(client)
            if (!running.get()) {
                openClientSockets.remove(client)
                try {
                    client.close()
                } catch (_: Exception) {
                }
                break
            }
            executor.execute {
                val handler = SftpClientConnectionHandler(client)
                try {
                    handler.run()
                } catch (_: Throwable) {
                    // Connection closed or protocol error; socket cleaned up in finally.
                } finally {
                    openClientSockets.remove(client)
                    handler.cleanup()
                }
            }
        }
        if (running.getAndSet(false)) {
            tearDownUnexpectedly("Listener loop exited unexpectedly")
        }
    }

    private fun tearDownUnexpectedly(reason: String) {
        serverSocket = null
        closeAllAcceptedSockets()
        publishActiveSessions()
        onUnexpectedExit?.invoke(reason)
        executor.shutdownNow()
    }

    private class ActiveConnectionHandle(
        val sessionId: String,
        val socket: Socket,
        val remoteAddress: String,
        val username: String,
        val clientBanner: String,
        val keyFingerprintSha256: String,
        val keyComment: String,
        val writable: Boolean,
        val connectedAtEpochMs: Long,
        val bytesRead: AtomicLong = AtomicLong(0L),
        val bytesWritten: AtomicLong = AtomicLong(0L),
    ) {
        fun snapshot(): SftpActiveClientSession = SftpActiveClientSession(
            sessionId = sessionId,
            remoteAddress = remoteAddress,
            username = username,
            clientBanner = clientBanner,
            keyFingerprintSha256 = keyFingerprintSha256,
            keyComment = keyComment,
            writable = writable,
            connectedAtEpochMs = connectedAtEpochMs,
            bytesRead = bytesRead.get(),
            bytesWritten = bytesWritten.get(),
        )

        fun closeQuietly() {
            runCatching { socket.close() }
        }
    }

    private data class AuthSuccess(
        val username: String,
        val key: SftpAuthorizedClientKey,
    )

    private inner class SftpClientConnectionHandler(
        private val socket: Socket,
    ) {
        private val random = SecureRandom()
        private val connectionUuid = UUID.randomUUID().toString()
        private var registeredHandle: ActiveConnectionHandle? = null

        private lateinit var input: DataInputStream
        private lateinit var output: OutputStream

        private var clientBanner: String = ""
        private var exchangeSessionId: ByteArray? = null

        private var sendSeq: Long = 0L
        private var recvSeq: Long = 0L
        private var strictKexNegotiated: Boolean = false
        private var clientWantsExtInfo: Boolean = false
        private var initialKexDone: Boolean = false

        private var sendState: PacketCipherState = PacketCipherState.Cleartext
        private var recvState: PacketCipherState = PacketCipherState.Cleartext

        private var pendingClientKexInitPayload: ByteArray? = null
        private var lastServerKexInitPayload: ByteArray? = null

        // Single SFTP session channel state
        private var channelOpen = false
        private var sftpStarted = false
        private var peerChannelId = 0
        private val localChannelId = 0
        private var peerWindowSize: Long = 0L
        private var peerMaxPacketSize: Int = 32_768
        private var localWindowRemaining: Long = INITIAL_LOCAL_WINDOW
        private val sftpFrameAccumulator = ByteArrayOutputStream()

        // SFTP handles
        private val nextHandleId = AtomicInteger(1)
        private val openReaders = ConcurrentHashMap<String, SftpRandomAccessReader>()
        private val openWriters = ConcurrentHashMap<String, SftpRandomAccessWriter>()
        private val openDirs = ConcurrentHashMap<String, ArrayDeque<SftpShareEntry>>()

        private var sessionWritable: Boolean = false

        fun run() {
            socket.tcpNoDelay = true
            socket.soTimeout = handshakeTimeoutMs
            input = DataInputStream(socket.getInputStream())
            output = socket.getOutputStream()

            // 1. Version banner exchange (RFC 4253 §4.2)
            output.write("$SERVER_BANNER\r\n".toByteArray(Charsets.US_ASCII))
            output.flush()
            clientBanner = readClientBanner()
            if (!clientBanner.startsWith("SSH-2.0-") && !clientBanner.startsWith("SSH-1.99-")) {
                throw IOException("Unsupported SSH protocol version: $clientBanner")
            }

            // 2. Initial key exchange
            performKeyExchange(initialClientKexInit = null)
            initialKexDone = true

            if (clientWantsExtInfo) {
                sendExtInfo()
            }

            // 3. Authenticate via ssh-userauth (publickey only)
            val authResult = performUserAuth()
            socket.soTimeout = idleSessionTimeoutMs

            sessionWritable = !backend.readOnly && authResult.key.allowWrite
            val remoteAddr = (socket.remoteSocketAddress as? InetSocketAddress)
                ?.let { "${it.address.hostAddress}:${it.port}" }
                ?: socket.inetAddress.hostAddress.orEmpty()
            val handle = ActiveConnectionHandle(
                sessionId = connectionUuid,
                socket = socket,
                remoteAddress = remoteAddr,
                username = authResult.username,
                clientBanner = clientBanner,
                keyFingerprintSha256 = authResult.key.fingerprintSha256,
                keyComment = authResult.key.comment,
                writable = sessionWritable,
                connectedAtEpochMs = System.currentTimeMillis(),
            )
            registeredHandle = handle
            liveConnections[connectionUuid] = handle
            publishActiveSessions()

            // Verify the key was not concurrently revoked during handshake registration
            if (!authorizedKeys.containsKey(authResult.key.fingerprintSha256)) {
                return
            }

            // 4. Connection loop (SFTP subsystem channel only + rekey support)
            serveConnectionLoop()
        }

        fun cleanup() {
            registeredHandle?.let { h ->
                if (liveConnections.remove(h.sessionId, h)) {
                    publishActiveSessions()
                }
            }
            for (r in openReaders.values) runCatching { r.close() }
            openReaders.clear()
            for (w in openWriters.values) runCatching { w.close() }
            openWriters.clear()
            openDirs.clear()
            runCatching { socket.close() }
        }

        private fun readClientBanner(): String {
            // Clients normally send SSH-2.0-... on line 1; cap lines and length strictly.
            repeat(8) {
                val sb = StringBuilder()
                while (sb.length < 255) {
                    val b = input.read()
                    if (b < 0) throw EOFException("EOF before SSH banner")
                    if (b == '\n'.code) break
                    if (b != '\r'.code) sb.append(b.toChar())
                }
                val line = sb.toString()
                if (line.startsWith("SSH-")) return line
            }
            throw IOException("Did not receive SSH identification string")
        }

        private fun buildServerKexInitPayload(): ByteArray {
            val cookie = ByteArray(16).also { random.nextBytes(it) }
            val w = SshWriter()
            w.writeByte(SSH_MSG_KEXINIT)
            w.writeRaw(cookie)
            val kexList = if (!initialKexDone) {
                "$SERVER_KEX_ALGORITHMS,$KEX_STRICT_SERVER"
            } else {
                SERVER_KEX_ALGORITHMS
            }
            w.writeString(kexList)
            w.writeString(SftpServerHostKey.KEY_TYPE)
            w.writeString(SERVER_CIPHERS)
            w.writeString(SERVER_CIPHERS)
            w.writeString(SERVER_MACS)
            w.writeString(SERVER_MACS)
            w.writeString("none")
            w.writeString("none")
            w.writeString("")
            w.writeString("")
            w.writeBoolean(false) // first_kex_packet_follows
            w.writeInt(0)
            return w.toByteArray()
        }

        private fun performKeyExchange(initialClientKexInit: ByteArray?) {
            val serverKexInit = buildServerKexInitPayload()
            lastServerKexInitPayload = serverKexInit
            sendPacket(serverKexInit)

            val clientKexInit = initialClientKexInit ?: run {
                while (true) {
                    val pkt = readPacket()
                    val msgType = pkt[0].toInt() and 0xFF
                    if (msgType == SSH_MSG_KEXINIT) break
                    if (!initialKexDone && (msgType == SSH_MSG_IGNORE || msgType == SSH_MSG_DEBUG || msgType == SSH_MSG_UNIMPLEMENTED)) {
                        // Allowed only if strict KEX is NOT negotiated; check below if needed,
                        // or reject extraneous pre-KEXINIT packets outright (safe for all standard clients).
                        throw IOException("Unexpected pre-KEXINIT message $msgType")
                    }
                    throw IOException("Expected SSH_MSG_KEXINIT, got $msgType")
                }
                pendingClientKexInitPayload!!
            }

            val parsedClient = parseKexInit(clientKexInit)
            if (!initialKexDone) {
                if (KEX_STRICT_CLIENT in parsedClient.kexAlgorithms) {
                    strictKexNegotiated = true
                }
                if ("ext-info-c" in parsedClient.kexAlgorithms) {
                    clientWantsExtInfo = true
                }
            }

            val negotiatedKex = negotiate(parsedClient.kexAlgorithms, SERVER_KEX_LIST)
                ?: throw IOException("No common KEX algorithm with client: ${parsedClient.kexAlgorithms}")
            val negotiatedHostKey = negotiate(parsedClient.hostKeyAlgorithms, listOf(SftpServerHostKey.KEY_TYPE))
                ?: throw IOException("Client does not accept ${SftpServerHostKey.KEY_TYPE} host key")
            check(negotiatedHostKey == SftpServerHostKey.KEY_TYPE)

            val c2sCipher = negotiate(parsedClient.ciphersC2S, SERVER_CIPHER_LIST)
                ?: throw IOException("No common c2s cipher: ${parsedClient.ciphersC2S}")
            val s2cCipher = negotiate(parsedClient.ciphersS2C, SERVER_CIPHER_LIST)
                ?: throw IOException("No common s2c cipher: ${parsedClient.ciphersS2C}")
            val c2sMac = if (isAeadCipher(c2sCipher)) "" else {
                negotiate(parsedClient.macsC2S, SERVER_MAC_LIST)
                    ?: throw IOException("No common c2s MAC: ${parsedClient.macsC2S}")
            }
            val s2cMac = if (isAeadCipher(s2cCipher)) "" else {
                negotiate(parsedClient.macsS2C, SERVER_MAC_LIST)
                    ?: throw IOException("No common s2c MAC: ${parsedClient.macsS2C}")
            }
            negotiate(parsedClient.compC2S, listOf("none"))
                ?: throw IOException("Client requires compression (${parsedClient.compC2S})")
            negotiate(parsedClient.compS2C, listOf("none"))
                ?: throw IOException("Client requires compression (${parsedClient.compS2C})")

            // If client sent a wrong first_kex_packet_follows guess, discard one packet.
            val clientGuessedRight = parsedClient.kexAlgorithms.firstOrNull() == negotiatedKex &&
                parsedClient.hostKeyAlgorithms.firstOrNull() == negotiatedHostKey
            if (parsedClient.firstKexPacketFollows && !clientGuessedRight) {
                readPacket()
            }

            // Read SSH_MSG_KEX_ECDH_INIT (30)
            val ecdhInit = readPacket()
            if ((ecdhInit[0].toInt() and 0xFF) != SSH_MSG_KEX_ECDH_INIT) {
                throw IOException("Expected SSH_MSG_KEX_ECDH_INIT (30), got ${ecdhInit[0].toInt() and 0xFF}")
            }
            val ecdhReader = SshReader(ecdhInit, offset = 1)
            val qC = ecdhReader.readBytes()
            if (qC.size != 32 || ecdhReader.remaining() != 0) {
                throw IOException("Invalid X25519 client public key length: ${qC.size}")
            }

            // Compute X25519 shared secret K
            val serverEphemeralPriv = X25519PrivateKeyParameters(random)
            val qS = serverEphemeralPriv.generatePublicKey().encoded
            val agreement = X25519Agreement()
            agreement.init(serverEphemeralPriv)
            val rawShared = ByteArray(32)
            agreement.calculateAgreement(X25519PublicKeyParameters(qC, 0), rawShared, 0)
            if (rawShared.all { it == 0.toByte() }) {
                throw IOException("Rejected low-order X25519 public key")
            }
            val kMpint = encodePositiveMpint(rawShared)

            // Compute exchange hash H = SHA-256(V_C || V_S || I_C || I_S || K_S || Q_C || Q_S || mpint(K))
            val hInput = SshWriter().apply {
                writeString(clientBanner)
                writeString(SERVER_BANNER)
                writeBytes(clientKexInit)
                writeBytes(serverKexInit)
                writeBytes(hostKey.publicKeyBlob)
                writeBytes(qC)
                writeBytes(qS)
                writeRaw(kMpint)
            }.toByteArray()
            val exchangeHash = MessageDigest.getInstance("SHA-256").digest(hInput)
            if (exchangeSessionId == null) {
                exchangeSessionId = exchangeHash
            }
            val sessionIdBytes = exchangeSessionId!!

            // Sign H with host key and send SSH_MSG_KEX_ECDH_REPLY (31)
            val sigBlob = hostKey.signSshBlob(exchangeHash)
            val reply = SshWriter().apply {
                writeByte(SSH_MSG_KEX_ECDH_REPLY)
                writeBytes(hostKey.publicKeyBlob)
                writeBytes(qS)
                writeBytes(sigBlob)
            }.toByteArray()
            sendPacket(reply)

            // Send SSH_MSG_NEWKEYS (21) and switch outbound cipher
            sendPacket(byteArrayOf(SSH_MSG_NEWKEYS.toByte()))
            if (strictKexNegotiated) {
                sendSeq = 0L
            }
            sendState = deriveCipherState(
                cipherName = s2cCipher,
                macName = s2cMac,
                encrypt = true,
                kMpint = kMpint,
                exchangeHash = exchangeHash,
                sessionId = sessionIdBytes,
                ivLetter = 'B',
                keyLetter = 'D',
                macLetter = 'F',
            )

            // Receive SSH_MSG_NEWKEYS (21) and switch inbound cipher
            val newKeysPkt = readPacket()
            if (newKeysPkt.size != 1 || (newKeysPkt[0].toInt() and 0xFF) != SSH_MSG_NEWKEYS) {
                throw IOException("Expected SSH_MSG_NEWKEYS (21)")
            }
            if (strictKexNegotiated) {
                recvSeq = 0L
            }
            recvState = deriveCipherState(
                cipherName = c2sCipher,
                macName = c2sMac,
                encrypt = false,
                kMpint = kMpint,
                exchangeHash = exchangeHash,
                sessionId = sessionIdBytes,
                ivLetter = 'A',
                keyLetter = 'C',
                macLetter = 'E',
            )
            pendingClientKexInitPayload = null
        }

        private fun sendExtInfo() {
            val pkt = SshWriter().apply {
                writeByte(SSH_MSG_EXT_INFO)
                writeInt(1)
                writeString("server-sig-algs")
                writeString("ssh-ed25519,ecdsa-sha2-nistp256,ecdsa-sha2-nistp384,ecdsa-sha2-nistp521,rsa-sha2-256,rsa-sha2-512")
            }.toByteArray()
            sendPacket(pkt)
        }

        private fun performUserAuth(): AuthSuccess {
            var attempts = 0
            while (attempts < MAX_AUTH_ATTEMPTS) {
                val pkt = readPacket()
                when (val msgType = pkt[0].toInt() and 0xFF) {
                    SSH_MSG_IGNORE, SSH_MSG_DEBUG -> continue
                    SSH_MSG_SERVICE_REQUEST -> {
                        val r = SshReader(pkt, offset = 1)
                        val service = r.readString()
                        if (service != "ssh-userauth") {
                            sendDisconnect(SSH_DISCONNECT_SERVICE_NOT_AVAILABLE, "Unsupported service: $service")
                            throw IOException("Unsupported service: $service")
                        }
                        sendPacket(
                            SshWriter().apply {
                                writeByte(SSH_MSG_SERVICE_ACCEPT)
                                writeString("ssh-userauth")
                            }.toByteArray(),
                        )
                    }
                    SSH_MSG_USERAUTH_REQUEST -> {
                        attempts++
                        val r = SshReader(pkt, offset = 1)
                        val username = r.readString()
                        val service = r.readString()
                        val method = r.readString()

                        val usernameOk = requiredUsername == null || username == requiredUsername
                        if (service != "ssh-connection" || !usernameOk || method != "publickey") {
                            sendAuthFailure()
                            continue
                        }

                        val hasSignature = r.readBoolean()
                        val sigAlg = r.readString()
                        val pubKeyBlob = r.readBytes()
                        val fp = SftpAuthorizedClientKey.fingerprintOf(pubKeyBlob)
                        val authorized = authorizedKeys[fp]

                        if (authorized == null || !authorized.publicKeyBlob.contentEquals(pubKeyBlob) || !isAllowedSigAlgForKey(authorized.keyType, sigAlg)) {
                            sendAuthFailure()
                            continue
                        }

                        if (!hasSignature) {
                            sendPacket(
                                SshWriter().apply {
                                    writeByte(SSH_MSG_USERAUTH_PK_OK)
                                    writeString(sigAlg)
                                    writeBytes(pubKeyBlob)
                                }.toByteArray(),
                            )
                            // Probe does not burn a failed-auth strike
                            attempts--
                            continue
                        }

                        val sigBlob = r.readBytes()
                        val signedPayload = SshWriter().apply {
                            writeBytes(exchangeSessionId!!)
                            writeByte(SSH_MSG_USERAUTH_REQUEST)
                            writeString(username)
                            writeString("ssh-connection")
                            writeString("publickey")
                            writeBoolean(true)
                            writeString(sigAlg)
                            writeBytes(pubKeyBlob)
                        }.toByteArray()

                        if (authorized.verifySignature(sigAlg, signedPayload, sigBlob)) {
                            sendPacket(byteArrayOf(SSH_MSG_USERAUTH_SUCCESS.toByte()))
                            return AuthSuccess(username = username, key = authorized)
                        } else {
                            sendAuthFailure()
                        }
                    }
                    else -> {
                        sendUnimplemented(recvSeq - 1L)
                    }
                }
            }
            sendDisconnect(SSH_DISCONNECT_NO_MORE_AUTH_METHODS_AVAILABLE, "Too many authentication failures")
            throw IOException("Too many authentication failures")
        }

        private fun isAllowedSigAlgForKey(keyType: String, sigAlg: String): Boolean = when (keyType) {
            "ssh-ed25519" -> sigAlg == "ssh-ed25519"
            "ecdsa-sha2-nistp256", "ecdsa-sha2-nistp384", "ecdsa-sha2-nistp521" -> sigAlg == keyType
            "ssh-rsa" -> sigAlg == "rsa-sha2-256" || sigAlg == "rsa-sha2-512"
            else -> false
        }

        private fun sendAuthFailure() {
            sendPacket(
                SshWriter().apply {
                    writeByte(SSH_MSG_USERAUTH_FAILURE)
                    writeString("publickey")
                    writeBoolean(false)
                }.toByteArray(),
            )
        }

        private fun serveConnectionLoop() {
            while (running.get() && !socket.isClosed) {
                val pkt = readPacket()
                handleConnectionPacket(pkt)
            }
        }

        private fun handleConnectionPacket(pkt: ByteArray) {
            when (val msgType = pkt[0].toInt() and 0xFF) {
                SSH_MSG_IGNORE, SSH_MSG_DEBUG -> Unit
                SSH_MSG_DISCONNECT -> throw EOFException("Client disconnected")
                SSH_MSG_KEXINIT -> {
                    pendingClientKexInitPayload = pkt
                    performKeyExchange(initialClientKexInit = pkt)
                }
                SSH_MSG_GLOBAL_REQUEST -> {
                    // Reject tcpip-forward and all other global requests; answer want_reply so OpenSSH keepalives succeed.
                    val r = SshReader(pkt, offset = 1)
                    r.readString() // request name
                    val wantReply = r.readBoolean()
                    if (wantReply) {
                        sendPacket(byteArrayOf(SSH_MSG_REQUEST_FAILURE.toByte()))
                    }
                }
                SSH_MSG_CHANNEL_OPEN -> {
                    val r = SshReader(pkt, offset = 1)
                    val channelType = r.readString()
                    val senderChannel = r.readInt()
                    val initialWindow = r.readUInt32()
                    val maxPacket = r.readInt().coerceIn(4096, 262_144)
                    if (channelType != "session" || channelOpen) {
                        sendPacket(
                            SshWriter().apply {
                                writeByte(SSH_MSG_CHANNEL_OPEN_FAILURE)
                                writeInt(senderChannel)
                                writeInt(SSH_OPEN_ADMINISTRATIVELY_PROHIBITED)
                                writeString("Only a single SFTP session channel is permitted")
                                writeString("en")
                            }.toByteArray(),
                        )
                    } else {
                        channelOpen = true
                        peerChannelId = senderChannel
                        peerWindowSize = initialWindow
                        peerMaxPacketSize = maxPacket
                        localWindowRemaining = INITIAL_LOCAL_WINDOW
                        sendPacket(
                            SshWriter().apply {
                                writeByte(SSH_MSG_CHANNEL_OPEN_CONFIRMATION)
                                writeInt(peerChannelId)
                                writeInt(localChannelId)
                                writeUInt32(localWindowRemaining)
                                writeInt(LOCAL_MAX_PACKET)
                            }.toByteArray(),
                        )
                    }
                }
                SSH_MSG_CHANNEL_REQUEST -> {
                    val r = SshReader(pkt, offset = 1)
                    val recipient = r.readInt()
                    val reqType = r.readString()
                    val wantReply = r.readBoolean()
                    val accepted = if (channelOpen && recipient == localChannelId && reqType == "subsystem") {
                        val subsys = r.readString()
                        if (subsys == "sftp" && !sftpStarted) {
                            sftpStarted = true
                            true
                        } else {
                            false
                        }
                    } else {
                        // Explicitly denies "shell", "exec", "pty-req", "x11-req", "auth-agent-req@openssh.com", etc.
                        false
                    }
                    if (wantReply) {
                        sendPacket(
                            SshWriter().apply {
                                writeByte(if (accepted) SSH_MSG_CHANNEL_SUCCESS else SSH_MSG_CHANNEL_FAILURE)
                                writeInt(peerChannelId)
                            }.toByteArray(),
                        )
                    }
                    // Immediately tear down the channel if the client requested an interactive shell or command execution
                    // (some clients such as JSch RequestShell send want_reply=false and only detect rejection on channel close).
                    if (!accepted && channelOpen && recipient == localChannelId && (reqType == "shell" || reqType == "exec")) {
                        channelOpen = false
                        sendPacket(
                            SshWriter().apply {
                                writeByte(SSH_MSG_CHANNEL_CLOSE)
                                writeInt(peerChannelId)
                            }.toByteArray(),
                        )
                    }
                }
                SSH_MSG_CHANNEL_WINDOW_ADJUST -> {
                    val r = SshReader(pkt, offset = 1)
                    val recipient = r.readInt()
                    val bytesToAdd = r.readUInt32()
                    if (channelOpen && recipient == localChannelId) {
                        peerWindowSize += bytesToAdd
                    }
                }
                SSH_MSG_CHANNEL_DATA -> {
                    val r = SshReader(pkt, offset = 1)
                    val recipient = r.readInt()
                    val data = r.readBytes()
                    if (!channelOpen || recipient != localChannelId || !sftpStarted) return
                    localWindowRemaining -= data.size
                    if (localWindowRemaining < INITIAL_LOCAL_WINDOW / 2) {
                        val delta = INITIAL_LOCAL_WINDOW - localWindowRemaining
                        localWindowRemaining += delta
                        sendPacket(
                            SshWriter().apply {
                                writeByte(SSH_MSG_CHANNEL_WINDOW_ADJUST)
                                writeInt(peerChannelId)
                                writeUInt32(delta)
                            }.toByteArray(),
                        )
                    }
                    onSftpChannelBytes(data)
                }
                SSH_MSG_CHANNEL_EOF -> {
                    if (channelOpen) {
                        channelOpen = false
                        sendPacket(
                            SshWriter().apply {
                                writeByte(SSH_MSG_CHANNEL_REQUEST)
                                writeInt(peerChannelId)
                                writeString("exit-status")
                                writeBoolean(false)
                                writeInt(0)
                            }.toByteArray(),
                        )
                        sendPacket(
                            SshWriter().apply {
                                writeByte(SSH_MSG_CHANNEL_EOF)
                                writeInt(peerChannelId)
                            }.toByteArray(),
                        )
                        sendPacket(
                            SshWriter().apply {
                                writeByte(SSH_MSG_CHANNEL_CLOSE)
                                writeInt(peerChannelId)
                            }.toByteArray(),
                        )
                    }
                }
                SSH_MSG_CHANNEL_CLOSE -> {
                    if (channelOpen) {
                        channelOpen = false
                        sendPacket(
                            SshWriter().apply {
                                writeByte(SSH_MSG_CHANNEL_CLOSE)
                                writeInt(peerChannelId)
                            }.toByteArray(),
                        )
                    }
                    throw EOFException("SFTP channel closed")
                }
                else -> sendUnimplemented(recvSeq - 1L)
            }
        }

        // --- SFTPv3 packet framing & dispatch ---

        private fun onSftpChannelBytes(chunk: ByteArray) {
            sftpFrameAccumulator.write(chunk)
            val buf = sftpFrameAccumulator.toByteArray()
            var offset = 0
            while (buf.size - offset >= 4) {
                val frameLen = ((buf[offset].toInt() and 0xFF) shl 24) or
                    ((buf[offset + 1].toInt() and 0xFF) shl 16) or
                    ((buf[offset + 2].toInt() and 0xFF) shl 8) or
                    (buf[offset + 3].toInt() and 0xFF)
                if (frameLen < 1 || frameLen > MAX_SFTP_FRAME_LENGTH) {
                    throw IOException("Invalid SFTP frame length: $frameLen")
                }
                if (buf.size - offset - 4 < frameLen) break
                val frame = buf.copyOfRange(offset + 4, offset + 4 + frameLen)
                offset += 4 + frameLen
                dispatchSftpFrame(frame)
            }
            sftpFrameAccumulator.reset()
            if (offset < buf.size) {
                sftpFrameAccumulator.write(buf, offset, buf.size - offset)
            }
        }

        private fun sendSftpFrame(payload: ByteArray) {
            val framed = ByteArray(4 + payload.size)
            framed[0] = ((payload.size ushr 24) and 0xFF).toByte()
            framed[1] = ((payload.size ushr 16) and 0xFF).toByte()
            framed[2] = ((payload.size ushr 8) and 0xFF).toByte()
            framed[3] = (payload.size and 0xFF).toByte()
            System.arraycopy(payload, 0, framed, 4, payload.size)

            var pos = 0
            while (pos < framed.size) {
                while (peerWindowSize <= 0L) {
                    // Drain incoming packets until peer sends SSH_MSG_CHANNEL_WINDOW_ADJUST or closes.
                    val pkt = readPacket()
                    when (pkt[0].toInt() and 0xFF) {
                        SSH_MSG_CHANNEL_WINDOW_ADJUST,
                        SSH_MSG_CHANNEL_CLOSE,
                        SSH_MSG_DISCONNECT,
                        SSH_MSG_KEXINIT,
                        SSH_MSG_IGNORE,
                        SSH_MSG_DEBUG -> handleConnectionPacket(pkt)
                        else -> handleConnectionPacket(pkt)
                    }
                    if (!channelOpen) return
                }
                val maxChunk = minOf(
                    (framed.size - pos).toLong(),
                    peerWindowSize,
                    (peerMaxPacketSize - 32).coerceAtLeast(1024).toLong(),
                ).toInt()
                val chunk = framed.copyOfRange(pos, pos + maxChunk)
                peerWindowSize -= maxChunk
                pos += maxChunk
                sendPacket(
                    SshWriter().apply {
                        writeByte(SSH_MSG_CHANNEL_DATA)
                        writeInt(peerChannelId)
                        writeBytes(chunk)
                    }.toByteArray(),
                )
            }
        }

        private fun dispatchSftpFrame(frame: ByteArray) {
            // Re-verify share availability before every SFTP operation (#1014:
            // "If Android revokes folder access, stop serving that share and explain why.")
            if (!backend.isAvailable()) {
                val reason = backend.unavailableReason() ?: "Folder access revoked"
                notifyBackendUnavailableIfNeeded(reason)
                throw EOFException(reason)
            }

            val r = SshReader(frame)
            val type = r.readByte()
            if (type == SSH_FXP_INIT) {
                r.readInt() // client version
                sendSftpFrame(
                    SshWriter().apply {
                        writeByte(SSH_FXP_VERSION)
                        writeInt(3)
                        writeString("posix-rename@openssh.com")
                        writeString("1")
                        writeString("statvfs@openssh.com")
                        writeString("2")
                    }.toByteArray(),
                )
                return
            }

            val requestId = r.readInt()
            try {
                when (type) {
                    SSH_FXP_REALPATH -> {
                        val rawPath = r.readString()
                        val norm = normalizeVirtualSftpPath(rawPath)
                        val entry = backend.stat(norm)
                        sendSingleNameResponse(requestId, norm, entry)
                    }
                    SSH_FXP_STAT, SSH_FXP_LSTAT -> {
                        val path = r.readString()
                        val entry = backend.stat(path, followLinks = type == SSH_FXP_STAT)
                        sendAttrsResponse(requestId, entry)
                    }
                    SSH_FXP_FSTAT -> {
                        val handle = r.readString()
                        val entry = openReaders[handle]?.stat()
                            ?: openWriters[handle]?.stat()
                            ?: throw SftpFailureException("Invalid file handle")
                        sendAttrsResponse(requestId, entry)
                    }
                    SSH_FXP_OPENDIR -> {
                        val path = r.readString()
                        val entries = backend.listDirectory(path)
                        val handle = "d${nextHandleId.getAndIncrement()}"
                        openDirs[handle] = ArrayDeque(entries)
                        sendHandleResponse(requestId, handle)
                    }
                    SSH_FXP_READDIR -> {
                        val handle = r.readString()
                        val queue = openDirs[handle] ?: throw SftpFailureException("Invalid directory handle")
                        if (queue.isEmpty()) {
                            sendStatus(requestId, SftpStatusCodes.SSH_FX_EOF, "End of directory")
                        } else {
                            val batch = mutableListOf<SftpShareEntry>()
                            while (queue.isNotEmpty() && batch.size < 64) {
                                batch += queue.removeFirst()
                            }
                            val w = SshWriter().apply {
                                writeByte(SSH_FXP_NAME)
                                writeInt(requestId)
                                writeInt(batch.size)
                                for (e in batch) {
                                    writeString(e.name)
                                    writeString(formatLongName(e))
                                    writeSftpAttrs(this, e)
                                }
                            }
                            sendSftpFrame(w.toByteArray())
                        }
                    }
                    SSH_FXP_OPEN -> {
                        val path = r.readString()
                        val pflags = r.readInt()
                        // Skip client ATTRS on OPEN (permissions/times optional)
                        val wantsWrite = (pflags and (SSH_FXF_WRITE or SSH_FXF_APPEND or SSH_FXF_CREAT or SSH_FXF_TRUNC)) != 0
                        if (wantsWrite) {
                            ensureSessionWritable()
                            val writer = backend.openWrite(
                                virtualPath = path,
                                create = (pflags and SSH_FXF_CREAT) != 0,
                                truncate = (pflags and SSH_FXF_TRUNC) != 0,
                                append = (pflags and SSH_FXF_APPEND) != 0,
                                exclusive = (pflags and SSH_FXF_EXCL) != 0,
                            )
                            val handle = "w${nextHandleId.getAndIncrement()}"
                            openWriters[handle] = writer
                            if ((pflags and SSH_FXF_READ) != 0) {
                                openReaders[handle] = backend.openRead(path)
                            }
                            sendHandleResponse(requestId, handle)
                        } else {
                            val reader = backend.openRead(path)
                            val handle = "r${nextHandleId.getAndIncrement()}"
                            openReaders[handle] = reader
                            sendHandleResponse(requestId, handle)
                        }
                    }
                    SSH_FXP_READ -> {
                        val handle = r.readString()
                        val offset = r.readInt64()
                        val requestedLen = r.readInt().coerceIn(0, MAX_SFTP_READ_CHUNK)
                        val reader = openReaders[handle] ?: throw SftpFailureException("Handle is not open for reading")
                        val buf = ByteArray(requestedLen)
                        val n = reader.readAt(offset, buf, 0, requestedLen)
                        if (n < 0) {
                            sendStatus(requestId, SftpStatusCodes.SSH_FX_EOF, "EOF")
                        } else {
                            registeredHandle?.bytesRead?.addAndGet(n.toLong())
                            val dataSlice = if (n == buf.size) buf else buf.copyOf(n)
                            sendSftpFrame(
                                SshWriter().apply {
                                    writeByte(SSH_FXP_DATA)
                                    writeInt(requestId)
                                    writeBytes(dataSlice)
                                }.toByteArray(),
                            )
                        }
                    }
                    SSH_FXP_WRITE -> {
                        ensureSessionWritable()
                        val handle = r.readString()
                        val offset = r.readInt64()
                        val data = r.readBytes()
                        val writer = openWriters[handle] ?: throw SftpPermissionDeniedException("Handle is not open for writing")
                        writer.writeAt(offset, data)
                        registeredHandle?.bytesWritten?.addAndGet(data.size.toLong())
                        sendStatus(requestId, SftpStatusCodes.SSH_FX_OK, "OK")
                    }
                    SSH_FXP_CLOSE -> {
                        val handle = r.readString()
                        val rRemoved = openReaders.remove(handle)
                        val wRemoved = openWriters.remove(handle)
                        val dRemoved = openDirs.remove(handle)
                        rRemoved?.close()
                        wRemoved?.close()
                        if (rRemoved == null && wRemoved == null && dRemoved == null) {
                            throw SftpFailureException("Unknown handle")
                        }
                        sendStatus(requestId, SftpStatusCodes.SSH_FX_OK, "OK")
                    }
                    SSH_FXP_MKDIR -> {
                        ensureSessionWritable()
                        val path = r.readString()
                        backend.mkdir(path)
                        sendStatus(requestId, SftpStatusCodes.SSH_FX_OK, "OK")
                    }
                    SSH_FXP_RMDIR -> {
                        ensureSessionWritable()
                        val path = r.readString()
                        backend.rmdir(path)
                        sendStatus(requestId, SftpStatusCodes.SSH_FX_OK, "OK")
                    }
                    SSH_FXP_REMOVE -> {
                        ensureSessionWritable()
                        val path = r.readString()
                        backend.delete(path)
                        sendStatus(requestId, SftpStatusCodes.SSH_FX_OK, "OK")
                    }
                    SSH_FXP_RENAME -> {
                        ensureSessionWritable()
                        val oldPath = r.readString()
                        val newPath = r.readString()
                        backend.rename(oldPath, newPath, overwrite = false)
                        sendStatus(requestId, SftpStatusCodes.SSH_FX_OK, "OK")
                    }
                    SSH_FXP_SETSTAT -> {
                        ensureSessionWritable()
                        val path = r.readString()
                        applySetAttrs(path = path, writer = null, reader = r)
                        sendStatus(requestId, SftpStatusCodes.SSH_FX_OK, "OK")
                    }
                    SSH_FXP_FSETSTAT -> {
                        ensureSessionWritable()
                        val handle = r.readString()
                        val writer = openWriters[handle] ?: throw SftpPermissionDeniedException("Handle is not open for writing")
                        applySetAttrs(path = null, writer = writer, reader = r)
                        sendStatus(requestId, SftpStatusCodes.SSH_FX_OK, "OK")
                    }
                    SSH_FXP_EXTENDED -> {
                        val extName = r.readString()
                        when (extName) {
                            "posix-rename@openssh.com" -> {
                                ensureSessionWritable()
                                val oldPath = r.readString()
                                val newPath = r.readString()
                                backend.rename(oldPath, newPath, overwrite = true)
                                sendStatus(requestId, SftpStatusCodes.SSH_FX_OK, "OK")
                            }
                            "statvfs@openssh.com" -> {
                                r.readString() // path inside share
                                val stats = backend.statFs()
                                val bsize = stats.blockSize.coerceAtLeast(1L)
                                val blocks = stats.totalBytes / bsize
                                val bfree = stats.freeBytes / bsize
                                val bavail = stats.availableBytes / bsize
                                val flags = if (!sessionWritable || stats.readOnly) 1L else 0L // SSH_FXE_STATVFS_ST_RDONLY
                                sendSftpFrame(
                                    SshWriter().apply {
                                        writeByte(SSH_FXP_EXTENDED_REPLY)
                                        writeInt(requestId)
                                        writeInt64(bsize) // f_bsize
                                        writeInt64(bsize) // f_frsize
                                        writeInt64(blocks) // f_blocks
                                        writeInt64(bfree) // f_bfree
                                        writeInt64(bavail) // f_bavail
                                        writeInt64(1_000_000L) // f_files
                                        writeInt64(1_000_000L) // f_ffree
                                        writeInt64(1_000_000L) // f_favail
                                        writeInt64(0L) // f_fsid
                                        writeInt64(flags) // f_flag
                                        writeInt64(255L) // f_namemax
                                    }.toByteArray(),
                                )
                            }
                            else -> sendStatus(requestId, SftpStatusCodes.SSH_FX_OP_UNSUPPORTED, "Unsupported extension: $extName")
                        }
                    }
                    else -> sendStatus(requestId, SftpStatusCodes.SSH_FX_OP_UNSUPPORTED, "Unsupported SFTP opcode $type")
                }
            } catch (e: SftpStatusException) {
                if (!backend.isAvailable()) {
                    notifyBackendUnavailableIfNeeded(e.message)
                }
                sendStatus(requestId, e.statusCode, e.message)
            } catch (e: Throwable) {
                sendStatus(requestId, SftpStatusCodes.SSH_FX_FAILURE, e.message ?: "Operation failed")
            }
        }

        private fun ensureSessionWritable() {
            if (!sessionWritable) {
                throw SftpPermissionDeniedException("Write access is disabled for this share or client key")
            }
        }

        private fun applySetAttrs(path: String?, writer: SftpRandomAccessWriter?, reader: SshReader) {
            val flags = reader.readInt()
            if ((flags and SSH_FILEXFER_ATTR_SIZE) != 0) {
                val newSize = reader.readInt64()
                if (writer != null) {
                    writer.truncate(newSize)
                } else if (path != null) {
                    backend.openWrite(path, create = false, truncate = false, append = false, exclusive = false).use {
                        it.truncate(newSize)
                    }
                }
            }
            if ((flags and SSH_FILEXFER_ATTR_UIDGID) != 0) {
                reader.readInt()
                reader.readInt()
            }
            if ((flags and SSH_FILEXFER_ATTR_PERMISSIONS) != 0) {
                reader.readInt()
            }
            if ((flags and SSH_FILEXFER_ATTR_ACMODTIME) != 0) {
                reader.readInt() // atime
                val mtime = reader.readUInt32()
                if (path != null) {
                    backend.setModifiedTime(path, mtime)
                }
            }
        }

        private fun sendStatus(requestId: Int, code: Int, message: String) {
            sendSftpFrame(
                SshWriter().apply {
                    writeByte(SSH_FXP_STATUS)
                    writeInt(requestId)
                    writeInt(code)
                    writeString(message)
                    writeString("en")
                }.toByteArray(),
            )
        }

        private fun sendHandleResponse(requestId: Int, handle: String) {
            sendSftpFrame(
                SshWriter().apply {
                    writeByte(SSH_FXP_HANDLE)
                    writeInt(requestId)
                    writeString(handle)
                }.toByteArray(),
            )
        }

        private fun sendAttrsResponse(requestId: Int, entry: SftpShareEntry) {
            sendSftpFrame(
                SshWriter().apply {
                    writeByte(SSH_FXP_ATTRS)
                    writeInt(requestId)
                    writeSftpAttrs(this, entry)
                }.toByteArray(),
            )
        }

        private fun sendSingleNameResponse(requestId: Int, name: String, entry: SftpShareEntry) {
            sendSftpFrame(
                SshWriter().apply {
                    writeByte(SSH_FXP_NAME)
                    writeInt(requestId)
                    writeInt(1)
                    writeString(name)
                    writeString(formatLongName(entry.copy(name = name)))
                    writeSftpAttrs(this, entry)
                }.toByteArray(),
            )
        }

        private fun writeSftpAttrs(w: SshWriter, entry: SftpShareEntry) {
            val flags = SSH_FILEXFER_ATTR_SIZE or
                SSH_FILEXFER_ATTR_UIDGID or
                SSH_FILEXFER_ATTR_PERMISSIONS or
                SSH_FILEXFER_ATTR_ACMODTIME
            w.writeInt(flags)
            w.writeInt64(entry.size)
            w.writeInt(1000) // uid
            w.writeInt(1000) // gid
            w.writeInt(entry.posixMode)
            val mtime = entry.modifiedTimeSeconds.coerceAtLeast(0L).toInt()
            w.writeInt(mtime)
            w.writeInt(mtime)
        }

        private fun formatLongName(entry: SftpShareEntry): String {
            val typeChar = if (entry.isDirectory) 'd' else '-'
            val p = entry.posixMode
            fun bit(mask: Int, ch: Char) = if ((p and mask) != 0) ch else '-'
            val perms = buildString(10) {
                append(typeChar)
                append(bit(0x0100, 'r')); append(bit(0x0080, 'w')); append(bit(0x0040, 'x'))
                append(bit(0x0020, 'r')); append(bit(0x0010, 'w')); append(bit(0x0008, 'x'))
                append(bit(0x0004, 'r')); append(bit(0x0002, 'w')); append(bit(0x0001, 'x'))
            }
            return "$perms   1 haven    haven    ${entry.size.toString().padStart(10)} Jan  1 00:00 ${entry.name}"
        }

        // --- Binary SSH packet layer (Cleartext, AES-GCM@openssh.com, AES-CTR + HMAC-SHA2-256 / ETM) ---

        @Synchronized
        private fun sendPacket(payload: ByteArray) {
            val seq = sendSeq
            sendSeq = (sendSeq + 1L) and 0xFFFF_FFFFL
            when (val st = sendState) {
                is PacketCipherState.Cleartext -> {
                    val blockSize = 8
                    val unpadded = 4 + 1 + payload.size
                    var padLen = blockSize - (unpadded % blockSize)
                    if (padLen < 4) padLen += blockSize
                    val pktLen = 1 + payload.size + padLen
                    val padding = ByteArray(padLen).also { random.nextBytes(it) }
                    val buf = ByteBuffer.allocate(4 + pktLen).order(ByteOrder.BIG_ENDIAN)
                    buf.putInt(pktLen)
                    buf.put(padLen.toByte())
                    buf.put(payload)
                    buf.put(padding)
                    output.write(buf.array())
                    output.flush()
                }
                is PacketCipherState.AesGcm -> {
                    val blockSize = 16
                    val unpadded = 1 + payload.size
                    var padLen = blockSize - (unpadded % blockSize)
                    if (padLen < 4) padLen += blockSize
                    val pktLen = 1 + payload.size + padLen
                    val padding = ByteArray(padLen).also { random.nextBytes(it) }
                    val aad = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(pktLen).array()
                    val plain = ByteArray(pktLen)
                    plain[0] = padLen.toByte()
                    System.arraycopy(payload, 0, plain, 1, payload.size)
                    System.arraycopy(padding, 0, plain, 1 + payload.size, padLen)
                    val cipherAndTag = st.seal(aad, plain)
                    output.write(aad)
                    output.write(cipherAndTag)
                    output.flush()
                }
                is PacketCipherState.AesCtrHmac -> {
                    val blockSize = 16
                    if (st.etm) {
                        val unpadded = 1 + payload.size
                        var padLen = blockSize - (unpadded % blockSize)
                        if (padLen < 4) padLen += blockSize
                        val pktLen = 1 + payload.size + padLen
                        val padding = ByteArray(padLen).also { random.nextBytes(it) }
                        val lenBytes = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(pktLen).array()
                        val plain = ByteArray(pktLen)
                        plain[0] = padLen.toByte()
                        System.arraycopy(payload, 0, plain, 1, payload.size)
                        System.arraycopy(padding, 0, plain, 1 + payload.size, padLen)
                        val encrypted = st.cipher.update(plain)
                        val mac = st.computeMac(seq, lenBytes, encrypted)
                        output.write(lenBytes)
                        output.write(encrypted)
                        output.write(mac)
                        output.flush()
                    } else {
                        val unpadded = 4 + 1 + payload.size
                        var padLen = blockSize - (unpadded % blockSize)
                        if (padLen < 4) padLen += blockSize
                        val pktLen = 1 + payload.size + padLen
                        val padding = ByteArray(padLen).also { random.nextBytes(it) }
                        val clearPacket = ByteBuffer.allocate(4 + pktLen).order(ByteOrder.BIG_ENDIAN).apply {
                            putInt(pktLen)
                            put(padLen.toByte())
                            put(payload)
                            put(padding)
                        }.array()
                        val mac = st.computeMac(seq, clearPacket)
                        val encrypted = st.cipher.update(clearPacket)
                        output.write(encrypted)
                        output.write(mac)
                        output.flush()
                    }
                }
            }
        }

        private fun readPacket(): ByteArray {
            val seq = recvSeq
            recvSeq = (recvSeq + 1L) and 0xFFFF_FFFFL
            val payload = when (val st = recvState) {
                is PacketCipherState.Cleartext -> {
                    val pktLen = input.readInt()
                    validatePacketLength(pktLen)
                    val body = ByteArray(pktLen)
                    input.readFully(body)
                    val padLen = body[0].toInt() and 0xFF
                    if (padLen < 4 || 1 + padLen >= pktLen) throw IOException("Invalid SSH padding length: $padLen")
                    body.copyOfRange(1, pktLen - padLen)
                }
                is PacketCipherState.AesGcm -> {
                    val aad = ByteArray(4)
                    input.readFully(aad)
                    val pktLen = ByteBuffer.wrap(aad).order(ByteOrder.BIG_ENDIAN).int
                    validatePacketLength(pktLen)
                    if (pktLen % 16 != 0) throw IOException("Invalid AES-GCM packet alignment: $pktLen")
                    val cipherAndTag = ByteArray(pktLen + 16)
                    input.readFully(cipherAndTag)
                    val plain = st.open(aad, cipherAndTag)
                    val padLen = plain[0].toInt() and 0xFF
                    if (padLen < 4 || 1 + padLen >= pktLen) throw IOException("Invalid SSH padding length: $padLen")
                    plain.copyOfRange(1, pktLen - padLen)
                }
                is PacketCipherState.AesCtrHmac -> {
                    if (st.etm) {
                        val lenBytes = ByteArray(4)
                        input.readFully(lenBytes)
                        val pktLen = ByteBuffer.wrap(lenBytes).order(ByteOrder.BIG_ENDIAN).int
                        validatePacketLength(pktLen)
                        if (pktLen % 16 != 0) throw IOException("Invalid ETM packet alignment: $pktLen")
                        val encrypted = ByteArray(pktLen)
                        input.readFully(encrypted)
                        val receivedMac = ByteArray(32)
                        input.readFully(receivedMac)
                        val expectedMac = st.computeMac(seq, lenBytes, encrypted)
                        if (!MessageDigest.isEqual(receivedMac, expectedMac)) {
                            throw IOException("SSH HMAC verification failed (ETM)")
                        }
                        val plain = st.cipher.update(encrypted)
                        val padLen = plain[0].toInt() and 0xFF
                        if (padLen < 4 || 1 + padLen >= pktLen) throw IOException("Invalid SSH padding length: $padLen")
                        plain.copyOfRange(1, pktLen - padLen)
                    } else {
                        val firstBlockEnc = ByteArray(16)
                        input.readFully(firstBlockEnc)
                        val firstBlock = st.cipher.update(firstBlockEnc)
                        val pktLen = ByteBuffer.wrap(firstBlock, 0, 4).order(ByteOrder.BIG_ENDIAN).int
                        validatePacketLength(pktLen)
                        if ((4 + pktLen) % 16 != 0) throw IOException("Invalid AES-CTR packet alignment: $pktLen")
                        val remainingBytes = 4 + pktLen - 16
                        val clearPacket = ByteArray(4 + pktLen)
                        System.arraycopy(firstBlock, 0, clearPacket, 0, 16)
                        if (remainingBytes > 0) {
                            val restEnc = ByteArray(remainingBytes)
                            input.readFully(restEnc)
                            val restPlain = st.cipher.update(restEnc)
                            System.arraycopy(restPlain, 0, clearPacket, 16, remainingBytes)
                        }
                        val receivedMac = ByteArray(32)
                        input.readFully(receivedMac)
                        val expectedMac = st.computeMac(seq, clearPacket)
                        if (!MessageDigest.isEqual(receivedMac, expectedMac)) {
                            throw IOException("SSH HMAC verification failed")
                        }
                        val padLen = clearPacket[4].toInt() and 0xFF
                        if (padLen < 4 || 1 + padLen >= pktLen) throw IOException("Invalid SSH padding length: $padLen")
                        clearPacket.copyOfRange(5, 4 + pktLen - padLen)
                    }
                }
            }
            if (payload.isEmpty()) throw IOException("Empty SSH packet payload")
            if ((payload[0].toInt() and 0xFF) == SSH_MSG_KEXINIT) {
                pendingClientKexInitPayload = payload
            }
            return payload
        }

        private fun validatePacketLength(pktLen: Int) {
            if (pktLen < 5 || pktLen > MAX_SSH_PACKET_LENGTH) {
                throw IOException("SSH packet length out of bounds: $pktLen")
            }
        }

        private fun sendUnimplemented(packetSeq: Long) {
            sendPacket(
                SshWriter().apply {
                    writeByte(SSH_MSG_UNIMPLEMENTED)
                    writeUInt32(packetSeq and 0xFFFF_FFFFL)
                }.toByteArray(),
            )
        }

        private fun sendDisconnect(reasonCode: Int, description: String) {
            runCatching {
                sendPacket(
                    SshWriter().apply {
                        writeByte(SSH_MSG_DISCONNECT)
                        writeInt(reasonCode)
                        writeString(description)
                        writeString("en")
                    }.toByteArray(),
                )
            }
        }
    }

    // --- KEX key derivation & packet cipher state ---

    private sealed interface PacketCipherState {
        data object Cleartext : PacketCipherState

        class AesGcm(
            private val keyBytes: ByteArray,
            iv12: ByteArray,
        ) : PacketCipherState {
            private val fixedField: ByteArray = iv12.copyOfRange(0, 4)
            private var invocationCounter: Long = ByteBuffer.wrap(iv12, 4, 8).order(ByteOrder.BIG_ENDIAN).long

            private fun nextIv(): ByteArray {
                val iv = ByteArray(12)
                System.arraycopy(fixedField, 0, iv, 0, 4)
                ByteBuffer.wrap(iv, 4, 8).order(ByteOrder.BIG_ENDIAN).putLong(invocationCounter)
                invocationCounter++
                return iv
            }

            fun seal(aad: ByteArray, plaintext: ByteArray): ByteArray {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, nextIv()))
                cipher.updateAAD(aad)
                return cipher.doFinal(plaintext)
            }

            fun open(aad: ByteArray, ciphertextAndTag: ByteArray): ByteArray {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, nextIv()))
                cipher.updateAAD(aad)
                return cipher.doFinal(ciphertextAndTag)
            }
        }

        class AesCtrHmac(
            val cipher: Cipher,
            private val macKey: ByteArray,
            val etm: Boolean,
        ) : PacketCipherState {
            fun computeMac(seq: Long, vararg chunks: ByteArray): ByteArray {
                val mac = Mac.getInstance("HmacSHA256")
                mac.init(SecretKeySpec(macKey, "HmacSHA256"))
                val seqBytes = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(seq.toInt()).array()
                mac.update(seqBytes)
                for (c in chunks) mac.update(c)
                return mac.doFinal()
            }
        }
    }

    private data class ParsedKexInit(
        val kexAlgorithms: List<String>,
        val hostKeyAlgorithms: List<String>,
        val ciphersC2S: List<String>,
        val ciphersS2C: List<String>,
        val macsC2S: List<String>,
        val macsS2C: List<String>,
        val compC2S: List<String>,
        val compS2C: List<String>,
        val firstKexPacketFollows: Boolean,
    )

    companion object {
        const val SERVER_BANNER = "SSH-2.0-HavenSFTP_1.0"

        private const val KEX_STRICT_CLIENT = "kex-strict-c-v00@openssh.com"
        private const val KEX_STRICT_SERVER = "kex-strict-s-v00@openssh.com"

        private val SERVER_KEX_LIST = listOf("curve25519-sha256", "curve25519-sha256@libssh.org")
        private val SERVER_KEX_ALGORITHMS = SERVER_KEX_LIST.joinToString(",")

        private val SERVER_CIPHER_LIST = listOf(
            "aes256-gcm@openssh.com",
            "aes128-gcm@openssh.com",
            "aes256-ctr",
            "aes128-ctr",
        )
        private val SERVER_CIPHERS = SERVER_CIPHER_LIST.joinToString(",")

        private val SERVER_MAC_LIST = listOf("hmac-sha2-256-etm@openssh.com", "hmac-sha2-256")
        private val SERVER_MACS = SERVER_MAC_LIST.joinToString(",")

        private const val MAX_AUTH_ATTEMPTS = 6
        private const val MAX_SSH_PACKET_LENGTH = 262_144
        private const val MAX_SFTP_FRAME_LENGTH = 256_000
        private const val MAX_SFTP_READ_CHUNK = 131_072
        private const val INITIAL_LOCAL_WINDOW = 2L * 1024L * 1024L
        private const val LOCAL_MAX_PACKET = 131_072

        // SSHv2 message numbers
        private const val SSH_MSG_DISCONNECT = 1
        private const val SSH_MSG_IGNORE = 2
        private const val SSH_MSG_UNIMPLEMENTED = 3
        private const val SSH_MSG_DEBUG = 4
        private const val SSH_MSG_SERVICE_REQUEST = 5
        private const val SSH_MSG_SERVICE_ACCEPT = 6
        private const val SSH_MSG_EXT_INFO = 7
        private const val SSH_MSG_KEXINIT = 20
        private const val SSH_MSG_NEWKEYS = 21
        private const val SSH_MSG_KEX_ECDH_INIT = 30
        private const val SSH_MSG_KEX_ECDH_REPLY = 31
        private const val SSH_MSG_USERAUTH_REQUEST = 50
        private const val SSH_MSG_USERAUTH_FAILURE = 51
        private const val SSH_MSG_USERAUTH_SUCCESS = 52
        private const val SSH_MSG_USERAUTH_PK_OK = 60
        private const val SSH_MSG_GLOBAL_REQUEST = 80
        private const val SSH_MSG_REQUEST_FAILURE = 82
        private const val SSH_MSG_CHANNEL_OPEN = 90
        private const val SSH_MSG_CHANNEL_OPEN_CONFIRMATION = 91
        private const val SSH_MSG_CHANNEL_OPEN_FAILURE = 92
        private const val SSH_MSG_CHANNEL_WINDOW_ADJUST = 93
        private const val SSH_MSG_CHANNEL_DATA = 94
        private const val SSH_MSG_CHANNEL_EOF = 96
        private const val SSH_MSG_CHANNEL_CLOSE = 97
        private const val SSH_MSG_CHANNEL_REQUEST = 98
        private const val SSH_MSG_CHANNEL_SUCCESS = 99
        private const val SSH_MSG_CHANNEL_FAILURE = 100

        private const val SSH_OPEN_ADMINISTRATIVELY_PROHIBITED = 1
        private const val SSH_DISCONNECT_SERVICE_NOT_AVAILABLE = 7
        private const val SSH_DISCONNECT_NO_MORE_AUTH_METHODS_AVAILABLE = 14

        // SFTPv3 opcodes & flags
        private const val SSH_FXP_INIT = 1
        private const val SSH_FXP_VERSION = 2
        private const val SSH_FXP_OPEN = 3
        private const val SSH_FXP_CLOSE = 4
        private const val SSH_FXP_READ = 5
        private const val SSH_FXP_WRITE = 6
        private const val SSH_FXP_LSTAT = 7
        private const val SSH_FXP_FSTAT = 8
        private const val SSH_FXP_SETSTAT = 9
        private const val SSH_FXP_FSETSTAT = 10
        private const val SSH_FXP_OPENDIR = 11
        private const val SSH_FXP_READDIR = 12
        private const val SSH_FXP_REMOVE = 13
        private const val SSH_FXP_MKDIR = 14
        private const val SSH_FXP_RMDIR = 15
        private const val SSH_FXP_REALPATH = 16
        private const val SSH_FXP_STAT = 17
        private const val SSH_FXP_RENAME = 18
        private const val SSH_FXP_STATUS = 101
        private const val SSH_FXP_HANDLE = 102
        private const val SSH_FXP_DATA = 103
        private const val SSH_FXP_NAME = 104
        private const val SSH_FXP_ATTRS = 105
        private const val SSH_FXP_EXTENDED = 200
        private const val SSH_FXP_EXTENDED_REPLY = 201

        private const val SSH_FXF_READ = 0x00000001
        private const val SSH_FXF_WRITE = 0x00000002
        private const val SSH_FXF_APPEND = 0x00000004
        private const val SSH_FXF_CREAT = 0x00000008
        private const val SSH_FXF_TRUNC = 0x00000010
        private const val SSH_FXF_EXCL = 0x00000020

        private const val SSH_FILEXFER_ATTR_SIZE = 0x00000001
        private const val SSH_FILEXFER_ATTR_UIDGID = 0x00000002
        private const val SSH_FILEXFER_ATTR_PERMISSIONS = 0x00000004
        private const val SSH_FILEXFER_ATTR_ACMODTIME = 0x00000008

        private fun isAeadCipher(cipherName: String): Boolean =
            cipherName == "aes256-gcm@openssh.com" || cipherName == "aes128-gcm@openssh.com"

        private fun negotiate(clientList: List<String>, serverList: List<String>): String? =
            clientList.firstOrNull { it in serverList }

        private fun parseKexInit(payload: ByteArray): ParsedKexInit {
            val r = SshReader(payload, offset = 1)
            r.skip(16) // cookie
            fun list(): List<String> = r.readString().split(',').filter { it.isNotEmpty() }
            val kex = list()
            val hostKey = list()
            val cC2S = list()
            val cS2C = list()
            val mC2S = list()
            val mS2C = list()
            val compC2S = list()
            val compS2C = list()
            r.readString() // lang c2s
            r.readString() // lang s2c
            val follows = r.readBoolean()
            r.readInt() // reserved
            return ParsedKexInit(kex, hostKey, cC2S, cS2C, mC2S, mS2C, compC2S, compS2C, follows)
        }

        /** Encodes a big-endian unsigned integer byte array as an RFC 4251 `mpint` (4-byte len + minimal bytes). */
        internal fun encodePositiveMpint(unsignedBigEndian: ByteArray): ByteArray {
            var firstNonZero = 0
            while (firstNonZero < unsignedBigEndian.size && unsignedBigEndian[firstNonZero] == 0.toByte()) {
                firstNonZero++
            }
            if (firstNonZero == unsignedBigEndian.size) {
                return byteArrayOf(0, 0, 0, 0)
            }
            val needsLeadingZero = (unsignedBigEndian[firstNonZero].toInt() and 0x80) != 0
            val significantLen = unsignedBigEndian.size - firstNonZero
            val mpintLen = significantLen + if (needsLeadingZero) 1 else 0
            val out = ByteBuffer.allocate(4 + mpintLen).order(ByteOrder.BIG_ENDIAN)
            out.putInt(mpintLen)
            if (needsLeadingZero) out.put(0)
            out.put(unsignedBigEndian, firstNonZero, significantLen)
            return out.array()
        }

        private fun deriveKeyMaterial(
            kMpint: ByteArray,
            exchangeHash: ByteArray,
            letter: Char,
            sessionId: ByteArray,
            neededBytes: Int,
        ): ByteArray {
            val out = ByteArrayOutputStream(neededBytes + 32)
            val sha = MessageDigest.getInstance("SHA-256")
            sha.update(kMpint)
            sha.update(exchangeHash)
            sha.update(letter.code.toByte())
            sha.update(sessionId)
            var block = sha.digest()
            out.write(block)
            while (out.size() < neededBytes) {
                sha.reset()
                sha.update(kMpint)
                sha.update(exchangeHash)
                sha.update(out.toByteArray())
                block = sha.digest()
                out.write(block)
            }
            return out.toByteArray().copyOf(neededBytes)
        }

        private fun deriveCipherState(
            cipherName: String,
            macName: String,
            encrypt: Boolean,
            kMpint: ByteArray,
            exchangeHash: ByteArray,
            sessionId: ByteArray,
            ivLetter: Char,
            keyLetter: Char,
            macLetter: Char,
        ): PacketCipherState {
            return when (cipherName) {
                "aes256-gcm@openssh.com", "aes128-gcm@openssh.com" -> {
                    val keyLen = if (cipherName.startsWith("aes256")) 32 else 16
                    val iv12 = deriveKeyMaterial(kMpint, exchangeHash, ivLetter, sessionId, 12)
                    val key = deriveKeyMaterial(kMpint, exchangeHash, keyLetter, sessionId, keyLen)
                    PacketCipherState.AesGcm(key, iv12)
                }
                "aes256-ctr", "aes128-ctr" -> {
                    val keyLen = if (cipherName.startsWith("aes256")) 32 else 16
                    val iv16 = deriveKeyMaterial(kMpint, exchangeHash, ivLetter, sessionId, 16)
                    val key = deriveKeyMaterial(kMpint, exchangeHash, keyLetter, sessionId, keyLen)
                    val macKey = deriveKeyMaterial(kMpint, exchangeHash, macLetter, sessionId, 32)
                    val cipher = Cipher.getInstance("AES/CTR/NoPadding").apply {
                        init(
                            if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE,
                            SecretKeySpec(key, "AES"),
                            IvParameterSpec(iv16),
                        )
                    }
                    PacketCipherState.AesCtrHmac(
                        cipher = cipher,
                        macKey = macKey,
                        etm = macName == "hmac-sha2-256-etm@openssh.com",
                    )
                }
                else -> throw IOException("Unsupported cipher: $cipherName")
            }
        }
    }
}

// --- Compact SSH wire buffer helpers ---

internal class SshReader(
    private val data: ByteArray,
    offset: Int = 0,
) {
    private var pos: Int = offset

    fun remaining(): Int = data.size - pos

    fun skip(count: Int) {
        require(count >= 0 && pos + count <= data.size) { "SSH buffer underflow" }
        pos += count
    }

    fun readByte(): Int {
        require(pos < data.size) { "SSH buffer underflow" }
        return data[pos++].toInt() and 0xFF
    }

    fun readBoolean(): Boolean = readByte() != 0

    fun readInt(): Int {
        require(pos + 4 <= data.size) { "SSH buffer underflow" }
        val v = ((data[pos].toInt() and 0xFF) shl 24) or
            ((data[pos + 1].toInt() and 0xFF) shl 16) or
            ((data[pos + 2].toInt() and 0xFF) shl 8) or
            (data[pos + 3].toInt() and 0xFF)
        pos += 4
        return v
    }

    fun readUInt32(): Long = readInt().toLong() and 0xFFFF_FFFFL

    fun readInt64(): Long {
        val hi = readUInt32()
        val lo = readUInt32()
        return (hi shl 32) or lo
    }

    fun readBytes(): ByteArray {
        val len = readInt()
        require(len >= 0 && pos + len <= data.size) { "Invalid SSH string length: $len" }
        val slice = data.copyOfRange(pos, pos + len)
        pos += len
        return slice
    }

    fun readString(): String = String(readBytes(), Charsets.UTF_8)
}

internal class SshWriter(initialCapacity: Int = 128) {
    private val out = ByteArrayOutputStream(initialCapacity)

    fun writeByte(value: Int) {
        out.write(value and 0xFF)
    }

    fun writeBoolean(value: Boolean) {
        out.write(if (value) 1 else 0)
    }

    fun writeInt(value: Int) {
        out.write((value ushr 24) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    fun writeUInt32(value: Long) {
        writeInt((value and 0xFFFF_FFFFL).toInt())
    }

    fun writeInt64(value: Long) {
        writeInt((value ushr 32).toInt())
        writeInt(value.toInt())
    }

    fun writeRaw(bytes: ByteArray) {
        out.write(bytes)
    }

    fun writeBytes(bytes: ByteArray) {
        writeInt(bytes.size)
        out.write(bytes)
    }

    fun writeString(value: String) {
        writeBytes(value.toByteArray(Charsets.UTF_8))
    }

    fun toByteArray(): ByteArray = out.toByteArray()
}
