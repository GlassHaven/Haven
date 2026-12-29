package sh.haven.core.tunnel

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import sh.haven.core.data.db.entities.TunnelConfig
import sh.haven.core.data.db.entities.TunnelConfigType
import sh.haven.core.data.db.entities.typeEnum
import sh.haven.core.data.repository.TunnelConfigRepository
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "TunnelManager"

/**
 * Constructs a live [Tunnel] from a stored [TunnelConfig]. Extracted
 * behind an interface so tests can swap in fakes — production code goes
 * through the native gomobile bridges, which can't be exercised from a
 * JVM-only unit test without Robolectric.
 */
interface TunnelFactory {
    fun create(config: TunnelConfig): Tunnel
    fun create(config: TunnelConfig, carrierSocksAddr: java.net.InetSocketAddress?): Tunnel =
        create(config)
    fun checkConflict(tunnel: Tunnel): WireGuardSystemVpnConflict? = null
}

/** A backend whose process-wide resource must be released before another factory call. */
internal interface ProcessBoundTunnel : Tunnel

/**
 * Extract the optional one-hop underlay carrier tunnel id configured on
 * [config], or null when [config] dials its underlay directly (#876).
 */
internal fun underlayTunnelIdOf(config: TunnelConfig): String? = when (config.typeEnum) {
    TunnelConfigType.NETBIRD ->
        NetbirdConfigBlob.parse(config.configText)?.underlayTunnelId?.takeIf { it.isNotBlank() }
    TunnelConfigType.YGGDRASIL ->
        YggdrasilConfigBlob.parse(config.configText)?.underlayTunnelId?.takeIf { it.isNotBlank() }
    TunnelConfigType.ANYCONNECT ->
        AnyConnectConfigBlob.parse(config.configText)?.underlayTunnelId?.takeIf { it.isNotBlank() }
    TunnelConfigType.STUNNEL ->
        StunnelConfigBlob.parse(config.configText)?.underlayTunnelId?.takeIf { it.isNotBlank() }
    else -> null
}

/**
 * Resolves a [TunnelConfig] (stored by id on a connection profile) into a
 * usable [Tunnel] and reference-counts the result so multiple profiles
 * sharing the same config share a single live tunnel handle.
 *
 * **Lifecycle:**
 *  - [acquire] gets-or-creates the [Tunnel] for the given config and
 *    records `profileId` as a dependent. Idempotent for the same
 *    `(configId, profileId)` pair.
 *  - [release] removes a dependent. The tunnel is torn down only when
 *    its last dependent releases. Releasing a profile that never
 *    acquired is a no-op.
 *  - If a profile re-acquires with a *different* config without
 *    releasing first, the prior slot is auto-released. Useful for the
 *    edge case of a user editing `tunnelConfigId` on a live profile.
 *
 * **Why this matters:** WireGuard handshakes take 1–2 s and Tailscale's
 * tsnet startup blocks up to 30 s. Without refcounting, a transport
 * tearing down its connection would close the handle out from under any
 * sibling transport sharing the same config (e.g. SSH + VNC in a
 * workspace profile both routed through one WireGuard tunnel).
 *
 * Dispatches by [TunnelConfigType.type]:
 *  - [TunnelConfigType.WIREGUARD] → [WireguardTunnel] (wireguard-go +
 *    gVisor netstack, bundled into libgojni.so).
 *  - [TunnelConfigType.TAILSCALE] → [TailscaleTunnel] (tsnet, same .so).
 *  - [TunnelConfigType.ANYCONNECT] → [AnyConnectTunnel] (ocbridge: Cisco
 *    AnyConnect / ocserv over CSTP into a gVisor netstack, same .so).
 *  - [TunnelConfigType.ZEROTIER] → [ZeroTierTunnel] (native ZeroTier overlay).
 *
 * Tailscale needs a per-config writable state directory for node keys +
 * cert cache. Created under `<filesDir>/tailscale-<configId>/` the first
 * time a given config is started and reused on subsequent starts so the
 * authkey is only consumed once.
 */
