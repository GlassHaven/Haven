package sh.haven.app.agent

import android.util.Log
import kotlinx.coroutines.flow.firstOrNull
import sh.haven.core.data.db.entities.ConnectionProfile
import sh.haven.core.data.repository.ConnectionRepository
import sh.haven.core.data.repository.SshIdentityRepository
import sh.haven.core.data.repository.SshKeyRepository
import sh.haven.core.mcp.McpError
import sh.haven.core.ssh.ConnectionConfig
import sh.haven.core.ssh.ExecResult
import sh.haven.core.ssh.HostKeyResult
import sh.haven.core.ssh.isSshNetworkError
import sh.haven.core.ssh.HostKeyVerifier
import sh.haven.core.ssh.SshClient
import sh.haven.core.ssh.SshKeyExporter
import sh.haven.core.ssh.SshSessionManager
import sh.haven.core.fido.FidoAuthenticator
import javax.inject.Inject
import javax.inject.Singleton
import sh.haven.core.redact.LogRedact

/**
 * One-shot `command in, output out` execution on a saved SSH profile for the
 * `run_command` MCP tool (#367) — the automation-shaped verb (MacroDroid /
 * Tasker HTTP Request macros, cron-style agents) that the interactive
 * terminal tools (connect_profile → send_terminal_input → read_terminal_
 * snapshot) are the wrong shape for.
 *
 * Two paths, tried in order:
 *
 * 1. **Reuse**: the profile has a CONNECTED session (a live terminal tab or
 *    the MCP carrier) — multiplex an exec channel over that session. Also
 *    the only path for profiles whose credentials can't authenticate
 *    headlessly (FIDO2 hardware key, encrypted key): connect interactively
 *    first, then run_command rides the live connection.
 * 2. **Headless connect**: a fresh throwaway [SshClient], resolved with the
 *    same non-interactive credential rules as the MCP-tunnel carrier
 *    ([HeadlessSshAuth]), fail-closed TOFU (an unknown or changed host key
 *    is refused, never silently trusted — trust is established by
 *    connecting the profile interactively once, #5), exec, disconnect.
 *
 * Not covered (v1): port-knock/SPA-guarded profiles and tunnel-routed
 * profiles on the headless path — connect those interactively and let the
 * reuse path serve them.
 */
