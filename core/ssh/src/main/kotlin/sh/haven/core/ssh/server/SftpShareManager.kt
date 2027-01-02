package sh.haven.core.ssh.server

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiInfo
import android.os.Build
import android.os.Environment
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
    val activeProfileId: String? = null,
    val activeProfileLabel: String? = null,
    val retryAttempt: Int = 0,
    val awaitingNetworkConfirmationProfileId: String? = null,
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

    data class SharedStorage(
        val rootDirectory: File = defaultSharedStorageDirectory(),
        override val label: String = "Shared storage",
    ) : SftpShareSource {
        companion object {
            fun defaultSharedStorageDirectory(): File =
                runCatching { Environment.getExternalStorageDirectory() }.getOrNull()
                    ?: File("/storage/emulated/0")
        }
    }
}

/**
 * Process-wide supervisor for Haven's built-in SFTP server (#1014 Stages 1 & 2).
 *
 * Enforces Wi-Fi-only LAN binding (or explicit `127.0.0.1` loopback), never falling
 * back to `0.0.0.0`, cellular, or VPN interfaces. Supervises saved [SftpShareProfile]
 * definitions across Wi-Fi transitions and post-unlock boot events, latches deliberate
 * user stops (`pausedByUser`), recovers from unexpected listener socket exits with
 * bounded backoff retries, and integrates with [SshConnectionService] so shares remain
 * reachable while the screen is off with no terminal tab open.
 */