@Singleton
class TunnelManager @Inject constructor(
    private val tunnelConfigRepository: TunnelConfigRepository,
    private val tunnelFactory: TunnelFactory,
    @ApplicationContext private val appContext: Context? = null,
) {
    private val mutex = Mutex()
    private val liveTunnels = mutableMapOf<String, Tunnel>()

    /**
     * Read-only copy of the live tunnels (configId → tunnel), republished on
     * every change. Lets non-suspending callers — the foreground-service
     * keep-alive and notification, the Tunnels screen's "Connected" badge —
     * see what's up without taking [mutex].
     */
    private val _live = MutableStateFlow<Map<String, Tunnel>>(emptyMap())
    val live: StateFlow<Map<String, Tunnel>> = _live.asStateFlow()

    /** For fire-and-forget work requested from non-suspending callers. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var _hasStandaloneDependents = false

    /** True when at least one standalone tunnel or port-forward rule holds a live tunnel (#792). */
    val hasStandaloneDependents: Boolean get() = _hasStandaloneDependents

    /** Observe saved standalone tunnels (WireGuard, Tailscale, ZeroTier, OpenVPN, AnyConnect, NetBird) (#835). */
    fun observeStandaloneConfigs(): kotlinx.coroutines.flow.Flow<List<TunnelConfig>> =
        tunnelConfigRepository.observeStandalone()

    /**
     * Lists the tailnet's exit nodes for the Tailscale editor's dropdown
     * (#985). The bridge creates a short-lived subdir under the app's
     * cache dir for its ephemeral logs/state; joining is bounded (~45 s)
     * and shows a temporary device in the admin console for the
     * duration of the call.
     *
     * @throws IllegalStateException when constructed without an
     *   application context (only possible in hand-rolled tests).
     */
    suspend fun listTailscaleExitNodes(authKey: String, controlURL: String): List<TailscaleExitNode> {
        val context = checkNotNull(appContext) {
            "TunnelManager has no application context; exit-node listing needs one"
        }
        return listTailscaleExitNodes(
            authKey = authKey,
            controlURL = controlURL,
            tempBaseDir = File(context.cacheDir, "tailscale-exitnodes"),
        )
    }

    /** Caller must hold [mutex]. */
    private fun publish() {
        _hasStandaloneDependents = acquiredBy.keys.any {
            it.startsWith("standalone:") || it.startsWith("tunnel-fwd:")
        }
        _live.value = liveTunnels.toMap()
    }
    /** configId → set of profileIds currently depending on this tunnel. */
    private val dependents = mutableMapOf<String, MutableSet<String>>()
    /** profileId → the configId it last acquired. One tunnel per profile, mirroring the data model. */
    private val acquiredBy = mutableMapOf<String, String>()

    /**
     * Get-or-create the tunnel for [configId] and register [profileId] as
     * a dependent. Returns null if the config was deleted from storage —
     * callers should treat that as "fall through to direct dialling".
     *
     * Idempotent: re-acquiring with the same (configId, profileId) pair
     * returns the same tunnel and leaves the dependent set unchanged.
     *
     * If [profileId] previously acquired a *different* config, that prior
     * slot is auto-released first (and its tunnel torn down if it had no
     * other dependents). Profiles only ever hold one tunnel at a time.
     */
    suspend fun acquire(configId: String, profileId: String): Tunnel? {
        val staleToClose = mutableListOf<Tunnel>()
        var conflictToThrow: WireGuardSystemVpnConflict? = null
        var startErrorToThrow: Throwable? = null
        val acquired = mutex.withLock {
            val previous = acquiredBy[profileId]
            if (previous != null && previous != configId) {
                Log.w(TAG, "Profile $profileId switching tunnel $previous → $configId without explicit release; auto-releasing prior")
                staleToClose.addAll(internalRelease(previous, profileId))
            }
            // A session that ended for good (sign-in refused, fatal OpenVPN
            // disconnect, or cancelled background re-login) is replaced rather
            // than handed out.
            liveTunnels[configId]?.takeIf { it.isDead }?.let { dead ->
                liveTunnels.remove(configId)
                retire(dead, staleToClose)
                val carrierHoldKey = "underlay:$configId"
                acquiredBy[carrierHoldKey]?.let { heldCarrier ->
                    staleToClose.addAll(internalRelease(heldCarrier, carrierHoldKey))
                }
            }
            // A live userspace WireGuard tunnel whose address is now held by a
            // system VPN (started after the userspace tunnel came up) must be
            // torn down immediately rather than handed out or left fighting the
            // system VPN over the shared server-side peer session.
            liveTunnels[configId]?.let { existing ->
                val conflict = tunnelFactory.checkConflict(existing)
                if (conflict != null) {
                    liveTunnels.remove(configId)
                    dependents.remove(configId)?.forEach { acquiredBy.remove(it) }
                    val carrierHoldKey = "underlay:$configId"
                    acquiredBy[carrierHoldKey]?.let { heldCarrier ->
                        staleToClose.addAll(internalRelease(heldCarrier, carrierHoldKey))
                    }
                    publish()
                    staleToClose.add(existing)
                    conflictToThrow = conflict
                    return@withLock null
                }
            }
            val tunnel = liveTunnels[configId] ?: run {
                val config = tunnelConfigRepository.getById(configId) ?: return@withLock null
                val carrierId = underlayTunnelIdOf(config)
                var carrierSocks: java.net.InetSocketAddress? = null
                val carrierHoldKey = "underlay:$configId"
                if (carrierId != null) {
                    if (carrierId == configId) {
                        startErrorToThrow = IOException(
                            "Tunnel '${config.label}' cannot route its underlay through itself",
                        )
                        return@withLock null
                    }
                    val carrierConfig = tunnelConfigRepository.getById(carrierId)
                    if (carrierConfig == null) {
                        startErrorToThrow = IOException(
                            "Underlay carrier tunnel for '${config.label}' no longer exists — edit the tunnel to pick another carrier",
                        )
                        return@withLock null
                    }
                    if (underlayTunnelIdOf(carrierConfig) != null) {
                        startErrorToThrow = IOException(
                            "Underlay carrier '${carrierConfig.label}' itself routes through another tunnel; only one underlay hop is supported",
                        )
                        return@withLock null
                    }
                    liveTunnels[carrierId]?.takeIf { it.isDead }?.let { deadCarrier ->
                        liveTunnels.remove(carrierId)
                        retire(deadCarrier, staleToClose)
                    }
                    val carrierTunnel = try {
                        liveTunnels[carrierId] ?: createOnIo(carrierConfig, null).also { liveTunnels[carrierId] = it }
                    } catch (t: Throwable) {
                        startErrorToThrow = t
                        return@withLock null
                    }
                    dependents.getOrPut(carrierId) { mutableSetOf() }.add(carrierHoldKey)
                    acquiredBy[carrierHoldKey] = carrierId
                    val resolvedSocks = try {
                        withContext(Dispatchers.IO) { carrierTunnel.socksAddress() }
                    } catch (t: Throwable) {
                        staleToClose.addAll(internalRelease(carrierId, carrierHoldKey))
                        publish()
                        startErrorToThrow = t
                        return@withLock null
                    }
                    if (resolvedSocks == null) {
                        staleToClose.addAll(internalRelease(carrierId, carrierHoldKey))
                        publish()
                        startErrorToThrow = IOException(
                            "Underlay carrier '${carrierConfig.label}' does not expose a SOCKS5 listener",
                        )
                        return@withLock null
                    }
                    carrierSocks = resolvedSocks
                }
                // Off the caller's thread: starting a tunnel blocks (handshakes,
                // and for AnyConnect possibly a user typing an SMS code into a
                // dialog that the main thread has to be free to draw).
                val created = try {
                    createOnIo(config, carrierSocks)
                } catch (t: Throwable) {
                    if (carrierId != null) {
                        staleToClose.addAll(internalRelease(carrierId, carrierHoldKey))
                        publish()
                    }
                    startErrorToThrow = t
                    return@withLock null
                }
                liveTunnels[configId] = created
                created
            }
            dependents.getOrPut(configId) { mutableSetOf() }.add(profileId)
            acquiredBy[profileId] = configId
            publish()
            tunnel
        }
        staleToClose.forEach { runCatching { it.close() } }
        conflictToThrow?.let { throw it }
        startErrorToThrow?.let { throw it }
        return acquired
    }

    private suspend fun createOnIo(config: TunnelConfig, carrier: java.net.InetSocketAddress?): Tunnel {
        if (config.typeEnum != TunnelConfigType.ZEROTIER) return withContext(Dispatchers.IO) {
            if (carrier == null) tunnelFactory.create(config) else tunnelFactory.create(config, carrier)
        }
        // Cancellation can discard a successfully created result on dispatch back
        // to the caller. Don't leave the only node slot occupied by an orphan.
        var started: Tunnel? = null
        try {
            return runInterruptible(Dispatchers.IO) { tunnelFactory.create(config).also { started = it } }
        } catch (failure: Throwable) {
            started?.let { withContext(NonCancellable + Dispatchers.IO) { it.close() } }
            throw failure
        }
    }

    /** Most backends close outside the lock. An exclusive one must finish first,
     * including a profile switching tunnels in a single acquire() call. */
    private suspend fun retire(tunnel: Tunnel, deferred: MutableList<Tunnel>) {
        if (tunnel is ProcessBoundTunnel) {
            withContext(NonCancellable + Dispatchers.IO) { tunnel.close() }
        } else {
            deferred.add(tunnel)
        }
    }

    /**
     * Release whatever tunnel [profileId] currently holds. Tears down the
     * underlying tunnel only if this was its last dependent. No-op if the
     * profile has no live acquire.
     *
     * Except for [ProcessBoundTunnel], closing is deferred until after unlocking.
     */
    suspend fun release(profileId: String) {
        val toClose = mutex.withLock {
            val configId = acquiredBy[profileId] ?: return@withLock emptyList()
            internalRelease(configId, profileId)
        }
        // (internalRelease publishes when it removes a tunnel.)
        toClose.forEach { runCatching { it.close() } }
    }

    /**
     * Caller must hold [mutex]. Returns the [Tunnel]s that should be closed
     * outside the lock if this drained the dependent set (including any
     * auto-acquired underlay carrier whose own dependent set also drained).
     */
    private suspend fun internalRelease(configId: String, profileId: String): List<Tunnel> {
        acquiredBy.remove(profileId)
        val deps = dependents[configId] ?: return emptyList()
        deps.remove(profileId)
        if (deps.isEmpty()) {
            dependents.remove(configId)
            // A lingering tunnel (AnyConnect with "Stay connected") stays up
            // with no dependents until disconnect(); the next acquire reuses it.
            if (liveTunnels[configId]?.lingerAfterRelease == true) return emptyList()
            val closed = mutableListOf<Tunnel>()
            liveTunnels.remove(configId)?.let { retire(it, closed) }
            val carrierHoldKey = "underlay:$configId"
            acquiredBy[carrierHoldKey]?.let { heldCarrierId ->
                closed.addAll(internalRelease(heldCarrierId, carrierHoldKey))
            }
            publish()
            return closed
        }
        return emptyList()
    }

    /**
     * Close the live tunnel for [configId] now, whoever is using it — the
     * user's explicit "Disconnect" / "Sign out", or "Disconnect All". With
     * [signOut] an AnyConnect session is also ended on the gateway (next use
     * signs in afresh); without, it stays resumable. Profiles still holding
     * the tunnel lose it: their connections drop and their next acquire
     * starts a new one. Returns whether a tunnel was live.
     */
    suspend fun disconnect(configId: String, signOut: Boolean = false): Boolean {
        val extraToClose = mutableListOf<Tunnel>()
        val tunnel = mutex.withLock {
            val t = liveTunnels.remove(configId) ?: return false
            dependents.remove(configId)?.forEach { acquiredBy.remove(it) }
            val carrierHoldKey = "underlay:$configId"
            acquiredBy[carrierHoldKey]?.let { heldCarrierId ->
                extraToClose.addAll(internalRelease(heldCarrierId, carrierHoldKey))
            }
            publish()
            if (t is ProcessBoundTunnel) {
                retire(t, extraToClose)
                null
            } else t
        }
        if (signOut && tunnel is AnyConnectTunnel) tunnel.signOut() else tunnel?.close()
        extraToClose.forEach { runCatching { it.close() } }
        return true
    }

    /** Non-suspending [disconnect] of every live AnyConnect tunnel (Disconnect All). */
    fun disconnectAllAnyConnectAsync() {
        val ids = _live.value.filterValues { it is AnyConnectTunnel }.keys
        if (ids.isEmpty()) return
        scope.launch { ids.forEach { disconnect(it) } }
    }

    /**
     * Ask every live tunnel to check or re-home its connection now — called
     * on network change and return to foreground. Non-blocking.
     */
    fun reviveAll() {
        val snapshot = _live.value
        if (snapshot.isEmpty()) return
        scope.launch {
            for ((configId, tunnel) in snapshot) {
                if (tunnelFactory.checkConflict(tunnel) != null) {
                    Log.w(TAG, "System VPN conflicts with live tunnel $configId; disconnecting userspace tunnel")
                    disconnect(configId)
                    continue
                }
                when (tunnel) {
                    is AnyConnectTunnel -> tunnel.revive()
                    is WireguardTunnel -> tunnel.reviveIfNetworkChanged("network change")
                }
            }
        }
    }

    /**
     * Register [profileId] as a dependent of whichever WireGuard tunnel is
     * currently live (the first, if several) and return it — or null if no
     * WireGuard tunnel is up. Used by the MCP server (#176) to bind its
     * endpoint listener on an already-active WG tunnel and keep that tunnel
     * alive (via the refcount) for as long as MCP is bound, even after the
     * profile that originally brought it up disconnects. Release with the
     * same [profileId] via [release].
     */
    suspend fun acquireFirstWireguard(profileId: String): Tunnel? = mutex.withLock {
        val entry = liveTunnels.entries.firstOrNull { it.value is WireguardTunnel }
            ?: return@withLock null
        val configId = entry.key
        val prev = acquiredBy[profileId]
        if (prev != null && prev != configId) {
            internalRelease(prev, profileId)
        }
        dependents.getOrPut(configId) { mutableSetOf() }.add(profileId)
        acquiredBy[profileId] = configId
        publish()
        entry.value
    }

    /**
     * Acquire an already-live inbound-capable tunnel (`listenTcp` + `localAddress`)
     * for MCP hosting, preferring [preferredConfigId] when specified and live,
     * and otherwise selecting the first live inbound-capable tunnel (`WIREGUARD`,
     * `TAILSCALE`, `ZEROTIER`, `NETBIRD`, `YGGDRASIL`, `OPENVPN`, `ANYCONNECT`, or test fake).
     */
    suspend fun acquireInboundTunnel(
        profileId: String,
        preferredConfigId: String? = null,
    ): AcquiredInboundTunnel? {
        val staleToClose = mutableListOf<Tunnel>()
        val result = mutex.withLock {
            val chosen: Pair<String, Tunnel> = preferredConfigId
                ?.takeIf { it.isNotBlank() }
                ?.let { id -> liveTunnels[id]?.takeIf { isInboundCapableTunnel(it) }?.let { id to it } }
                ?: liveTunnels.entries
                    .firstOrNull { (_, t) -> isInboundCapableTunnel(t) }
                    ?.let { it.key to it.value }
                ?: return@withLock null

            val (configId, tunnel) = chosen
            val prev = acquiredBy[profileId]
            if (prev != null && prev != configId) {
                staleToClose.addAll(internalRelease(prev, profileId))
            }
            dependents.getOrPut(configId) { mutableSetOf() }.add(profileId)
            acquiredBy[profileId] = configId
            publish()
            val cfgType = runCatching { tunnelConfigRepository.getById(configId)?.typeEnum }.getOrNull()
            AcquiredInboundTunnel(configId = configId, configType = cfgType, tunnel = tunnel)
        }
        staleToClose.forEach { runCatching { it.close() } }
        return result
    }

    private fun isInboundCapableTunnel(t: Tunnel): Boolean {
        if (t.isDead) return false
        return t.localAddress() != null ||
            t is WireguardTunnel ||
            t is TailscaleTunnel ||
            t is NetbirdTunnel ||
            t is YggdrasilTunnel ||
            t is OpenVpnTunnel ||
            t is AnyConnectTunnel
    }

    /** Test / introspection — number of live dependents on the given config. */
    suspend fun dependentCount(configId: String): Int = mutex.withLock {
        dependents[configId]?.size ?: 0
    }

    /**
     * True iff at least one WireGuard tunnel is currently live.
     */
    suspend fun hasLiveWireguard(): Boolean = mutex.withLock {
        liveTunnels.values.any { it is WireguardTunnel }
    }

    /** True iff at least one inbound-capable tunnel is currently live. */
    suspend fun hasLiveInboundTunnel(): Boolean = mutex.withLock {
        liveTunnels.values.any { isInboundCapableTunnel(it) }
    }

    /**
     * Snapshot of the live tunnel state — every configId that currently
     * has at least one active dependent, paired with the set of profile
     * ids holding it. For agent / debug tooling that wants to verify
     * refcount semantics end-to-end (#149 integration tests).
     */
    suspend fun liveSnapshot(): List<LiveTunnelEntry> = mutex.withLock {
        dependents
            .filterValues { it.isNotEmpty() }
            .map { (configId, deps) -> LiveTunnelEntry(configId, deps.toSet()) }
    }
}