@Singleton
class HeadlessSshExec @Inject constructor(
    private val connectionRepository: ConnectionRepository,
    private val sshSessionManager: SshSessionManager,
    private val sshKeyRepository: SshKeyRepository,
    private val sshIdentityRepository: SshIdentityRepository,
    private val hostKeyVerifier: HostKeyVerifier,
    private val hostRediscovery: sh.haven.feature.connections.HostRediscovery,
    // SK key on the profile's own auth must work on the headless exec path too
    // (#732); default null keeps explicit test constructions unchanged.
    private val fidoAuthenticator: FidoAuthenticator? = null,
    // Security-chip keys sign via the Keystore + biometric ceremony; same
    // default-null convention as fidoAuthenticator.
    private val keystoreSshKeySigner: sh.haven.core.ssh.KeystoreSshKeySigner? = null,
    // #777: honour SOCKS/HTTP proxy and tunnel routing on headless exec too;
    // default null keeps existing unit-test constructors unchanged.
    private val tunnelResolver: sh.haven.core.tunnel.TunnelResolver? = null,
    private val preferencesRepository: sh.haven.core.data.preferences.UserPreferencesRepository? = null,
    private val portForwardRepository: sh.haven.core.data.repository.PortForwardRepository? = null,
) {
    private val defaultClientFactory: () -> sh.haven.core.ssh.SshConnection = {
        SshClient().apply {
            fidoAuthenticator = this@HeadlessSshExec.fidoAuthenticator
            hardwareKeySigner = this@HeadlessSshExec.keystoreSshKeySigner
        }
    }

    /** Test seam — unit tests swap this to avoid opening real sockets. */
    internal var clientFactory: () -> sh.haven.core.ssh.SshConnection = defaultClientFactory

    data class Outcome(val exec: ExecResult, val reusedLiveConnection: Boolean)

    data class HeadlessSessionOutcome(
        val sessionId: String,
        val reused: Boolean,
        val tunnelOnly: Boolean = false,
        val activeForwards: Int = 0,
    )

    /**
     * Establish or reuse a persistent, process-scoped interactive SSH terminal
     * session when no UI collector is mounted (`AgentUiCommandBus.hasSubscribers == false`,
     * e.g. when "Hide from recent apps" finished `MainActivity`, #1015).
     *
     * Registers the session in [SshSessionManager] and opens its PTY shell via
     * [SshSessionManager.openShellAndAwaitReady], which attaches the app-scoped
     * `SshTerminalEmulatorOwner` and `TerminalSessionRegistry` automatically so
     * `list_sessions`, `send_terminal_input`, and `read_terminal_snapshot` work
     * immediately without an Activity. If the profile requires UI interaction
     * (non-SSH transport, Mosh/ET, jump host, knock/SPA, missing/interactive
     * credentials, or untrusted host key), throws [McpError] with `no_ui_consumer`.
     */
    suspend fun connectTerminalSession(
        profileId: String,
        sessionName: String? = null,
    ): HeadlessSessionOutcome {
        val stored = connectionRepository.getById(profileId)
            ?: throw McpError(-32602, "Unknown connection profile: $profileId (see list_connections)")
        if (!stored.isSsh || stored.useMosh || stored.useEternalTerminal) {
            val kind = when {
                stored.useMosh -> "MOSH"
                stored.useEternalTerminal -> "ET"
                else -> stored.connectionType
            }
            throw McpError(
                -32001,
                "no_ui_consumer: Haven's UI activity is not running (for example when 'Hide from recent apps' " +
                    "dismissed the task), and '${stored.label}' ($kind) requires the UI to connect. " +
                    "Open Haven or disable 'Hide from recent apps' in Settings -> Security.",
            )
        }
        if (stored.jumpProfileId != null ||
            !stored.portKnockSequence.isNullOrBlank() ||
            (!stored.spaKey.isNullOrBlank() && !stored.spaAccessSpec.isNullOrBlank())
        ) {
            throw McpError(
                -32001,
                "no_ui_consumer: Haven's UI activity is not running, and '${stored.label}' uses a jump host " +
                    "or pre-connect knock/SPA gate that requires the UI connect orchestrator. " +
                    "Open Haven or disable 'Hide from recent apps' in Settings -> Security.",
            )
        }

        val liveSessions = sshSessionManager.getSessionsForProfile(profileId)
            .filter { it.status == SshSessionManager.SessionState.Status.CONNECTED }
        if (sessionName == null && liveSessions.isNotEmpty()) {
            val live = liveSessions.first()
            return HeadlessSessionOutcome(
                sessionId = live.sessionId,
                reused = true,
                tunnelOnly = stored.tunnelOnly,
                activeForwards = live.activeForwards.size,
            )
        }
        if (sessionName != null) {
            val wanted = sh.haven.core.ssh.SessionManager.sanitizeSessionName(sessionName)
            liveSessions.firstOrNull { s ->
                s.chosenSessionName?.let(sh.haven.core.ssh.SessionManager::sanitizeSessionName) == wanted &&
                    sshSessionManager.isLiveTerminal(s.sessionId)
            }?.let {
                return HeadlessSessionOutcome(
                    sessionId = it.sessionId,
                    reused = true,
                    tunnelOnly = stored.tunnelOnly,
                    activeForwards = it.activeForwards.size,
                )
            }
        }

        val profile = sshIdentityRepository.applyTo(stored)
        val auth = HeadlessSshAuth.resolve(profile, sshKeyRepository)
            ?: throw McpError(
                -32001,
                "no_ui_consumer: Haven's UI activity is not running, and '${profile.label}' requires an " +
                    "interactive credential prompt (password, passphrase, FIDO2 touch, or biometric key). " +
                    "Open Haven or disable 'Hide from recent apps' in Settings -> Security.",
            )

        val remoteCmd = profile.remoteCommand?.takeIf { it.isNotBlank() }
        val config = ConnectionConfig(
            host = profile.host,
            port = profile.port,
            username = profile.username,
            authMethod = auth,
            sshOptions = sh.haven.core.ssh.SshCryptoPolicy.effectiveOptions(
                profile.sshOptions,
                preferencesRepository,
            ),
            forwardAgent = profile.forwardAgent,
            displayName = profile.label,
            remoteCommand = remoteCmd,
            requestPty = profile.requestPty,
            addressFamily = ConnectionConfig.AddressFamily.valueOf(profile.addressFamilyEnum.name),
            bindAddress = profile.bindAddress,
            reconnectPolicy = ConnectionConfig.ReconnectPolicy(autoReconnect = profile.autoReconnect),
        )
        val client = if (clientFactory === defaultClientFactory) {
            sh.haven.core.ssh.SshConnectionFactory.create(config).apply {
                fidoAuthenticator = this@HeadlessSshExec.fidoAuthenticator
                hardwareKeySigner = this@HeadlessSshExec.keystoreSshKeySigner
            }
        } else {
            clientFactory()
        }
        val proxy = tunnelResolver?.havenProxy(profile)
        suspend fun verifyHeadlessHostKey(entry: sh.haven.core.ssh.KnownHostEntry) {
            when (hostKeyVerifier.verify(entry)) {
                is HostKeyResult.Trusted -> { /* ok */ }
                is HostKeyResult.NewHost -> throw McpError(
                    -32001,
                    "no_ui_consumer: Unknown host key for '${profile.label}' — refusing headless TOFU while Haven's UI " +
                        "is closed. Open Haven and connect the profile interactively once to trust the host.",
                )
                is HostKeyResult.KeyChanged -> throw McpError(
                    -32603,
                    "HOST KEY CHANGED for '${profile.label}' — refusing (possible MITM). " +
                        "Reconnect interactively in Haven to review the new key.",
                )
            }
        }

        var effectiveConfig = config
        var verifiedInKex = false
        val hostKeyEntry = try {
            client.connect(
                config,
                proxy = proxy,
                trustedHostCaKeys = hostKeyVerifier.trustedHostCaKeys(),
                hostKeyGate = { entry ->
                    verifyHeadlessHostKey(entry)
                    verifiedInKex = true
                },
            )
        } catch (e: McpError) {
            runCatching { client.disconnect() }
            throw e
        } catch (e: Exception) {
            val newHost = if (e.isSshNetworkError()) {
                runCatching { hostRediscovery.rediscover(profile) }.getOrNull()
            } else null
            if (newHost == null) {
                runCatching { client.disconnect() }
                throw McpError(-32603, "Connect to '${profile.label}' failed: ${e.message ?: e.cause?.message ?: e.javaClass.simpleName}")
            }
            Log.i(TAG, "'${LogRedact.of(profile.label)}' host rediscovered ${LogRedact.of(profile.host)} → ${LogRedact.of(newHost)} — retrying")
            effectiveConfig = config.copy(host = newHost)
            try {
                client.connect(
                    effectiveConfig,
                    proxy = proxy,
                    trustedHostCaKeys = hostKeyVerifier.trustedHostCaKeys(),
                    hostKeyGate = { entry ->
                        verifyHeadlessHostKey(entry)
                        verifiedInKex = true
                    },
                )
            } catch (e2: McpError) {
                runCatching { client.disconnect() }
                throw e2
            } catch (e2: Exception) {
                runCatching { client.disconnect() }
                throw McpError(-32603, "Connect to '${profile.label}' failed after host rediscovery ($newHost): ${e2.message ?: e2.javaClass.simpleName}")
            }
        }
        if (!verifiedInKex && hostKeyEntry != null) {
            try {
                verifyHeadlessHostKey(hostKeyEntry)
            } catch (e: Throwable) {
                runCatching { client.disconnect() }
                throw e
            }
        }

        val sessionMgr = resolveHeadlessSessionManager(profile)
        val sessionCmdOverride = preferencesRepository?.sessionCommandOverride?.firstOrNull()
        val sessionId = sshSessionManager.registerSession(profile.id, profile.label, client)
        try {
            sshSessionManager.storeConnectionConfig(
                sessionId = sessionId,
                config = effectiveConfig,
                sessionMgr = sessionMgr,
                sessionCommandOverride = sessionCmdOverride,
                postLoginCommand = profile.postLoginCommand,
                postLoginBeforeSessionManager = profile.postLoginBeforeSessionManager,
                remoteCommand = effectiveConfig.remoteCommand,
                requestPty = effectiveConfig.requestPty,
            )
            if (!profile.tunnelOnly) {
                val chosen = sessionName
                    ?: profile.lastSessionName?.split("|")?.firstOrNull()?.takeIf { it.isNotBlank() }
                    ?: profile.label.takeIf { sessionMgr != sh.haven.core.ssh.SessionManager.NONE }
                if (chosen != null && sessionMgr != sh.haven.core.ssh.SessionManager.NONE) {
                    sshSessionManager.setChosenSessionName(sessionId, chosen)
                }
                val outcome = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    sshSessionManager.openShellAndAwaitReady(sessionId)
                }
                when (outcome) {
                    is sh.haven.core.ssh.ShellOutcome.Ready -> { /* proceed to port forwards + CONNECTED */ }
                    is sh.haven.core.ssh.ShellOutcome.ShellClosed -> {
                        sshSessionManager.removeSession(sessionId)
                        runCatching { client.disconnect() }
                        throw McpError(
                            -32603,
                            "Remote shell closed immediately (exit ${outcome.exitStatus}) on '${profile.label}'",
                        )
                    }
                    is sh.haven.core.ssh.ShellOutcome.Failed -> {
                        sshSessionManager.removeSession(sessionId)
                        runCatching { client.disconnect() }
                        throw McpError(
                            -32603,
                            "Failed to open remote shell on '${profile.label}': ${outcome.reason}",
                        )
                    }
                }
            }
            val activeForwards = applyHeadlessPortForwards(sessionId, profile)
            sshSessionManager.updateStatus(sessionId, SshSessionManager.SessionState.Status.CONNECTED)
            if (!profile.ephemeral) {
                runCatching { connectionRepository.markConnected(profile.id) }
            }
            return HeadlessSessionOutcome(
                sessionId = sessionId,
                reused = false,
                tunnelOnly = profile.tunnelOnly,
                activeForwards = activeForwards,
            )
        } catch (e: McpError) {
            throw e
        } catch (e: Exception) {
            sshSessionManager.removeSession(sessionId)
            runCatching { client.disconnect() }
            throw McpError(-32603, "Failed to start SSH session for '${profile.label}': ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private suspend fun applyHeadlessPortForwards(
        sessionId: String,
        profile: ConnectionProfile,
    ): Int {
        val repo = portForwardRepository ?: return 0
        val mcpEndpointId = preferencesRepository?.mcpTunnelEndpointProfileId?.firstOrNull()
        val rules = repo.getEnabledForProfile(profile.id)
            .filterNot { rule ->
                mcpEndpointId == profile.id &&
                    rule.type == sh.haven.core.data.db.entities.PortForwardRule.Type.REMOTE &&
                    rule.bindPort == McpTools.MCP_REVERSE_TUNNEL_PORT &&
                    rule.targetPort == McpTools.MCP_REVERSE_TUNNEL_PORT &&
                    rule.targetHost == "127.0.0.1"
            }
        if (rules.isEmpty()) return 0
        val forwards = rules.map { rule ->
            SshSessionManager.PortForwardInfo(
                ruleId = rule.id,
                type = when (rule.type) {
                    sh.haven.core.data.db.entities.PortForwardRule.Type.LOCAL -> SshSessionManager.PortForwardType.LOCAL
                    sh.haven.core.data.db.entities.PortForwardRule.Type.REMOTE -> SshSessionManager.PortForwardType.REMOTE
                    sh.haven.core.data.db.entities.PortForwardRule.Type.DYNAMIC -> SshSessionManager.PortForwardType.DYNAMIC
                },
                bindAddress = rule.bindAddress,
                bindPort = rule.bindPort,
                targetHost = rule.targetHost,
                targetPort = rule.targetPort,
            )
        }
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            sshSessionManager.applyPortForwards(sessionId, forwards)
        }
        return sshSessionManager.getSession(sessionId)?.activeForwards?.size
            ?.takeIf { it > 0 } ?: forwards.size
    }

    private suspend fun resolveHeadlessSessionManager(profile: ConnectionProfile): sh.haven.core.ssh.SessionManager {
        val override = profile.sessionManager
        if (!override.isNullOrBlank()) {
            try {
                return sh.haven.core.ssh.SessionManager.valueOf(override)
            } catch (_: IllegalArgumentException) {}
        }
        val pref = preferencesRepository?.sessionManager?.firstOrNull()
            ?: return sh.haven.core.ssh.SessionManager.NONE
        return runCatching { sh.haven.core.ssh.SessionManager.valueOf(pref.name) }
            .getOrDefault(sh.haven.core.ssh.SessionManager.NONE)
    }

    /**
     * Run [command] on [profileId], bounded by [timeoutMs] (a timeout
     * force-closes the exec channel and returns the partial output with
     * `timedOut = true` rather than failing). Throws [McpError] with an
     * actionable message on every non-exec failure.
     */
    suspend fun run(profileId: String, command: String, timeoutMs: Long): Outcome {
        val stored = connectionRepository.getById(profileId)
            ?: throw McpError(-32602, "Unknown connection profile: $profileId (see list_connections)")
        if (!stored.isSsh) {
            throw McpError(-32602, "Profile '${stored.label}' is ${stored.connectionType}, not SSH — run_command needs an SSH profile")
        }

        sshSessionManager.getSshClientForProfile(profileId)?.let { live ->
            try {
                return Outcome(live.execCommand(command, timeoutMs), reusedLiveConnection = true)
            } catch (e: IllegalStateException) {
                // "Not connected": the session status raced the transport
                // (e.g. a mosh session whose bootstrap SSH client is gone).
                // Fall through to a fresh headless connect.
                Log.i(TAG, "Live client for '${LogRedact.of(stored.label)}' not usable (${e.message}) — trying headless connect")
            }
        }

        val profile = sshIdentityRepository.applyTo(stored)
        val auth = HeadlessSshAuth.resolve(profile, sshKeyRepository)
            ?: throw McpError(
                -32603,
                "Profile '${profile.label}' has no headless-usable credential (needs a stored password, an " +
                    "unencrypted software key, or an encrypted key with a saved passphrase). Connect it in Haven first — run_command reuses a live connection.",
            )
        val config = ConnectionConfig(
            host = profile.host,
            port = profile.port,
            username = profile.username,
            authMethod = auth,
            sshOptions = sh.haven.core.ssh.SshCryptoPolicy.effectiveOptions(
                profile.sshOptions,
                preferencesRepository,
            ),
            addressFamily = ConnectionConfig.AddressFamily.valueOf(profile.addressFamilyEnum.name),
            bindAddress = profile.bindAddress,
            reconnectPolicy = ConnectionConfig.ReconnectPolicy(autoReconnect = false),
        )
        val client = if (clientFactory === defaultClientFactory) {
            sh.haven.core.ssh.SshConnectionFactory.create(config).apply {
                fidoAuthenticator = this@HeadlessSshExec.fidoAuthenticator
                hardwareKeySigner = this@HeadlessSshExec.keystoreSshKeySigner
            }
        } else {
            clientFactory()
        }
        val proxy = tunnelResolver?.havenProxy(profile)
        suspend fun verifyHeadlessHostKey(entry: sh.haven.core.ssh.KnownHostEntry) {
            when (hostKeyVerifier.verify(entry)) {
                is HostKeyResult.Trusted -> { /* ok */ }
                is HostKeyResult.NewHost -> throw McpError(
                    -32603,
                    "Unknown host key for '${profile.label}' — refusing (fail-closed TOFU). " +
                        "Connect the profile interactively once to trust the host, then retry.",
                )
                is HostKeyResult.KeyChanged -> throw McpError(
                    -32603,
                    "HOST KEY CHANGED for '${profile.label}' — refusing (possible MITM). " +
                        "Reconnect interactively in Haven to review the new key.",
                )
            }
        }
        try {
            var verifiedInKex = false
            val hostKeyEntry = try {
                client.connect(
                    config,
                    proxy = proxy,
                    trustedHostCaKeys = hostKeyVerifier.trustedHostCaKeys(),
                    hostKeyGate = { entry ->
                        verifyHeadlessHostKey(entry)
                        verifiedInKex = true
                    },
                )
            } catch (e: McpError) {
                throw e
            } catch (e: Exception) {
                // #376: a network failure on a private address may just mean
                // DHCP moved the device — follow its host key once, so
                // automations (MacroDroid run_command against a hotspot
                // client) survive address rotation without macro changes.
                val newHost = if (e.isSshNetworkError()) {
                    runCatching { hostRediscovery.rediscover(profile) }.getOrNull()
                } else null
                if (newHost == null) {
                    throw McpError(-32603, "Connect to '${profile.label}' failed: ${e.message ?: e.cause?.message ?: e.javaClass.simpleName}")
                }
                Log.i(TAG, "'${LogRedact.of(profile.label)}' host rediscovered ${LogRedact.of(profile.host)} → ${LogRedact.of(newHost)} — retrying")
                try {
                    client.connect(
                        config.copy(host = newHost),
                        proxy = proxy,
                        trustedHostCaKeys = hostKeyVerifier.trustedHostCaKeys(),
                        hostKeyGate = { entry ->
                            verifyHeadlessHostKey(entry)
                            verifiedInKex = true
                        },
                    )
                } catch (e2: McpError) {
                    throw e2
                } catch (e2: Exception) {
                    throw McpError(-32603, "Connect to '${profile.label}' failed after host rediscovery ($newHost): ${e2.message ?: e2.javaClass.simpleName}")
                }
            }
            if (!verifiedInKex && hostKeyEntry != null) {
                verifyHeadlessHostKey(hostKeyEntry)
            }
            return Outcome(client.execCommand(command, timeoutMs), reusedLiveConnection = false)
        } finally {
            runCatching { client.disconnect() }
        }
    }

    private companion object {
        const val TAG = "HeadlessSshExec"
    }
}