@Singleton
class SftpShareManager internal constructor(
    private val context: Context,
    private val registry: Lazy<SessionManagerRegistry>?,
    private val hostKeyProvider: () -> SftpServerHostKey,
    private val wifiSnapshotProvider: () -> SftpWifiNetworkSnapshot,
    private val foregroundHooks: ForegroundHooks,
    private val profileStore: SftpShareProfileStore = InMemorySftpShareProfileStore(),
    private val hasAllFilesAccessProvider: () -> Boolean = { defaultHasAllFilesAccess() },
    private val retryDelaysMs: List<Long> = DEFAULT_RETRY_DELAYS_MS,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    interface ForegroundHooks {
        fun onShareStarted()
        fun onShareStopped(hasOtherForegroundSessions: Boolean)
        fun registerWifiCallback(onWifiChanged: () -> Unit): (() -> Unit)?
        fun onBackgroundStartBlocked(profile: SftpShareProfile, reason: String) {}
    }

    internal constructor(
        context: Context,
        registry: Lazy<SessionManagerRegistry>?,
        hostKeyProvider: () -> SftpServerHostKey,
        wifiAddressesProvider: () -> List<InetAddress>,
        foregroundHooks: ForegroundHooks,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    ) : this(
        context = context,
        registry = registry,
        hostKeyProvider = hostKeyProvider,
        wifiSnapshotProvider = { SftpWifiNetworkSnapshot(addresses = wifiAddressesProvider()) },
        foregroundHooks = foregroundHooks,
        profileStore = InMemorySftpShareProfileStore(),
        scope = scope,
    )

    @Inject
    constructor(
        @ApplicationContext context: Context,
        registry: Lazy<SessionManagerRegistry>,
    ) : this(
        context = context,
        registry = registry,
        hostKeyProvider = { SftpServerHostKeyStore.getOrCreateHostKey(context) },
        wifiSnapshotProvider = { discoverWifiSnapshot(context) },
        foregroundHooks = AndroidForegroundHooks(context),
        profileStore = TinkSftpShareProfileStore(context),
    )

    private data class ActiveRetrySpec(
        val source: SftpShareSource,
        val authorizedKeys: List<SftpAuthorizedClientKey>,
        val port: Int,
        val username: String,
        val readOnly: Boolean,
        val loopbackOnly: Boolean,
        val expiresAtEpochMs: Long?,
        val profileId: String?,
        val profileLabel: String?,
    )

    private val lock = Any()
    private var activeServer: EmbeddedSftpServer? = null
    private var activeSource: SftpShareSource? = null
    private var activeRetrySpec: ActiveRetrySpec? = null
    internal var serverGenerationForTest: Long = 0L
        private set
    private var sessionCollectorJob: Job? = null
    private var expiryJob: Job? = null
    private var retryJob: Job? = null
    private var unregisterWifiCallback: (() -> Unit)? = null
    private var confirmedUnidentifiedSsidProfileId: String? = null

    private val _state = MutableStateFlow(SftpShareState())
    val state: StateFlow<SftpShareState> = _state.asStateFlow()

    private val _profiles = MutableStateFlow<List<SftpShareProfile>>(emptyList())
    val profiles: StateFlow<List<SftpShareProfile>> = _profiles.asStateFlow()

    init {
        synchronized(lock) {
            val loaded = runCatching { profileStore.loadProfiles() }.getOrDefault(emptyList())
            _profiles.value = loaded
            syncWifiWatcherLocked()
        }
    }

    val isRunning: Boolean
        get() = _state.value.running

    /** True when Android `All files access` (`MANAGE_EXTERNAL_STORAGE`) is granted for `/storage/emulated/0`. */
    fun hasAllFilesAccess(): Boolean = runCatching { hasAllFilesAccessProvider() }.getOrDefault(false)

    /** Lazily loads (or generates once) Haven's persistent `ssh-ed25519` server host key. */
    fun hostKeyInfo(): SftpServerHostKey = hostKeyProvider()

    /** Returns the current non-VPN Wi-Fi transport snapshot (unicast IPs, default gateways, optional SSID). */
    fun currentWifiSnapshot(): SftpWifiNetworkSnapshot =
        runCatching { wifiSnapshotProvider() }.getOrDefault(SftpWifiNetworkSnapshot())

    /** Returns non-VPN, non-cellular Wi-Fi interface unicast addresses currently active on the device. */
    fun currentWifiAddresses(): List<InetAddress> = currentWifiSnapshot().addresses

    /** Reloads saved profiles from encrypted storage and synchronizes the standing Wi-Fi watcher. */
    fun reloadProfiles(): List<SftpShareProfile> = synchronized(lock) {
        val loaded = profileStore.loadProfiles()
        _profiles.value = loaded
        syncWifiWatcherLocked()
        loaded
    }

    /** Creates or updates a persistent [SftpShareProfile] and evaluates trusted Wi-Fi auto-activation. */
    fun saveProfile(profile: SftpShareProfile): SftpShareProfile = synchronized(lock) {
        val current = _profiles.value.toMutableList()
        val idx = current.indexOfFirst { it.id == profile.id }
        if (idx >= 0) {
            current[idx] = profile
        } else {
            current += profile
        }
        profileStore.saveProfiles(current)
        _profiles.value = current.toList()
        syncWifiWatcherLocked()

        // If this profile is currently running and its user disabled auto-start or paused it, leave manual runs alone;
        // if idle and auto-start is enabled + unpaused, evaluate trusted Wi-Fi immediately.
        if (!isRunning && profile.autoStartOnTrustedWifi && !profile.pausedByUser) {
            evaluateAutoStartLocked(fromBoot = false)
        }
        profile
    }

    /** Deletes a saved [SftpShareProfile], stopping the listener if that profile is currently active. */
    fun deleteProfile(profileId: String): Boolean = synchronized(lock) {
        val before = _profiles.value
        val updated = before.filterNot { it.id == profileId }
        if (updated.size == before.size) return false
        profileStore.saveProfiles(updated)
        _profiles.value = updated
        if (_state.value.activeProfileId == profileId || activeRetrySpec?.profileId == profileId) {
            cancelRetryLocked()
            stopShareLocked(reason = "Profile deleted", notifyForegroundStop = true, clearProfileAssociation = true)
        }
        if (_state.value.awaitingNetworkConfirmationProfileId == profileId) {
            _state.value = _state.value.copy(awaitingNetworkConfirmationProfileId = null)
        }
        syncWifiWatcherLocked()
        true
    }

    /**
     * Explicitly starts a saved [SftpShareProfile] right now, clearing any [SftpShareProfile.pausedByUser] latch.
     */
    fun startProfile(
        profileId: String,
        allowUnidentifiedSsidOnce: Boolean = false,
    ): SftpShareState = synchronized(lock) {
        val existing = _profiles.value.firstOrNull { it.id == profileId }
            ?: throw IllegalArgumentException("Unknown SFTP share profile: $profileId")
        val unpaused = if (existing.pausedByUser) {
            updateProfileLocked(existing.copy(pausedByUser = false))
        } else {
            existing
        }
        if (allowUnidentifiedSsidOnce) {
            confirmedUnidentifiedSsidProfileId = profileId
        }
        startShareInternalLocked(
            source = resolveProfileSource(unpaused),
            authorizedKeys = unpaused.authorizedKeys,
            port = unpaused.port,
            username = unpaused.username,
            readOnly = unpaused.readOnly,
            loopbackOnly = false,
            expiresAtEpochMs = null,
            profileId = unpaused.id,
            profileLabel = unpaused.label,
            fromBoot = false,
        )
    }

    /**
     * Clears [SftpShareProfile.pausedByUser] on a previously stopped profile and starts it if
     * the device is currently connected to a matching trusted Wi-Fi network.
     */
    fun resumeProfile(profileId: String): SftpShareProfile? = synchronized(lock) {
        val existing = _profiles.value.firstOrNull { it.id == profileId } ?: return null
        val unpaused = updateProfileLocked(existing.copy(pausedByUser = false))
        syncWifiWatcherLocked()
        if (!isRunning) {
            evaluateAutoStartLocked(fromBoot = false)
        }
        unpaused
    }

    /** Confirms the currently connected Wi-Fi network for an SSID-only profile when Android redacted the SSID. */
    fun confirmCurrentWifiForProfile(profileId: String): SftpShareState =
        startProfile(profileId = profileId, allowUnidentifiedSsidOnce = true)

    /**
     * Evaluates saved profiles after device reboot + first unlock (`ACTION_USER_UNLOCKED` / `BOOT_COMPLETED`).
     * Arms the standing Wi-Fi watcher for any profile with `resumeAfterBoot && autoStartOnTrustedWifi && !pausedByUser`
     * and starts a matching profile immediately if trusted Wi-Fi is already connected.
     */
    fun evaluateBootAutoResume() = synchronized(lock) {
        val loaded = runCatching { profileStore.loadProfiles() }.getOrDefault(_profiles.value)
        _profiles.value = loaded
        syncWifiWatcherLocked()
        if (!isRunning) {
            evaluateAutoStartLocked(fromBoot = true)
        }
    }

    /**
     * Starts an SFTP share (stopping any previously running share first).
     *
     * @throws IllegalArgumentException on invalid port, empty authorized keys, or invalid username.
     * @throws IOException if Wi-Fi is unavailable (when [loopbackOnly] is false), All-files access is
     *   missing for [SftpShareSource.SharedStorage], or the port cannot be bound.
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
        if (durationMinutes != null) {
            require(durationMinutes in 1..10_080) { "Duration must be between 1 and 10080 minutes" }
        }
        val expiresAt = durationMinutes?.let { System.currentTimeMillis() + it * 60_000L }
        startShareInternalLocked(
            source = source,
            authorizedKeys = authorizedKeys,
            port = port,
            username = username,
            readOnly = readOnly,
            loopbackOnly = loopbackOnly,
            expiresAtEpochMs = expiresAt,
            profileId = null,
            profileLabel = null,
            fromBoot = false,
        )
    }

    private fun startShareInternalLocked(
        source: SftpShareSource,
        authorizedKeys: List<SftpAuthorizedClientKey>,
        port: Int,
        username: String,
        readOnly: Boolean,
        loopbackOnly: Boolean,
        expiresAtEpochMs: Long?,
        profileId: String?,
        profileLabel: String?,
        fromBoot: Boolean,
        retryAttempt: Int = 0,
    ): SftpShareState {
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

        if (source is SftpShareSource.SharedStorage && !hasAllFilesAccess()) {
            throw IOException("All files access (MANAGE_EXTERNAL_STORAGE) is required to share ${source.rootDirectory.absolutePath}")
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

        if (retryAttempt == 0) {
            cancelRetryLocked()
        }
        stopShareLocked(reason = null, notifyForegroundStop = false, clearProfileAssociation = false)

        val backend: SftpShareBackend = when (source) {
            is SftpShareSource.LocalDirectory -> ChrootedFileShareBackend(
                rootDirectory = source.directory,
                readOnly = readOnly,
            )
            is SftpShareSource.SharedStorage -> ChrootedFileShareBackend(
                rootDirectory = source.rootDirectory,
                readOnly = readOnly,
            )
            is SftpShareSource.SafTree -> SafTreeShareBackend(
                context = context,
                treeUri = source.treeUri,
                readOnly = readOnly,
            )
        }
        val hostKey = hostKeyProvider()
        lateinit var serverRef: EmbeddedSftpServer
        val server = EmbeddedSftpServer(
            bindAddress = bindInet,
            requestedPort = port,
            hostKey = hostKey,
            backend = backend,
            requiredUsername = cleanUser,
            initialAuthorizedKeys = authorizedKeys,
            onShareUnavailable = { reason ->
                scope.launch {
                    synchronized(lock) {
                        if (activeServer === serverRef) {
                            cancelRetryLocked()
                            stopShareLocked(reason = reason, notifyForegroundStop = true, clearProfileAssociation = true)
                        }
                    }
                }
            },
            onUnexpectedExit = { reason ->
                onServerUnexpectedExit(serverRef, reason)
            },
        )
        serverRef = server
        server.start()

        try {
            foregroundHooks.onShareStarted()
        } catch (e: Exception) {
            // Android 15+ background FGS launch restriction after reboot before user interaction:
            // tear down listener cleanly and surface a one-tap resume hook instead of running un-supervised.
            runCatching { server.stop() }
            val profile = profileId?.let { id -> _profiles.value.firstOrNull { it.id == id } }
            val msg = e.message ?: "Foreground service start blocked by Android background restrictions"
            if (fromBoot && profile != null) {
                foregroundHooks.onBackgroundStartBlocked(profile, msg)
            }
            _state.value = _state.value.copy(
                running = false,
                bindAddress = "",
                lastStopReason = msg,
            )
            throw IOException(msg, e)
        }

        val now = System.currentTimeMillis()
        val actualPort = server.boundPort
        val targetString = when (source) {
            is SftpShareSource.LocalDirectory -> source.directory.absolutePath
            is SftpShareSource.SharedStorage -> source.rootDirectory.absolutePath
            is SftpShareSource.SafTree -> source.treeUri.toString()
        }

        activeServer = server
        activeSource = source
        serverGenerationForTest++
        activeRetrySpec = ActiveRetrySpec(
            source = source,
            authorizedKeys = server.listAuthorizedKeys(),
            // Always retry on actualPort so existing clients reconnect to the exact advertised URI
            port = actualPort,
            username = cleanUser,
            readOnly = readOnly,
            loopbackOnly = loopbackOnly,
            expiresAtEpochMs = expiresAtEpochMs,
            profileId = profileId,
            profileLabel = profileLabel,
        )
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
            expiresAtEpochMs = expiresAtEpochMs,
            lastStopReason = null,
            activeProfileId = profileId,
            activeProfileLabel = profileLabel,
            retryAttempt = 0,
            awaitingNetworkConfirmationProfileId = null,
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

        if (expiresAtEpochMs != null) {
            val delayMs = (expiresAtEpochMs - now).coerceAtLeast(1L)
            expiryJob = scope.launch {
                delay(delayMs)
                synchronized(lock) {
                    if (activeServer === server) {
                        cancelRetryLocked()
                        stopShareLocked(
                            reason = "Time-limited share expired",
                            notifyForegroundStop = true,
                            clearProfileAssociation = true,
                        )
                    }
                }
            }
        }

        syncWifiWatcherLocked()
        return _state.value
    }

    /** Adds or updates an authorized client public key on the running SFTP share without restarting it. */
    fun authorizeClientKey(publicKeyLine: String, allowWrite: Boolean = true): SftpAuthorizedClientKey = synchronized(lock) {
        val srv = activeServer ?: throw IllegalStateException("SFTP share is not running")
        val added = srv.authorizeClientKey(publicKeyLine, allowWrite)
        val updatedKeys = srv.listAuthorizedKeys()
        _state.value = _state.value.copy(authorizedKeys = updatedKeys)
        activeRetrySpec = activeRetrySpec?.copy(authorizedKeys = updatedKeys)
        added
    }

    /**
     * Revokes a client public key by [fingerprintSha256] and immediately disconnects any
     * active client sessions authenticated with that key.
     */
    fun revokeClientKey(fingerprintSha256: String): Int = synchronized(lock) {
        val srv = activeServer ?: return 0
        val disconnected = srv.revokeClientKey(fingerprintSha256)
        val updatedKeys = srv.listAuthorizedKeys()
        _state.value = _state.value.copy(
            authorizedKeys = updatedKeys,
            activeClients = srv.activeSessions(),
        )
        activeRetrySpec = activeRetrySpec?.copy(authorizedKeys = updatedKeys)
        disconnected
    }

    /** Immediately disconnects a single active client session by [sessionId]. */
    fun disconnectClient(sessionId: String): Boolean = synchronized(lock) {
        val srv = activeServer ?: return false
        val ok = srv.disconnectSession(sessionId)
        _state.value = _state.value.copy(activeClients = srv.activeSessions())
        ok
    }

    /**
     * Stops the running SFTP share and closes all active client sockets.
     *
     * When [userInitiated] is true and the share belongs to a saved profile with
     * [SftpShareProfile.autoStartOnTrustedWifi], latches [SftpShareProfile.pausedByUser] so
     * Wi-Fi transitions will not auto-restart the profile until the user resumes it.
     */
    fun stopShare(reason: String? = null, userInitiated: Boolean = true) {
        synchronized(lock) {
            val activeProfId = _state.value.activeProfileId ?: activeRetrySpec?.profileId
            cancelRetryLocked()
            if (userInitiated && activeProfId != null) {
                val prof = _profiles.value.firstOrNull { it.id == activeProfId }
                if (prof != null && prof.autoStartOnTrustedWifi && !prof.pausedByUser) {
                    updateProfileLocked(prof.copy(pausedByUser = true))
                }
            }
            if (userInitiated) {
                confirmedUnidentifiedSsidProfileId = null
            }
            stopShareLocked(reason = reason, notifyForegroundStop = true, clearProfileAssociation = true)
            syncWifiWatcherLocked()
        }
    }

    /** Test seam simulating an unexpected OS socket reset on the active [EmbeddedSftpServer]. */
    internal fun simulateUnexpectedServerExitForTest(afterSocketClosedLocked: (() -> Unit)? = null) {
        synchronized(lock) {
            val srv = activeServer ?: return
            srv.simulateUnexpectedListenerCloseForTest()
            afterSocketClosedLocked?.invoke()
        }
    }

    private fun onServerUnexpectedExit(exitedServer: EmbeddedSftpServer, reason: String) {
        synchronized(lock) {
            if (activeServer !== exitedServer) return
            val spec = activeRetrySpec
            stopShareLocked(
                reason = "Server exited unexpectedly ($reason) — scheduling retry",
                notifyForegroundStop = false,
                clearProfileAssociation = false,
            )
            if (spec == null || retryDelaysMs.isEmpty()) {
                stopShareLocked(reason = reason, notifyForegroundStop = true, clearProfileAssociation = true)
                return
            }
            scheduleBoundedRetryLocked(spec, lastFailureReason = reason)
        }
    }

    private fun scheduleBoundedRetryLocked(spec: ActiveRetrySpec, lastFailureReason: String) {
        retryJob?.cancel()
        activeRetrySpec = spec
        retryJob = scope.launch {
            var failureMsg = lastFailureReason
            for ((index, delayMs) in retryDelaysMs.withIndex()) {
                val attemptNumber = index + 1
                synchronized(lock) {
                    if (activeRetrySpec !== spec) return@launch
                    _state.value = _state.value.copy(
                        retryAttempt = attemptNumber,
                        lastStopReason = "Retrying SFTP share ($attemptNumber/${retryDelaysMs.size}): $failureMsg",
                    )
                }
                delay(delayMs)
                val recovered = synchronized(lock) {
                    if (activeRetrySpec !== spec) return@launch
                    // Verify policy still permits sharing before retrying
                    if (!isRetryStillPermittedLocked(spec)) {
                        cancelRetryLocked()
                        stopShareLocked(
                            reason = "Auto-restart cancelled due to network policy change",
                            notifyForegroundStop = true,
                            clearProfileAssociation = true,
                        )
                        syncWifiWatcherLocked()
                        return@launch
                    }
                    runCatching {
                        startShareInternalLocked(
                            source = spec.source,
                            authorizedKeys = spec.authorizedKeys,
                            port = spec.port,
                            username = spec.username,
                            readOnly = spec.readOnly,
                            loopbackOnly = spec.loopbackOnly,
                            expiresAtEpochMs = spec.expiresAtEpochMs,
                            profileId = spec.profileId,
                            profileLabel = spec.profileLabel,
                            fromBoot = false,
                            retryAttempt = attemptNumber,
                        )
                    }.onFailure { err ->
                        failureMsg = err.message ?: err.javaClass.simpleName
                    }.isSuccess
                }
                if (recovered) {
                    return@launch
                }
            }
            synchronized(lock) {
                if (activeRetrySpec === spec) {
                    activeRetrySpec = null
                    retryJob = null
                    stopShareLocked(
                        reason = "Stopped after ${retryDelaysMs.size} failed restart attempts: $failureMsg",
                        notifyForegroundStop = true,
                        clearProfileAssociation = true,
                    )
                    syncWifiWatcherLocked()
                }
            }
        }
    }

    private fun isRetryStillPermittedLocked(spec: ActiveRetrySpec): Boolean {
        if (spec.expiresAtEpochMs != null && System.currentTimeMillis() >= spec.expiresAtEpochMs) {
            return false
        }
        if (spec.loopbackOnly) return true
        val wifi = currentWifiSnapshot()
        if (wifi.addresses.isEmpty()) return false
        val profId = spec.profileId ?: return true
        val prof = _profiles.value.firstOrNull { it.id == profId } ?: return false
        if (prof.pausedByUser) return false
        val match = prof.evaluateTrustedWifi(wifi)
        return match == TrustedWifiMatchResult.MATCHED ||
            (match == TrustedWifiMatchResult.AWAITING_CONFIRMATION_SSID_REDACTED && confirmedUnidentifiedSsidProfileId == profId)
    }

    private fun onWifiTransportChanged() {
        synchronized(lock) {
            val wifi = currentWifiSnapshot()
            if (wifi.addresses.isEmpty()) {
                confirmedUnidentifiedSsidProfileId = null
            }
            val current = _state.value

            // Cancel any pending retry if Wi-Fi dropped or stopped matching
            activeRetrySpec?.let { spec ->
                if (!spec.loopbackOnly && !isRetryStillPermittedLocked(spec)) {
                    cancelRetryLocked()
                    stopShareLocked(
                        reason = if (wifi.addresses.isEmpty()) "Wi-Fi disconnected" else "Left trusted Wi-Fi network",
                        notifyForegroundStop = true,
                        clearProfileAssociation = true,
                    )
                }
            }

            val srv = activeServer
            if (srv != null && current.running && !current.loopbackOnly) {
                if (wifi.addresses.isEmpty()) {
                    // Wi-Fi dropped completely: close listener and active sessions immediately (#1014).
                    cancelRetryLocked()
                    stopShareLocked(reason = "Wi-Fi disconnected", notifyForegroundStop = true, clearProfileAssociation = true)
                    syncWifiWatcherLocked()
                    return
                }

                // If running a saved trusted-Wi-Fi profile, verify the new Wi-Fi still matches its policy!
                val activeProf = current.activeProfileId?.let { id -> _profiles.value.firstOrNull { it.id == id } }
                if (activeProf != null && activeProf.autoStartOnTrustedWifi) {
                    val match = activeProf.evaluateTrustedWifi(wifi)
                    val allowed = match == TrustedWifiMatchResult.MATCHED ||
                        (match == TrustedWifiMatchResult.AWAITING_CONFIRMATION_SSID_REDACTED &&
                            confirmedUnidentifiedSsidProfileId == activeProf.id)
                    if (!allowed) {
                        confirmedUnidentifiedSsidProfileId = null
                        cancelRetryLocked()
                        stopShareLocked(
                            reason = "Left trusted Wi-Fi network",
                            notifyForegroundStop = true,
                            clearProfileAssociation = true,
                        )
                        // Check if a different saved profile matches the newly joined Wi-Fi network!
                        evaluateAutoStartLocked(fromBoot = false, wifiSnapshot = wifi)
                        syncWifiWatcherLocked()
                        return
                    }
                }

                val stillBound = wifi.addresses.any { it.hostAddress.orEmpty().substringBefore('%') == current.bindAddress }
                if (stillBound) return

                // Wi-Fi IP changed on a permitted Wi-Fi interface: rebind cleanly to the new Wi-Fi IP (#1014).
                val src = activeSource ?: run {
                    stopShareLocked(reason = "Wi-Fi address changed", notifyForegroundStop = true, clearProfileAssociation = true)
                    return
                }
                val keys = srv.listAuthorizedKeys()
                if (keys.isEmpty()) {
                    stopShareLocked(reason = "Wi-Fi address changed", notifyForegroundStop = true, clearProfileAssociation = true)
                    return
                }
                if (current.expiresAtEpochMs != null && System.currentTimeMillis() >= current.expiresAtEpochMs) {
                    stopShareLocked(reason = "Time-limited share expired", notifyForegroundStop = true, clearProfileAssociation = true)
                    return
                }
                runCatching {
                    startShareInternalLocked(
                        source = src,
                        authorizedKeys = keys,
                        port = current.port,
                        username = current.username,
                        readOnly = current.readOnly,
                        loopbackOnly = false,
                        expiresAtEpochMs = current.expiresAtEpochMs,
                        profileId = current.activeProfileId,
                        profileLabel = current.activeProfileLabel,
                        fromBoot = false,
                    )
                }.onFailure { err ->
                    stopShareLocked(
                        reason = "Wi-Fi address changed (${err.message})",
                        notifyForegroundStop = true,
                        clearProfileAssociation = true,
                    )
                }
                return
            }

            // Server is not currently running: check if any auto-start profile matches the newly available Wi-Fi!
            if (!current.running && activeRetrySpec == null) {
                evaluateAutoStartLocked(fromBoot = false, wifiSnapshot = wifi)
            }
            syncWifiWatcherLocked()
        }
    }

    private fun evaluateAutoStartLocked(
        fromBoot: Boolean,
        wifiSnapshot: SftpWifiNetworkSnapshot = currentWifiSnapshot(),
    ) {
        if (wifiSnapshot.addresses.isEmpty()) {
            if (_state.value.awaitingNetworkConfirmationProfileId != null) {
                _state.value = _state.value.copy(awaitingNetworkConfirmationProfileId = null)
            }
            return
        }
        val candidates = _profiles.value.filter { profile ->
            profile.autoStartOnTrustedWifi &&
                !profile.pausedByUser &&
                (!fromBoot || profile.resumeAfterBoot)
        }
        var awaitingConfirmId: String? = null
        for (profile in candidates) {
            when (profile.evaluateTrustedWifi(wifiSnapshot)) {
                TrustedWifiMatchResult.MATCHED -> {
                    runCatching {
                        startShareInternalLocked(
                            source = resolveProfileSource(profile),
                            authorizedKeys = profile.authorizedKeys,
                            port = profile.port,
                            username = profile.username,
                            readOnly = profile.readOnly,
                            loopbackOnly = false,
                            expiresAtEpochMs = null,
                            profileId = profile.id,
                            profileLabel = profile.label,
                            fromBoot = fromBoot,
                        )
                    }.onFailure { err ->
                        _state.value = _state.value.copy(
                            lastStopReason = "Auto-start failed for '${profile.label}': ${err.message}",
                        )
                    }
                    return
                }
                TrustedWifiMatchResult.AWAITING_CONFIRMATION_SSID_REDACTED -> {
                    if (confirmedUnidentifiedSsidProfileId == profile.id) {
                        runCatching {
                            startShareInternalLocked(
                                source = resolveProfileSource(profile),
                                authorizedKeys = profile.authorizedKeys,
                                port = profile.port,
                                username = profile.username,
                                readOnly = profile.readOnly,
                                loopbackOnly = false,
                                expiresAtEpochMs = null,
                                profileId = profile.id,
                                profileLabel = profile.label,
                                fromBoot = fromBoot,
                            )
                        }
                        return
                    }
                    if (awaitingConfirmId == null) {
                        awaitingConfirmId = profile.id
                    }
                }
                TrustedWifiMatchResult.NO_WIFI,
                TrustedWifiMatchResult.UNTRUSTED_NETWORK -> Unit
            }
        }
        if (awaitingConfirmId != null) {
            _state.value = _state.value.copy(
                awaitingNetworkConfirmationProfileId = awaitingConfirmId,
                lastStopReason = "Wi-Fi SSID unavailable — confirm network to start share",
            )
        } else if (_state.value.awaitingNetworkConfirmationProfileId != null) {
            _state.value = _state.value.copy(awaitingNetworkConfirmationProfileId = null)
        }
    }

    private fun resolveProfileSource(profile: SftpShareProfile): SftpShareSource = when (profile.sourceKind) {
        SftpShareSourceKind.SAF_TREE -> SftpShareSource.SafTree(
            treeUri = Uri.parse(profile.target),
            label = profile.folderLabel,
        )
        SftpShareSourceKind.LOCAL_DIRECTORY -> SftpShareSource.LocalDirectory(
            directory = File(profile.target),
            label = profile.folderLabel,
        )
        SftpShareSourceKind.SHARED_STORAGE -> SftpShareSource.SharedStorage(
            rootDirectory = if (profile.target.isNotBlank()) File(profile.target) else SftpShareSource.SharedStorage.defaultSharedStorageDirectory(),
            label = profile.folderLabel,
        )
    }

    private fun updateProfileLocked(updated: SftpShareProfile): SftpShareProfile {
        val list = _profiles.value.map { if (it.id == updated.id) updated else it }
        profileStore.saveProfiles(list)
        _profiles.value = list
        return updated
    }

    private fun shouldWatchWifiLocked(): Boolean {
        val runningLan = _state.value.running && !_state.value.loopbackOnly
        val retryingLan = activeRetrySpec?.let { !it.loopbackOnly } == true
        val hasActiveAutoProfile = _profiles.value.any { it.autoStartOnTrustedWifi && !it.pausedByUser }
        return runningLan || retryingLan || hasActiveAutoProfile
    }

    private fun syncWifiWatcherLocked() {
        val want = shouldWatchWifiLocked()
        if (want && unregisterWifiCallback == null) {
            unregisterWifiCallback = foregroundHooks.registerWifiCallback {
                onWifiTransportChanged()
            }
        } else if (!want && unregisterWifiCallback != null) {
            unregisterWifiCallback?.invoke()
            unregisterWifiCallback = null
        }
    }

    private fun cancelRetryLocked() {
        retryJob?.cancel()
        retryJob = null
        activeRetrySpec = null
    }

    private fun stopShareLocked(
        reason: String?,
        notifyForegroundStop: Boolean,
        clearProfileAssociation: Boolean,
    ) {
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
            activeProfileId = if (clearProfileAssociation) null else _state.value.activeProfileId,
            activeProfileLabel = if (clearProfileAssociation) null else _state.value.activeProfileLabel,
            retryAttempt = if (clearProfileAssociation) 0 else _state.value.retryAttempt,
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
            ContextCompat.startForegroundService(
                appContext,
                Intent(appContext, SshConnectionService::class.java),
            )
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
        val DEFAULT_RETRY_DELAYS_MS: List<Long> = listOf(2_000L, 5_000L, 15_000L, 30_000L)

        internal fun defaultHasAllFilesAccess(): Boolean =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Environment.isExternalStorageManager()
            } else {
                true
            }

        /**
         * Discovers active Wi-Fi interface addresses, default-route gateways, and optional SSID
         * via [ConnectivityManager], excluding VPN overlays, cellular interfaces, loopback,
         * link-local, and wildcard addresses.
         */
        @SuppressLint("MissingPermission")
        fun discoverWifiSnapshot(context: Context): SftpWifiNetworkSnapshot {
            val cm = context.getSystemService(ConnectivityManager::class.java)
                ?: return SftpWifiNetworkSnapshot()
            val ipv4 = mutableListOf<InetAddress>()
            val ipv6 = mutableListOf<InetAddress>()
            val gateways = mutableListOf<InetAddress>()
            var resolvedSsid: String? = null

            for (network in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(network) ?: continue
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                if (resolvedSsid == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val wifiInfo = caps.transportInfo as? WifiInfo
                    val rawSsid = wifiInfo?.ssid?.trim()?.removeSurrounding("\"")
                    if (!rawSsid.isNullOrBlank() && !rawSsid.equals("<unknown ssid>", ignoreCase = true)) {
                        resolvedSsid = rawSsid
                    }
                }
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
                for (route in lp.routes) {
                    val gw = route.gateway ?: continue
                    if (!gw.isAnyLocalAddress && !gw.isLoopbackAddress && gw !in gateways) {
                        gateways += gw
                    }
                }
            }
            return SftpWifiNetworkSnapshot(
                addresses = ipv4 + ipv6,
                gatewayAddresses = gateways,
                ssid = resolvedSsid,
            )
        }

        @SuppressLint("MissingPermission")
        fun discoverWifiAddresses(context: Context): List<InetAddress> =
            discoverWifiSnapshot(context).addresses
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
                    val title = st.activeProfileLabel?.let { "$it (${st.folderLabel})" } ?: st.folderLabel
                    return listOf(
                        SftpShareForegroundSession(
                            profileId = "sftp-share:${st.activeProfileId ?: st.folderLabel}",
                            label = "SFTP share ($mode): $title on ${st.bindAddress}:${st.port}$clientSuffix",
                        ),
                    )
                }

            override val changes get() = manager.get().state.map { }

            override fun disconnectAll() {
                manager.get().stopShare(reason = null, userInitiated = true)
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
