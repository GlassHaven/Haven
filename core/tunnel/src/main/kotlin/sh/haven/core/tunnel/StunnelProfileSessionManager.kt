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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import sh.haven.core.data.db.entities.PortForwardRule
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
 */
@Singleton
class StunnelProfileSessionManager(
    private val tunnelManager: TunnelManager,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    @Inject
    constructor(tunnelManager: TunnelManager) : this(tunnelManager, Dispatchers.IO)

    data class SessionState(
        val sessionId: String,
        val profileId: String,
        val label: String,
        val status: Status,
        val upstreamMode: StunnelUpstreamMode = StunnelUpstreamMode.SOCKS5,
        val activeForwards: List<SshSessionManager.PortForwardInfo> = emptyList(),
        val errorMessage: String? = null,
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
        val rules: ConcurrentHashMap<String, RunningRule> = ConcurrentHashMap(),
    )

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val bridgePool = Executors.newCachedThreadPool { r ->
        Thread(r, "haven-tls-pf").apply { isDaemon = true }
    }
    private val mutex = Mutex()
    private val runtimes = ConcurrentHashMap<String, ActiveProfileRuntime>()

    private val _sessions = MutableStateFlow<Map<String, SessionState>>(emptyMap())
    val sessions: StateFlow<Map<String, SessionState>> = _sessions.asStateFlow()

    val activeSessions: List<SessionState>
        get() = _sessions.value.values.filter {
            it.status == SessionState.Status.CONNECTED ||
                it.status == SessionState.Status.CONNECTING
        }

    fun getSessionForProfile(profileId: String): SessionState? = _sessions.value[profileId]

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
                runtime.rules.values.forEach { it.close() }
                runtime.rules.clear()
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
        val existing = mutex.withLock { runtimes.remove(profileId) }
        if (existing != null) {
            existing.rules.values.forEach { it.close() }
            existing.rules.clear()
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