/**
 * Resolve a non-interactive [ConnectionConfig.AuthMethod] for a profile, or
 * null if authenticating would require a UI prompt (encrypted key with no saved
 * passphrase, biometric-protected key, FIDO2 hardware key, security-chip key,
 * or no stored credential at all). Encrypted software keys whose passphrase has
 * been saved in [SshKeyRepository.getStoredPassphrase] (#290/#1015) are accepted
 * headlessly unless `biometricProtected` is set on the key.
 *
 * Shared by [HeadlessSshExec] and [McpTunnelManager] so the two headless
 * connectors can never drift on what counts as a usable credential.
 */
internal object HeadlessSshAuth {
    private const val OPENKEYCHAIN_KEY_TYPE = "openkeychain"

    private suspend fun resolveExplicitKey(
        keyId: String,
        sshKeyRepository: SshKeyRepository,
    ): ConnectionConfig.AuthMethod.PrivateKey? {
        val key = sshKeyRepository.getById(keyId) ?: return null
        // Hardware-resident, biometric-gated, FIDO2 (`sk-`), and external-app
        // keys require a foreground biometric/touch/IPC ceremony that a
        // headless connect cannot guarantee.
        if (key.biometricProtected ||
            key.hardwareAlias != null ||
            key.keyType.startsWith("sk-") ||
            key.keyType == OPENKEYCHAIN_KEY_TYPE
        ) return null
        val storedPassphrase = if (key.isEncrypted) {
            sshKeyRepository.getStoredPassphrase(keyId)?.takeIf { it.isNotEmpty() } ?: return null
        } else {
            null
        }
        val keyBytes = sshKeyRepository.getDecryptedKeyBytes(keyId) ?: return null
        val certBytes = sshKeyRepository.getCertificateBytes(keyId)
        return ConnectionConfig.AuthMethod.PrivateKey(
            // Encrypted keys are already stored as an OpenSSH PEM envelope;
            // pass verbatim so JSch/sshlib decrypts with storedPassphrase (#1015).
            keyBytes = if (key.isEncrypted) keyBytes else SshKeyExporter.toPem(keyBytes, key.keyType),
            passphrase = storedPassphrase?.toCharArray() ?: CharArray(0),
            certificateBytes = certBytes,
        )
    }

