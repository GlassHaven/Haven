package sh.haven.app.agent

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import sh.haven.core.data.agent.McpStatusHolder
import sh.haven.core.data.agent.NearCarrierStatus
import sh.haven.core.data.preferences.UserPreferencesRepository
import sh.haven.core.data.repository.ConnectionRepository
import sh.haven.core.ssh.SshSessionManager
import javax.inject.Inject
import javax.inject.Singleton
import sh.haven.core.redact.LogRedact

private const val TAG = "McpNearCarrier"

/**
 * Carries MCP over the SSH session the user's normal *interactive* Haven
 * connection to [UserPreferencesRepository.mcpTunnelEndpointProfileId]
 * already authenticates — instead of [McpTunnelManager]'s separate,
 * independently-authenticated headless session. That headless auth can't use
 * FIDO2 keys (no UI to drive a touch prompt from a background service) and
 * otherwise falls back to trying every non-SK key in the whole keystore,
 * including ones never meant for that host — the actual cause of a real
 * "MCP won't reconnect without a force-stop" bug this class fixes. MCP-over
 * -near is now available exactly when that profile has a CONNECTED,
 * interactive session — no separate credential to go stale.
 *
 * Pure observer, not a connect-loop: [SshSessionManager] already owns
 * reconnecting the interactive session (with the user's normal auth, FIDO2
 * touch and all); this just reacts to its state and applies the forward. The
 * forward is marked critical so bind failures are reported, but a failure
 * still never tears down the user's actual terminal session; it only leaves
 * MCP-over-near down (WireGuard remains the primary carrier regardless).
 *
 * [McpTunnelManager]'s own headless session is unchanged and keeps carrying
 * adb-forwarding and guest-MCP-service forwarding — this class only takes
 * over the MCP forward itself.
 */
