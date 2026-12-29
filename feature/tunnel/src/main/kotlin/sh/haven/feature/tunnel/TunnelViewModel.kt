package sh.haven.feature.tunnel

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import sh.haven.core.data.db.entities.ConnectionLog
import sh.haven.core.data.db.entities.TunnelConfig
import sh.haven.core.data.db.entities.TunnelConfigType
import sh.haven.core.data.db.entities.typeEnum
import sh.haven.core.data.repository.ConnectionLogRepository
import sh.haven.core.data.repository.TunnelConfigRepository
import sh.haven.core.tunnel.AnyConnectConfigBlob
import sh.haven.core.tunnel.AnyConnectSessionController
import sh.haven.core.tunnel.CloudflareAccessTunnel
import sh.haven.core.tunnel.StunnelClientAuthMode
import sh.haven.core.tunnel.StunnelConfigBlob
import sh.haven.core.tunnel.ZeroTierConfigBlob
import sh.haven.core.tunnel.StunnelTrustMode
import sh.haven.core.tunnel.StunnelTunnel
import sh.haven.core.tunnel.StunnelUpstreamMode
import sh.haven.core.tunnel.TailscaleExitNode
import sh.haven.core.tunnel.TunnelForwardProtocol
import sh.haven.core.tunnel.TunnelManager
import sh.haven.core.tunnel.TunnelPortForwardManager
import sh.haven.core.tunnel.TunnelPortForwardRule
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/**
 * Exit-node candidates for the Tailscale dialog's dropdown (#985):
 * [loading] while the ephemeral tailnet join runs, [nodes] once the
 * fetch succeeded, [error] with the labelled failure when it did not.
 */
data class TailscaleExitNodeList(
    val loading: Boolean = false,
    val nodes: List<TailscaleExitNode> = emptyList(),
    val error: String? = null,
)

/**
 * Backs the "Tunnels" management screen. List/add/edit/delete tunnel
 * configs (WireGuard for now; Tailscale wiring follows in a second pass once
 * the tsnet bridge is in place).
 */
