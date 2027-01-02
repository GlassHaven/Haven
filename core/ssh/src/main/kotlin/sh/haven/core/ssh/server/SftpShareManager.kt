package sh.haven.core.ssh.server

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import androidx.core.content.ContextCompat
import dagger.Lazy
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import sh.haven.core.security.SftpServerHostKey
import sh.haven.core.security.SftpServerHostKeyStore
import sh.haven.core.session.ForegroundKeepAlive
import sh.haven.core.session.ForegroundSessionInfo
import sh.haven.core.session.ForegroundSessionParticipant
import sh.haven.core.session.SessionManagerRegistry
import sh.haven.core.ssh.SshConnectionService
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import javax.inject.Inject
import javax.inject.Singleton

data class SftpShareState(
    val running: Boolean = false,
    val folderLabel: String = "",
    val folderTarget: String = "",
    val bindAddress: String = "",
    val port: Int = SftpShareManager.DEFAULT_PORT,
    val username: String = SftpShareManager.DEFAULT_USERNAME,
    val readOnly: Boolean = true,
    val loopbackOnly: Boolean = false,
    val hostKeyFingerprintSha256: String = "",
    val hostKeyPublicKeyOpenSsh: String = "",
    val authorizedKeys: List<SftpAuthorizedClientKey> = emptyList(),
    val activeClients: List<SftpActiveClientSession> = emptyList(),
    val startedAtEpochMs: Long? = null,
    val expiresAtEpochMs: Long? = null,
    val lastStopReason: String? = null,
) {
    val connectionUri: String
        get() {
            if (!running || bindAddress.isEmpty()) return ""
            val hostLiteral = if (':' in bindAddress && !bindAddress.startsWith("[")) "[$bindAddress]" else bindAddress
            return "sftp://$username@$hostLiteral:$port"
        }

    val sftpCliCommand: String
        get() {
            if (!running || bindAddress.isEmpty()) return ""
            return "sftp -P $port $username@$bindAddress"
        }

    val knownHostsLine: String
        get() {
            if (bindAddress.isEmpty() || hostKeyPublicKeyOpenSsh.isEmpty()) return hostKeyPublicKeyOpenSsh
            return "[$bindAddress]:$port $hostKeyPublicKeyOpenSsh"
        }
}

sealed interface SftpShareSource {
    val label: String

    data class LocalDirectory(
        val directory: File,
        override val label: String = directory.name.ifEmpty { directory.absolutePath },
    ) : SftpShareSource

    data class SafTree(
        val treeUri: Uri,
        override val label: String,
    ) : SftpShareSource
}

/**
 * Process-wide supervisor for Haven's built-in SFTP server (#1014 Stage 1).
 *
 * Enforces Wi-Fi-only LAN binding (or explicit `127.0.0.1` loopback), never falling
 * back to `0.0.0.0`, cellular, or VPN interfaces. Watches active Wi-Fi transport state
 * via [ConnectivityManager.NetworkCallback] so leaving Wi-Fi immediately closes the
 * listener and active client sessions, and integrates with [SshConnectionService] so
 * shares remain reachable while the screen is off with no terminal tab open.
 */