@Singleton
class McpNearCarrier @Inject constructor(
    private val sshSessionManager: SshSessionManager,
    private val connectionRepository: ConnectionRepository,
    private val preferencesRepository: UserPreferencesRepository,
    private val mcpStatusHolder: McpStatusHolder,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    private val httpsPorts = MutableStateFlow(0 to 0)

    // The session a forward was last successfully applied to — avoids
    // re-applying (a cheap no-op on the SSH side, but noisy) on every
    // unrelated `sessions` emission once already up for the live session.
    private var appliedSessionId: String? = null
    private var appliedHttpsPorts: Pair<Int, Int> = 0 to 0

    /**
     * Start (or restart) watching for the configured endpoint's interactive
     * session. [mcpPort] is the *remote-side* bind (what clients on the far
     * host dial — unchanged contract, 8730–8739); [tunneledPort] is the
     * phone-side target: the MCP server's dedicated tunneled-origin listener,
     * NOT the device-trusted loopback binder, so traffic arriving through the
     * `-R` forward can never inherit loopback auto-trust (#mcp-backbone
     * Stage 2). When `Expose local HTTPS listener` is enabled (#926),
     * [httpsPort] (`8750..8759`) is also forwarded to [tunneledHttpsPort]
     * (`8760..8769`, `McpOrigin.TUNNELED`).
     */
    fun start(
        mcpPort: Int,
        tunneledPort: Int,
        httpsPort: Int = 0,
        tunneledHttpsPort: Int = 0,
    ) {
        job?.cancel()
        appliedSessionId = null
        appliedHttpsPorts = 0 to 0
        httpsPorts.value = if (httpsPort > 0 && tunneledHttpsPort > 0) {
            httpsPort to tunneledHttpsPort
        } else {
            0 to 0
        }
        job = scope.launch {
            combine(
                preferencesRepository.mcpTunnelEndpointProfileId,
                sshSessionManager.sessions,
                httpsPorts,
            ) { profileId, sessions, https -> Triple(profileId, sessions, https) }
                .distinctUntilChanged()
                .collectLatest { (profileId, sessions, https) ->
                    reconcile(profileId, sessions, mcpPort, tunneledPort, https.first, https.second)
                }
        }
    }

    /**
     * Hot-update the optional HTTPS reverse-forward ports when the user toggles
     * `Expose local HTTPS listener` or rotates TLS credentials while MCP is
     * running (#926).
     */
    fun updateHttpsPorts(httpsPort: Int, tunneledHttpsPort: Int) {
        httpsPorts.value = if (httpsPort > 0 && tunneledHttpsPort > 0) {
            httpsPort to tunneledHttpsPort
        } else {
            0 to 0
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        appliedSessionId = null
        appliedHttpsPorts = 0 to 0
        httpsPorts.value = 0 to 0
        mcpStatusHolder.setNearCarrier(NearCarrierStatus())
    }

    private suspend fun reconcile(
        profileId: String?,
        sessions: Map<String, SshSessionManager.SessionState>,
        mcpPort: Int,
        tunneledPort: Int,
        httpsPort: Int,
        tunneledHttpsPort: Int,
    ) {
        val prevId = appliedSessionId
        val desiredHttps = if (httpsPort > 0 && tunneledHttpsPort > 0) {
            httpsPort to tunneledHttpsPort
        } else {
            0 to 0
        }
        when (val decision = decideNearCarrier(profileId, sessions, prevId)) {
            is NearCarrierDecision.NoProfileConfigured -> {
                if (prevId != null) {
                    sshSessionManager.forgetPortForward(prevId, MCP_REVERSE_TUNNEL_RULE_ID)
                    sshSessionManager.forgetPortForward(prevId, MCP_HTTPS_REVERSE_TUNNEL_RULE_ID)
                }
                appliedSessionId = null
                appliedHttpsPorts = 0 to 0
                mcpStatusHolder.setNearCarrier(NearCarrierStatus())
            }
            is NearCarrierDecision.NoInteractiveSession -> {
                if (prevId != null) {
                    sshSessionManager.forgetPortForward(prevId, MCP_REVERSE_TUNNEL_RULE_ID)
                    sshSessionManager.forgetPortForward(prevId, MCP_HTTPS_REVERSE_TUNNEL_RULE_ID)
                }
                appliedSessionId = null
                appliedHttpsPorts = 0 to 0
                val label = connectionRepository.getById(decision.profileId)?.label
                mcpStatusHolder.setNearCarrier(
                    NearCarrierStatus(active = false, profileId = decision.profileId, profileLabel = label),
                )
            }
            is NearCarrierDecision.AlreadyRiding -> {
                val session = decision.session
                if (appliedHttpsPorts != desiredHttps) {
                    appliedHttpsPorts = desiredHttps
                    if (session.activeForwards.any { it.ruleId == MCP_HTTPS_REVERSE_TUNNEL_RULE_ID }) {
                        sshSessionManager.forgetPortForward(session.sessionId, MCP_HTTPS_REVERSE_TUNNEL_RULE_ID)
                    }
                    val httpsActive = if (desiredHttps.first > 0) {
                        sshSessionManager.applyPortForwards(
                            session.sessionId,
                            listOf(httpsForwardInfo(desiredHttps.first, desiredHttps.second)),
                        )
                        nearForwardIsActive(
                            true,
                            sshSessionManager.getSession(session.sessionId),
                            MCP_HTTPS_REVERSE_TUNNEL_RULE_ID,
                        )
                    } else {
                        false
                    }
                    if (desiredHttps.first > 0 && !httpsActive) {
                        appliedHttpsPorts = 0 to 0
                    }
                    mcpStatusHolder.setNearCarrier(
                        NearCarrierStatus(
                            active = true,
                            profileId = session.profileId,
                            profileLabel = session.label,
                            remotePort = mcpPort,
                            remoteHttpsPort = desiredHttps.first.takeIf { httpsActive },
                        ),
                    )
                }
            }
            is NearCarrierDecision.ShouldApplyTo -> {
                val session = decision.session
                if (prevId != null && prevId != session.sessionId) {
                    sshSessionManager.forgetPortForward(prevId, MCP_REVERSE_TUNNEL_RULE_ID)
                    sshSessionManager.forgetPortForward(prevId, MCP_HTTPS_REVERSE_TUNNEL_RULE_ID)
                }
                val forwards = buildList {
                    add(httpForwardInfo(mcpPort, tunneledPort))
                    if (desiredHttps.first > 0) {
                        add(httpsForwardInfo(desiredHttps.first, desiredHttps.second))
                    }
                }
                // Mark appliedSessionId + appliedHttpsPorts before applyPortForwards
                // mutates _sessions via recordActiveForward; otherwise collectLatest
                // cancels reconcile while recordTunnelSshPid is still running and
                // re-invokes applyPortForwards on the same session a second time.
                appliedSessionId = session.sessionId
                appliedHttpsPorts = desiredHttps
                val ok = try {
                    sshSessionManager.applyPortForwards(session.sessionId, forwards)
                } catch (t: Throwable) {
                    appliedSessionId = null
                    appliedHttpsPorts = 0 to 0
                    throw t
                }
                val updated = sshSessionManager.getSession(session.sessionId)
                if (nearForwardIsActive(ok, updated, MCP_REVERSE_TUNNEL_RULE_ID)) {
                    val httpsActive = desiredHttps.first > 0 &&
                        nearForwardIsActive(true, updated, MCP_HTTPS_REVERSE_TUNNEL_RULE_ID)
                    if (!httpsActive) {
                        appliedHttpsPorts = 0 to 0
                    }
                    Log.i(
                        TAG,
                        "MCP now riding the interactive session for ${LogRedact.of(session.label)} " +
                            "(-R $mcpPort${if (httpsActive) ", HTTPS -R ${desiredHttps.first}" else ""})",
                    )
                    mcpStatusHolder.setNearCarrier(
                        NearCarrierStatus(
                            active = true,
                            profileId = session.profileId,
                            profileLabel = session.label,
                            remotePort = mcpPort,
                            remoteHttpsPort = desiredHttps.first.takeIf { httpsActive },
                        ),
                    )
                } else {
                    appliedSessionId = null
                    appliedHttpsPorts = 0 to 0
                    Log.w(TAG, "MCP forward failed to bind on the interactive session for ${LogRedact.of(session.label)} — leaving MCP-over-near down")
                    mcpStatusHolder.setNearCarrier(
                        NearCarrierStatus(active = false, profileId = session.profileId, profileLabel = session.label),
                    )
                }
            }
        }
    }

    private fun httpForwardInfo(mcpPort: Int, tunneledPort: Int) = SshSessionManager.PortForwardInfo(
        ruleId = MCP_REVERSE_TUNNEL_RULE_ID,
        type = SshSessionManager.PortForwardType.REMOTE,
        bindAddress = "127.0.0.1",
        bindPort = mcpPort,
        targetHost = "127.0.0.1",
        // The tunneled-origin listener, NOT the device-trusted loopback binder (#mcp-backbone Stage 2).
        targetPort = tunneledPort,
        critical = true,
        selfHealOnBindFailure = true,
    )

    private fun httpsForwardInfo(httpsPort: Int, tunneledHttpsPort: Int) = SshSessionManager.PortForwardInfo(
        ruleId = MCP_HTTPS_REVERSE_TUNNEL_RULE_ID,
        type = SshSessionManager.PortForwardType.REMOTE,
        bindAddress = "127.0.0.1",
        bindPort = httpsPort,
        targetHost = "127.0.0.1",
        targetPort = tunneledHttpsPort,
        critical = false,
        selfHealOnBindFailure = true,
    )

    private companion object {
        const val MCP_REVERSE_TUNNEL_RULE_ID = "mcp-reverse-tunnel"
        const val MCP_HTTPS_REVERSE_TUNNEL_RULE_ID = "mcp-https-reverse-tunnel"
    }
}

internal fun nearForwardIsActive(
    appliedOk: Boolean,
    session: SshSessionManager.SessionState?,
    ruleId: String,
): Boolean = appliedOk && session?.activeForwards?.any { it.ruleId == ruleId } == true

internal fun buildMcpCarriersJson(
    mcpStatusHolder: McpStatusHolder,
    currentOrigin: String?,
): org.json.JSONObject = org.json.JSONObject().apply {
    put("servedVia", currentOrigin ?: org.json.JSONObject.NULL)
    put("tunnelEndpointUrl", mcpStatusHolder.tunnelEndpointUrl.value ?: org.json.JSONObject.NULL)
    put("httpsEndpointUrl", mcpStatusHolder.httpsEndpointUrl.value ?: org.json.JSONObject.NULL)
    val collision = mcpStatusHolder.wireguardCollision.value
    put("wireguardCollision", collision?.let { "${it.vpnInterface} @ ${it.address}" } ?: org.json.JSONObject.NULL)
    val near = mcpStatusHolder.nearCarrier.value
    put("near", org.json.JSONObject().apply {
        put("active", near.active)
        put("profileId", near.profileId ?: org.json.JSONObject.NULL)
        put("profileLabel", near.profileLabel ?: org.json.JSONObject.NULL)
        put("remotePort", if (near.active) near.remotePort else org.json.JSONObject.NULL)
        put("remoteHttpsPort", near.remoteHttpsPort ?: org.json.JSONObject.NULL)
    })
}

/** [McpNearCarrier.reconcile]'s decision, given the current [SshSessionManager] state — pure, so it's unit-testable without a coroutine scope. */
internal sealed interface NearCarrierDecision {
    data object NoProfileConfigured : NearCarrierDecision
    data class NoInteractiveSession(val profileId: String) : NearCarrierDecision
    data class AlreadyRiding(val session: SshSessionManager.SessionState) : NearCarrierDecision
    data class ShouldApplyTo(val session: SshSessionManager.SessionState) : NearCarrierDecision
}

/**
 * Which session (if any) should carry MCP for [profileId], given the live
 * [sessions] map and the session id a forward was last applied to
 * ([currentAppliedSessionId], to avoid redundant re-applies). Only an
 * **interactive** (non-headless) CONNECTED session for that profile
 * qualifies — deliberately excludes [McpTunnelManager]'s own headless
 * session for the same profileId (adb/guest-service forwarding), which this
 * carrier doesn't touch.
 */
internal fun decideNearCarrier(
    profileId: String?,
    sessions: Map<String, SshSessionManager.SessionState>,
    currentAppliedSessionId: String?,
): NearCarrierDecision {
    if (profileId.isNullOrBlank()) return NearCarrierDecision.NoProfileConfigured
    // Prefer staying on currentAppliedSessionId while it remains an eligible
    // CONNECTED session for profileId. Otherwise, when a second session earlier
    // in map iteration order finishes reconnecting alongside currentAppliedSessionId,
    // firstOrNull would hop back to the earlier session and trigger a self-heal
    // bind duel between the two sessions.
    val current = currentAppliedSessionId?.let { sessions[it] }
    if (current != null &&
        current.profileId == profileId &&
        !current.headless &&
        current.status == SshSessionManager.SessionState.Status.CONNECTED
    ) {
        return NearCarrierDecision.AlreadyRiding(current)
    }
    val session = sessions.values.firstOrNull {
        it.profileId == profileId &&
            !it.headless &&
            it.status == SshSessionManager.SessionState.Status.CONNECTED
    } ?: return NearCarrierDecision.NoInteractiveSession(profileId)
    return NearCarrierDecision.ShouldApplyTo(session)
}
