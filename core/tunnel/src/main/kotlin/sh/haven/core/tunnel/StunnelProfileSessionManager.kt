package sh.haven.core.tunnel

import android.util.Log
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import sh.haven.core.data.db.entities.PortForwardRule
import sh.haven.core.data.db.entities.TunnelConfig
import sh.haven.core.data.repository.PortForwardRepository
import sh.haven.core.data.repository.TunnelConfigRepository
import sh.haven.core.redact.LogRedact
import sh.haven.core.ssh.SshSessionManager
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "StunnelProfileSession"

/**
 * First-class session and multi-rule port-forward manager for `TLS (stunnel)`
 * `ConnectionProfile`s (`connectionType == "TLS"`, #937).
 *
 * Bridges a saved `TLS` profile on the **Connections** list to its backing
 * [StunnelTunnel] (via [TunnelManager]) and binds its configured
 * [PortForwardRule]s (`-L` `LOCAL` and `-D` `DYNAMIC`), exposing live
 * [SshSessionManager.PortForwardInfo] state for `PortForwardDialog` and
 * participating in foreground service keepalive + `SessionManagerRegistry`.
 *
 * A `TLS` profile also owns an embedded stunnel [TunnelConfig] that other
 * profiles can pick under `Route through`. A profile routed that way acquires
 * the tunnel under its own id, so [TunnelManager.live] is the one place a
 * carried TLS connection shows up; this manager follows it (#956): while the
 * tunnel is up for another profile, the `TLS` row reports `CONNECTED` and its
 * own port forwards are bound on the live tunnel, and both go away when the
 * tunnel does.
 */