    private suspend fun resolveAutoOfferedKeys(
        sshKeyRepository: SshKeyRepository,
    ): ConnectionConfig.AuthMethod.PrivateKeys? {
        val entries = sshKeyRepository.getAllDecrypted()
            .filter {
                !it.biometricProtected &&
                    !it.keyType.startsWith("sk-") &&
                    it.keyType != OPENKEYCHAIN_KEY_TYPE &&
                    it.hardwareAlias == null &&
                    it.enabledForAuth
            }
            .mapNotNull { key ->
                if (key.isEncrypted) {
                    val stored = sshKeyRepository.getStoredPassphrase(key.id)
                        ?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    ConnectionConfig.AuthMethod.PrivateKeys.KeyEntry(
                        label = key.label,
                        keyBytes = key.privateKeyBytes,
                        certificateBytes = key.certificateBytes,
                        passphrase = stored.toByteArray(Charsets.UTF_8),
                    )
                } else {
                    ConnectionConfig.AuthMethod.PrivateKeys.KeyEntry(
                        label = key.label,
                        keyBytes = SshKeyExporter.toPem(key.privateKeyBytes, key.keyType),
                        certificateBytes = key.certificateBytes, // CA-only servers (#185)
                    )
                }
            }
        return if (entries.isNotEmpty()) ConnectionConfig.AuthMethod.PrivateKeys(keys = entries) else null
    }