@Singleton
class SftpShareManager internal constructor(
    private val context: Context,
    private val registry: Lazy<SessionManagerRegistry>?,
    private val hostKeyProvider: () -> SftpServerHostKey,
    private val wifiAddressesProvider: () -> List<InetAddress>,
    private val foregroundHooks: ForegroundHooks,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    interface ForegroundHooks {
        fun onShareStarted()
        fun onShareStopped(hasOtherForegroundSessions: Boolean)
        fun registerWifiCallback(onWifiChanged: () -> Unit): (() -> Unit)?
    }

    @Inject
    constructor(
        @ApplicationContext context: Context,
        registry: Lazy<SessionManagerRegistry>,
    ) : this(
        context = context,
        registry = registry,
        hostKeyProvider = { SftpServerHostKeyStore.getOrCreateHostKey(context) },
        wifiAddressesProvider = { discoverWifiAddresses(context) },
        foregroundHooks = AndroidForegroundHooks(context),
    )

    private val lock = Any()
    private var activeServer: EmbeddedSftpServer? = null
    private var activeSource: SftpShareSource? = null
    private var sessionCollectorJob: Job? = null
    private var expiryJob: Job? = null
    private var unregisterWifiCallback: (() -> Unit)? = null

    private val _state = MutableStateFlow(SftpShareState())
    val state: StateFlow<SftpShareState> = _state.asStateFlow()

    val isRunning: Boolean
        get() = _state.value.running

    /** Lazily loads (or generates once) Haven's persistent `ssh-ed25519` server host key. */
    fun hostKeyInfo(): SftpServerHostKey = hostKeyProvider()

    /** Returns non-VPN, non-cellular Wi-Fi interface unicast addresses currently active on the device. */
    fun currentWifiAddresses(): List<InetAddress> = runCatching { wifiAddressesProvider() }.getOrDefault(emptyList())

    /**
     * Starts an SFTP share (stopping any previously running share first).
     *
     * @throws IllegalArgumentException on invalid port, empty authorized keys, or invalid username.
     * @throws IOException if Wi-Fi is unavailable (when [loopbackOnly] is false) or the port cannot be bound.
     */
    fun startShare(
        source: SftpShareSource,
        authorizedKeys: List<SftpAuthorizedClientKey>,
        port: Int = DEFAULT_PORT,
        username: String = DEFAULT_USERNAME,
        readOnly: Boolean = true,
        loopbackOnly: Boolean = false,
        durationMinutes: Int? = null,
    ): SftpShareState = synchronized(lock) {
        require(port == 0 || port in MIN_UNPRIVILEGED_PORT..MAX_PORT) {
            "Port must be between $MIN_UNPRIVILEGED_PORT and $MAX_PORT (got $port)"
        }
        val cleanUser = username.trim()
        require(cleanUser.isNotEmpty() && cleanUser.all { it.isLetterOrDigit() || it == '_' || it == '-' || it == '.' }) {
            "Username must contain only letters, digits, '.', '_', or '-'"
        }
        require(authorizedKeys.isNotEmpty()) {
            "At least one authorized client SSH public key is required"
        }
        if (durationMinutes != null) {
            require(durationMinutes in 1..10_080) { "Duration must be between 1 and 10080 minutes" }
        }

        val bindInet: InetAddress = if (loopbackOnly) {
            InetAddress.getByName("127.0.0.1")
        } else {
            val wifiAddrs = currentWifiAddresses()
            if (wifiAddrs.isEmpty()) {
                throw IOException("No active Wi-Fi address found. Connect to Wi-Fi before starting a LAN SFTP share.")
            }
            wifiAddrs.first()
        }
        check(!bindInet.isAnyLocalAddress) { "Refusing to bind SFTP share to wildcard address" }

        stopShareLocked(reason = null, notifyForegroundStop = false)

        val backend: SftpShareBackend = when (source) {
            is SftpShareSource.LocalDirectory -> ChrootedFileShareBackend(
                rootDirectory = source.directory,
                readOnly = readOnly,
            )
            is SftpShareSource.SafTree -> SafTreeShareBackend(
                context = context,
                treeUri = source.treeUri,
                readOnly = readOnly,
            )
        }
        val hostKey = hostKeyProvider()
        val server = EmbeddedSftpServer(
            bindAddress = bindInet,
            requestedPort = port,
            hostKey = hostKey,
            backend = backend,
            requiredUsername = cleanUser,
            initialAuthorizedKeys = authorizedKeys,
            onShareUnavailable = { reason ->
                scope.launch {
                    stopShare(reason = reason)
                }
            },
        )
        server.start()

        val now = System.currentTimeMillis()
        val expiresAt = durationMinutes?.let { now + it * 60_000L }
        val actualPort = server.boundPort
        val targetString = when (source) {
            is SftpShareSource.LocalDirectory -> source.directory.absolutePath
            is SftpShareSource.SafTree -> source.treeUri.toString()
        }

        activeServer = server
        activeSource = source
        _state.value = SftpShareState(
            running = true,
            folderLabel = source.label,
            folderTarget = targetString,
            bindAddress = bindInet.hostAddress.orEmpty().substringBefore('%'),
            port = actualPort,
            username = cleanUser,
            readOnly = readOnly,
            loopbackOnly = loopbackOnly,
            hostKeyFingerprintSha256 = hostKey.fingerprintSha256,
            hostKeyPublicKeyOpenSsh = hostKey.publicKeyOpenSsh,
            authorizedKeys = server.listAuthorizedKeys(),
            activeClients = emptyList(),
            startedAtEpochMs = now,
            expiresAtEpochMs = expiresAt,
            lastStopReason = null,
        )

        sessionCollectorJob = scope.launch {
            server.activeSessionsFlow.collect { sessions ->
                synchronized(lock) {
                    if (activeServer === server) {
                        _state.value = _state.value.copy(activeClients = sessions)
                    }
                }
            }
        }

        if (expiresAt != null) {
            val delayMs = (expiresAt - now).coerceAtLeast(1L)
            expiryJob = scope.launch {
                delay(delayMs)
                synchronized(lock) {
                    if (activeServer === server) {
                        stopShareLocked(reason = "Time-limited share expired", notifyForegroundStop = true)
                    }
                }
            }
        }

        if (!loopbackOnly) {
            unregisterWifiCallback = foregroundHooks.registerWifiCallback {
                onWifiTransportChanged()
            }
        }

        foregroundHooks.onShareStarted()
        return _state.value
    }

    /** Adds or updates an authorized client public key on the running SFTP share without restarting it. */
    fun authorizeClientKey(publicKeyLine: String, allowWrite: Boolean = true): SftpAuthorizedClientKey = synchronized(lock) {
        val srv = activeServer ?: throw IllegalStateException("SFTP share is not running")
        val added = srv.authorizeClientKey(publicKeyLine, allowWrite)
        _state.value = _state.value.copy(authorizedKeys = srv.listAuthorizedKeys())
        added
    }

    /**
     * Revokes a client public key by [fingerprintSha256] and immediately disconnects any
     * active client sessions authenticated with that key.
     */
    fun revokeClientKey(fingerprintSha256: String): Int = synchronized(lock) {
        val srv = activeServer ?: return 0
        val disconnected = srv.revokeClientKey(fingerprintSha256)
        _state.value = _state.value.copy(
            authorizedKeys = srv.listAuthorizedKeys(),
            activeClients = srv.activeSessions(),
        )
        disconnected
    }

    /** Immediately disconnects a single active client session by [sessionId]. */
    fun disconnectClient(sessionId: String): Boolean = synchronized(lock) {
        val srv = activeServer ?: return false
        val ok = srv.disconnectSession(sessionId)
        _state.value = _state.value.copy(activeClients = srv.activeSessions())
        ok
    }

    /** Stops the running SFTP share and closes all active client sockets. */
    fun stopShare(reason: String? = null) {
        synchronized(lock) {
            stopShareLocked(reason = reason, notifyForegroundStop = true)
        }
    }

    private fun onWifiTransportChanged() {
        synchronized(lock) {
            val srv = activeServer ?: return
            val current = _state.value
            if (!current.running || current.loopbackOnly) return

            val wifiAddrs = currentWifiAddresses()
            if (wifiAddrs.isEmpty()) {
                // Wi-Fi dropped completely: close listener and active sessions immediately (#1014).
                stopShareLocked(reason = "Wi-Fi disconnected", notifyForegroundStop = true)
                return
            }
            val stillBound = wifiAddrs.any { it.hostAddress.orEmpty().substringBefore('%') == current.bindAddress }
            if (stillBound) return

            // Wi-Fi IP changed on the active Wi-Fi interface: rebind cleanly to the new Wi-Fi IP (#1014).
            val src = activeSource ?: run {
                stopShareLocked(reason = "Wi-Fi address changed", notifyForegroundStop = true)
                return
            }
            val keys = srv.listAuthorizedKeys()
            if (keys.isEmpty()) {
                stopShareLocked(reason = "Wi-Fi address changed", notifyForegroundStop = true)
                return
            }
            val remainingMinutes = current.expiresAtEpochMs?.let { exp ->
                val remMs = exp - System.currentTimeMillis()
                if (remMs <= 0L) {
                    stopShareLocked(reason = "Time-limited share expired", notifyForegroundStop = true)
                    return
                }
                ((remMs + 59_999L) / 60_000L).toInt().coerceAtLeast(1)
            }
            runCatching {
                startShare(
                    source = src,
                    authorizedKeys = keys,
                    port = current.port,
                    username = current.username,
                    readOnly = current.readOnly,
                    loopbackOnly = false,
                    durationMinutes = remainingMinutes,
                )
            }.onFailure { err ->
                stopShareLocked(reason = "Wi-Fi address changed (${err.message})", notifyForegroundStop = true)
            }
        }
    }

    private fun stopShareLocked(reason: String?, notifyForegroundStop: Boolean) {
        unregisterWifiCallback?.invoke()
        unregisterWifiCallback = null
        expiryJob?.cancel()
        expiryJob = null
        sessionCollectorJob?.cancel()
        sessionCollectorJob = null

        val srv = activeServer
        activeServer = null
        activeSource = null
        val wasRunning = srv != null || _state.value.running
        runCatching { srv?.stop() }

        val hostKey = runCatching { hostKeyProvider() }.getOrNull()
        _state.value = _state.value.copy(
            running = false,
            bindAddress = "",
            activeClients = emptyList(),
            startedAtEpochMs = null,
            expiresAtEpochMs = null,
            hostKeyFingerprintSha256 = hostKey?.fingerprintSha256 ?: _state.value.hostKeyFingerprintSha256,
            hostKeyPublicKeyOpenSsh = hostKey?.publicKeyOpenSsh ?: _state.value.hostKeyPublicKeyOpenSsh,
            lastStopReason = reason,
        )

        if (notifyForegroundStop && wasRunning) {
            val othersActive = runCatching { registry?.get()?.hasActiveSessions() ?: false }.getOrDefault(false)
            foregroundHooks.onShareStopped(hasOtherForegroundSessions = othersActive)
        }
    }

    private class AndroidForegroundHooks(
        private val appContext: Context,
    ) : ForegroundHooks {
        override fun onShareStarted() {
            runCatching {
                ContextCompat.startForegroundService(
                    appContext,
                    Intent(appContext, SshConnectionService::class.java),
                )
            }
        }

        override fun onShareStopped(hasOtherForegroundSessions: Boolean) {
            if (!hasOtherForegroundSessions) {
                runCatching {
                    appContext.stopService(Intent(appContext, SshConnectionService::class.java))
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun registerWifiCallback(onWifiChanged: () -> Unit): (() -> Unit)? {
            val cm = appContext.getSystemService(ConnectivityManager::class.java) ?: return null
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = onWifiChanged()
                override fun onLost(network: Network) = onWifiChanged()
                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) =
                    onWifiChanged()
                override fun onLinkPropertiesChanged(network: Network, linkProperties: android.net.LinkProperties) =
                    onWifiChanged()
            }
            return try {
                cm.registerNetworkCallback(request, callback)
                ({ runCatching { cm.unregisterNetworkCallback(callback) }; Unit })
            } catch (_: Exception) {
                null
            }
        }
    }

    companion object {
        const val DEFAULT_PORT = 8022
        const val MIN_UNPRIVILEGED_PORT = 1024
        const val MAX_PORT = 65535
        const val DEFAULT_USERNAME = "haven"

        /**
         * Discovers active Wi-Fi interface addresses via [ConnectivityManager], excluding
         * VPN overlays, cellular interfaces, loopback, link-local, and wildcard addresses.
         * Prefers IPv4 addresses first so LAN `sftp://haven@192.168.x.y:8022` URIs stay compact.
         */
        @SuppressLint("MissingPermission")
        fun discoverWifiAddresses(context: Context): List<InetAddress> {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
            val ipv4 = mutableListOf<InetAddress>()
            val ipv6 = mutableListOf<InetAddress>()
            for (network in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(network) ?: continue
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                val lp = cm.getLinkProperties(network) ?: continue
                for (linkAddr in lp.linkAddresses) {
                    val addr = linkAddr.address ?: continue
                    if (addr.isLoopbackAddress || addr.isAnyLocalAddress || addr.isMulticastAddress || addr.isLinkLocalAddress) {
                        continue
                    }
                    when (addr) {
                        is Inet4Address -> if (addr !in ipv4) ipv4 += addr
                        is Inet6Address -> if (addr !in ipv6) ipv6 += addr
                    }
                }
            }
            return ipv4 + ipv6
        }
    }
}

private data class SftpShareForegroundSession(
    override val profileId: String,
    override val label: String,
) : ForegroundSessionInfo

@Module
@InstallIn(SingletonComponent::class)
object SftpShareForegroundModule {

    @Provides
    @IntoSet
    fun sftpShareParticipant(manager: Lazy<SftpShareManager>): ForegroundSessionParticipant =
        object : ForegroundSessionParticipant {
            override val activeSessions: List<ForegroundSessionInfo>
                get() {
                    val st = manager.get().state.value
                    if (!st.running) return emptyList()
                    val mode = if (st.readOnly) "RO" else "RW"
                    val clients = st.activeClients.size
                    val clientSuffix = if (clients > 0) " · $clients client${if (clients == 1) "" else "s"}" else ""
                    return listOf(
                        SftpShareForegroundSession(
                            profileId = "sftp-share:${st.folderLabel}",
                            label = "SFTP share ($mode): ${st.folderLabel} on ${st.bindAddress}:${st.port}$clientSuffix",
                        ),
                    )
                }

            override val changes get() = manager.get().state.map { }

            override fun disconnectAll() {
                manager.get().stopShare(reason = null)
            }
        }

    @Provides
    @IntoSet
    fun sftpShareKeepAlive(manager: Lazy<SftpShareManager>): ForegroundKeepAlive =
        object : ForegroundKeepAlive {
            override val isActive: Boolean get() = manager.get().isRunning
            override val changes get() = manager.get().state.map { }
        }
}