@Singleton
class StunnelProfileSessionManager(
    private val tunnelManager: TunnelManager,
    private val tunnelConfigRepository: TunnelConfigRepository,
    private val portForwardRepository: PortForwardRepository,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    @Inject
    constructor(
        tunnelManager: TunnelManager,
        tunnelConfigRepository: TunnelConfigRepository,
        portForwardRepository: PortForwardRepository,
    ) : this(tunnelManager, tunnelConfigRepository, portForwardRepository, Dispatchers.IO)

    data class SessionState(
        val sessionId: String,
        val profileId: String,
        val label: String,
        val status: Status,
        val upstreamMode: StunnelUpstreamMode = StunnelUpstreamMode.SOCKS5,
        val activeForwards: List<SshSessionManager.PortForwardInfo> = emptyList(),
        val errorMessage: String? = null,
        /** True while another profile's traffic holds the tunnel up (#956); the session holds no lease of its own. */
        val carried: Boolean = false,
    ) {
        enum class Status { CONNECTING, CONNECTED, DISCONNECTED, ERROR }
    }

    private class RunningRule(
        val rule: PortForwardRule,
        val info: SshSessionManager.PortForwardInfo,
        val serverSocket: ServerSocket,
        val acceptJob: Job,
        val activeStreams: CopyOnWriteArraySet<Closeable>,
    ) {
        fun close() {
            acceptJob.cancel()
            runCatching { serverSocket.close() }
            for (stream in activeStreams) {
                runCatching { stream.close() }
            }
            activeStreams.clear()
        }
    }

    private class ActiveProfileRuntime(
        val profileId: String,
        val label: String,
        val tunnelConfigId: String,
        val tunnel: Tunnel,
        /** True while the tunnel is held by another profile, not by this session's own lease. */
        val carried: Boolean = false,
        val rules: ConcurrentHashMap<String, RunningRule> = ConcurrentHashMap(),
    ) {
        fun closeRules() {
            rules.values.forEach { it.close() }
            rules.clear()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val bridgePool = Executors.newCachedThreadPool { r ->
        Thread(r, "haven-tls-pf").apply { isDaemon = true }
    }
    private val mutex = Mutex()
    private val runtimes = ConcurrentHashMap<String, ActiveProfileRuntime>()

    /**
     * `TLS` profiles the user disconnected while another profile still held
     * their tunnel, keyed to the [Tunnel] instance that was live then. The
     * row stays idle for as long as that instance is the live one; the next
     * time the tunnel is brought up it is a new instance and is carried again.
     * Guarded by [mutex].
     */
    private val dismissedCarriers = HashMap<String, Tunnel>()

    private val _sessions = MutableStateFlow<Map<String, SessionState>>(emptyMap())
    val sessions: StateFlow<Map<String, SessionState>> = _sessions.asStateFlow()

    init {
        scope.launch { tunnelManager.live.collect { syncCarriedSessions(it) } }
    }

    val activeSessions: List<SessionState>
        get() = _sessions.value.values.filter {
            it.status == SessionState.Status.CONNECTED ||
                it.status == SessionState.Status.CONNECTING
        }

    fun getSessionForProfile(profileId: String): SessionState? = _sessions.value[profileId]

    /**
     * Follow [TunnelManager.live] for `TLS` profiles whose tunnel another
     * profile brought up. A carried session takes no lease of its own, so
     * the tunnel still goes down with its last real holder and the session
     * goes with it; a revived tunnel (same config, new [Tunnel] instance)
     * rebinds on the new handle.
     */
    private suspend fun syncCarriedSessions(live: Map<String, Tunnel>) {
        // A runtime already on this tunnel instance has nothing to look up (the
        // config read decrypts at rest, so it stays off the common path).
        val tracked = mutex.withLock {
            runtimes.values
                .filter { live[it.tunnelConfigId] === it.tunnel }
                .mapTo(HashSet()) { it.tunnelConfigId }
        }
        val owned = HashMap<String, TunnelConfig>()
        for ((configId, tunnel) in live) {
            if (tunnel !is StunnelTunnel || configId in tracked) continue
            val config = tunnelConfigRepository.getById(configId) ?: continue
            if (config.ownerProfileId != null) owned[configId] = config
        }

        val adopted = mutableListOf<ActiveProfileRuntime>()
        mutex.withLock {
            dismissedCarriers.values.retainAll(live.values)
            runtimes.values
                .filter { it.carried && live[it.tunnelConfigId] !== it.tunnel }
                .forEach { runtime ->
                    runtimes.remove(runtime.profileId)
                    runtime.closeRules()
                    _sessions.update { current ->
                        if (current[runtime.profileId]?.carried == true) current - runtime.profileId else current
                    }
                }

            for ((configId, config) in owned) {
                val owner = config.ownerProfileId ?: continue
                val tunnel = live.getValue(configId)
                // Dismissed for this instance only; a new instance means the tunnel went down since.
                if (dismissedCarriers[owner] === tunnel) continue
                dismissedCarriers.remove(owner)
                if (runtimes.containsKey(owner)) continue
                // A tap on the row owns the profile's status while it connects or is connected.
                val status = _sessions.value[owner]?.status
                if (status == SessionState.Status.CONNECTING || status == SessionState.Status.CONNECTED) continue

                // Claim the slot before the handshake and binds so a concurrent tap
                // tears this runtime down instead of racing it for the forward ports.
                val runtime = ActiveProfileRuntime(
                    profileId = owner,
                    label = config.label,
                    tunnelConfigId = configId,
                    tunnel = tunnel,
                    carried = true,
                )
                runtimes[owner] = runtime
                adopted += runtime
            }
        }

        for (runtime in adopted) {
            val stunnel = runtime.tunnel as? StunnelTunnel
            val upstreamMode = stunnel?.config?.upstreamMode ?: StunnelUpstreamMode.SOCKS5
            val remote = LogRedact.host(stunnel?.config?.host, stunnel?.config?.port ?: 0)
            // The row may only go green once the TLS handshake is known to succeed.
            val verified = runCatching { stunnel?.verifyHandshake() }
            val rules = verified.fold(
                onSuccess = {
                    runCatching { portForwardRepository.observeForProfile(runtime.profileId).first() }
                        .onFailure { Log.w(TAG, "Could not read port forwards for carried TLS profile ${runtime.profileId}: ${it.message}") }
                        .getOrDefault(emptyList())
                },
                onFailure = { emptyList() },
            )
            // The handshake runs outside the lock; binds and the publish take it so a
            // tap that tears this runtime down cannot collide with its forward ports.
            mutex.withLock {
                if (runtimes[runtime.profileId] !== runtime) return@withLock
                verified.exceptionOrNull()?.let { e ->
                    Log.w(TAG, "Not carrying TLS profile ${runtime.profileId} ($remote): ${e.message}")
                    runtimes.remove(runtime.profileId)
                    dismissedCarriers[runtime.profileId] = runtime.tunnel
                    return@withLock
                }

                val bound = mutableListOf<SshSessionManager.PortForwardInfo>()
                for (rule in rules) {
                    if (!rule.enabled) continue
                    try {
                        bindRuleInternal(runtime, rule, upstreamMode)?.let { bound += it }
                    } catch (e: Throwable) {
                        Log.w(TAG, "Skipping port forward ${rule.id} on carried TLS profile ${runtime.profileId}: ${e.message}")
                    }
                }
                Log.i(TAG, "TLS profile ${runtime.profileId} carried by another profile's tunnel ($remote); ${bound.size} port forward(s) active")
                _sessions.update { current ->
                    current + (runtime.profileId to SessionState(
                        sessionId = sessionIdFor(runtime.profileId),
                        profileId = runtime.profileId,
                        label = runtime.label,
                        status = SessionState.Status.CONNECTED,
                        upstreamMode = upstreamMode,
                        activeForwards = bound.toList(),
                        carried = true,
                    ))
                }
            }
        }
    }

    suspend fun connect(
        profileId: String,
        label: String,
        tunnelConfigId: String,
        rules: List<PortForwardRule>,
    ): SessionState = withContext(ioDispatcher) {
        val sessionId = sessionIdFor(profileId)
        teardownInternal(profileId, markDisconnected = false)

        val connecting = SessionState(
            sessionId = sessionId,
            profileId = profileId,
            label = label,
            status = SessionState.Status.CONNECTING,
        )
        _sessions.update { it + (profileId to connecting) }

        val depId = dependentId(profileId)
        try {
            val tunnel = tunnelManager.acquire(tunnelConfigId, depId)
                ?: throw IOException("Missing TLS (stunnel) configuration for \"$label\"")

            val stunnel = tunnel as? StunnelTunnel
            val upstreamMode = stunnel?.config?.upstreamMode ?: StunnelUpstreamMode.SOCKS5

            try {
                stunnel?.verifyHandshake()
            } catch (e: Throwable) {
                tunnelManager.release(depId)
                throw e
            }

            val runtime = ActiveProfileRuntime(
                profileId = profileId,
                label = label,
                tunnelConfigId = tunnelConfigId,
                tunnel = tunnel,
            )
            val boundInfos = mutableListOf<SshSessionManager.PortForwardInfo>()
            try {
                for (rule in rules) {
                    if (!rule.enabled) continue
                    bindRuleInternal(runtime, rule, upstreamMode)?.let { boundInfos += it }
                }
            } catch (e: Throwable) {
                runtime.closeRules()
                tunnelManager.release(depId)
                throw e
            }

            mutex.withLock {
                runtimes[profileId] = runtime
            }
            val connected = SessionState(
                sessionId = sessionId,
                profileId = profileId,
                label = label,
                status = SessionState.Status.CONNECTED,
                upstreamMode = upstreamMode,
                activeForwards = boundInfos.toList(),
            )
            _sessions.update { it + (profileId to connected) }
            connected
        } catch (e: Throwable) {
            val failed = SessionState(
                sessionId = sessionId,
                profileId = profileId,
                label = label,
                status = SessionState.Status.ERROR,
                errorMessage = e.message ?: "TLS connection failed",
            )
            _sessions.update { it + (profileId to failed) }
            throw e
        }
    }

    /**
     * Add or update a [PortForwardRule] on a currently connected `TLS` profile
     * without tearing down the TLS session cache or sibling forwards (#937).
     */
    suspend fun upsertRule(profileId: String, rule: PortForwardRule) = withContext(ioDispatcher) {
        val runtime = mutex.withLock { runtimes[profileId] } ?: return@withContext
        runtime.rules.remove(rule.id)?.close()
        val upstreamMode = (runtime.tunnel as? StunnelTunnel)?.config?.upstreamMode
            ?: StunnelUpstreamMode.SOCKS5
        if (rule.enabled) {
            bindRuleInternal(runtime, rule, upstreamMode)
        }
        publishActiveForwards(runtime)
    }

    /** Stop and remove a single port-forward rule on a live `TLS` session. */
    suspend fun removeRule(profileId: String, ruleId: String) = withContext(ioDispatcher) {
        val runtime = mutex.withLock { runtimes[profileId] } ?: return@withContext
        if (runtime.rules.remove(ruleId)?.also { it.close() } != null) {
            publishActiveForwards(runtime)
        }
    }

    fun removeAllSessionsForProfile(profileId: String) {
        scope.launch {
            teardownInternal(profileId, markDisconnected = true)
        }
        // Immediately reflect DISCONNECTED in UI state while sockets finish closing.
        _sessions.update { current -> current - profileId }
    }

    fun disconnectAll() {
        val ids = (_sessions.value.keys + runtimes.keys).toSet()
        ids.forEach { removeAllSessionsForProfile(it) }
    }

    private suspend fun teardownInternal(profileId: String, markDisconnected: Boolean) {
        val existing = mutex.withLock {
            runtimes.remove(profileId)?.also { runtime ->
                // A disconnect holds for as long as the tunnel instance it ended
                // stays live; the tunnel being brought up again is a new instance.
                if (markDisconnected) dismissedCarriers[profileId] = runtime.tunnel
            }
        }
        if (existing != null) {
            existing.closeRules()
            runCatching { tunnelManager.release(dependentId(profileId)) }
        }
        if (markDisconnected) {
            _sessions.update { it - profileId }
        }
    }

    private fun publishActiveForwards(runtime: ActiveProfileRuntime) {
        val infos = runtime.rules.values.map { it.info }
        _sessions.update { current ->
            val prev = current[runtime.profileId] ?: return@update current
            current + (runtime.profileId to prev.copy(activeForwards = infos))
        }
    }

    private fun bindRuleInternal(
        runtime: ActiveProfileRuntime,
        rule: PortForwardRule,
        upstreamMode: StunnelUpstreamMode,
    ): SshSessionManager.PortForwardInfo? {
        when (rule.type) {
            PortForwardRule.Type.REMOTE -> {
                Log.w(TAG, "Skipping unsupported REMOTE (-R) rule ${rule.id} on TLS profile ${runtime.profileId}")
                return null
            }
            PortForwardRule.Type.DYNAMIC -> {
                if (upstreamMode == StunnelUpstreamMode.RAW_TCP) {
                    Log.w(TAG, "Skipping DYNAMIC (-D) rule ${rule.id} on RAW_TCP stunnel profile ${runtime.profileId}")
                    return null
                }
            }
            PortForwardRule.Type.LOCAL -> Unit
        }

        val bindHost = rule.bindAddress.ifBlank { "127.0.0.1" }
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(InetAddress.getByName(bindHost), rule.bindPort), 64)
        val actualPort = ss.localPort

        val sshType = when (rule.type) {
            PortForwardRule.Type.LOCAL -> SshSessionManager.PortForwardType.LOCAL
            PortForwardRule.Type.DYNAMIC -> SshSessionManager.PortForwardType.DYNAMIC
            PortForwardRule.Type.REMOTE -> SshSessionManager.PortForwardType.REMOTE
        }
        val stunnel = runtime.tunnel as? StunnelTunnel
        val effectiveTargetHost = if (rule.type == PortForwardRule.Type.LOCAL && upstreamMode == StunnelUpstreamMode.RAW_TCP) {
            rule.targetHost.ifBlank { stunnel?.config?.host ?: "localhost" }
        } else {
            rule.targetHost
        }
        val effectiveTargetPort = if (rule.type == PortForwardRule.Type.LOCAL && upstreamMode == StunnelUpstreamMode.RAW_TCP && rule.targetPort <= 0) {
            stunnel?.config?.port ?: 0
        } else {
            rule.targetPort
        }

        val info = SshSessionManager.PortForwardInfo(
            ruleId = rule.id,
            type = sshType,
            bindAddress = bindHost,
            bindPort = if (rule.bindPort > 0) rule.bindPort else actualPort,
            targetHost = effectiveTargetHost,
            targetPort = effectiveTargetPort,
            actualBoundPort = actualPort,
        )
        val activeStreams = CopyOnWriteArraySet<Closeable>()
        val job = scope.launch {
            while (isActive && !ss.isClosed) {
                val client = try {
                    ss.accept()
                } catch (_: IOException) {
                    break
                }
                if (!isActive) {
                    runCatching { client.close() }
                    break
                }
                when (rule.type) {
                    PortForwardRule.Type.DYNAMIC -> {
                        if (stunnel != null) {
                            stunnel.dispatchProxyClient(client)
                        } else {
                            runCatching { client.close() }
                        }
                    }
                    PortForwardRule.Type.LOCAL -> {
                        val clientHandle = Closeable { runCatching { client.close() } }
                        activeStreams.add(clientHandle)
                        bridgePool.execute {
                            try {
                                forwardLocalStream(client, runtime.tunnel, effectiveTargetHost, effectiveTargetPort, activeStreams)
                            } catch (e: Throwable) {
                                if (!ss.isClosed) {
                                    Log.d(
                                        TAG,
                                        "TLS -L forward ${LogRedact.host(effectiveTargetHost, effectiveTargetPort)} ended: ${e.message}",
                                    )
                                }
                            } finally {
                                activeStreams.remove(clientHandle)
                                runCatching { client.close() }
                            }
                        }
                    }
                    PortForwardRule.Type.REMOTE -> runCatching { client.close() }
                }
            }
        }

        val running = RunningRule(
            rule = rule,
            info = info,
            serverSocket = ss,
            acceptJob = job,
            activeStreams = activeStreams,
        )
        runtime.rules[rule.id] = running
        return info
    }

    private fun forwardLocalStream(
        client: Socket,
        tunnel: Tunnel,
        targetHost: String,
        targetPort: Int,
        activeStreams: MutableSet<Closeable>,
    ) {
        client.tcpNoDelay = true
        val remote = tunnel.dial(targetHost, targetPort, DEFAULT_DIAL_TIMEOUT_MS)
        val remoteHandle = Closeable { runCatching { remote.close() } }
        activeStreams.add(remoteHandle)
        try {
            val upDone = Thread({
                try {
                    client.getInputStream().copyTo(remote.outputStream)
                    runCatching { remote.outputStream.flush() }
                } catch (_: IOException) {
                } finally {
                    runCatching { remote.close() }
                }
            }, "haven-tls-pf-up").apply {
                isDaemon = true
                start()
            }
            try {
                remote.inputStream.copyTo(client.getOutputStream())
                runCatching { client.getOutputStream().flush() }
            } catch (_: IOException) {
            } finally {
                runCatching { client.shutdownOutput() }
            }
            upDone.join(2_000)
        } finally {
            activeStreams.remove(remoteHandle)
            runCatching { remote.close() }
        }
    }

    companion object {
        private const val DEFAULT_DIAL_TIMEOUT_MS = 15_000
        fun sessionIdFor(profileId: String): String = "tls-$profileId"
        internal fun dependentId(profileId: String): String = "tls-profile:$profileId"
    }
}