    suspend fun resolve(
        profile: ConnectionProfile,
        sshKeyRepository: SshKeyRepository,
    ): ConnectionConfig.AuthMethod? {
        if (profile.ignoreSavedKeys) {
            val password = profile.sshPassword
            return if (!password.isNullOrEmpty()) ConnectionConfig.AuthMethod.Password(password) else null
        }

        val specs = ConnectionProfile.AuthMethodSpec.parseList(profile.authMethods)
        if (specs.any {
                it is ConnectionProfile.AuthMethodSpec.AnyHardwareKey ||
                    it is ConnectionProfile.AuthMethodSpec.KeyboardInteractive ||
                    it is ConnectionProfile.AuthMethodSpec.Totp
            }
        ) {
            return null
        }
        if (specs.size > 1) {
            val methods = mutableListOf<ConnectionConfig.AuthMethod>()
            for (spec in specs) {
                val resolved = when (spec) {
                    is ConnectionProfile.AuthMethodSpec.Key ->
                        if (spec.keyId != null) resolveExplicitKey(spec.keyId!!, sshKeyRepository)
                        else resolveAutoOfferedKeys(sshKeyRepository)
                    is ConnectionProfile.AuthMethodSpec.Password ->
                        profile.sshPassword?.takeIf { it.isNotEmpty() }
                            ?.let { ConnectionConfig.AuthMethod.Password(it) }
                    else -> null
                } ?: return null
                methods += resolved
            }
            return ConnectionConfig.AuthMethod.Multi(methods)
        }

        val explicitKeyId = profile.keyId
            ?: (specs.singleOrNull() as? ConnectionProfile.AuthMethodSpec.Key)?.keyId
        if (explicitKeyId != null) {
            return resolveExplicitKey(explicitKeyId, sshKeyRepository)
        }
        if (specs.singleOrNull() is ConnectionProfile.AuthMethodSpec.Key) {
            return resolveAutoOfferedKeys(sshKeyRepository)
        }

        // No explicit key — try stored unencrypted (or saved-passphrase encrypted),
        // non-biometric, non-FIDO, non-hardware, auto-auth-enabled keys.
        resolveAutoOfferedKeys(sshKeyRepository)?.let { return it }

        val password = profile.sshPassword
        if (!password.isNullOrEmpty()) {
            return ConnectionConfig.AuthMethod.Password(password)
        }
        return null
    }
}