/** A live tunnel as visible to introspection: the config it came from, and the profiles depending on it. */
data class LiveTunnelEntry(
    val configId: String,
    val dependentProfileIds: Set<String>,
)

/** Live inbound-capable tunnel acquired for MCP hosting, carrying its resolved [TunnelConfigType]. */
data class AcquiredInboundTunnel(
    val configId: String,
    val configType: TunnelConfigType?,
    val tunnel: Tunnel,
)

/**
 * Production [TunnelFactory] — dispatches by config type and wires up
 * per-config Tailscale state directories under the app's private files
 * dir. Hilt-provides the singleton; tests construct [TunnelManager]
 * directly with their own factory.
 */
@Singleton
class DefaultTunnelFactory @Inject constructor(
    @ApplicationContext private val context: Context,
    private val httpClient: OkHttpClient,
    private val authBroker: TunnelAuthBroker,
    private val systemVpnAddressProbe: SystemVpnAddressProbe,
    private val underlayNetworkResolver: UnderlayNetworkResolver,
) : TunnelFactory {

    constructor(
        context: Context,
        httpClient: OkHttpClient,
        authBroker: TunnelAuthBroker,
        systemVpnAddressProbe: SystemVpnAddressProbe,
    ) : this(
        context = context,
        httpClient = httpClient,
        authBroker = authBroker,
        systemVpnAddressProbe = systemVpnAddressProbe,
        underlayNetworkResolver = AndroidUnderlayNetworkResolver(context),
    )

    override fun checkConflict(tunnel: Tunnel): WireGuardSystemVpnConflict? =
        (tunnel as? WireguardTunnel)?.let {
            SystemVpnAddressProbe.collides(it.configText, systemVpnAddressProbe)
        }

    override fun create(config: TunnelConfig): Tunnel = create(config, null)

    override fun create(
        config: TunnelConfig,
        carrierSocksAddr: java.net.InetSocketAddress?,
    ): Tunnel = when (config.typeEnum) {
        TunnelConfigType.ZEROTIER -> {
            val blob = ZeroTierConfigBlob.parse(config.configText)
                ?: throw IOException("Invalid ZeroTier network ID or Planet — edit the tunnel")
            ZeroTierTunnel(sh.haven.core.zerotier.ZeroTierNode.open(
                context.noBackupFilesDir, config.id, blob.networkIdLong(), blob.planetBytes,
            ))
        }
        TunnelConfigType.WIREGUARD -> {
            val text = String(config.configText, Charsets.UTF_8)
            // Refuse to run a second WG device on a key the phone's system
            // VPN already holds (the "same config loaded in both apps" case):
            // two devices on one peer key fight over the single server-side
            // session and BOTH flap. Rides the system VPN instead. The refuser
            // lives here, before the native device exists, so acquire() fails
            // fast and the resolver falls through to direct dialling.
            SystemVpnAddressProbe.collides(text, systemVpnAddressProbe)?.let { throw it }
            val underlayPref = WireguardUnderlayConfig.extract(text)
            if (underlayPref != UnderlayNetworkPreference.DEFAULT) {
                underlayNetworkResolver.resolveRequiredHandle(underlayPref, config.label)
            }
            WireguardTunnel(
                text,
                networkKeyProvider = { underlayNetworkResolver.currentNetworkKey(underlayPref) },
                underlayNetworkHandleProvider = {
                    if (underlayPref == UnderlayNetworkPreference.DEFAULT) {
                        0L
                    } else {
                        underlayNetworkResolver.resolveRequiredHandle(underlayPref, config.label)
                    }
                },
            )
        }
        TunnelConfigType.TAILSCALE -> {
            val parsed = TailscaleConfigBlob.parse(config.configText)
            TailscaleTunnel(
                authKey = parsed.authKey,
                stateDir = File(context.filesDir, "tailscale-${config.id}").also { it.mkdirs() },
                hostname = deriveHostname(config.label),
                controlURL = parsed.controlURL,
                exitNodeID = parsed.exitNodeID,
            )
        }
        TunnelConfigType.CLOUDFLARE_ACCESS -> {
            val parsed = CloudflareAccessConfigBlob.parse(config.configText)
            CloudflareAccessTunnel(
                hostname = parsed.hostname,
                jwt = parsed.jwt,
                jumpDestination = parsed.jumpDestination,
                httpClient = httpClient,
            )
        }
        TunnelConfigType.NETBIRD -> {
            val parsed = NetbirdConfigBlob.parse(config.configText)
                ?: throw IOException(
                    "NetBird tunnel '${config.label}' has no setup key — re-add the tunnel",
                )
            val socksProxy = carrierSocksAddr?.let { "${it.hostString}:${it.port}" }
            NetbirdTunnel(
                setupKey = parsed.setupKey,
                stateDir = File(context.filesDir, "netbird-${config.id}").also { it.mkdirs() },
                hostname = deriveHostname(config.label),
                managementURL = parsed.managementURL,
                rosenpass = parsed.rosenpass,
                carrierSocksProxy = socksProxy,
            )
        }
        TunnelConfigType.OPENVPN -> {
            val parsed = OpenVpnConfigBlob.parse(config.configText)
                ?: throw IOException(
                    "OpenVPN tunnel '${config.label}' has no profile text — re-add the tunnel",
                )
            OpenVpnTunnel(
                configText = parsed.ovpnConfigText,
                username = parsed.username,
                password = parsed.password,
            )
        }
        TunnelConfigType.ANYCONNECT -> {
            val parsed = AnyConnectConfigBlob.parse(config.configText)
                ?: throw IOException(
                    "AnyConnect tunnel '${config.label}' is missing its server or username — edit the tunnel",
                )
            val socksProxy = carrierSocksAddr?.let { "${it.hostString}:${it.port}" }
            val underlayPref = UnderlayNetworkPreference.fromStorage(parsed.underlayNetwork)
            val networkHandle = if (socksProxy == null && underlayPref != UnderlayNetworkPreference.DEFAULT) {
                underlayNetworkResolver.resolveRequiredHandle(underlayPref, config.label)
            } else {
                0L
            }
            AnyConnectTunnel(
                parsed,
                label = config.label,
                authBroker = authBroker,
                carrierSocksProxy = socksProxy,
                underlayNetworkHandle = networkHandle,
            )
        }
        TunnelConfigType.YGGDRASIL -> {
            val parsed = YggdrasilConfigBlob.parse(config.configText)
                ?: throw IOException(
                    "Yggdrasil tunnel '${config.label}' has an invalid config — re-add the tunnel",
                )
            val effective = if (carrierSocksAddr != null) {
                parsed.withCarrierSocks(carrierSocksAddr.hostString, carrierSocksAddr.port)
            } else {
                parsed
            }
            YggdrasilTunnel(configJSON = String(effective.encode(), Charsets.UTF_8))
        }
        TunnelConfigType.STUNNEL -> {
            val parsed = StunnelConfigBlob.parse(config.configText)
                ?: throw IOException(
                    "stunnel '${config.label}' has an invalid config — edit or re-add the tunnel",
                )
            val underlayPref = UnderlayNetworkPreference.fromStorage(parsed.underlayNetwork)
            val networkHandle = if (carrierSocksAddr == null && underlayPref != UnderlayNetworkPreference.DEFAULT) {
                underlayNetworkResolver.resolveRequiredHandle(underlayPref, config.label)
            } else {
                0L
            }
            StunnelTunnel(
                config = parsed,
                carrierSocksAddr = carrierSocksAddr,
                underlayNetworkHandle = networkHandle,
                keyChainResolver = StunnelTunnel.androidKeyChainResolver(context),
            )
        }
    }

    /**
     * Tailscale nodes appear in the tailnet admin console by hostname
     * (NetBird peers likewise), so derive from the config label to let
     * users tell entries apart; sanitise to DNS-compatible characters
     * because Tailscale enforces that and it is a sensible default
     * everywhere else.
     */
    private fun deriveHostname(label: String): String {
        val safe = label.lowercase()
            .map { if (it.isLetterOrDigit()) it else '-' }
            .joinToString("")
            .trim('-')
        return if (safe.isBlank()) "haven-android" else "haven-$safe"
    }
}