@HiltViewModel
class TunnelViewModel @Inject constructor(
    private val repository: TunnelConfigRepository,
    private val connectionLogRepository: ConnectionLogRepository,
    private val httpClient: OkHttpClient,
    private val tunnelManager: TunnelManager,
    private val anyConnectSessions: AnyConnectSessionController,
    private val portForwardManager: TunnelPortForwardManager,
    @ApplicationContext private val appContext: Context? = null,
) : ViewModel() {

    constructor(
        repository: TunnelConfigRepository,
        connectionLogRepository: ConnectionLogRepository,
        httpClient: OkHttpClient,
        tunnelManager: TunnelManager,
        anyConnectSessions: AnyConnectSessionController,
    ) : this(
        repository = repository,
        connectionLogRepository = connectionLogRepository,
        httpClient = httpClient,
        tunnelManager = tunnelManager,
        anyConnectSessions = anyConnectSessions,
        portForwardManager = TunnelPortForwardManager(tunnelManager = tunnelManager),
        appContext = null,
    )

    /** Ids of tunnels that are up right now, for the list's "Connected" badge. */
    val connectedIds: StateFlow<Set<String>> = tunnelManager.live
        .map { it.keys }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /** Ids of tunnels currently establishing a standalone connection (#792). */
    private val _connectingIds = MutableStateFlow<Set<String>>(emptySet())
    val connectingIds: StateFlow<Set<String>> = _connectingIds.asStateFlow()

    /** Active localhost SOCKS5 port per connected tunnel (`configId -> port`, #792). */
    val socksPorts: StateFlow<Map<String, Int>> = portForwardManager.socksPorts

    /** Configured plain TCP/UDP port-forward rules across tunnels (#792). */
    val portForwardRules: StateFlow<List<TunnelPortForwardRule>> = portForwardManager.rules

    /** Actual bound local port per active port-forward rule (`ruleId -> localPort`). */
    val boundForwardPorts: StateFlow<Map<String, Int>> = portForwardManager.boundPorts

    /** Per-rule error message when a port-forward listener or tunnel dial setup fails. */
    val forwardRuleErrors: StateFlow<Map<String, String>> = portForwardManager.ruleErrors

    /** Whether PRoot shells/desktops auto-export `ALL_PROXY` when a tunnel SOCKS5 proxy is up. */
    val autoProxyGuests: StateFlow<Boolean> = portForwardManager.autoProxyGuests

    /** Exit-node candidates fetched for the Tailscale dropdown (#985). */
    private val _tailscaleExitNodes = MutableStateFlow(TailscaleExitNodeList())
    val tailscaleExitNodes: StateFlow<TailscaleExitNodeList> = _tailscaleExitNodes.asStateFlow()

    /**
     * Fetch the tailnet's exit nodes for the dropdown. The native listing
     * joins as a short-lived ephemeral node, so a temporary device
     * ("haven-exitnode-list") briefly appears in the tailnet admin console
     * — triggered by an explicit tap only, never automatically.
     */
    fun fetchTailscaleExitNodes(authKey: String, controlURL: String) {
        if (authKey.isBlank()) {
            _tailscaleExitNodes.value = TailscaleExitNodeList(error = "Auth key is required")
            return
        }
        _tailscaleExitNodes.value = TailscaleExitNodeList(loading = true)
        viewModelScope.launch {
            _tailscaleExitNodes.value = try {
                TailscaleExitNodeList(nodes = tunnelManager.listTailscaleExitNodes(authKey.trim(), controlURL.trim()))
            } catch (e: Exception) {
                TailscaleExitNodeList(error = e.message ?: "Failed to list exit nodes")
            }
        }
    }

    /** Clears a fetched (or failed) list when the dialog inputs change materially. */
    fun resetTailscaleExitNodes() {
        _tailscaleExitNodes.value = TailscaleExitNodeList()
    }

    /**
     * Connect a standalone tunnel directly from the Tunnels screen (#792) so
     * local PRoot Linux and QEMU VMs can use its localhost SOCKS5 proxy or
     * port forwards without needing an SSH/RDP connection profile.
     */
    fun connect(id: String) {
        if (id in _connectingIds.value) return
        _connectingIds.value = _connectingIds.value + id
        viewModelScope.launch {
            try {
                val tunnel = portForwardManager.connectStandalone(id)
                if (tunnel == null) {
                    _error.value = "Tunnel no longer exists"
                } else {
                    val socksPort = portForwardManager.socksPorts.value[id]
                    _message.value = if (socksPort != null && tunnel is StunnelTunnel) {
                        "Tunnel connected (SOCKS5 / HTTP 127.0.0.1:$socksPort · QEMU 10.0.2.2:$socksPort)"
                    } else if (socksPort != null) {
                        "Tunnel connected (SOCKS5 127.0.0.1:$socksPort · QEMU 10.0.2.2:$socksPort)"
                    } else {
                        "Tunnel connected"
                    }
                }
            } catch (e: Throwable) {
                _error.value = "Connect failed: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                _connectingIds.value = _connectingIds.value - id
            }
        }
    }

    fun setAutoProxyGuests(enabled: Boolean) {
        portForwardManager.setAutoProxyGuests(enabled)
    }

    fun addPortForward(
        tunnelConfigId: String,
        protocol: TunnelForwardProtocol,
        localPortText: String,
        remoteHost: String,
        remotePortText: String,
    ) {
        val localPort = localPortText.trim().toIntOrNull()
        if (localPort == null || localPort !in 1..65535) {
            _error.value = "Local port must be between 1 and 65535"
            return
        }
        val trimmedHost = remoteHost.trim()
        if (trimmedHost.isEmpty()) {
            _error.value = "Remote host is required"
            return
        }
        val remotePort = remotePortText.trim().toIntOrNull()
        if (remotePort == null || remotePort !in 1..65535) {
            _error.value = "Remote port must be between 1 and 65535"
            return
        }
        viewModelScope.launch {
            try {
                portForwardManager.addRule(
                    tunnelConfigId = tunnelConfigId,
                    protocol = protocol,
                    localPort = localPort,
                    remoteHost = trimmedHost,
                    remotePort = remotePort,
                )
                val err = portForwardManager.ruleErrors.value.entries
                    .lastOrNull { (ruleId, _) ->
                        portForwardManager.rules.value.any { it.id == ruleId && it.tunnelConfigId == tunnelConfigId && it.localPort == localPort }
                    }?.value
                if (err != null) {
                    _error.value = "Forward failed: $err"
                } else {
                    _message.value = "Forwarding ${protocol.name} 127.0.0.1:$localPort → $trimmedHost:$remotePort"
                }
            } catch (e: Throwable) {
                _error.value = "Forward failed: ${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    fun removePortForward(ruleId: String) {
        viewModelScope.launch {
            try {
                portForwardManager.removeRule(ruleId)
            } catch (e: Throwable) {
                _error.value = "Remove forward failed: ${e.message}"
            }
        }
    }

    /**
     * Disconnect a live tunnel. For AnyConnect, [signOut] also ends the
     * gateway session (next connect signs in, e.g. with a new SMS code);
     * without it the session stays resumable for the gateway's idle timeout.
     */
    fun disconnect(id: String, signOut: Boolean) {
        viewModelScope.launch {
            try {
                portForwardManager.disconnectStandalone(id)
                anyConnectSessions.disconnect(id, signOut)
            } catch (e: Exception) {
                _error.value = "Disconnect failed: ${e.message}"
            }
        }
    }

    /**
     * Result of a [testCloudflareAccess] call, surfaced inline next to
     * the "Test connection" button. Typealiased to the top-level
     * [CloudflareTunnelTestResult] so the same composable
     * ([CloudflareInlineFields]) renders results produced either here
     * or in another ViewModel (the SSH profile editor, GH #154).
     */
    @Deprecated(
        "Use CloudflareTunnelTestResult directly",
        ReplaceWith("CloudflareTunnelTestResult", "sh.haven.feature.tunnel.CloudflareTunnelTestResult"),
    )
    sealed class CloudflareAccessTestResult {
        data object Idle : CloudflareAccessTestResult()
        data object Running : CloudflareAccessTestResult()
        data class Success(val message: String) : CloudflareAccessTestResult()
        data class Failure(val message: String) : CloudflareAccessTestResult()
    }

    private val _cfTestResult = MutableStateFlow<CloudflareTunnelTestResult>(
        CloudflareTunnelTestResult.Idle,
    )
    val cfTestResult: StateFlow<CloudflareTunnelTestResult> = _cfTestResult.asStateFlow()

    fun resetCfTestResult() {
        _cfTestResult.value = CloudflareTunnelTestResult.Idle
    }

    sealed class StunnelProbeUiState {
        data object Idle : StunnelProbeUiState()
        data object Running : StunnelProbeUiState()
        data class Success(val message: String, val leafSha256: String) : StunnelProbeUiState()
        data class Failure(val message: String) : StunnelProbeUiState()
    }

    private val _stunnelProbeState = MutableStateFlow<StunnelProbeUiState>(StunnelProbeUiState.Idle)
    val stunnelProbeState: StateFlow<StunnelProbeUiState> = _stunnelProbeState.asStateFlow()

    fun resetStunnelProbe() {
        _stunnelProbeState.value = StunnelProbeUiState.Idle
    }

    /**
     * Probe the remote `stunnel` TLS listener (#937):
     * - When [verifyTrust] is true ("Test TLS"), validates the configured CA / pin,
     *   hostname, SNI, and TLS 1.2/1.3 session resumption.
     * - When [verifyTrust] is false ("Fetch & pin cert"), inspects the server's leaf
     *   certificate SHA-256 fingerprint and hands it back to [onPinFetched].
     */
    fun probeStunnel(
        form: StunnelForm,
        verifyTrust: Boolean,
        onPinFetched: ((String) -> Unit)? = null,
    ) {
        val parsedEndpoint = StunnelConfigBlob.parseEndpoint(form.server)
        if (parsedEndpoint == null) {
            _stunnelProbeState.value = StunnelProbeUiState.Failure(
                "Enter a valid stunnel server host or host:port (plain http:// is not supported)",
            )
            return
        }
        val blob = if (verifyTrust) {
            validateStunnel(label = "probe", form = form, reportToProbeState = true) ?: return
        } else {
            val clientMode = when (form.clientAuthMode) {
                StunnelClientAuthMode.KEYCHAIN ->
                    if (form.clientKeyChainAlias.isNotBlank()) StunnelClientAuthMode.KEYCHAIN else StunnelClientAuthMode.NONE
                StunnelClientAuthMode.PKCS12 ->
                    if (form.clientP12Base64.isNotBlank()) StunnelClientAuthMode.PKCS12 else StunnelClientAuthMode.NONE
                StunnelClientAuthMode.NONE -> StunnelClientAuthMode.NONE
            }
            StunnelConfigBlob(
                host = parsedEndpoint.first,
                port = parsedEndpoint.second,
                sni = form.sni.trim(),
                verifyHost = form.verifyHost.trim().removeSurrounding("[", "]"),
                clientAuthMode = clientMode,
                clientKeyChainAlias = if (clientMode == StunnelClientAuthMode.KEYCHAIN) form.clientKeyChainAlias.trim() else "",
                clientP12Base64 = if (clientMode == StunnelClientAuthMode.PKCS12) form.clientP12Base64.trim() else "",
                clientP12Password = if (clientMode == StunnelClientAuthMode.PKCS12) form.clientP12Password else "",
            )
        }
        _stunnelProbeState.value = StunnelProbeUiState.Running
        viewModelScope.launch {
            val syntheticId = "stunnel-test:${blob.host}:${blob.port}"
            val started = System.currentTimeMillis()
            try {
                val result = withContext(Dispatchers.IO) {
                    StunnelTunnel.probeServer(
                        config = blob,
                        verifyTrust = verifyTrust,
                        checkResumption = verifyTrust,
                        timeoutMs = 8_000,
                        keyChainResolver = appContext?.let { StunnelTunnel.androidKeyChainResolver(it) },
                    )
                }
                if (!verifyTrust) {
                    onPinFetched?.invoke(result.leafSha256)
                }
                val resumeTag = if (verifyTrust) {
                    if (result.sessionResumed) " · session resumption OK" else " · new session (no ticket reuse)"
                } else {
                    " · SHA-256 pinned"
                }
                val clientCertTag = when {
                    result.clientCertSent -> " · mTLS client cert accepted"
                    result.clientCertRequested -> " · server requested client cert (none configured)"
                    blob.clientAuthMode != StunnelClientAuthMode.NONE -> " · client cert configured (server did not request)"
                    else -> ""
                }
                val sniTag = result.sniSent.takeIf { it.isNotEmpty() }?.let { " · SNI $it" }.orEmpty()
                val summary = "${result.protocol} (${result.cipherSuite})$sniTag$resumeTag$clientCertTag\n${result.leafSubject}\nSHA-256: ${result.leafSha256}"
                _stunnelProbeState.value = StunnelProbeUiState.Success(summary, result.leafSha256)
                connectionLogRepository.logEvent(
                    profileId = syntheticId,
                    status = ConnectionLog.Status.CONNECTED,
                    durationMs = System.currentTimeMillis() - started,
                    details = "stunnel TLS probe: ${result.protocol} ${result.cipherSuite}$resumeTag$clientCertTag",
                )
            } catch (e: Throwable) {
                val msg = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                _stunnelProbeState.value = StunnelProbeUiState.Failure(msg)
                connectionLogRepository.logEvent(
                    profileId = syntheticId,
                    status = ConnectionLog.Status.FAILED,
                    durationMs = System.currentTimeMillis() - started,
                    details = "stunnel TLS probe failed: $msg",
                )
            }
        }
    }

    /**
     * Build a transient [CloudflareAccessTunnel] from the form's current
     * state and try a single dial+close against the Cloudflare Tunnel
     * endpoint.
     *
     * Success means the WebSocket upgrade completed. Failure carries the
     * diagnostic detail produced by `CloudflareAccessTunnel.mapFailure` —
     * typically status code + `cf-ray` + a body excerpt for Cloudflare
     * error pages. The 302→`/cdn-cgi/access/login` case is mapped to a
     * "this route needs Access auth, sign in" hint.
     *
     * JWT is optional — unprotected Tunnel routes need only a hostname.
     *
     * Writes a row to the Connection Log either way so the user has a
     * persistent record after the inline UI clears. The synthetic
     * profileId `cf-tunnel-test:<hostname>` keeps the row out of the
     * per-profile log lookups but visible in the global summary view.
     */
    fun testCloudflareAccess(hostname: String, jwt: String, jumpDestination: String = "") {
        val trimmedHost = hostname.trim()
            .removePrefix("https://")
            .removePrefix("http://")
            .substringBefore('/')
        if (trimmedHost.isEmpty()) {
            _cfTestResult.value = CloudflareTunnelTestResult.Failure(
                "Hostname required to test the Cloudflare Tunnel connection",
            )
            return
        }
        _cfTestResult.value = CloudflareTunnelTestResult.Running
        viewModelScope.launch {
            val syntheticId = "cf-tunnel-test:$trimmedHost"
            val started = System.currentTimeMillis()
            try {
                withContext(Dispatchers.IO) {
                    val tunnel = CloudflareAccessTunnel.forTest(
                        hostname = trimmedHost,
                        jwt = jwt.trim(),
                        jumpDestination = jumpDestination.trim(),
                        httpClient = httpClient.newBuilder()
                            .callTimeout(8, TimeUnit.SECONDS)
                            .build(),
                    )
                    try {
                        tunnel.dial(trimmedHost, 22, 8_000).close()
                    } finally {
                        tunnel.close()
                    }
                }
                val msg = if (jwt.isBlank()) {
                    "Cloudflare Tunnel reachable; WebSocket upgrade succeeded (no Access auth)."
                } else {
                    "Cloudflare Tunnel reachable; WebSocket upgrade succeeded with Access JWT."
                }
                _cfTestResult.value = CloudflareTunnelTestResult.Success(msg)
                connectionLogRepository.logEvent(
                    profileId = syntheticId,
                    status = ConnectionLog.Status.CONNECTED,
                    durationMs = System.currentTimeMillis() - started,
                    details = "Cloudflare Tunnel test: $msg",
                )
            } catch (e: Throwable) {
                val msg = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                _cfTestResult.value = CloudflareTunnelTestResult.Failure(msg)
                connectionLogRepository.logEvent(
                    profileId = syntheticId,
                    status = ConnectionLog.Status.FAILED,
                    durationMs = System.currentTimeMillis() - started,
                    details = "Cloudflare Tunnel test failed: $msg",
                )
            }
        }
    }

    /**
     * Standalone tunnels only — Cloudflare Tunnels embedded on an SSH
     * profile (GH #154) are hidden from this list; the user manages those
     * through the SSH profile editor.
     */
    val tunnels: StateFlow<List<TunnelConfig>> = repository.observeStandalone()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()
    fun dismissError() {
        _error.value = null
    }

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()
    fun dismissMessage() {
        _message.value = null
    }

    fun addZeroTierConfig(label: String, networkId: String, planetBytes: ByteArray) {
        val blob = validateZeroTier(label, networkId, planetBytes) ?: return
        save(label, TunnelConfigType.ZEROTIER, blob.encode())
    }

    fun updateZeroTierConfig(id: String, label: String, networkId: String, planetBytes: ByteArray) {
        val blob = validateZeroTier(label, networkId, planetBytes) ?: return
        update(id, label, blob.encode())
    }

    private fun validateZeroTier(label: String, networkId: String, planetBytes: ByteArray): ZeroTierConfigBlob? {
        if (label.isBlank()) {
            _error.value = "Label is required"
            return null
        }
        return ZeroTierConfigBlob.create(networkId, planetBytes).also {
            if (it == null) _error.value = "Invalid ZeroTier network ID or Planet file"
        }
    }

    /**
     * Create a WireGuard tunnel config. Minimal validation — the Go-side
     * parser rejects malformed configs at connect time with a clear
     * message. Doing deep validation here would duplicate parser logic
     * and risk drifting out of sync.
     */
    fun addWireguardConfig(label: String, configText: String, underlayNetwork: String? = null) {
        if (label.isBlank()) {
            _error.value = "Label is required"
            return
        }
        val stripped = sh.haven.core.tunnel.WireguardUnderlayConfig.stripDirective(configText)
        if (stripped.isBlank()) {
            _error.value = "Config text is required"
            return
        }
        val encoded = if (underlayNetwork != null) {
            val pref = sh.haven.core.tunnel.UnderlayNetworkPreference.parseStrict(underlayNetwork)
            if (pref == null) {
                _error.value = "Underlay network must be DEFAULT, WIFI, CELLULAR, or ETHERNET"
                return
            }
            sh.haven.core.tunnel.WireguardUnderlayConfig.withPreference(stripped, pref)
        } else {
            configText
        }
        save(label, TunnelConfigType.WIREGUARD, encoded.toByteArray(Charsets.UTF_8))
    }

    /**
     * Create a Cloudflare Tunnel config (#154). JWT is **optional** —
     * unprotected Cloudflare Tunnel published-hostname routes need no
     * auth; only Access-protected ones do. When present, [jwt] is the
     * `CF_Authorization` JWT obtained either from the in-app WebView
     * login flow or pasted from a desktop `cloudflared access token`
     * run, and [expiresAtSeconds] is its `exp` claim (0 if unparseable).
     *
     * [jumpDestination] forwards as `Cf-Access-Jump-Destination` on the
     * WS upgrade — only meaningful for bastion-mode multi-target
     * tunnels. Blank for one-target routes.
     *
     * The config is **per-hostname**: dial() on the resulting tunnel
     * only accepts the configured hostname. This mirrors how
     * `cloudflared access ssh --hostname X` itself works — the server
     * side connector decides the upstream SSH target.
     */
    fun addCloudflareAccessConfig(
        label: String,
        hostname: String,
        teamDomain: String,
        jwt: String,
        expiresAtSeconds: Long,
        jumpDestination: String = "",
    ) {
        if (label.isBlank()) {
            _error.value = "Label is required"
            return
        }
        if (hostname.isBlank()) {
            _error.value = "Hostname is required"
            return
        }
        val blob = sh.haven.core.tunnel.CloudflareAccessConfigBlob(
            hostname = hostname.trim()
                .removePrefix("https://")
                .removePrefix("http://")
                .substringBefore('/'),
            teamDomain = teamDomain.trim().removePrefix("https://").removePrefix("http://"),
            jwt = jwt.trim(),
            jwtExpiresAt = expiresAtSeconds,
            jumpDestination = jumpDestination.trim(),
        )
        save(label, TunnelConfigType.CLOUDFLARE_ACCESS, blob.encode())
    }

    /**
     * Create a Tailscale tunnel config. The authkey joins the tailnet on
     * first use; tsnet persists node state under a per-config dir so
     * subsequent starts don't re-consume it.
     *
     * [controlURL] points at a self-hosted Headscale (or other compatible)
     * coordination server, e.g. "https://headscale.example.com". Leave
     * blank for the default Tailscale control plane (#124, mcbalaam).
     *
     * [exitNodeID] selects a tailnet exit node for the tunnel's non-tailnet
     * traffic (#985); blank means direct. Opaque string — no validation
     * beyond trimming; the Go side fails a start when the id is not a
     * known exit-capable node.
     */
    fun addTailscaleConfig(label: String, authKey: String, controlURL: String = "", exitNodeID: String = "") {
        if (label.isBlank()) {
            _error.value = "Label is required"
            return
        }
        if (authKey.isBlank()) {
            _error.value = "Auth key is required"
            return
        }
        val trimmedUrl = controlURL.trim()
        if (trimmedUrl.isNotEmpty() &&
            !trimmedUrl.startsWith("https://") &&
            !trimmedUrl.startsWith("http://")
        ) {
            _error.value = "Control plane URL must start with https:// (or http:// for local testing)"
            return
        }
        // Strip any leading/trailing whitespace paste artifacts — authkeys
        // are a single token with no internal spaces. Control URL likewise.
        val blob = sh.haven.core.tunnel.TailscaleConfigBlob(
            authKey = authKey.trim(),
            controlURL = trimmedUrl,
            exitNodeID = exitNodeID.trim(),
        )
        save(label, TunnelConfigType.TAILSCALE, blob.encode())
    }

    /**
     * Create a NetBird tunnel config. The setup key joins the network on
     * first use; the client embed persists peer state under a per-config
     * dir so subsequent starts don't re-consume it.
     *
     * [managementURL] points at a self-hosted NetBird management server,
     * e.g. "https://netbird.example.com". Leave blank for NetBird's
     * hosted default (#492). [rosenpass] enables NetBird's post-quantum
     * Rosenpass key exchange for peers that require it (#662).
     */
    fun addNetbirdConfig(
        label: String,
        setupKey: String,
        managementURL: String = "",
        rosenpass: Boolean = false,
        underlayTunnelId: String = "",
    ) {
        if (label.isBlank()) {
            _error.value = "Label is required"
            return
        }
        if (setupKey.isBlank()) {
            _error.value = "Setup key is required"
            return
        }
        val trimmedUrl = managementURL.trim()
        if (trimmedUrl.isNotEmpty() &&
            !trimmedUrl.startsWith("https://") &&
            !trimmedUrl.startsWith("http://")
        ) {
            _error.value = "Management URL must start with https:// (or http:// for local testing)"
            return
        }
        // Strip any leading/trailing whitespace paste artifacts — setup keys
        // are a single token with no internal spaces. Management URL likewise.
        val blob = sh.haven.core.tunnel.NetbirdConfigBlob(
            setupKey = setupKey.trim(),
            managementURL = trimmedUrl,
            rosenpass = rosenpass,
            underlayTunnelId = underlayTunnelId.trim(),
        )
        save(label, TunnelConfigType.NETBIRD, blob.encode())
    }

    /**
     * Create an OpenVPN tunnel config from a pasted `.ovpn` profile.
     * [username]/[password] are only needed when the profile's server uses
     * `auth-user-pass` without an inline credentials file — most profiles
     * carry a client certificate and need neither.
     */
    fun addOpenVpnConfig(label: String, ovpnConfigText: String, username: String = "", password: String = "") {
        if (label.isBlank()) {
            _error.value = "Label is required"
            return
        }
        if (ovpnConfigText.isBlank()) {
            _error.value = "OpenVPN profile text is required"
            return
        }
        val blob = sh.haven.core.tunnel.OpenVpnConfigBlob(
            ovpnConfigText = ovpnConfigText,
            username = username.trim(),
            password = password,
        )
        save(label, TunnelConfigType.OPENVPN, blob.encode())
    }

    /** Overwrite an existing OpenVPN tunnel's profile and credentials. */
    fun updateOpenVpnConfig(
        id: String,
        label: String,
        ovpnConfigText: String,
        username: String = "",
        password: String = "",
    ) {
        if (label.isBlank()) {
            _error.value = "Label is required"
            return
        }
        if (ovpnConfigText.isBlank()) {
            _error.value = "OpenVPN profile text is required"
            return
        }
        val blob = sh.haven.core.tunnel.OpenVpnConfigBlob(
            ovpnConfigText = ovpnConfigText,
            username = username.trim(),
            password = password,
        )
        update(id, label, blob.encode())
    }

    /**
     * Create a Cisco AnyConnect / ocserv tunnel config. Only shape is
     * validated here (the server is reachable over https, a username is
     * present); the native side reports auth problems — wrong password,
     * unknown group, missing second factor, untrusted certificate — with
     * actionable messages at connect time.
     */
    fun addAnyConnectConfig(label: String, form: AnyConnectForm) {
        val blob = validateAnyConnect(label, form) ?: return
        save(label, TunnelConfigType.ANYCONNECT, blob.encode())
    }

    /**
     * Overwrite an existing AnyConnect tunnel in place (same contract as #666
     * edits). A live or resumable session made with the old settings is
     * ended first, so the next connect uses the new ones: signed out on the
     * gateway when the account changed (server / user / group), merely
     * disconnected — still resumable — when only e.g. the password, pin, or
     * underlay carrier did. Label and "Stay connected" edits leave a live
     * tunnel alone.
     */
    fun updateAnyConnectConfig(id: String, label: String, form: AnyConnectForm) {
        val blob = validateAnyConnect(label, form, editingId = id) ?: return
        viewModelScope.launch {
            val old = repository.getById(id)
                ?.takeIf { it.typeEnum == TunnelConfigType.ANYCONNECT }
                ?.let { AnyConnectConfigBlob.parse(it.configText) }
            if (old != null && (
                    old.toNativeConfig() != blob.toNativeConfig() ||
                        old.underlayTunnelId != blob.underlayTunnelId ||
                        old.underlayNetwork != blob.underlayNetwork
                )
            ) {
                val accountChanged = old.server != blob.server ||
                    !old.username.equals(blob.username, ignoreCase = true) ||
                    !old.authGroup.equals(blob.authGroup, ignoreCase = true)
                runCatching { anyConnectSessions.disconnect(id, signOut = accountChanged) }
            }
            update(id, label, blob.encode())
        }
    }

    private fun validateAnyConnect(
        label: String,
        form: AnyConnectForm,
        editingId: String? = null,
    ): sh.haven.core.tunnel.AnyConnectConfigBlob? {
        if (label.isBlank()) {
            _error.value = "Label is required"
            return null
        }
        if (form.server.isBlank()) {
            _error.value = "Server is required"
            return null
        }
        val server = sh.haven.core.tunnel.AnyConnectConfigBlob.normalizeServer(form.server)
        if (server == null) {
            _error.value = "Server must use https:// (AnyConnect gateways never use plain http)"
            return null
        }
        if (form.username.isBlank()) {
            _error.value = "Username is required"
            return null
        }
        val cert = form.serverCert.trim()
        if (cert.isNotEmpty() && !CERT_PIN.matches(cert)) {
            _error.value = "Server certificate must look like pin-sha256:<base64>, sha256:<hex> or sha1:<hex>"
            return null
        }
        val trimmedUnderlay = form.underlayTunnelId.trim()
        if (editingId != null && trimmedUnderlay.isNotEmpty() && trimmedUnderlay == editingId) {
            _error.value = "A tunnel cannot route its underlay through itself"
            return null
        }
        val underlayPref = sh.haven.core.tunnel.UnderlayNetworkPreference.parseStrict(form.underlayNetwork)
        if (underlayPref == null) {
            _error.value = "Underlay network must be DEFAULT, WIFI, CELLULAR, or ETHERNET"
            return null
        }
        return sh.haven.core.tunnel.AnyConnectConfigBlob(
            server = server,
            username = form.username.trim(),
            // Passwords are taken verbatim — whitespace can be significant.
            password = form.password,
            authGroup = form.authGroup.trim(),
            otpSecret = form.otpSecret.trim(),
            secondaryPassword = form.secondaryPassword,
            serverCert = cert,
            stayConnected = form.stayConnected,
            underlayTunnelId = trimmedUnderlay,
            underlayNetwork = underlayPref.storageValue,
        )
    }

    private fun save(label: String, type: TunnelConfigType, bytes: ByteArray) {
        viewModelScope.launch {
            try {
                repository.save(
                    TunnelConfig(
                        label = label.trim(),
                        type = type.name,
                        configText = bytes,
                    ),
                )
                _message.value = "Tunnel \"${label.trim()}\" saved"
            } catch (e: Exception) {
                _error.value = "Save failed: ${e.message}"
            }
        }
    }

    /**
     * Decrypted row for the edit dialog's prefill. Null when the row is
     * gone (deleted concurrently between the list render and the tap).
     */
    suspend fun getDecryptedTunnel(id: String): TunnelConfig? = repository.getById(id)

    /**
     * Overwrite an existing WireGuard tunnel in place (#666), keeping the
     * row's id, type, createdAt and owner so the encrypted-at-rest row stays
     * addressable and the list keeps its created ordering.
     */
    fun updateWireguardConfig(
        id: String,
        label: String,
        configText: String,
        underlayNetwork: String? = null,
    ) {
        if (label.isBlank()) {
            _error.value = "Label is required"
            return
        }
        val stripped = sh.haven.core.tunnel.WireguardUnderlayConfig.stripDirective(configText)
        if (stripped.isBlank()) {
            _error.value = "Config text is required"
            return
        }
        val encoded = if (underlayNetwork != null) {
            val pref = sh.haven.core.tunnel.UnderlayNetworkPreference.parseStrict(underlayNetwork)
            if (pref == null) {
                _error.value = "Underlay network must be DEFAULT, WIFI, CELLULAR, or ETHERNET"
                return
            }
            sh.haven.core.tunnel.WireguardUnderlayConfig.withPreference(stripped, pref)
        } else {
            configText
        }
        update(id, label, encoded.toByteArray(Charsets.UTF_8))
    }

    /** Edit an existing Tailscale tunnel's label / authkey / control plane / exit node (#666, #985). */
    fun updateTailscaleConfig(id: String, label: String, authKey: String, controlURL: String = "", exitNodeID: String = "") {
        if (label.isBlank()) {
            _error.value = "Label is required"
            return
        }
        if (authKey.isBlank()) {
            _error.value = "Auth key is required"
            return
        }
        val trimmedUrl = controlURL.trim()
        if (trimmedUrl.isNotEmpty() &&
            !trimmedUrl.startsWith("https://") &&
            !trimmedUrl.startsWith("http://")
        ) {
            _error.value = "Control plane URL must start with https:// (or http:// for local testing)"
            return
        }
        val blob = sh.haven.core.tunnel.TailscaleConfigBlob(
            authKey = authKey.trim(),
            controlURL = trimmedUrl,
            exitNodeID = exitNodeID.trim(),
        )
        update(id, label, blob.encode())
    }

    /** Overwrite an existing NetBird tunnel's label / setup key / management URL / rosenpass / underlay carrier (#666, #662, #876). */
    fun updateNetbirdConfig(
        id: String,
        label: String,
        setupKey: String,
        managementURL: String = "",
        rosenpass: Boolean = false,
        underlayTunnelId: String = "",
    ) {
        if (label.isBlank()) {
            _error.value = "Label is required"
            return
        }
        if (setupKey.isBlank()) {
            _error.value = "Setup key is required"
            return
        }
        val trimmedUrl = managementURL.trim()
        if (trimmedUrl.isNotEmpty() &&
            !trimmedUrl.startsWith("https://") &&
            !trimmedUrl.startsWith("http://")
        ) {
            _error.value = "Management URL must start with https:// (or http:// for local testing)"
            return
        }
        val trimmedUnderlay = underlayTunnelId.trim()
        if (trimmedUnderlay.isNotEmpty() && trimmedUnderlay == id) {
            _error.value = "A tunnel cannot route its underlay through itself"
            return
        }
        val blob = sh.haven.core.tunnel.NetbirdConfigBlob(
            setupKey = setupKey.trim(),
            managementURL = trimmedUrl,
            rosenpass = rosenpass,
            underlayTunnelId = trimmedUnderlay,
        )
        update(id, label, blob.encode())
    }

    /**
     * Create a Yggdrasil mesh tunnel config. [peers] is whitespace-separated
     * outbound peer URIs (e.g. "tls://host:port"); at least one reachable peer
     * is required or the node is isolated. [privateKey] (hex) is optional —
     * empty generates a fresh identity, but persist a key to keep the mesh
     * IPv6 address stable. [listen] accepts inbound peerings; [groupPassword]
     * forms a private sub-network.
     */
    fun addYggdrasilConfig(
        label: String,
        peers: String,
        privateKey: String = "",
        listen: String = "",
        ifMTU: Int = 0,
        groupPassword: String = "",
        underlayTunnelId: String = "",
    ) {
        if (label.isBlank()) {
            _error.value = "Label is required"
            return
        }
        val peerList = peers.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (peerList.isEmpty()) {
            _error.value = "At least one peer URI is required (e.g. tls://host:port)"
            return
        }
        val blob = sh.haven.core.tunnel.YggdrasilConfigBlob(
            privateKey = privateKey.trim(),
            peers = peerList,
            listen = listen.split(Regex("\\s+")).filter { it.isNotBlank() },
            ifMTU = ifMTU,
            groupPassword = groupPassword.trim(),
            underlayTunnelId = underlayTunnelId.trim(),
        )
        save(label, TunnelConfigType.YGGDRASIL, blob.encode())
    }

    /** Overwrite an existing Yggdrasil tunnel's label / peers / key / listen / MTU / group password / underlay carrier (#876). */
    fun updateYggdrasilConfig(
        id: String,
        label: String,
        peers: String,
        privateKey: String = "",
        listen: String = "",
        ifMTU: Int = 0,
        groupPassword: String = "",
        underlayTunnelId: String = "",
    ) {
        if (label.isBlank()) {
            _error.value = "Label is required"
            return
        }
        val peerList = peers.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (peerList.isEmpty()) {
            _error.value = "At least one peer URI is required (e.g. tls://host:port)"
            return
        }
        val trimmedUnderlay = underlayTunnelId.trim()
        if (trimmedUnderlay.isNotEmpty() && trimmedUnderlay == id) {
            _error.value = "A tunnel cannot route its underlay through itself"
            return
        }
        val blob = sh.haven.core.tunnel.YggdrasilConfigBlob(
            privateKey = privateKey.trim(),
            peers = peerList,
            listen = listen.split(Regex("\\s+")).filter { it.isNotBlank() },
            ifMTU = ifMTU,
            groupPassword = groupPassword.trim(),
            underlayTunnelId = trimmedUnderlay,
        )
        update(id, label, blob.encode())
    }

    /** Create a client-mode `stunnel` TLS tunnel config (#937). */
    fun addStunnelConfig(label: String, form: StunnelForm) {
        val blob = validateStunnel(label, form) ?: return
        save(label, TunnelConfigType.STUNNEL, blob.encode())
    }

    /** Overwrite an existing `stunnel` TLS tunnel config in place (#937). */
    fun updateStunnelConfig(id: String, label: String, form: StunnelForm) {
        val blob = validateStunnel(label, form, editingId = id) ?: return
        viewModelScope.launch {
            val old = repository.getById(id)
                ?.takeIf { it.typeEnum == TunnelConfigType.STUNNEL }
                ?.let { StunnelConfigBlob.parse(it.configText) }
            val wasStandalone = id in connectedIds.value
            if (old != null && old != blob && wasStandalone) {
                runCatching { portForwardManager.disconnectStandalone(id) }
            }
            update(id, label, blob.encode())
        }
    }

    private fun validateStunnel(
        label: String,
        form: StunnelForm,
        editingId: String? = null,
        reportToProbeState: Boolean = false,
    ): StunnelConfigBlob? {
        fun fail(msg: String): StunnelConfigBlob? {
            if (reportToProbeState) {
                _stunnelProbeState.value = StunnelProbeUiState.Failure(msg)
            } else {
                _error.value = msg
            }
            return null
        }

        if (label.isBlank()) return fail("Label is required")
        val endpoint = StunnelConfigBlob.parseEndpoint(form.server)
            ?: return fail("Enter a valid stunnel server host or host:port (plain http:// is not supported)")
        val localPortText = form.localPort.trim()
        val localPort = if (localPortText.isEmpty()) {
            0
        } else {
            val p = localPortText.toIntOrNull()
            if (p == null || p !in 0..65535) {
                return fail("Local listen port must be between 0 and 65535")
            }
            p
        }
        val caPem = form.caPem.trim()
        if (form.trustMode == StunnelTrustMode.CUSTOM_CA && caPem.isEmpty()) {
            return fail("Custom CA mode requires at least one PEM certificate")
        }
        if (form.trustMode == StunnelTrustMode.CUSTOM_CA) {
            val parsedCerts = runCatching { StunnelTunnel.parsePemCertificates(caPem) }.getOrNull()
            if (parsedCerts.isNullOrEmpty()) {
                return fail("Could not parse any X.509 PEM certificate from the Custom CA field")
            }
        }
        val rawPin = form.pinnedSha256.trim()
        val normalizedPin = if (rawPin.isEmpty()) {
            ""
        } else {
            StunnelConfigBlob.normalizePin(rawPin)
                ?: return fail("Certificate pin must be a 64-character SHA-256 hex fingerprint or pin-sha256:<base64>")
        }
        if (form.trustMode == StunnelTrustMode.PINNED_CERT && normalizedPin.isEmpty()) {
            return fail("SHA-256 certificate pin mode requires a certificate fingerprint")
        }
        val trimmedUnderlay = form.underlayTunnelId.trim()
        if (editingId != null && trimmedUnderlay.isNotEmpty() && trimmedUnderlay == editingId) {
            return fail("A tunnel cannot route its underlay through itself")
        }
        val underlayPref = sh.haven.core.tunnel.UnderlayNetworkPreference.parseStrict(form.underlayNetwork)
            ?: return fail("Underlay network must be DEFAULT, WIFI, CELLULAR, or ETHERNET")

        val trimmedAlias = form.clientKeyChainAlias.trim()
        val trimmedP12 = form.clientP12Base64.trim()
        when (form.clientAuthMode) {
            StunnelClientAuthMode.KEYCHAIN -> {
                if (trimmedAlias.isEmpty()) {
                    return fail("Choose a client certificate from Android KeyChain")
                }
            }
            StunnelClientAuthMode.PKCS12 -> {
                if (trimmedP12.isEmpty()) {
                    return fail("Import a .p12 or .pfx client certificate file")
                }
                val p12Err = runCatching {
                    StunnelTunnel.validatePkcs12(trimmedP12, form.clientP12Password)
                }.exceptionOrNull()
                if (p12Err != null) {
                    return fail(p12Err.message ?: "Could not open PKCS#12 client certificate")
                }
            }
            StunnelClientAuthMode.NONE -> Unit
        }

        return StunnelConfigBlob(
            host = endpoint.first,
            port = endpoint.second,
            sni = form.sni.trim(),
            verifyHost = form.verifyHost.trim().removeSurrounding("[", "]"),
            upstreamMode = form.upstreamMode,
            localPort = localPort,
            trustMode = form.trustMode,
            caPem = if (form.trustMode == StunnelTrustMode.CUSTOM_CA) caPem else "",
            pinnedSha256 = normalizedPin,
            verifyHostname = form.verifyHostname,
            proxyUsername = form.proxyUsername.trim(),
            proxyPassword = form.proxyPassword,
            underlayTunnelId = trimmedUnderlay,
            underlayNetwork = underlayPref.storageValue,
            clientAuthMode = form.clientAuthMode,
            clientKeyChainAlias = if (form.clientAuthMode == StunnelClientAuthMode.KEYCHAIN) trimmedAlias else "",
            clientP12Base64 = if (form.clientAuthMode == StunnelClientAuthMode.PKCS12) trimmedP12 else "",
            clientP12Password = if (form.clientAuthMode == StunnelClientAuthMode.PKCS12) form.clientP12Password else "",
        )
    }

    /**
     * Shared overwrite path. Id/key fields all come from the CURRENT row (a
     * re-fetched [TunnelConfig]), not from the caller — the dialog locks the
     * type in edit mode, so the payload never changes meaning under an
     * existing key.
     */
    private fun update(id: String, label: String, bytes: ByteArray) {
        viewModelScope.launch {
            try {
                val existing = repository.getById(id)
                if (existing == null) {
                    _error.value = "Tunnel no longer exists"
                    return@launch
                }
                repository.save(
                    TunnelConfig(
                        id = existing.id,
                        label = label.trim(),
                        type = existing.type,
                        configText = bytes,
                        createdAt = existing.createdAt,
                        ownerProfileId = existing.ownerProfileId,
                    ),
                )
                _message.value = "Tunnel \"${label.trim()}\" saved"
            } catch (e: Exception) {
                _error.value = "Save failed: ${e.message}"
            }
        }
    }

    private companion object {
        /** Shape check only; ocbridge validates the hash length precisely. */
        val CERT_PIN = Regex(
            """^(pin-sha256:[A-Za-z0-9+/=]+|(sha256:|sha1:)?[0-9A-Fa-f:]{40,95})$""",
            RegexOption.IGNORE_CASE,
        )
    }

    fun delete(id: String) {
        viewModelScope.launch {
            try {
                runCatching { portForwardManager.removeRulesForTunnel(id) }
                runCatching { portForwardManager.disconnectStandalone(id) }
                // Don't leave a VPN session behind on the gateway for a
                // tunnel that no longer exists.
                if (repository.getById(id)?.typeEnum == TunnelConfigType.ANYCONNECT) {
                    runCatching { anyConnectSessions.disconnect(id, signOut = true) }
                }
                repository.delete(id)
            } catch (e: Exception) {
                _error.value = "Delete failed: ${e.message}"
            }
        }
    }
}

/**
 * The AnyConnect add/edit form's fields, bundled because there are too
 * many to pass positionally without mixing them up. Blank optional fields
 * are omitted from the stored config.
 */
data class AnyConnectForm(
    val server: String,
    val username: String,
    val password: String,
    val authGroup: String = "",
    val otpSecret: String = "",
    val secondaryPassword: String = "",
    val serverCert: String = "",
    val stayConnected: Boolean = true,
    val underlayTunnelId: String = "",
    val underlayNetwork: String = "",
) {
    companion object {
        fun from(blob: sh.haven.core.tunnel.AnyConnectConfigBlob?) = AnyConnectForm(
            server = blob?.server.orEmpty(),
            username = blob?.username.orEmpty(),
            password = blob?.password.orEmpty(),
            authGroup = blob?.authGroup.orEmpty(),
            otpSecret = blob?.otpSecret.orEmpty(),
            secondaryPassword = blob?.secondaryPassword.orEmpty(),
            serverCert = blob?.serverCert.orEmpty(),
            stayConnected = blob?.stayConnected ?: true,
            underlayTunnelId = blob?.underlayTunnelId.orEmpty(),
            underlayNetwork = blob?.underlayNetwork.orEmpty(),
        )
    }
}

/**
 * Form state for the client-mode `stunnel` TLS tunnel add/edit dialog (#937).
 */
data class StunnelForm(
    val server: String = "",
    val sni: String = "",
    val verifyHost: String = "",
    val upstreamMode: StunnelUpstreamMode = StunnelUpstreamMode.SOCKS5,
    val localPort: String = "",
    val trustMode: StunnelTrustMode = StunnelTrustMode.SYSTEM_CA,
    val caPem: String = "",
    val pinnedSha256: String = "",
    val verifyHostname: Boolean = true,
    val proxyUsername: String = "",
    val proxyPassword: String = "",
    val underlayTunnelId: String = "",
    val underlayNetwork: String = "",
    val clientAuthMode: StunnelClientAuthMode = StunnelClientAuthMode.NONE,
    val clientKeyChainAlias: String = "",
    val clientP12Base64: String = "",
    val clientP12Password: String = "",
) {
    companion object {
        fun from(blob: StunnelConfigBlob?): StunnelForm {
            if (blob == null) return StunnelForm()
            val formattedServer = if (blob.host.contains(':')) {
                "[${blob.host}]:${blob.port}"
            } else {
                "${blob.host}:${blob.port}"
            }
            return StunnelForm(
                server = formattedServer,
                sni = blob.sni,
                verifyHost = blob.verifyHost,
                upstreamMode = blob.upstreamMode,
                localPort = blob.localPort.takeIf { it > 0 }?.toString().orEmpty(),
                trustMode = blob.trustMode,
                caPem = blob.caPem,
                pinnedSha256 = blob.pinnedSha256,
                verifyHostname = blob.verifyHostname,
                proxyUsername = blob.proxyUsername,
                proxyPassword = blob.proxyPassword,
                underlayTunnelId = blob.underlayTunnelId,
                underlayNetwork = blob.underlayNetwork,
                clientAuthMode = blob.clientAuthMode,
                clientKeyChainAlias = blob.clientKeyChainAlias,
                clientP12Base64 = blob.clientP12Base64,
                clientP12Password = blob.clientP12Password,
            )
        }
    }

    fun toValidatedBlob(editingTunnelId: String? = null): Result<StunnelConfigBlob> {
        val endpoint = StunnelConfigBlob.parseEndpoint(server)
            ?: return Result.failure(IllegalArgumentException("Enter a valid stunnel server host or host:port (plain http:// is not supported)"))
        val localPortText = localPort.trim()
        val parsedLocalPort = if (localPortText.isEmpty()) {
            0
        } else {
            val p = localPortText.toIntOrNull()
            if (p == null || p !in 0..65535) {
                return Result.failure(IllegalArgumentException("Local listen port must be between 0 and 65535"))
            }
            p
        }
        val trimmedCa = caPem.trim()
        if (trustMode == StunnelTrustMode.CUSTOM_CA && trimmedCa.isEmpty()) {
            return Result.failure(IllegalArgumentException("Custom CA mode requires at least one PEM certificate"))
        }
        if (trustMode == StunnelTrustMode.CUSTOM_CA) {
            val parsedCerts = runCatching { StunnelTunnel.parsePemCertificates(trimmedCa) }.getOrNull()
            if (parsedCerts.isNullOrEmpty()) {
                return Result.failure(IllegalArgumentException("Could not parse any X.509 PEM certificate from the Custom CA field"))
            }
        }
        val rawPin = pinnedSha256.trim()
        val normalizedPin = if (rawPin.isEmpty()) {
            ""
        } else {
            StunnelConfigBlob.normalizePin(rawPin)
                ?: return Result.failure(IllegalArgumentException("Certificate pin must be a 64-character SHA-256 hex fingerprint or pin-sha256:<base64>"))
        }
        if (trustMode == StunnelTrustMode.PINNED_CERT && normalizedPin.isEmpty()) {
            return Result.failure(IllegalArgumentException("SHA-256 certificate pin mode requires a certificate fingerprint"))
        }
        val trimmedUnderlay = underlayTunnelId.trim()
        if (editingTunnelId != null && trimmedUnderlay.isNotEmpty() && trimmedUnderlay == editingTunnelId) {
            return Result.failure(IllegalArgumentException("A tunnel cannot route its underlay through itself"))
        }
        val underlayPref = sh.haven.core.tunnel.UnderlayNetworkPreference.parseStrict(underlayNetwork)
            ?: return Result.failure(IllegalArgumentException("Underlay network must be DEFAULT, WIFI, CELLULAR, or ETHERNET"))

        val trimmedAlias = clientKeyChainAlias.trim()
        val trimmedP12 = clientP12Base64.trim()
        when (clientAuthMode) {
            StunnelClientAuthMode.KEYCHAIN -> {
                if (trimmedAlias.isEmpty()) {
                    return Result.failure(IllegalArgumentException("Choose a client certificate from Android KeyChain"))
                }
            }
            StunnelClientAuthMode.PKCS12 -> {
                if (trimmedP12.isEmpty()) {
                    return Result.failure(IllegalArgumentException("Import a .p12 or .pfx client certificate file"))
                }
                val p12Err = runCatching {
                    StunnelTunnel.validatePkcs12(trimmedP12, clientP12Password)
                }.exceptionOrNull()
                if (p12Err != null) {
                    return Result.failure(IllegalArgumentException(p12Err.message ?: "Could not open PKCS#12 client certificate"))
                }
            }
            StunnelClientAuthMode.NONE -> Unit
        }

        return Result.success(
            StunnelConfigBlob(
                host = endpoint.first,
                port = endpoint.second,
                sni = sni.trim(),
                verifyHost = verifyHost.trim().removeSurrounding("[", "]"),
                upstreamMode = upstreamMode,
                localPort = parsedLocalPort,
                trustMode = trustMode,
                caPem = if (trustMode == StunnelTrustMode.CUSTOM_CA) trimmedCa else "",
                pinnedSha256 = normalizedPin,
                verifyHostname = verifyHostname,
                proxyUsername = proxyUsername.trim(),
                proxyPassword = proxyPassword,
                underlayTunnelId = trimmedUnderlay,
                underlayNetwork = underlayPref.storageValue,
                clientAuthMode = clientAuthMode,
                clientKeyChainAlias = if (clientAuthMode == StunnelClientAuthMode.KEYCHAIN) trimmedAlias else "",
                clientP12Base64 = if (clientAuthMode == StunnelClientAuthMode.PKCS12) trimmedP12 else "",
                clientP12Password = if (clientAuthMode == StunnelClientAuthMode.PKCS12) clientP12Password else "",
            ),
        )
    }
}
