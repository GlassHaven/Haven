package sh.haven.feature.connections

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import sh.haven.core.data.db.entities.ConnectionProfile
import sh.haven.core.data.db.entities.PortForwardRule
import sh.haven.core.data.db.entities.SshKey
import sh.haven.core.data.preferences.TerminalScheme
import sh.haven.core.data.preferences.UserPreferencesRepository
import sh.haven.core.data.db.entities.ConnectionLog
import sh.haven.core.data.repository.DecryptedKeys
import sh.haven.core.data.repository.KeyMaterial
import sh.haven.core.data.repository.KeyUnlockDeclinedException
import sh.haven.core.data.repository.ConnectionLogRepository
import sh.haven.core.data.repository.ConnectionRepository
import sh.haven.core.data.repository.PortForwardRepository
import sh.haven.core.data.repository.SshKeyRepository
import sh.haven.core.ssh.ConnectionConfig
import sh.haven.core.ssh.HardwareKeyInvalidatedException
import sh.haven.core.ssh.HardwareKeySignDeclinedException
import sh.haven.core.ssh.KeystoreSshKeySigner
import sh.haven.core.ssh.OpenKeychainClientFactory
import sh.haven.core.ssh.openkeychain.OpenKeychainKeyData
import sh.haven.core.ssh.HostKeyAuthFailure
import sh.haven.core.ssh.HostKeyResult
import sh.haven.core.ssh.isSshNetworkError
import sh.haven.core.ssh.LegacyHostKeyFallback
import sh.haven.core.ssh.HostKeyVerifier
import sh.haven.core.ssh.KeyboardInteractiveChallenge
import sh.haven.core.ssh.KeyboardInteractivePrompter
import sh.haven.core.ssh.isSavablePasswordPrompt
import sh.haven.core.ssh.KnownHostEntry
import sh.haven.core.ssh.SshClient
import sh.haven.core.ssh.SshConnection
import sh.haven.core.ssh.SshConnectionFactory
import sh.haven.core.ssh.sshEngineFromOptionsText
import sh.haven.core.ssh.SshConnectionService
import sh.haven.core.ssh.SshKeyExporter
import sh.haven.core.ssh.SessionManager
import sh.haven.core.ssh.killCommandOn
import sh.haven.core.ssh.listCommandOn
import sh.haven.core.session.SessionManagerRegistry
import sh.haven.core.ssh.SshSessionManager
import sh.haven.core.ssh.SshVerboseLogger
import sh.haven.core.data.db.entities.KnownHost
import sh.haven.core.mosh.MoshSessionManager
import sh.haven.core.et.EtSessionManager
import sh.haven.core.fido.FidoAuthenticator
import sh.haven.core.fido.FidoTouchPrompt
import sh.haven.core.local.LocalSessionManager
import sh.haven.core.rclone.RcloneClient
import sh.haven.core.rclone.RcloneSessionManager
import sh.haven.core.mail.MailConnectParams
import sh.haven.core.mail.MailEngine
import sh.haven.core.mail.MailException
import sh.haven.core.mail.MailSessionManager
import sh.haven.core.openai.OpenAiConnectParams
import sh.haven.core.openai.OpenAiSessionManager
import sh.haven.core.security.Totp
import sh.haven.core.reticulum.DiscoveredDestination
import sh.haven.core.reticulum.ReticulumSessionManager
import sh.haven.core.reticulum.ReticulumIdentityImport
import sh.haven.core.reticulum.ReticulumTransport
import sh.haven.core.knock.KnockResult
import sh.haven.core.knock.KnockSequence
import sh.haven.core.knock.PortKnocker
import sh.haven.core.spa.SpaConfig
import sh.haven.core.spa.SpaResult
import sh.haven.core.security.CredentialEncryption
import sh.haven.feature.connections.R
import sh.haven.core.smb.SmbSessionManager
import sh.haven.core.stepca.CertRenewalGate
import android.util.Log
import sh.haven.core.ssh.HavenProxy
import java.io.File
import javax.inject.Inject
import sh.haven.core.redact.LogRedact

private const val TAG = "ConnectionsVM"

/**
 * Consecutive #421 auto-reconnects allowed before Haven stops trying. Each one
 * costs an SSH connect and a new mosh-server on the host, so an unreachable
 * server must not be retried forever — after this the session stays down and
 * the user reconnects when they know the server is back.
 */
internal const val MOSH_RECONNECT_MAX_ATTEMPTS = 3

/** Linear backoff between those attempts (0s, 30s, 60s). */
internal const val MOSH_RECONNECT_BACKOFF_MS = 30_000L

/**
 * Quiet period after which a profile's attempt counter resets. Longer than the
 * escalation threshold plus a couple of backoffs, so a session that genuinely
 * came back and ran for a while is treated as recovered rather than as another
 * failure in the same streak.
 */
internal const val MOSH_RECONNECT_RESET_MS = 10 * 60_000L

/** Outcome of the #421 reconnect policy: whether to retry, and after how long. */
internal data class MoshReconnectDecision(
    val reconnect: Boolean,
    val backoffMs: Long,
    val attempt: Int,
)

/**
 * Decide whether a died mosh session should be reconnected (#421).
 *
 * [attempts] is how many consecutive auto-reconnects this profile has already
 * had, [lastAttemptMs] when the last one was. A streak older than
 * [MOSH_RECONNECT_RESET_MS] is not a streak — the session recovered and later
 * failed for its own reasons — so the count starts over. Pure so the give-up
 * rule is tested directly: the whole point of this policy is that it *stops*,
 * and a policy that silently never stops looks identical in a passing test.
 */
internal fun decideMoshReconnect(
    attempts: Int,
    lastAttemptMs: Long,
    nowMs: Long,
): MoshReconnectDecision {
    val streak = if (nowMs - lastAttemptMs > MOSH_RECONNECT_RESET_MS) 0 else attempts
    if (streak >= MOSH_RECONNECT_MAX_ATTEMPTS) {
        return MoshReconnectDecision(reconnect = false, backoffMs = 0, attempt = streak)
    }
    return MoshReconnectDecision(
        reconnect = true,
        backoffMs = MOSH_RECONNECT_BACKOFF_MS * streak,
        attempt = streak + 1,
    )
}

/**
 * True when [profile] would offer an SSH key during auth: it has an explicit
 * key or a Key element in its auth chain, and keys aren't force-disabled.
 * Used to decide whether a jump-host connect may borrow the profile's saved
 * login password (#381).
 */
internal fun profileUsesKeyAuth(profile: ConnectionProfile): Boolean =
    !profile.ignoreSavedKeys && (
        profile.keyId != null ||
            profile.authMethodSpecs.any { it is ConnectionProfile.AuthMethodSpec.Key }
        )

/**
 * The password value a jump-host connect threads into `resolveAuthMethods`.
 * `resolveAuthMethods` reuses this both as the password-auth password AND as
 * the passphrase for an encrypted key, so the choice matters:
 *  - A caller-supplied password (explicit SSH-side jump chain) always wins.
 *  - #121: a PASSWORD-auth jump borrows the profile's saved sshPassword when
 *    the auto-connect caller passed none, so password jumps still succeed.
 *  - #381: a KEY-auth jump must NOT borrow it — the saved *login* password
 *    would be handed to a passphrase-protected key as its passphrase, so the
 *    key can't decrypt and is never offered (fails "publickey" on the jump leg
 *    while a direct connect, which passes "", works). Return "" so the key
 *    resolves via its stored passphrase, exactly like a direct connect.
 */
internal fun jumpConnectPassword(
    typedPassword: String,
    jumpUsesKeyAuth: Boolean,
    savedSshPassword: String?,
): String = when {
    typedPassword.isNotEmpty() -> typedPassword
    jumpUsesKeyAuth -> ""
    else -> savedSshPassword ?: ""
}

/**
 * How long a host-key accept/reject prompt waits for an on-screen tap before
 * giving up. Without a bound, a prompt raised while Connections isn't the
 * composed/visible screen (a background reconnect, an MCP-triggered
 * connect_profile) blocks the connect forever with no error and no further
 * log output — reproduced live via a USB-drive-VM profile hanging 5+ minutes.
 */
private const val HOST_KEY_PROMPT_TIMEOUT_MS = 90_000L

/**
 * Port the MCP server binds (first free in 8730..8739). The reverse-tunnel
 * rule maps this 1:1 so an MCP client on the SSH server reaches Haven at
 * `http://127.0.0.1:8730/mcp`.
 */
private const val MCP_REVERSE_TUNNEL_PORT = 8730

/** Unified connection status that maps both SSH and Reticulum states. */
enum class ProfileStatus { CONNECTING, CONNECTED, RECONNECTING, DISCONNECTED, ERROR }

/**
 * How a connection exposes Haven's MCP server to its sessions. INTERACTIVE = a
 * per-connection reverse-tunnel rule (rides the user's own sessions); HEADLESS
 * = the designated always-on endpoint (a dedicated self-healing tunnel).
 * Absence from the [ConnectionsViewModel.mcpExposure] map = not exposed.
 */
enum class McpExposureKind { INTERACTIVE, HEADLESS }

data class GroupLaunchState(
    val groupId: String,
    val total: Int,
    val completed: Int,
    val succeeded: Int,
    val skipped: Int,
    val connectingIds: Set<String>,
)

@HiltViewModel
class ConnectionsViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val repository: ConnectionRepository,
    private val agentActivityHolder: sh.haven.core.data.agent.AgentActivityHolder,
    private val connectionGroupDao: sh.haven.core.data.db.ConnectionGroupDao,
    private val sshIdentityRepository: sh.haven.core.data.repository.SshIdentityRepository,
    private val portForwardRepository: PortForwardRepository,
    private val sshSessionManager: SshSessionManager,
    private val backgroundDisconnectDetector: sh.haven.core.ssh.BackgroundDisconnectDetector,
    private val sshSessionAttacher: sh.haven.core.ssh.SshSessionAttacher,
    private val reticulumSessionManager: ReticulumSessionManager,
    private val moshSessionManager: MoshSessionManager,
    private val etSessionManager: EtSessionManager,
    private val btSerialSessionManager: sh.haven.core.btserial.BtSerialSessionManager,
    private val bleSerialSessionManager: sh.haven.core.bleserial.BleSerialSessionManager,
    private val usbSerialSessionManager: sh.haven.core.usbserial.UsbSerialSessionManager,
    private val telnetSessionManager: sh.haven.core.telnet.TelnetSessionManager,
    private val usbBroker: sh.haven.core.usb.UsbBroker,
    private val reticulumTransport: ReticulumTransport,
    private val reticulumForwardServer: sh.haven.core.reticulum.ReticulumForwardServer,
    private val smbSessionManager: SmbSessionManager,
    private val rcloneSessionManager: RcloneSessionManager,
    private val rcloneClient: RcloneClient,
    private val mailSessionManager: MailSessionManager,
    private val openAiSessionManager: OpenAiSessionManager,
    private val aiRouteRegistry: sh.haven.core.openai.AiRouteRegistry,
    private val fidoAuthenticator: FidoAuthenticator,
    /** Security-chip SSH keys sign through the Keystore + biometric ceremony. */
    private val keystoreSshKeySigner: KeystoreSshKeySigner,
    private val localSessionManager: LocalSessionManager,
    private val umlGuestManager: sh.haven.core.local.uml.UmlGuestManager,
    private val sessionManagerRegistry: SessionManagerRegistry,
    private val sshKeyRepository: SshKeyRepository,
    private val totpSecretRepository: sh.haven.core.data.repository.TotpSecretRepository,
    private val preferencesRepository: UserPreferencesRepository,
    private val hostKeyVerifier: HostKeyVerifier,
    private val connectionLogRepository: ConnectionLogRepository,
    private val tunnelResolver: sh.haven.core.tunnel.TunnelResolver,
    private val portKnocker: PortKnocker,
    private val spaSender: sh.haven.core.spa.SpaSender,
    private val tunnelConfigRepository: sh.haven.core.data.repository.TunnelConfigRepository,
    private val certRenewalGate: CertRenewalGate,
    private val agentUiCommandBus: sh.haven.core.data.agent.AgentUiCommandBus,
    private val desktopSessionRegistry: sh.haven.core.data.desktop.DesktopSessionRegistry,
    private val userMessageBus: sh.haven.core.data.message.UserMessageBus,
    private val hostRediscovery: HostRediscovery,
    private val usbipForwarder: sh.haven.feature.connections.usb.UsbipConnectionForwarder,
    private val biometricGate: sh.haven.core.data.keystore.BiometricGate,
    private val pendingAuthPromptHolder: sh.haven.core.data.agent.PendingAuthPromptHolder,
    private val sessionSelectionHolder: sh.haven.core.data.agent.SessionSelectionHolder,
    private val connectionPreflight: sh.haven.core.data.repository.ConnectionPreflight,
    private val stunnelProfileSessionManager: sh.haven.core.tunnel.StunnelProfileSessionManager,
) : ViewModel() {

    val tlsSessions: StateFlow<Map<String, sh.haven.core.tunnel.StunnelProfileSessionManager.SessionState>>
        get() = stunnelProfileSessionManager.sessions

    /**
     * Gate revealing a stored credential behind a biometric/device-credential
     * prompt (#274). Returns true only on an explicit ALLOW; DENY, timeout, or
     * no-foreground-Activity (UNAVAILABLE) keep the value masked. Reuses the
     * key-unlock [sh.haven.core.data.keystore.BiometricGate], whose 30s
     * session-unlock window means one prompt per edit session.
     */
    suspend fun authToRevealPassword(title: String, subtitle: String): Boolean =
        biometricGate.request(label = title, detail = subtitle) ==
            sh.haven.core.data.keystore.BiometricGate.Decision.ALLOW

    /** Live USB/IP auto-forwards, keyed by sessionId (Slice 1). Torn down on disconnect. */
    private val usbForwardHandles =
        java.util.concurrent.ConcurrentHashMap<String, sh.haven.feature.connections.usb.UsbipConnectionForwarder.Handle>()

    /**
     * Installed distros `(id, label)` for the LOCAL profile editor's
     * "open in" distro picker. Empty when no rootfs is installed.
     */
    fun installedLocalDistros(): List<Pair<String, String>> =
        localSessionManager.installedDistros()

    /** Attached phone USB devices `(vidPid, label)` for the SSH USB-forward picker. */
    fun availableUsbDevices(): List<Pair<String, String>> =
        usbipForwarder.availableDevices()

    /**
     * Re-exposed from [CertRenewalGate] so the Connections screen can
     * render a status banner ("Renewing cert via step-ca…") while a
     * connect-time renewal is in flight. (#133 phase 2b)
     */
    val certRenewing: StateFlow<CertRenewalGate.Renewing?> = certRenewalGate.renewing

    /** Verbose SSH log captured during connect, keyed by sessionId. Consumed by finishConnect. */
    private val pendingVerboseLogs = mutableMapOf<String, String>()

    init {
        // Log Bluetooth-serial link drops to the connection log (#406), so a user
        // whose adapter goes out of range sees a DISCONNECTED entry they can send,
        // not silence. Watches for a session leaving CONNECTED on its own.
        viewModelScope.launch {
            val wasConnected = mutableSetOf<String>()
            btSerialSessionManager.sessions.collect { map ->
                map.values.forEach { s ->
                    val connected = s.status == sh.haven.core.btserial.BtSerialSessionManager.SessionState.Status.CONNECTED
                    if (connected) {
                        wasConnected += s.sessionId
                    } else if (s.sessionId in wasConnected) {
                        wasConnected -= s.sessionId
                        connectionLogRepository.logEvent(
                            s.profileId,
                            ConnectionLog.Status.DISCONNECTED,
                            details = "Bluetooth serial link to ${s.deviceAddress} dropped",
                        )
                        // Toast the drop while the user is likely on the Terminal
                        // screen (out-of-range adapter, dongle unplugged). Only an
                        // UNEXPECTED drop lands here — an intentional disconnect
                        // removes the session from the map, so it never triggers.
                        userMessageBus.emit(
                            sh.haven.core.data.message.UserMessage(
                                "${s.label}: Bluetooth serial link lost",
                                sh.haven.core.data.message.UserMessage.Severity.WARNING,
                            ),
                        )
                    }
                }
            }
        }
        // #495: an SSH session that dies within seconds of the app going to the
        // background, while the process and its foreground-service notification
        // are both still alive, is the signature of a vendor background
        // restriction rather than anything Haven did. Say so once, with the
        // setting to check — Android's own battery-optimisation exemption cannot
        // see those switches, so Haven otherwise reports "exempt, all good"
        // while the thing killing connections sits in a screen it can't read.
        //
        // Deliberately NOT a general SSH-drop log: an intentional disconnect
        // leaves an SSH session in the map as DISCONNECTED, unlike the serial
        // transports above, so logging every transition would be noise. Gating
        // on the background window keeps this to the case it can explain.
        viewModelScope.launch {
            val wasConnected = mutableSetOf<String>()
            var alreadyReported = false
            sshSessionManager.sessions.collect { map ->
                map.values.forEach { s ->
                    val connected = s.status == SshSessionManager.SessionState.Status.CONNECTED
                    if (connected) {
                        wasConnected += s.sessionId
                    } else if (s.sessionId in wasConnected) {
                        wasConnected -= s.sessionId
                        if (!alreadyReported && backgroundDisconnectDetector.looksLikeBackgroundRestriction()) {
                            alreadyReported = true
                            val hint = sh.haven.core.ssh.BackgroundDisconnectDetector
                                .vendorBackgroundSettingHint(android.os.Build.MANUFACTURER)
                            connectionLogRepository.logEvent(
                                s.profileId,
                                ConnectionLog.Status.DISCONNECTED,
                                details = buildString {
                                    append(
                                        "Dropped within ")
                                    append(sh.haven.core.ssh.BackgroundDisconnectDetector.WINDOW_MS / 1000)
                                    append("s of Haven going to the background, while the ")
                                    append("connection notification was still showing. That is usually the ")
                                    append("phone's own background restrictions cutting the connection, not ")
                                    append("Haven closing it — and it is a separate setting from Android's ")
                                    append("battery optimisation, which Haven cannot read. ")
                                    if (hint != null) {
                                        append("On ")
                                        append(android.os.Build.MANUFACTURER)
                                        append(": ")
                                        append(hint)
                                        append(".")
                                    } else {
                                        append(
                                            "Look for an 'allow background activity' or 'autostart' " +
                                                "switch in your phone's app settings.",
                                        )
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
        // Same out-of-range/drop logging for BLE-serial links.
        viewModelScope.launch {
            val wasConnected = mutableSetOf<String>()
            bleSerialSessionManager.sessions.collect { map ->
                map.values.forEach { s ->
                    val connected = s.status == sh.haven.core.bleserial.BleSerialSessionManager.SessionState.Status.CONNECTED
                    if (connected) {
                        wasConnected += s.sessionId
                    } else if (s.sessionId in wasConnected) {
                        wasConnected -= s.sessionId
                        connectionLogRepository.logEvent(
                            s.profileId,
                            ConnectionLog.Status.DISCONNECTED,
                            details = "BLE serial link to ${s.deviceAddress} dropped",
                        )
                        userMessageBus.emit(
                            sh.haven.core.data.message.UserMessage(
                                "${s.label}: BLE serial link lost",
                                sh.haven.core.data.message.UserMessage.Severity.WARNING,
                            ),
                        )
                    }
                }
            }
        }
        // Agent-driven connect: MCP `connect_profile` tool posts here.
        // Look up the profile and dispatch through the unified connect()
        // entry so route-through, stored passwords, and key auth all
        // apply identically to a UI tap.
        viewModelScope.launch {
            agentUiCommandBus.commands.collect { command ->
                if (command is sh.haven.core.data.agent.AgentUiCommand.ConnectProfile) {
                    val profile = repository.getById(command.profileId)
                    if (profile != null) {
                        connect(profile, password = "", sessionName = command.sessionName)
                    } else {
                        Log.w(TAG, "ConnectProfile: profile ${command.profileId} not found")
                    }
                } else if (command is sh.haven.core.data.agent.AgentUiCommand.AnswerAuthPrompt) {
                    // MCP answer_auth_prompt: supply the secret to the live
                    // password/passphrase fallback and re-drive the connect.
                    answerPasswordFallback(
                        command.password,
                        username = command.username,
                        rememberPassword = command.rememberPassword,
                    )
                } else if (command is sh.haven.core.data.agent.AgentUiCommand.AnswerSessionSelection) {
                    // MCP answer_session_picker: choose a session (or null =
                    // create new) on the live picker and re-drive the attach,
                    // exactly as a human tap on the picker would.
                    if (_sessionSelection.value != null) {
                        onSessionSelected(command.sessionId, command.sessionName)
                    }
                } else if (command is sh.haven.core.data.agent.AgentUiCommand.ConnectFromDeepLink) {
                    // haven://connect matched a saved profile (#305). Show a
                    // confirm sheet first — a BROWSABLE link can be fired by a
                    // web page, and confirming blocks a drive-by connect that
                    // would use this profile's stored credentials.
                    val profile = repository.getById(command.profileId)
                    if (profile != null) {
                        _connectConfirm.value = ConnectConfirm(profile, command.sessionName, command.startupCommand)
                    } else {
                        Log.w(TAG, "ConnectFromDeepLink: profile ${command.profileId} not found")
                    }
                } else if (command is sh.haven.core.data.agent.AgentUiCommand.PrefillNewConnection) {
                    // haven://connect with no saved match (#305): surface the
                    // New-Connection editor pre-filled for the user to review,
                    // add auth, and save.
                    _prefillNewConnection.value = command
                }
            }
        }

        // Stop foreground service when last session closes, regardless of how it was removed
        // (close tab, network drop, etc.). Debounce prevents rapid start/stop cycling.
        @OptIn(kotlinx.coroutines.FlowPreview::class)
        viewModelScope.launch {
            combine(
                sshSessionManager.sessions,
                reticulumSessionManager.sessions,
                moshSessionManager.sessions,
                etSessionManager.sessions,
                localSessionManager.sessions,
                umlGuestManager.sessions,
            ) { flows -> flows }
                .debounce(500L)
                .collect { updateServiceNotification() }
        }

    }

    // SAF "local folder" locations (#415) are Files-tab constructs, not real
    // connections — they carry no host and nothing to connect. Keep them out of
    // the Connections screen (and its group-launch/auto-connect sweeps, which
    // would otherwise misroute a host-less profile to the SSH path); they're
    // created, browsed and managed entirely from the Files tab.
    val connections: StateFlow<List<ConnectionProfile>> = repository.observeAll()
        .map { profiles -> profiles.filterNot { it.isSaf } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val groups: StateFlow<List<sh.haven.core.data.db.entities.ConnectionGroup>> =
        connectionGroupDao.observeAll()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Jump-host / SSH-carrier parent IDs whose sub-connections are collapsed (#925). */
    val collapsedParentIds: StateFlow<Set<String>> =
        preferencesRepository.collapsedParentProfileIds
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    /** Namespaced item keys pinned to the top of lists (#940). */
    val pinnedItemKeys: StateFlow<Set<String>> =
        preferencesRepository.pinnedItemKeys
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    /** Namespaced item keys locked against accidental deletion (#940). */
    val lockedItemKeys: StateFlow<Set<String>> =
        preferencesRepository.lockedItemKeys
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    val sshKeys: StateFlow<List<SshKey>> = sshKeyRepository.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Reusable SSH identities (#360), for the connection editor's picker. */
    val identities: StateFlow<List<sh.haven.core.data.db.entities.SshIdentity>> =
        sshIdentityRepository.observeAll()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val totpSecrets: StateFlow<List<sh.haven.core.data.db.entities.TotpSecret>> =
        totpSecretRepository.observeAll()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * Shared (non-embedded) tunnel configs the route-through dropdown
     * surfaces in the SSH profile editor. Cloudflare Tunnels embedded on
     * a single SSH profile (GH #154, `ownerProfileId != null`) are
     * excluded from this list — they're surfaced inline on the owning
     * profile instead.
     */
    val tunnelConfigs: StateFlow<List<sh.haven.core.data.db.entities.TunnelConfig>> =
        tunnelConfigRepository.observeAll()
            .map { all ->
                all.filter {
                    it.ownerProfileId == null ||
                        it.type == sh.haven.core.data.db.entities.TunnelConfigType.STUNNEL.name
                }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val globalSessionManagerLabel: StateFlow<String> = preferencesRepository.sessionManager
        .map { it.label }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "None")

    /** The user's own terminal colour schemes, offered in the connection editor. */
    val terminalCustomSchemes: StateFlow<List<TerminalScheme>> =
        preferencesRepository.terminalCustomSchemes
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Global default address family applied to NEW SSH connections (#855). */
    val defaultAddressFamily: StateFlow<String> = preferencesRepository.defaultAddressFamily
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "AUTO")

    internal suspend fun effectiveSshOptions(rawOptions: String?): Map<String, String> =
        sh.haven.core.ssh.SshCryptoPolicy.effectiveOptions(rawOptions, preferencesRepository)

    val batteryPromptDismissed: StateFlow<Boolean> = preferencesRepository.batteryPromptDismissed
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true) // default true to avoid flash

    fun dismissBatteryPrompt() {
        viewModelScope.launch {
            preferencesRepository.setBatteryPromptDismissed()
        }
    }

    /** Permanent opt-out — the prompt never returns, drops included (#494). */
    fun neverAskBatteryPrompt() {
        viewModelScope.launch {
            preferencesRepository.setBatteryPromptNeverAsk()
        }
    }

    /**
     * Decide what the screen should do about the battery prompt for the
     * current [exemptNow] observation, and record that observation. A drop
     * (previously exempt, now not) clears the episodic dismissal so the
     * offer returns with the it-was-switched-off wording (#494 — Realme UI
     * resets the exemption on app update).
     */
    suspend fun batteryPromptCheck(exemptNow: Boolean): BatteryPromptAction {
        val action = batteryPromptAction(
            exemptNow = exemptNow,
            lastKnownExempt = preferencesRepository.batteryLastKnownExempt.first(),
            dismissed = preferencesRepository.batteryPromptDismissed.first(),
            neverAsk = preferencesRepository.batteryPromptNeverAsk.first(),
        )
        if (action == BatteryPromptAction.OFFER_DROPPED) {
            preferencesRepository.setBatteryPromptDismissed(false)
        }
        preferencesRepository.setBatteryLastKnownExempt(exemptNow)
        return action
    }

    /**
     * Tell the user, once per death, when the previous Haven process was
     * killed by the system while it had visible work (#494) — the in-app
     * version of `adb shell dumpsys activity exit-info`. Runs from the
     * Connections screen so the root snackbar collector is already live.
     */
    fun announceRecentKills() {
        viewModelScope.launch(Dispatchers.IO) {
            val fresh = try {
                sh.haven.core.data.ProcessExitLog(appContext).consumeUnnotified()
            } catch (e: Exception) {
                Log.w(TAG, "process exit announce failed: ${e.message}")
                return@launch
            }
            val bannerEnabled = try {
                preferencesRepository.processKillBannerEnabled.first()
            } catch (_: Exception) {
                true
            }
            // Newest eligible kill only: after a kill-loop the count is the story,
            // not each entry, and user-requested stops (or a disabled setting) stay quiet (#991).
            val latest = latestProcessExitToAnnounce(fresh, bannerEnabled = bannerEnabled) ?: return@launch
            val time = android.text.format.DateFormat.getTimeFormat(appContext)
                .format(java.util.Date(latest.timestampMs))
            val cause = appContext.getString(processExitCauseRes(latest.kind))
            userMessageBus.emit(
                sh.haven.core.data.message.UserMessage(
                    appContext.getString(R.string.connections_process_killed_banner, time, cause),
                    sh.haven.core.data.message.UserMessage.Severity.ERROR,
                ),
            )
        }
    }

    val sessions: StateFlow<Map<String, SshSessionManager.SessionState>> = sshSessionManager.sessions

    /**
     * Which connections expose Haven's MCP to their sessions, and how:
     * INTERACTIVE = a per-connection reverse-tunnel rule; HEADLESS = the
     * designated always-on endpoint ([UserPreferencesRepository.mcpTunnelEndpointProfileId]).
     * Absence = not exposed. Drives the connections-row MCP badge so it's clear
     * which connection serves `:8730` to all of its sessions.
     */
    /** `profileId → last-agent-activity-millis`, for the per-connection MCP indicator glow. */
    val agentActiveProfiles: StateFlow<Map<String, Long>> = agentActivityHolder.activeProfiles

    /** Toggle whether the MCP agent may operate on [profileId]. */
    fun toggleMcpEnabled(profileId: String, enabled: Boolean) {
        viewModelScope.launch { repository.updateMcpEnabled(profileId, enabled) }
    }

    val mcpExposure: StateFlow<Map<String, McpExposureKind>> =
        combine(
            portForwardRepository.observeAll(),
            preferencesRepository.mcpTunnelEndpointProfileId,
        ) { rules, endpointId ->
            val map = mutableMapOf<String, McpExposureKind>()
            rules.filter { it.isMcpReverseTunnel() }
                .forEach { map[it.profileId] = McpExposureKind.INTERACTIVE }
            endpointId?.let { map[it] = McpExposureKind.HEADLESS }
            map.toMap()
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    /** Derive profile-level statuses for the connections list UI (merges SSH + Reticulum + Mosh + ET). */
    val profileStatuses: StateFlow<Map<String, ProfileStatus>> =
        combine(
            combine(
                sshSessionManager.sessions,
                reticulumSessionManager.sessions,
                moshSessionManager.sessions,
                etSessionManager.sessions,
            ) { ssh, rns, mosh, et -> arrayOf(ssh, rns, mosh, et) },
            combine(
                smbSessionManager.sessions,
                localSessionManager.sessions,
                rcloneSessionManager.sessions,
                umlGuestManager.sessions,
            ) { smb, local, rclone, guest -> arrayOf(smb, local, rclone, guest) },
            desktopSessionRegistry.statuses,
            combine(
                openAiSessionManager.sessions,
                stunnelProfileSessionManager.sessions,
            ) { oa, tls -> oa to tls },
            telnetSessionManager.sessions,
        ) { base, extra, deskMap, oaAndTls, telnetMap ->
            @Suppress("UNCHECKED_CAST")
            val sshMap = base[0] as Map<String, SshSessionManager.SessionState>
            @Suppress("UNCHECKED_CAST")
            val rnsMap = base[1] as Map<String, ReticulumSessionManager.SessionState>
            @Suppress("UNCHECKED_CAST")
            val moshMap = base[2] as Map<String, MoshSessionManager.SessionState>
            @Suppress("UNCHECKED_CAST")
            val etMap = base[3] as Map<String, EtSessionManager.SessionState>
            @Suppress("UNCHECKED_CAST")
            val smbMap = extra[0] as Map<String, SmbSessionManager.SessionState>
            @Suppress("UNCHECKED_CAST")
            val localMap = extra[1] as Map<String, LocalSessionManager.SessionState>
            @Suppress("UNCHECKED_CAST")
            val rcloneMap = extra[2] as Map<String, RcloneSessionManager.SessionState>
            @Suppress("UNCHECKED_CAST")
            val guestMap = extra[3] as Map<String, sh.haven.core.local.uml.UmlGuestManager.SessionState>
            @Suppress("UNCHECKED_CAST")
            val openaiMap = oaAndTls.first as Map<String, sh.haven.core.openai.OpenAiSessionManager.SessionState>
            @Suppress("UNCHECKED_CAST")
            val tlsMap = oaAndTls.second as Map<String, sh.haven.core.tunnel.StunnelProfileSessionManager.SessionState>
            val result = mutableMapOf<String, ProfileStatus>()

            // Track which profiles have transport-specific sessions (Mosh/ET/RNS/Local).
            // Their status takes precedence over the SSH infrastructure session
            // (which stays CONNECTED for SFTP even after the transport disconnects).
            val transportProfiles = mutableSetOf<String>()

            // SSH statuses (base — may be overridden by transport-specific status).
            // Exclude headless background tunnel sessions (e.g. McpTunnelManager's
            // adb/guest-service forwarder) so they don't make the user profile card
            // show CONNECTED or route card taps into ensureShellForProfile on the
            // headless session.
            sshMap.values.filter { !it.headless }.groupBy { it.profileId }.forEach { (profileId, states) ->
                val statuses = states.map { it.status }
                result[profileId] = when {
                    SshSessionManager.SessionState.Status.CONNECTED in statuses -> ProfileStatus.CONNECTED
                    SshSessionManager.SessionState.Status.RECONNECTING in statuses -> ProfileStatus.RECONNECTING
                    SshSessionManager.SessionState.Status.CONNECTING in statuses -> ProfileStatus.CONNECTING
                    SshSessionManager.SessionState.Status.ERROR in statuses -> ProfileStatus.ERROR
                    else -> ProfileStatus.DISCONNECTED
                }
            }

            // Reticulum statuses
            rnsMap.values.groupBy { it.profileId }.forEach { (profileId, states) ->
                transportProfiles.add(profileId)
                val statuses = states.map { it.status }
                result[profileId] = when {
                    ReticulumSessionManager.SessionState.Status.CONNECTED in statuses -> ProfileStatus.CONNECTED
                    ReticulumSessionManager.SessionState.Status.CONNECTING in statuses -> ProfileStatus.CONNECTING
                    ReticulumSessionManager.SessionState.Status.ERROR in statuses -> ProfileStatus.ERROR
                    else -> ProfileStatus.DISCONNECTED
                }
            }

            // Mosh statuses (override SSH for this profile)
            moshMap.values.groupBy { it.profileId }.forEach { (profileId, states) ->
                transportProfiles.add(profileId)
                val statuses = states.map { it.status }
                result[profileId] = when {
                    MoshSessionManager.SessionState.Status.CONNECTED in statuses -> ProfileStatus.CONNECTED
                    MoshSessionManager.SessionState.Status.CONNECTING in statuses -> ProfileStatus.CONNECTING
                    MoshSessionManager.SessionState.Status.ERROR in statuses -> ProfileStatus.ERROR
                    else -> ProfileStatus.DISCONNECTED
                }
            }

            // ET statuses (override SSH for this profile)
            etMap.values.groupBy { it.profileId }.forEach { (profileId, states) ->
                transportProfiles.add(profileId)
                val statuses = states.map { it.status }
                result[profileId] = when {
                    EtSessionManager.SessionState.Status.CONNECTED in statuses -> ProfileStatus.CONNECTED
                    EtSessionManager.SessionState.Status.CONNECTING in statuses -> ProfileStatus.CONNECTING
                    EtSessionManager.SessionState.Status.ERROR in statuses -> ProfileStatus.ERROR
                    else -> ProfileStatus.DISCONNECTED
                }
            }

            // SMB statuses (merge — SMB coexists with SSH, doesn't replace it)
            smbMap.values.groupBy { it.profileId }.forEach { (profileId, states) ->
                val statuses = states.map { it.status }
                val smbStatus = when {
                    SmbSessionManager.SessionState.Status.CONNECTED in statuses -> ProfileStatus.CONNECTED
                    SmbSessionManager.SessionState.Status.CONNECTING in statuses -> ProfileStatus.CONNECTING
                    SmbSessionManager.SessionState.Status.ERROR in statuses -> ProfileStatus.ERROR
                    else -> ProfileStatus.DISCONNECTED
                }
                val existing = result[profileId]
                if (existing == null || smbStatus.ordinal < existing.ordinal) {
                    result[profileId] = smbStatus
                }
            }

            // Local statuses (merge)
            localMap.values.groupBy { it.profileId }.forEach { (profileId, states) ->
                val statuses = states.map { it.status }
                val localStatus = when {
                    LocalSessionManager.SessionState.Status.CONNECTED in statuses -> ProfileStatus.CONNECTED
                    LocalSessionManager.SessionState.Status.CONNECTING in statuses -> ProfileStatus.CONNECTING
                    LocalSessionManager.SessionState.Status.ERROR in statuses -> ProfileStatus.ERROR
                    else -> ProfileStatus.DISCONNECTED
                }
                val existing = result[profileId]
                if (existing == null || localStatus.ordinal < existing.ordinal) {
                    result[profileId] = localStatus
                }
            }

            // Rclone statuses (merge)
            rcloneMap.values.groupBy { it.profileId }.forEach { (profileId, states) ->
                val statuses = states.map { it.status }
                val rcloneStatus = when {
                    RcloneSessionManager.SessionState.Status.CONNECTED in statuses -> ProfileStatus.CONNECTED
                    RcloneSessionManager.SessionState.Status.CONNECTING in statuses -> ProfileStatus.CONNECTING
                    RcloneSessionManager.SessionState.Status.ERROR in statuses -> ProfileStatus.ERROR
                    else -> ProfileStatus.DISCONNECTED
                }
                val existing = result[profileId]
                if (existing == null || rcloneStatus.ordinal < existing.ordinal) {
                    result[profileId] = rcloneStatus
                }
            }

            // Guest statuses (merge — a GUEST profile shares no infrastructure
            // session, so like SMB/Local this only ever fills an empty slot)
            guestMap.values.groupBy { it.profileId }.forEach { (profileId, states) ->
                val statuses = states.map { it.status }
                val guestStatus = when {
                    sh.haven.core.local.uml.UmlGuestManager.SessionState.Status.CONNECTED in statuses -> ProfileStatus.CONNECTED
                    sh.haven.core.local.uml.UmlGuestManager.SessionState.Status.CONNECTING in statuses -> ProfileStatus.CONNECTING
                    sh.haven.core.local.uml.UmlGuestManager.SessionState.Status.ERROR in statuses -> ProfileStatus.ERROR
                    else -> ProfileStatus.DISCONNECTED
                }
                val existing = result[profileId]
                if (existing == null || guestStatus.ordinal < existing.ordinal) {
                    result[profileId] = guestStatus
                }
            }

            // OpenAI/chat statuses (merge — an OPENAI profile has no transport
            // session of its own, so like SMB/Local this only fills an empty
            // slot). Without this an OPENAI profile never reaches CONNECTED, so
            // its row shows no status dot and tapping it falls through to the
            // SSH password prompt instead of opening the chat.
            openaiMap.values.groupBy { it.profileId }.forEach { (profileId, states) ->
                val statuses = states.map { it.status }
                val openaiStatus = when {
                    sh.haven.core.openai.OpenAiSessionManager.SessionState.Status.CONNECTED in statuses -> ProfileStatus.CONNECTED
                    sh.haven.core.openai.OpenAiSessionManager.SessionState.Status.CONNECTING in statuses -> ProfileStatus.CONNECTING
                    sh.haven.core.openai.OpenAiSessionManager.SessionState.Status.ERROR in statuses -> ProfileStatus.ERROR
                    else -> ProfileStatus.DISCONNECTED
                }
                val existing = result[profileId]
                if (existing == null || openaiStatus.ordinal < existing.ordinal) {
                    result[profileId] = openaiStatus
                }
            }

            // TLS (stunnel) background tunnel profiles (#937)
            tlsMap.values.groupBy { it.profileId }.forEach { (profileId, states) ->
                val statuses = states.map { it.status }
                val tlsStatus = when {
                    sh.haven.core.tunnel.StunnelProfileSessionManager.SessionState.Status.CONNECTED in statuses -> ProfileStatus.CONNECTED
                    sh.haven.core.tunnel.StunnelProfileSessionManager.SessionState.Status.CONNECTING in statuses -> ProfileStatus.CONNECTING
                    sh.haven.core.tunnel.StunnelProfileSessionManager.SessionState.Status.ERROR in statuses -> ProfileStatus.ERROR
                    else -> ProfileStatus.DISCONNECTED
                }
                val existing = result[profileId]
                if (existing == null || tlsStatus.ordinal < existing.ordinal) {
                    result[profileId] = tlsStatus
                }
            }

            // Telnet terminal sessions (#964). Merge, like the other byte-stream
            // transports: a telnet profile has no SSH infrastructure session to
            // override, so this only ever fills an empty slot. Without it the row
            // shows no status dot while connected.
            telnetMap.values.groupBy { it.profileId }.forEach { (profileId, states) ->
                val statuses = states.map { it.status }
                val telnetStatus = when {
                    sh.haven.core.telnet.TelnetSessionManager.SessionState.Status.CONNECTED in statuses -> ProfileStatus.CONNECTED
                    sh.haven.core.telnet.TelnetSessionManager.SessionState.Status.CONNECTING in statuses -> ProfileStatus.CONNECTING
                    sh.haven.core.telnet.TelnetSessionManager.SessionState.Status.ERROR in statuses -> ProfileStatus.ERROR
                    else -> ProfileStatus.DISCONNECTED
                }
                val existing = result[profileId]
                if (existing == null || telnetStatus.ordinal < existing.ordinal) {
                    result[profileId] = telnetStatus
                }
            }

            // Remote-desktop (VNC/RDP) tabs have no transport session of their
            // own — they live as Desktop tabs in DesktopViewModel — so their
            // connections-list row would otherwise show no status. Reflect the
            // tab's real live state (DesktopSessionRegistry, set at the actual
            // handshake) onto the profile row: connecting while it dials,
            // connected once the desktop is up, cleared on teardown (#121).
            deskMap.forEach { (profileId, status) ->
                val deskStatus = when (status) {
                    sh.haven.core.data.desktop.DesktopStatus.CONNECTED -> ProfileStatus.CONNECTED
                    sh.haven.core.data.desktop.DesktopStatus.CONNECTING -> ProfileStatus.CONNECTING
                    sh.haven.core.data.desktop.DesktopStatus.DISCONNECTED -> ProfileStatus.DISCONNECTED
                    sh.haven.core.data.desktop.DesktopStatus.ERROR -> ProfileStatus.ERROR
                }
                val existing = result[profileId]
                if (existing == null || deskStatus.ordinal < existing.ordinal) {
                    result[profileId] = deskStatus
                }
            }

            result.toMap()
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    /** The profileId currently being connected (for spinner in UI). */
    private val _connectingProfileId = MutableStateFlow<String?>(null)
    val connectingProfileId: StateFlow<String?> = _connectingProfileId.asStateFlow()

    /** Tracks progress of a group launch operation. */
    private val _groupLaunchState = MutableStateFlow<GroupLaunchState?>(null)
    val groupLaunchState: StateFlow<GroupLaunchState?> = _groupLaunchState.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    /**
     * Non-fatal warning surfaced alongside a successful or in-progress connect.
     * Distinct from [error] so the UI can style it differently and so callers
     * don't accidentally abort a working connection on a cosmetic warning.
     * Example: agent forwarding enabled but all stored keys are encrypted.
     */
    private val _warning = MutableStateFlow<String?>(null)
    val warning: StateFlow<String?> = _warning.asStateFlow()

    /** Profiles that have already shown the agent-forwarding warning this session. */
    private val agentWarningShownFor = mutableSetOf<String>()

    /** Ephemeral Quick Connect profiles and port forwards (#919), keyed by profileId. */
    private val ephemeralProfiles = java.util.concurrent.ConcurrentHashMap<String, ConnectionProfile>()
    private val ephemeralPortForwards = java.util.concurrent.ConcurrentHashMap<String, List<PortForwardRule>>()

    /**
     * Direct re-export of [FidoAuthenticator.touchPrompt] so the connections
     * screen can show a "plug in / tap your security key" prompt during a
     * FIDO2 SSH assertion. Re-exporting (rather than collecting and copying)
     * keeps the StateFlow's hot semantics — the prompt appears and disappears
     * exactly when the authenticator's assertion goroutine sets/clears it.
     */
    val fidoTouchPrompt: StateFlow<FidoTouchPrompt?> = fidoAuthenticator.touchPrompt

    /** Cancel an in-flight FIDO key wait/touch (the dialog's Cancel button). */
    fun cancelFido() = fidoAuthenticator.cancelPending()

    private val _showMoshSetupGuide = MutableStateFlow(false)
    val showMoshSetupGuide: StateFlow<Boolean> = _showMoshSetupGuide.asStateFlow()

    private val _showMoshClientMissing = MutableStateFlow(false)
    val showMoshClientMissing: StateFlow<Boolean> = _showMoshClientMissing.asStateFlow()

    fun dismissMoshSetupGuide() { _showMoshSetupGuide.value = false }
    fun dismissMoshClientMissing() { _showMoshClientMissing.value = false }

    /** When non-null, key auth failed and the UI should show a password dialog as fallback. */
    private val _passwordFallback = MutableStateFlow<ConnectionProfile?>(null)
    val passwordFallback: StateFlow<ConnectionProfile?> = _passwordFallback.asStateFlow()

    // Mirror the password/passphrase fallback dialog to a process-wide holder so
    // the MCP agent can observe it (get_pending_auth_prompt) and answer it
    // (answer_auth_prompt) without a human tap. This init block is declared
    // AFTER _passwordFallback so the collector never captures the field before
    // it's initialised (Main.immediate runs init collectors synchronously).
    init {
        viewModelScope.launch {
            _passwordFallback.collect { profile ->
                pendingAuthPromptHolder.set(
                    profile?.let {
                        val encrypted = it.keyId?.let { id ->
                            sshKeyRepository.getById(id)?.isEncrypted
                        } ?: false
                        sh.haven.core.data.agent.PendingAuthPrompt(
                            profileId = it.id,
                            label = it.label,
                            requiresPassphrase = encrypted,
                        )
                    }
                )
            }
        }
    }

    /**
     * VNC/RDP/SMB-over-SSH-tunnel paths used to fail silently when the
     * jump host had no saved password — they auto-connected with empty
     * credentials and the resulting "Auth cancel for methods…" error
     * went unsurfaced (#121a, KoriKraut). We now detect "no saved auth"
     * up front, surface a password prompt, and (after submit) replay
     * the dependent connect against the now-authed jump host. This
     * holds the dependent's profile so the password dialog's onConnect
     * handler knows to dispatch back here instead of running the
     * generic SSH-login path.
     */
    private val _pendingTunnelDependent = MutableStateFlow<ConnectionProfile?>(null)
    val pendingTunnelDependent: StateFlow<ConnectionProfile?> = _pendingTunnelDependent.asStateFlow()

    // #729: when the jump leg of an SSH-terminal connect fails auth, the
    // replay has to re-drive the TARGET connect with the password the user
    // already typed for it (and the remember tick from that dialog), or the
    // target comes up password-less and fails its own auth a second time.
    // Tunnel-mode dependents (VNC/RDP/SMB) authenticate later in their own
    // dialogs, so they thread null and keep today's behaviour.
    private val _pendingDependentPassword = MutableStateFlow<String?>(null)
    private val _pendingDependentRememberPassword = MutableStateFlow<Boolean?>(null)
    // internal for unit tests (#729): the replay's queued dependent credentials
    // are not otherwise observable.
    internal val pendingDependentPassword: StateFlow<String?> = _pendingDependentPassword.asStateFlow()
    internal val pendingDependentRememberPassword: StateFlow<Boolean?> = _pendingDependentRememberPassword.asStateFlow()

    sealed class HostKeyPrompt {
        data class NewHost(
            val entry: KnownHostEntry,
            val deferred: kotlinx.coroutines.CompletableDeferred<Boolean>,
        ) : HostKeyPrompt()
        data class KeyChanged(
            val oldFingerprint: String,
            val entry: KnownHostEntry,
            val deferred: kotlinx.coroutines.CompletableDeferred<Boolean>,
        ) : HostKeyPrompt()
    }

    private val _hostKeyPrompt = MutableStateFlow<HostKeyPrompt?>(null)
    val hostKeyPrompt: StateFlow<HostKeyPrompt?> = _hostKeyPrompt.asStateFlow()

    fun onHostKeyAccepted() {
        (_hostKeyPrompt.value as? HostKeyPrompt.NewHost)?.deferred?.complete(true)
        (_hostKeyPrompt.value as? HostKeyPrompt.KeyChanged)?.deferred?.complete(true)
        _hostKeyPrompt.value = null
    }

    fun onHostKeyRejected() {
        (_hostKeyPrompt.value as? HostKeyPrompt.NewHost)?.deferred?.complete(false)
        (_hostKeyPrompt.value as? HostKeyPrompt.KeyChanged)?.deferred?.complete(false)
        _hostKeyPrompt.value = null
    }

    /**
     * In-flight keyboard-interactive auth round. When non-null the UI should
     * render [KeyboardInteractiveDialog] to collect responses (typically a
     * 2FA / TOTP code after the password) and call either [submit] or
     * [cancel]. Cancelling returns `null` to JSch, which aborts the KI
     * auth attempt. See #100.
     */
    class PendingKeyboardInteractiveAuth(
        val challenge: KeyboardInteractiveChallenge,
        private val deferred: CompletableDeferred<List<String>?>,
        val canRememberPassword: Boolean = false,
        val initialRememberPassword: Boolean = false,
        private val onRememberDecision: ((responses: List<String>, rememberPassword: Boolean) -> Unit)? = null,
    ) {
        fun submit(responses: List<String>, rememberPassword: Boolean = initialRememberPassword) {
            onRememberDecision?.invoke(responses, rememberPassword)
            deferred.complete(responses)
        }
        fun cancel() {
            deferred.complete(null)
        }
    }

    private val _keyboardInteractiveAuth = MutableStateFlow<PendingKeyboardInteractiveAuth?>(null)
    val keyboardInteractiveAuth: StateFlow<PendingKeyboardInteractiveAuth?> =
        _keyboardInteractiveAuth.asStateFlow()

    /**
     * In-flight SSH auth banner (`SSH_MSG_USERAUTH_BANNER`) received while
     * `Session.connect` is authenticating (#781, e.g. Tailscale SSH `check`
     * mode). Shown to the user while the connect is in progress with tappable
     * `http://` / `https://` links and a Cancel button.
     */
    data class PendingSshAuthBanner(
        val destination: String,
        val message: String,
        val urls: List<String> = sh.haven.core.ssh.extractAuthBannerUrls(message),
    )

    private val _sshAuthBanner = MutableStateFlow<PendingSshAuthBanner?>(null)
    val sshAuthBanner: StateFlow<PendingSshAuthBanner?> = _sshAuthBanner.asStateFlow()

    @Volatile
    private var activeConnectingSshClient: SshConnection? = null

    @Volatile
    private var sshAuthBannerCancelled: Boolean = false

    @Volatile
    private var lastConnectAuthBanner: String? = null

    private fun resetSshAuthBannerForConnect() {
        _sshAuthBanner.value = null
        sshAuthBannerCancelled = false
        lastConnectAuthBanner = null
    }

    /**
     * Drain [verboseLogger] if verbose SSH logging is enabled; otherwise, if
     * the server sent an `SSH_MSG_USERAUTH_BANNER` during this connect (#781),
     * still return the banner text so the Connection Log always records it.
     */
    private fun drainVerboseOrBanner(verboseLogger: SshVerboseLogger?): String? {
        val drained = verboseLogger?.drain()
        val banner = lastConnectAuthBanner?.takeIf { it.isNotBlank() }
        lastConnectAuthBanner = null
        if (drained != null) {
            return if (banner != null && !drained.contains(banner)) {
                "$drained\n[haven/auth-banner] $banner"
            } else {
                drained
            }
        }
        return banner?.let { "SSH auth banner:\n$it" }
    }

    /**
     * Shared prompter for every SSH connect path. Suspends in the JSch IO
     * thread (via [KeyboardInteractiveUserInfo]'s `runBlocking`) until the
     * user submits or cancels the dialog, and forwards non-blocking
     * `SSH_MSG_USERAUTH_BANNER` messages to [sshAuthBanner] (#781).
     */
    private val keyboardInteractivePrompter = object : KeyboardInteractivePrompter {
        override suspend fun prompt(challenge: KeyboardInteractiveChallenge): List<String>? {
            val deferred = CompletableDeferred<List<String>?>()
            android.util.Log.d("HavenKI", "VM prompter: set pending challenge prompts=${challenge.prompts.size} first='${challenge.prompts.firstOrNull()?.text}'")
            _keyboardInteractiveAuth.value = PendingKeyboardInteractiveAuth(challenge, deferred)
            return try {
                deferred.await().also {
                    android.util.Log.d("HavenKI", "VM prompter: deferred resumed with ${if (it == null) "null" else "${it.size} responses"}")
                }
            } finally {
                _keyboardInteractiveAuth.value = null
            }
        }

        override fun onBanner(destination: String, message: String) {
            val trimmed = message.trim()
            if (trimmed.isEmpty()) return
            lastConnectAuthBanner = lastConnectAuthBanner?.let { "$it\n$trimmed" } ?: trimmed
            _sshAuthBanner.update { existing ->
                val combined = if (existing != null && existing.destination == destination) {
                    "${existing.message}\n$trimmed"
                } else {
                    trimmed
                }
                PendingSshAuthBanner(destination = destination, message = combined)
            }
        }
    }

    fun submitKeyboardInteractiveResponses(
        responses: List<String>,
        rememberPassword: Boolean? = null,
    ) {
        val pending = _keyboardInteractiveAuth.value
        android.util.Log.d(
            "HavenKI",
            "VM submit called: responses=${responses.size} lens=${responses.map{it.length}} pending=${pending != null} remember=$rememberPassword",
        )
        if (rememberPassword != null) {
            pending?.submit(responses, rememberPassword)
        } else {
            pending?.submit(responses)
        }
    }

    private fun buildProfileKeyboardInteractivePrompter(
        profile: ConnectionProfile,
        multiUserProfile: Boolean = false,
        onPrompted: (() -> Unit)? = null,
        onRememberedPassword: (Boolean, String) -> Unit,
    ): KeyboardInteractivePrompter = object : KeyboardInteractivePrompter {
        override suspend fun prompt(challenge: KeyboardInteractiveChallenge): List<String>? {
            onPrompted?.invoke()
            val savableIdx = challenge.prompts.indexOfFirst { it.isSavablePasswordPrompt() }
            val canRemember = !multiUserProfile && !profile.ephemeral && savableIdx >= 0
            val initialRemember = canRemember && !profile.sshPassword.isNullOrEmpty()
            val deferred = CompletableDeferred<List<String>?>()
            _keyboardInteractiveAuth.value = PendingKeyboardInteractiveAuth(
                challenge = challenge,
                deferred = deferred,
                canRememberPassword = canRemember,
                initialRememberPassword = initialRemember,
                onRememberDecision = if (canRemember) {
                    { responses, remember ->
                        onRememberedPassword(remember, responses.getOrNull(savableIdx).orEmpty())
                    }
                } else {
                    null
                },
            )
            return try {
                deferred.await()
            } finally {
                _keyboardInteractiveAuth.value = null
            }
        }

        override fun onBanner(destination: String, message: String) {
            keyboardInteractivePrompter.onBanner(destination, message)
        }
    }

    fun cancelKeyboardInteractive() {
        android.util.Log.d("HavenKI", "VM cancel called")
        _keyboardInteractiveAuth.value?.cancel()
    }

    fun dismissSshAuthBanner() {
        _sshAuthBanner.value = null
    }

    /**
     * Cancel an in-flight SSH connect while waiting on an auth banner (e.g.
     * Tailscale SSH `check` mode approval, #781). Disconnects the active
     * [SshConnection] so JSch's blocked `Session.connect` wakes up immediately.
     */
    fun cancelSshAuthBanner() {
        sshAuthBannerCancelled = true
        _sshAuthBanner.value = null
        _keyboardInteractiveAuth.value?.cancel()
        val clientToCancel = activeConnectingSshClient
        activeConnectingSshClient = null
        if (clientToCancel != null) {
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { clientToCancel.disconnect() }
            }
        }
    }

    /**
     * Run TOFU host-key verification against [entry], prompting the user for
     * accept/reject on first contact or key change. Throws if rejected, or if
     * nobody answers within [HOST_KEY_PROMPT_TIMEOUT_MS] — a prompt raised
     * while Connections isn't the visible screen (background reconnect,
     * MCP-triggered connect_profile) would otherwise await a tap that can
     * never come, hanging the connect forever with no error and no further
     * log output (reproduced live).
     *
     * [autoAccept] skips the prompt (and its timeout) entirely, accepting the
     * key immediately — only correct for profiles Haven itself originates
     * *and* owns both ends of (USB-drive-VM loopback profiles): the guest's
     * host key is generated fresh by Haven's own boot script every VM boot,
     * over a loopback-only connection, so there is no third party to
     * trust-on-first-use against, and a fresh key every boot would otherwise
     * re-prompt on every single drive reopen. Every other profile keeps the
     * normal interactive prompt — callers must not set this for anything else
     * without deliberately deciding to trade away that check.
     *
     * Shared by every interactive connect path so that they behave the same
     * way on fresh contact, key change, and (post-fix) auth-failure-after-KEX.
     */
    /**
     * Silent-path variant of the TOFU decision: a null [entry] can only come
     * from [SshClient.connect]'s fail-closed CA path (#133) — the host cert
     * verified against a trusted host CA during KEX — and is Trusted.
     */
    private suspend fun verifyOrCaTrusted(entry: KnownHostEntry?): HostKeyResult =
        if (entry == null) HostKeyResult.Trusted else hostKeyVerifier.verify(entry)

    private suspend fun runTofuVerification(
        entry: KnownHostEntry?,
        clientToDisconnectOnReject: SshConnection? = null,
        rejectedOnNewHostMessage: String = "Host key rejected by user",
        rejectedOnChangeMessage: String = "Host key change rejected by user",
        autoAccept: Boolean = false,
    ) {
        if (entry == null) {
            // SshClient.connect returned null: the host presented a certificate
            // that JSch verified against a trusted host CA (#133). Nothing to
            // TOFU — trust was established cryptographically during KEX.
            Log.i(TAG, "Host verified by trusted host CA — no TOFU prompt")
            return
        }
        when (val result = hostKeyVerifier.verify(entry)) {
            is HostKeyResult.Trusted -> return
            is HostKeyResult.NewHost -> {
                if (autoAccept) {
                    Log.d(TAG, "Auto-accepting new host key — Haven-owned USB-drive-VM loopback profile")
                    hostKeyVerifier.accept(result.entry)
                    return
                }
                val deferred = CompletableDeferred<Boolean>()
                _hostKeyPrompt.value = HostKeyPrompt.NewHost(result.entry, deferred)
                if (!awaitHostKeyDecision(deferred)) {
                    clientToDisconnectOnReject?.disconnect()
                    throw Exception(rejectedOnNewHostMessage)
                }
                hostKeyVerifier.accept(result.entry)
            }
            is HostKeyResult.KeyChanged -> {
                if (autoAccept) {
                    Log.d(TAG, "Auto-accepting changed host key — Haven-owned USB-drive-VM loopback profile")
                    hostKeyVerifier.accept(result.new)
                    return
                }
                val deferred = CompletableDeferred<Boolean>()
                _hostKeyPrompt.value = HostKeyPrompt.KeyChanged(
                    oldFingerprint = result.old.fingerprint,
                    entry = result.new,
                    deferred = deferred,
                )
                if (!awaitHostKeyDecision(deferred)) {
                    clientToDisconnectOnReject?.disconnect()
                    throw Exception(rejectedOnChangeMessage)
                }
                hostKeyVerifier.accept(result.new)
            }
        }
    }

    /**
     * Connect [client] and run interactive TOFU verification during KEX (before
     * any credentials are sent to the server), keeping a post-connect fallback
     * for unit-test doubles that stub [SshConnection.connect] without invoking
     * `hostKeyGate`.
     */
    private suspend fun connectWithTofu(
        client: SshConnection,
        config: ConnectionConfig,
        proxy: sh.haven.core.ssh.HavenProxy? = null,
        keyboardInteractivePrompter: KeyboardInteractivePrompter? = null,
        totpCodeProvider: (() -> String)? = null,
        confirmOtp: Boolean = false,
        preConnect: (suspend () -> Unit)? = null,
        rejectedOnNewHostMessage: String = "Host key rejected by user",
        rejectedOnChangeMessage: String = "Host key change rejected by user",
        autoAccept: Boolean = false,
        rememberPasswordProfile: ConnectionProfile? = null,
        multiUserProfile: Boolean = false,
        onKiPrompted: (() -> Unit)? = null,
        onKiPasswordPersisted: ((ConnectionProfile) -> Unit)? = null,
    ) {
        var capturedKiPassword: Pair<Boolean, String>? = null
        val effectivePrompter = if (
            keyboardInteractivePrompter === this.keyboardInteractivePrompter &&
            rememberPasswordProfile != null
        ) {
            buildProfileKeyboardInteractivePrompter(
                profile = rememberPasswordProfile,
                multiUserProfile = multiUserProfile,
                onPrompted = onKiPrompted,
                onRememberedPassword = { remember, pw -> capturedKiPassword = remember to pw },
            )
        } else {
            keyboardInteractivePrompter
        }
        var verifiedInKex = false
        val hostKeyEntry = client.connect(
            config = config,
            proxy = proxy,
            keyboardInteractivePrompter = effectivePrompter,
            totpCodeProvider = totpCodeProvider,
            confirmOtp = confirmOtp,
            preConnect = preConnect,
            trustedHostCaKeys = hostKeyVerifier.trustedHostCaKeys(),
            hostKeyGate = { entry ->
                runTofuVerification(
                    entry = entry,
                    clientToDisconnectOnReject = null,
                    rejectedOnNewHostMessage = rejectedOnNewHostMessage,
                    rejectedOnChangeMessage = rejectedOnChangeMessage,
                    autoAccept = autoAccept,
                )
                verifiedInKex = true
            },
        )
        if (!verifiedInKex) {
            runTofuVerification(
                entry = hostKeyEntry,
                clientToDisconnectOnReject = client,
                rejectedOnNewHostMessage = rejectedOnNewHostMessage,
                rejectedOnChangeMessage = rejectedOnChangeMessage,
                autoAccept = autoAccept,
            )
        }
        val captured = capturedKiPassword
        if (captured != null && rememberPasswordProfile != null &&
            !rememberPasswordProfile.ephemeral && !multiUserProfile
        ) {
            val (remember, enteredPw) = captured
            try {
                if (remember && enteredPw.isNotEmpty()) {
                    val updated = rememberPasswordProfile.copy(sshPassword = enteredPw)
                    repository.save(updated)
                    onKiPasswordPersisted?.invoke(updated)
                } else if (!remember && rememberPasswordProfile.sshPassword != null) {
                    val updated = rememberPasswordProfile.copy(sshPassword = null)
                    repository.save(updated)
                    onKiPasswordPersisted?.invoke(updated)
                }
            } catch (e: Exception) {
                Log.e(TAG, "could not persist keyboard-interactive password; keeping the session", e)
                _error.value = appContext.getString(R.string.connections_error_credential_not_saved)
            }
        }
    }

    /**
     * Silent fail-closed connect helper: requires the server's host key to
     * match an already-trusted known host (or a trusted host CA) during KEX
     * before sending credentials.
     */
    private suspend fun connectWithTrustedHostKey(
        client: SshConnection,
        config: ConnectionConfig,
        hostLabel: String = config.host,
        proxy: sh.haven.core.ssh.HavenProxy? = null,
        preConnect: (suspend () -> Unit)? = null,
    ) {
        suspend fun verifyFailClosed(entry: KnownHostEntry?, disconnectOnReject: SshConnection?) {
            when (verifyOrCaTrusted(entry)) {
                is HostKeyResult.Trusted -> {}
                is HostKeyResult.NewHost -> {
                    disconnectOnReject?.disconnect()
                    throw sh.haven.core.ssh.SshHostKeyRejectedException(
                        entry!!,
                        "Unknown host key for $hostLabel — open this connection from " +
                            "the Connections tab first to verify and trust its host key.",
                    )
                }
                is HostKeyResult.KeyChanged -> {
                    disconnectOnReject?.disconnect()
                    throw sh.haven.core.ssh.SshHostKeyRejectedException(
                        entry!!,
                        "Host key changed for $hostLabel — possible MITM",
                    )
                }
            }
        }
        var verifiedInKex = false
        val hostKeyEntry = client.connect(
            config = config,
            proxy = proxy,
            preConnect = preConnect,
            trustedHostCaKeys = hostKeyVerifier.trustedHostCaKeys(),
            hostKeyGate = { entry ->
                verifyFailClosed(entry, disconnectOnReject = null)
                verifiedInKex = true
            },
        )
        if (!verifiedInKex) {
            verifyFailClosed(hostKeyEntry, disconnectOnReject = client)
        }
    }

    /** Awaits [deferred] with [HOST_KEY_PROMPT_TIMEOUT_MS]; a timeout clears the stale prompt and counts as reject. */
    private suspend fun awaitHostKeyDecision(deferred: CompletableDeferred<Boolean>): Boolean {
        val decided = withTimeoutOrNull(HOST_KEY_PROMPT_TIMEOUT_MS) { deferred.await() }
        if (decided == null) {
            Log.w(TAG, "Host-key prompt timed out after ${HOST_KEY_PROMPT_TIMEOUT_MS}ms with no on-screen response — treating as rejected")
            _hostKeyPrompt.value = null
        }
        return decided ?: false
    }

    /** Emitted once after a successful connect to trigger navigation to terminal (profileId). */
    private val _navigateToTerminal = MutableStateFlow<String?>(null)
    val navigateToTerminal: StateFlow<String?> = _navigateToTerminal.asStateFlow()

    /** Emitted to navigate back to Connections screen after a post-connect failure. */
    private val _navigateToConnections = MutableStateFlow(false)
    val navigateToConnections: StateFlow<Boolean> = _navigateToConnections.asStateFlow()

    /** Emitted to navigate to VNC screen with connection params. */
    data class VncNavigation(
        val host: String,
        val port: Int,
        val password: String?,
        val username: String? = null,
        val sshForward: Boolean = false,
        val sshSessionId: String? = null,
        val profileId: String? = null,
        val colorDepth: String = "BPP_24_TRUE",
        /** Optional knock sequence; honoured only on the direct path
         *  (sshForward=false) since SSH-tunneled connects can't reach
         *  the remote firewall from this device. */
        val portKnockSequence: String? = null,
        val portKnockDelayMs: Int = 100,
    )
    private val _navigateToVnc = MutableStateFlow<VncNavigation?>(null)
    val navigateToVnc: StateFlow<VncNavigation?> = _navigateToVnc.asStateFlow()

    /** Emitted to navigate to the native Wayland desktop view. */
    private val _navigateToWayland = MutableStateFlow(false)
    val navigateToWayland: StateFlow<Boolean> = _navigateToWayland.asStateFlow()

    /** Emitted to navigate to RDP screen with connection params. */
    data class RdpNavigation(
        val host: String,
        val port: Int,
        val username: String,
        val password: String,
        val domain: String,
        val sshForward: Boolean = false,
        val sshSessionId: String? = null,
        val profileId: String? = null,
        val useNla: Boolean = true,
        val useKerberos: Boolean = false,
        val kdcUrl: String? = null,
        val colorDepth: Int = 32,
        val portKnockSequence: String? = null,
        val portKnockDelayMs: Int = 100,
        val keyboardLayout: String? = null,
        val enableClipboard: Boolean = false,
        val audioMode: String = ConnectionProfile.RdpAudioMode.PLAY_ON_DEVICE.name,
        val sharedFolderUri: String? = null,
        val enableLocation: Boolean = false,
        val enableCamera: Boolean = false,
        val enableMicrophone: Boolean = false,
    )
    private val _navigateToRdp = MutableStateFlow<RdpNavigation?>(null)
    val navigateToRdp: StateFlow<RdpNavigation?> = _navigateToRdp.asStateFlow()

    /** Emitted to navigate to the SPICE desktop with connection params (#286). */
    data class SpiceNavigation(
        val host: String,
        val port: Int,
        val password: String?,
        val sshForward: Boolean = false,
        val sshSessionId: String? = null,
        val profileId: String? = null,
        val keyboardLayout: String? = null,
        val compression: String = "AUTO",
    )
    private val _navigateToSpice = MutableStateFlow<SpiceNavigation?>(null)
    val navigateToSpice: StateFlow<SpiceNavigation?> = _navigateToSpice.asStateFlow()

    /** Emitted to open the GLKVM viewer tab (PiKVM-style kvmd API). */
    data class GlkvmNavigation(
        val host: String,
        val port: Int,
        val user: String?,
        val password: String?,
        val targetLayout: String? = null,
        val sshForward: Boolean = false,
        val sshSessionId: String? = null,
        val profileId: String? = null,
    )
    private val _navigateToGlkvm = MutableStateFlow<GlkvmNavigation?>(null)
    val navigateToGlkvm: StateFlow<GlkvmNavigation?> = _navigateToGlkvm.asStateFlow()

    /** Emitted to navigate to Files tab for an SMB connection. */
    private val _navigateToSmb = MutableStateFlow<String?>(null)
    val navigateToSmb: StateFlow<String?> = _navigateToSmb.asStateFlow()

    private val _navigateToRclone = MutableStateFlow<String?>(null)
    val navigateToRclone: StateFlow<String?> = _navigateToRclone.asStateFlow()

    /** Emitted to navigate to the Mail tab for an EMAIL connection. */
    private val _navigateToEmail = MutableStateFlow<String?>(null)
    val navigateToEmail: StateFlow<String?> = _navigateToEmail.asStateFlow()
    private val _navigateToChat = MutableStateFlow<String?>(null)
    val navigateToChat: StateFlow<String?> = _navigateToChat.asStateFlow()

    /** Emitted to open a new session (new tab) on an already-connected profile. */
    private val _newSessionProfileId = MutableStateFlow<String?>(null)
    val newSessionProfileId: StateFlow<String?> = _newSessionProfileId.asStateFlow()

    /** When non-null, the UI should show a session picker dialog. */
    data class SessionSelection(
        val sessionId: String,
        val profileId: String,
        val managerLabel: String,
        val sessionNames: List<String>,
        /** Session names that were open last time (for "Restore" action). */
        val previousSessionNames: List<String> = emptyList(),
        val manager: SessionManager = SessionManager.NONE,
        /** "SSH" or "MOSH" — determines which finish path onSessionSelected uses. */
        val transportType: String = "SSH",
        /** Pre-filled name for the "Create new session" text field. (#112) */
        val suggestedNewName: String = "",
    )

    private val _sessionSelection = MutableStateFlow<SessionSelection?>(null)
    val sessionSelection: StateFlow<SessionSelection?> = _sessionSelection.asStateFlow()

    // --- haven://connect deep link (#305) ---

    /** A matched saved profile awaiting the user's confirm before connecting. */
    data class ConnectConfirm(
        val profile: ConnectionProfile,
        val sessionName: String?,
        val startupCommand: String? = null,
    )

    private val _connectConfirm = MutableStateFlow<ConnectConfirm?>(null)
    val connectConfirm: StateFlow<ConnectConfirm?> = _connectConfirm.asStateFlow()

    /** User confirmed the deep-link connect: run the same path as ConnectProfile. */
    fun confirmDeepLinkConnect() {
        val c = _connectConfirm.value ?: return
        _connectConfirm.value = null
        connect(
            c.profile,
            password = "",
            sessionName = c.sessionName,
            startupCommand = c.startupCommand,
        )
    }

    fun dismissDeepLinkConnect() {
        _connectConfirm.value = null
    }

    /** Params for the New-Connection editor to open pre-filled (unmatched host). */
    private val _prefillNewConnection =
        MutableStateFlow<sh.haven.core.data.agent.AgentUiCommand.PrefillNewConnection?>(null)
    val prefillNewConnection:
        StateFlow<sh.haven.core.data.agent.AgentUiCommand.PrefillNewConnection?> =
        _prefillNewConnection.asStateFlow()

    /** Clear the prefill request once the editor has consumed it. */
    fun consumePrefillNewConnection() {
        _prefillNewConnection.value = null
    }

    // Mirror the session-manager picker to a process-wide holder so the MCP
    // agent can observe it (get_pending_session_picker) and answer it
    // (answer_session_picker) without a human tap. Declared AFTER
    // _sessionSelection so the Main.immediate init collector never captures the
    // field before it's set (same gotcha as the _passwordFallback mirror).
    init {
        viewModelScope.launch {
            _sessionSelection.collect { sel ->
                sessionSelectionHolder.set(
                    sel?.let {
                        sh.haven.core.data.agent.PendingSessionSelection(
                            profileId = it.profileId,
                            sessionId = it.sessionId,
                            managerLabel = it.managerLabel,
                            sessionNames = it.sessionNames,
                            previousSessionNames = it.previousSessionNames,
                            suggestedNewName = it.suggestedNewName,
                        )
                    }
                )
            }
        }
        // #421: a mosh session that died unexpectedly (transport declared it dead
        // while online, or a fatal local error) is reconnected with the same
        // bootstrap the user's manual close-and-reconnect runs, which recovers
        // immediately where the transport's own retries never do.
        //
        // Bounded on purpose. One reconnect per death is not enough on its own:
        // when the server side stays unreachable while the phone is online, the
        // replacement session is dead too, escalates ~45s later, and reconnects
        // again — a loop by succession rather than repetition, each cycle costing
        // an SSH connect and a fresh mosh-server on the host. Device-verified with
        // scripts/mosh-fault-rig.py. So: back off between attempts, give up after
        // MOSH_RECONNECT_MAX_ATTEMPTS, and only re-arm once a session has actually
        // survived (MOSH_RECONNECT_RESET_MS), which is what distinguishes a
        // one-off stall from a server that is simply gone.
        moshSessionManager.onSessionDied = { profileId, sessionId ->
            // Drain the dead session's transport trace into the connection log
            // before dropping it (#421). The #421 escalation discards the
            // in-memory trace otherwise, so a log captured after auto-recovery
            // only ever shows the fresh replacement session — the freeze window
            // we actually need is lost.
            moshSessionManager.sessions.value[sessionId]?.moshSession?.drainTransportLog()?.let { trace ->
                viewModelScope.launch {
                    connectionLogRepository.logEvent(
                        profileId,
                        ConnectionLog.Status.DISCONNECTED,
                        verboseLog = trace,
                    )
                }
            }
            // Drop the dead session rather than leaving it behind: every
            // reconnect used to add a tab while the corpse lingered, so a few
            // cycles left a pile of DISCONNECTED entries for one profile.
            moshSessionManager.removeSession(sessionId)
            scheduleMoshReconnect(profileId)
        }
    }

    /**
     * Run the #421 reconnect policy for [profileId], and keep running it if the
     * reconnect itself fails.
     *
     * That last part is the fix for the second half of #421. The policy used to
     * live inline in `onSessionDied`, so the only thing that could start an
     * attempt was a session *dying*. When `connectMoshSilent` threw, the
     * exception was logged and nothing rescheduled — and there was no session
     * left to die a second time, so the chain ended there. A reporter's log
     * caught exactly that: the transport escalated correctly, the reconnect
     * fired 15s after the network came back, and
     *
     *     Mosh auto-reconnect failed for …: Could not resolve hostname: fire.walla
     *
     * was the last thing that ever happened. A name that had resolved fine when
     * the session was established failed once during the network transition, and
     * "no automatic reconnect" — the issue title — followed from that single
     * transient DNS miss.
     *
     * Retrying is safe because the bound is in [decideMoshReconnect], not in the
     * caller: the attempt counter is recorded *before* the connect is tried, so a
     * failed attempt still counts against MOSH_RECONNECT_MAX_ATTEMPTS and the
     * backoff still grows. Each retry is a fresh coroutine, not stack recursion.
     */
    private fun scheduleMoshReconnect(profileId: String) {
        if (!reconnectingMoshProfiles.add(profileId)) return
        viewModelScope.launch {
            var retryAfterFailure = false
            try {
                val profile = repository.getById(profileId)
                if (profile == null || !profile.isMosh) return@launch
                val now = System.currentTimeMillis()
                val state = moshReconnectState[profileId]
                val decision = decideMoshReconnect(
                    attempts = state?.attempts ?: 0,
                    lastAttemptMs = state?.lastAttemptMs ?: 0L,
                    nowMs = now,
                )
                if (!decision.reconnect) {
                    Log.w(
                        TAG,
                        "Mosh session for ${profile.label} died again after ${decision.attempt} " +
                            "reconnects — giving up, reconnect manually (#421)",
                    )
                    moshReconnectState[profileId] = MoshReconnectState(decision.attempt, now)
                    return@launch
                }
                if (decision.backoffMs > 0) {
                    Log.d(TAG, "Mosh reconnect for ${LogRedact.of(profile.label)} in ${decision.backoffMs}ms (attempt ${decision.attempt})")
                    delay(decision.backoffMs)
                }
                moshReconnectState[profileId] =
                    MoshReconnectState(decision.attempt, System.currentTimeMillis())
                Log.d(TAG, "Mosh session for ${LogRedact.of(profile.label)} died — reconnecting (attempt ${decision.attempt}) (#421)")
                connectMoshSilent(profile)
            } catch (e: Exception) {
                Log.e(TAG, "Mosh auto-reconnect failed for $profileId: ${e.message} — retrying (#421)", e)
                retryAfterFailure = true
            } finally {
                reconnectingMoshProfiles.remove(profileId)
            }
            if (retryAfterFailure) scheduleMoshReconnect(profileId)
        }
    }

    /** Consecutive #421 auto-reconnects for a profile, for the give-up rule. */
    private data class MoshReconnectState(val attempts: Int, val lastAttemptMs: Long)

    private val moshReconnectState = java.util.concurrent.ConcurrentHashMap<String, MoshReconnectState>()

    /** Profiles with an in-flight #421 auto-reconnect, so a death can't re-enter. */
    private val reconnectingMoshProfiles = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** SSH client + host kept alive during mosh session picker (for mosh-server exec). */
    private var moshPendingClient: SshConnection? = null
    private var moshPendingHost: String? = null
    private var moshPendingVerboseLogger: SshVerboseLogger? = null

    /** SSH client + host kept alive during ET session picker. */
    private var etPendingClient: SshConnection? = null
    private var etPendingProfile: ConnectionProfile? = null
    private var etPendingVerboseLogger: SshVerboseLogger? = null

    fun onNavigated() {
        _navigateToTerminal.value = null
        _navigateToVnc.value = null
        _navigateToRdp.value = null
        _navigateToSpice.value = null
        _navigateToGlkvm.value = null
        _navigateToSmb.value = null
        _navigateToRclone.value = null
        _navigateToEmail.value = null
        _navigateToChat.value = null
        _navigateToConnections.value = false
        _newSessionProfileId.value = null
    }

    /**
     * Consume just the desktop (VNC/RDP) navigation events. Collected at the
     * always-composed nav-host level so a desktop tab is created the instant the
     * connect emits, independent of which screen is on-screen — fixes Retry /
     * MCP connect_profile failing to open a tab when the Connections screen
     * isn't composed (#121). Separate from [onNavigated] so it doesn't clobber a
     * concurrent terminal/SMB navigation owned by the Connections screen.
     */
    fun onDesktopNavigated() {
        _navigateToVnc.value = null
        _navigateToRdp.value = null
        _navigateToSpice.value = null
        _navigateToGlkvm.value = null
    }

    /** Open a new terminal session on an already-connected profile. */
    fun openNewSession(profileId: String) {
        _newSessionProfileId.value = profileId
    }

    private val _discoveredDestinations = MutableStateFlow<List<DiscoveredDestination>>(emptyList())
    val discoveredDestinations: StateFlow<List<DiscoveredDestination>> = _discoveredDestinations.asStateFlow()

    private val _reticulumScanning = MutableStateFlow(false)
    val reticulumScanning: StateFlow<Boolean> = _reticulumScanning.asStateFlow()

    private val _reticulumIdentityHash = MutableStateFlow<String?>(null)

    /**
     * The identity hash this device presents to rnsh servers, or null if none
     * has been created yet (#585).
     *
     * Read rather than derived, because it changes underneath the UI: an import
     * replaces it, and the first connection of a fresh install creates it.
     */
    val reticulumIdentityHash: StateFlow<String?> = _reticulumIdentityHash.asStateFlow()

    /** The Reticulum config dir — one place, since three call sites want it. */
    private fun reticulumConfigDir(): File =
        File(appContext.filesDir, "reticulum").apply { mkdirs() }

    fun refreshReticulumIdentity() {
        viewModelScope.launch(Dispatchers.IO) {
            _reticulumIdentityHash.value = runCatching {
                reticulumTransport.clientIdentityHash(reticulumConfigDir().absolutePath)
            }.getOrNull()
        }
    }

    /**
     * Adopt a Reticulum identity the user picked from storage (#585).
     *
     * The file is copied into the cache first because the transport works on
     * files and a SAF pick is a stream, then deleted again — it is a private
     * key, and leaving a second copy of it in the cache would be the kind of
     * quiet mistake that is hard to notice later.
     */
    fun importReticulumIdentity(source: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val staged = File(appContext.cacheDir, "reticulum-identity-import")
            try {
                val copied = runCatching {
                    appContext.contentResolver.openInputStream(source)?.use { input ->
                        staged.outputStream().use { output -> input.copyTo(output) }
                    } != null
                }.getOrDefault(false)
                if (!copied) {
                    _error.value = appContext.getString(R.string.connections_identity_unreadable)
                    return@launch
                }

                when (
                    val result = reticulumTransport.importClientIdentity(
                        reticulumConfigDir().absolutePath,
                        staged,
                    )
                ) {
                    is ReticulumIdentityImport.Installed -> {
                        _reticulumIdentityHash.value = result.hexHash
                        _warning.value = if (result.takesEffectAfterRestart) {
                            appContext.getString(
                                R.string.connections_identity_imported_restart,
                                result.hexHash,
                            )
                        } else {
                            appContext.getString(R.string.connections_identity_imported, result.hexHash)
                        }
                    }
                    is ReticulumIdentityImport.NotAnIdentity ->
                        _error.value = appContext.getString(R.string.connections_identity_not_an_identity)
                    is ReticulumIdentityImport.InstallFailed ->
                        _error.value = appContext.getString(
                            R.string.connections_identity_install_failed,
                            result.reason,
                        )
                }
            } finally {
                staged.delete()
            }
        }
    }

    /**
     * Scan for rnsh nodes by initialising Reticulum with the given gateway
     * and waiting for announces. Called from the edit dialog's Scan button.
     */
    fun scanReticulumDestinations(host: String, port: Int, networkName: String?, passphrase: String?) {
        viewModelScope.launch(Dispatchers.IO) {
            _reticulumScanning.value = true
            try {
                val configDir = File(appContext.filesDir, "reticulum")
                    .apply { mkdirs() }.absolutePath
                reticulumTransport.init(configDir, host, port, networkName, passphrase)
                Log.d(TAG, "scanReticulum: transport initialised, waiting for gateway stabilisation...")

                // Wait for the gateway's IFAC handshake and tunnel synthesis
                // to complete before starting the announce collection window.
                kotlinx.coroutines.delay(5000)

                // Also request paths for any saved rnsh destinations — this
                // triggers the gateway to forward cached announces/paths.
                requestPathsForSavedConnections()

                // Collect announces for 10 seconds (init + TCP connect + announce
                // propagation can take several seconds)
                val job = launch {
                    reticulumTransport.discoveredDestinations.collect { list ->
                        _discoveredDestinations.value = list
                        if (list.isNotEmpty()) {
                            Log.d(TAG, "scanReticulum: ${list.size} destination(s) discovered so far")
                        }
                    }
                }
                kotlinx.coroutines.delay(10_000)
                job.cancel()

                // Final snapshot
                _discoveredDestinations.value = reticulumTransport.discoveredDestinations.value
                Log.d(TAG, "Scan complete: ${_discoveredDestinations.value.size} destinations found")
            } catch (e: Exception) {
                Log.e(TAG, "scanReticulumDestinations failed", e)
            } finally {
                _reticulumScanning.value = false
            }
        }
    }

    private val networkDiscovery = NetworkDiscovery(appContext)
    val discoveredHosts: StateFlow<List<DiscoveredHost>> = networkDiscovery.hosts
    val discoveredSmbHosts: StateFlow<List<DiscoveredHost>> = networkDiscovery.smbHosts
    val localVmStatus: StateFlow<LocalVmStatus> = networkDiscovery.localVm

    val showLinuxVmCard: StateFlow<Boolean> = preferencesRepository.showLinuxVmCard
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    val showDesktopsCard: StateFlow<Boolean> = preferencesRepository.showDesktopsCard
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    init {
        // Feed the Tailscale-discovery preference (#654) into the probe: the
        // scan paths read the @Volatile flag, so flipping the setting takes
        // effect on the next scan without recreating the VM.
        viewModelScope.launch {
            preferencesRepository.tailscaleDiscoveryEnabled.collect {
                networkDiscovery.tailscaleDiscoveryEnabled = it
            }
        }
    }

    private var periodicRefreshJob: Job? = null

    fun startPeriodicRefresh() {
        stopPeriodicRefresh()
        periodicRefreshJob = viewModelScope.launch {
            while (true) {
                refreshDiscoveredDestinations()
                delay(30_000)
            }
        }
    }

    fun stopPeriodicRefresh() {
        periodicRefreshJob?.cancel()
        periodicRefreshJob = null
    }

    fun startNetworkDiscovery() {
        networkDiscovery.start()
        networkDiscovery.startVmPolling(viewModelScope)
        viewModelScope.launch { networkDiscovery.discoverTailscale() }
    }

    fun refreshLocalVm() {
        viewModelScope.launch {
            networkDiscovery.scanLocalVm()
        }
    }

    private val _subnetScanning = MutableStateFlow(false)
    val subnetScanning: StateFlow<Boolean> = _subnetScanning.asStateFlow()

    fun scanSubnet() {
        viewModelScope.launch {
            _subnetScanning.value = true
            networkDiscovery.scanSubnet()
            networkDiscovery.discoverTailscale()
            _subnetScanning.value = false
        }
    }


    // --- Scan the network behind a jump host (opt-in) ---

    private val _jumpScanning = MutableStateFlow(false)
    val jumpScanning: StateFlow<Boolean> = _jumpScanning.asStateFlow()

    /** Non-null when the last jump scan could not run, for the dialog to show. */
    private val _jumpScanError = MutableStateFlow<String?>(null)
    val jumpScanError: StateFlow<String?> = _jumpScanError.asStateFlow()

    fun clearJumpScanError() { _jumpScanError.value = null }

    /**
     * Sweep the jump host's own /24 for SSH, using its dynamic (SOCKS) forward
     * so the probes originate there instead of here.
     *
     * v1 requires the jump host to be connected already. Dialling it here would
     * mean driving the full connect path — host-key prompts, passphrases, MFA —
     * from inside the edit dialog, on top of whatever the user was typing. That
     * is a worse experience than asking them to connect it first, so this says
     * so plainly rather than doing it badly.
     */
    fun scanSubnetViaJump(jumpProfileId: String) {
        viewModelScope.launch {
            _jumpScanError.value = null
            val client = sshSessionManager.getSshClientForProfile(jumpProfileId)
            if (client == null) {
                _jumpScanError.value = appContext.getString(R.string.connections_jump_scan_not_connected)
                return@launch
            }

            _jumpScanning.value = true
            var socksPort = -1
            try {
                withContext(Dispatchers.IO) {
                    // Ephemeral port: nothing else needs to find this proxy, and
                    // a fixed one would collide with a user's own -D forward.
                    socksPort = client.setPortForwardingDynamic("127.0.0.1", 0)

                    val bases = discoverJumpSubnets(client)
                    if (bases.isEmpty()) {
                        _jumpScanError.value =
                            appContext.getString(R.string.connections_jump_scan_no_subnet)
                        return@withContext
                    }

                    val proxy = java.net.Proxy(
                        java.net.Proxy.Type.SOCKS,
                        java.net.InetSocketAddress("127.0.0.1", socksPort),
                    )
                    networkDiscovery.clearJumpHosts()
                    // Usually one; a multi-homed jump host is swept in turn.
                    bases.forEach { base -> networkDiscovery.scanSubnetVia(proxy, base) }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Jump-host scan failed", e)
                _jumpScanError.value =
                    appContext.getString(R.string.connections_jump_scan_failed, e.message ?: "")
            } finally {
                if (socksPort > 0) {
                    runCatching { client.delPortForwardingDynamic("127.0.0.1", socksPort) }
                        .onFailure { Log.d(TAG, "SOCKS teardown: ${it.message}") }
                }
                _jumpScanning.value = false
            }
        }
    }

    /**
     * Ask the jump host which networks it is on. `ip -o -4 addr` is the only
     * thing consulted — the address Haven dials the jump host on is a poor
     * guess, because that is frequently a WAN address with no relationship to
     * the LAN behind it.
     */
    private suspend fun discoverJumpSubnets(client: sh.haven.core.ssh.SshConnection): List<String> {
        val addrs = runCatching {
            client.execCommand("ip -o -4 addr show scope global", timeoutMs = 8_000)
        }.getOrNull() ?: return emptyList()
        // The default route decides WHICH of those networks the host is really
        // on. Without it a developer box offers up docker0, virbr0 and a
        // compose bridge alongside the LAN, and the sweep quadruples into
        // networks nobody asked about.
        val route = runCatching {
            client.execCommand("ip -o -4 route show default", timeoutMs = 8_000)
        }.getOrNull()
        return NetworkDiscovery.parseSubnetBases(addrs.stdout, route?.stdout)
    }

    private val _smbSubnetScanning = MutableStateFlow(false)
    val smbSubnetScanning: StateFlow<Boolean> = _smbSubnetScanning.asStateFlow()

    fun scanSubnetSmb() {
        viewModelScope.launch {
            _smbSubnetScanning.value = true
            networkDiscovery.scanSubnetSmb()
            _smbSubnetScanning.value = false
        }
    }

    fun stopNetworkDiscovery() {
        networkDiscovery.stop() // also stops VM polling
    }

    fun refreshDiscoveredDestinations() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                if (!reticulumTransport.isInitialised) {
                    Log.d(TAG, "RNS not initialised, skipping destination refresh")
                    return@launch
                }

                // Proactively request paths for saved Reticulum connections
                requestPathsForSavedConnections()

                // Read discovered destinations from the transport's StateFlow
                val list = reticulumTransport.discoveredDestinations.value
                Log.d(TAG, "Discovered ${list.size} destinations: ${list.map { it.hash.take(8) }}")
                _discoveredDestinations.value = list
            } catch (e: Exception) {
                Log.e(TAG, "refreshDiscoveredDestinations failed", e)
            }
        }
    }

    private suspend fun requestPathsForSavedConnections() {
        try {
            val saved = connections.value.filter { it.isReticulum && !it.destinationHash.isNullOrBlank() }
            for (profile in saved) {
                val hash = profile.destinationHash ?: continue
                val alreadyKnown = reticulumTransport.requestPath(hash)
                Log.d(TAG, "requestPath(${hash.take(8)}...): known=$alreadyKnown")
            }
        } catch (e: Exception) {
            Log.e(TAG, "requestPathsForSavedConnections failed", e)
        }
    }

    fun saveConnection(profile: ConnectionProfile) {
        viewModelScope.launch {
            try {
                val existing = repository.getById(profile.id)
                // A connection arriving under a jump host goes after the
                // children already there, not into an order arranged by hand.
                val toSave = sortOrderAfterSiblings(profile, existing, connections.value)
                    ?.let { profile.copy(sortOrder = it) }
                    ?: profile
                repository.save(toSave)
                if (existing != null && routingOrEndpointChanged(existing, profile)) {
                    disconnectSessionsOnRouteChange(existing, profile)
                }
            } catch (e: CredentialEncryption.KeystoreUnavailableException) {
                // #579: the save encrypts every credential field on the profile,
                // and a Keystore that will not serve the master key used to take
                // the process down from here — an uncaught throw on the main
                // thread the moment anyone typed a passphrase. Nothing is
                // written when this happens, so the stored profile is untouched
                // and the user is told rather than dropped back to a dead app.
                Log.e(TAG, "save failed: credential Keystore unavailable", e)
                _error.value = appContext.getString(R.string.connections_error_keystore_unavailable)
            } catch (e: Exception) {
                Log.e(TAG, "save failed", e)
                _error.value = e.message ?: "Could not save the connection"
            }
        }
    }

    /**
     * Persist an SSH profile alongside its embedded Cloudflare Tunnel
     * transport (GH #154). When [cfTunnel] is non-null, the tunnel blob is
     * upserted first (so we know its id), then the profile is saved with
     * `tunnelConfigId` pointing at it and port forced to 22 — the CF
     * tunnel dial ignores port anyway, but the resolver path expects a
     * sensible value. When [cfTunnel] is null, any existing embedded
     * tunnel owned by this profile is dropped so the user can switch back
     * to direct-dial or a shared tunnel cleanly.
     */
    fun saveProfileWithEmbeddedCloudflareTunnel(
        profile: ConnectionProfile,
        cfTunnel: EmbeddedCloudflareTunnelInput?,
        stunnelBlob: sh.haven.core.tunnel.StunnelConfigBlob? = null,
    ) {
        viewModelScope.launch {
            val existing = repository.getById(profile.id)
            val previousEmbedded = if (profile.isTls) {
                tunnelConfigRepository.findByOwner(profile.id)
                    ?.let { sh.haven.core.tunnel.StunnelConfigBlob.parse(it.configText) }
            } else {
                null
            }
            val saved = if (stunnelBlob != null && profile.isTls) {
                val effectiveLabel = profile.label.ifBlank { "TLS: ${stunnelBlob.host}:${stunnelBlob.port}" }
                val tunnelId = tunnelConfigRepository.upsertEmbedded(
                    profileId = profile.id,
                    type = sh.haven.core.data.db.entities.TunnelConfigType.STUNNEL.name,
                    label = effectiveLabel,
                    configText = stunnelBlob.encode(),
                )
                profile.copy(
                    label = effectiveLabel,
                    host = stunnelBlob.host,
                    port = stunnelBlob.port,
                    tunnelConfigId = tunnelId,
                    proxyType = null,
                    proxyHost = null,
                ).also { repository.save(it) }
            } else if (cfTunnel != null) {
                val hostname = cfTunnel.hostname.trim()
                    .removePrefix("https://")
                    .removePrefix("http://")
                    .substringBefore('/')
                val blob = sh.haven.core.tunnel.CloudflareAccessConfigBlob(
                    hostname = hostname,
                    teamDomain = cfTunnel.teamDomain.trim()
                        .removePrefix("https://")
                        .removePrefix("http://"),
                    jwt = cfTunnel.jwt.trim(),
                    jwtExpiresAt = cfTunnel.jwtExpiresAt,
                    jumpDestination = cfTunnel.jumpDestination.trim(),
                )
                val tunnelId = tunnelConfigRepository.upsertEmbedded(
                    profileId = profile.id,
                    type = sh.haven.core.data.db.entities.TunnelConfigType.CLOUDFLARE_ACCESS.name,
                    label = "Cloudflare Tunnel: $hostname",
                    configText = blob.encode(),
                )
                profile.copy(
                    tunnelConfigId = tunnelId,
                    port = 22,
                    proxyType = null,
                    proxyHost = null,
                ).also { repository.save(it) }
            } else {
                tunnelConfigRepository.deleteByOwner(profile.id)
                profile.also { repository.save(it) }
            }
            if (profile.isTls && previousEmbedded != null && previousEmbedded != stunnelBlob) {
                stunnelProfileSessionManager.removeAllSessionsForProfile(profile.id)
                updateServiceNotification()
            } else if (existing != null && routingOrEndpointChanged(existing, saved)) {
                disconnectSessionsOnRouteChange(existing, saved)
            }
        }
    }

    /**
     * #777: when a profile's proxy, tunnel, jump host, or host:port changes
     * while an SSH session is already open (or kept alive as a shell-less
     * jump carrier, #764), tear down the stale non-headless session so the
     * next tap dials through the newly configured route instead of reusing
     * the old direct SshConnection via `ensureShellForProfile`.
     */
    private fun routingOrEndpointChanged(a: ConnectionProfile, b: ConnectionProfile): Boolean =
        a.host != b.host ||
            a.port != b.port ||
            a.proxyType != b.proxyType ||
            a.proxyHost != b.proxyHost ||
            a.proxyPort != b.proxyPort ||
            a.proxyUser != b.proxyUser ||
            a.proxyPassword != b.proxyPassword ||
            a.tunnelConfigId != b.tunnelConfigId ||
            a.jumpProfileId != b.jumpProfileId

    private suspend fun disconnectSessionsOnRouteChange(
        previous: ConnectionProfile,
        updated: ConnectionProfile,
    ) {
        val sessions = sshSessionManager.getSessionsForProfile(updated.id)
        for (session in sessions) {
            if (session.headless) continue
            if (session.activeForwards.any { it.ruleId == "mcp-reverse-tunnel" }) continue
            sshSessionManager.removeSession(session.sessionId)
        }
        if (previous.tunnelConfigId != null && previous.tunnelConfigId != updated.tunnelConfigId) {
            runCatching { tunnelResolver.release(updated.id) }
        }
    }

    /**
     * One-shot fetch of an SSH profile's embedded Cloudflare Tunnel, if
     * any. The Connections screen calls this when opening the edit dialog
     * so the inline form can pre-populate. Returns the decrypted blob row;
     * null if the profile has no embedded tunnel.
     */
    suspend fun embeddedCloudflareTunnelFor(profileId: String): sh.haven.core.data.db.entities.TunnelConfig? =
        tunnelConfigRepository.findByOwner(profileId)

    /** Persist new sort order for a reordered list of top-level profile IDs. */
    fun createGroup(label: String) {
        viewModelScope.launch {
            connectionGroupDao.upsert(sh.haven.core.data.db.entities.ConnectionGroup(label = label))
        }
    }

    sealed class DestinationGroupChoice {
        data object FromFile : DestinationGroupChoice()
        data object None : DestinationGroupChoice()
        data class Existing(val groupId: String) : DestinationGroupChoice()
        data class NewGroup(val label: String) : DestinationGroupChoice()
    }

    data class SshImportSummary(
        val importedCount: Int,
        val skippedCount: Int,
        val createdGroupsCount: Int,
    )

    fun importSshHosts(
        selected: List<ImportedSshHost>,
        skippedCount: Int,
        destination: DestinationGroupChoice,
        onComplete: (SshImportSummary) -> Unit,
        onError: (String) -> Unit,
    ) {
        viewModelScope.launch {
            try {
                val summary = executeSshHostImport(
                    selected = selected,
                    skippedCount = skippedCount,
                    destination = destination,
                    connectionGroupDao = connectionGroupDao,
                    repository = repository,
                )
                onComplete(summary)
            } catch (e: Exception) {
                Log.e(TAG, "importSshHosts failed", e)
                onError(e.message ?: "Import failed")
            }
        }
    }

    fun renameGroup(id: String, label: String) {
        viewModelScope.launch {
            connectionGroupDao.getById(id)?.let {
                connectionGroupDao.upsert(it.copy(label = label))
            }
        }
    }

    fun deleteGroup(id: String) {
        viewModelScope.launch {
            // Move connections in this group to ungrouped
            connections.value.filter { it.groupId == id }.forEach { profile ->
                repository.save(profile.copy(groupId = null))
            }
            connectionGroupDao.deleteById(id)
        }
    }

    fun toggleGroupCollapsed(id: String) {
        viewModelScope.launch {
            connectionGroupDao.getById(id)?.let {
                connectionGroupDao.updateCollapsed(id, !it.collapsed)
            }
        }
    }

    fun toggleParentCollapsed(id: String) {
        viewModelScope.launch {
            preferencesRepository.toggleCollapsedParentProfile(id)
        }
    }

    fun toggleConnectionPinned(id: String) {
        viewModelScope.launch {
            preferencesRepository.toggleItemPinned(
                sh.haven.core.data.preferences.ProtectedItemKey.connection(id),
            )
        }
    }

    fun toggleConnectionLocked(
        id: String,
        unlockPromptTitle: String,
        unlockPromptSubtitle: String,
    ) {
        viewModelScope.launch {
            val key = sh.haven.core.data.preferences.ProtectedItemKey.connection(id)
            val currentlyLocked = preferencesRepository.isItemLocked(key)
            if (currentlyLocked) {
                val authorized = sh.haven.core.data.preferences.ProtectedItemKey.authorizeProtectedMutation(
                    currentlyLocked = true,
                    biometricGate = biometricGate,
                    promptTitle = unlockPromptTitle,
                    promptSubtitle = unlockPromptSubtitle,
                )
                if (!authorized) return@launch
                preferencesRepository.setItemLocked(key, false)
            } else {
                preferencesRepository.setItemLocked(key, true)
            }
        }
    }

    fun reorderGroups(orderedIds: List<String>) {
        viewModelScope.launch {
            orderedIds.forEachIndexed { index, id ->
                connectionGroupDao.updateSortOrder(id, index)
            }
        }
    }

    fun updateGroupSortOrder(id: String, sortOrder: Int) {
        viewModelScope.launch {
            connectionGroupDao.updateSortOrder(id, sortOrder)
        }
    }

    fun updateSortOrder(profileId: String, sortOrder: Int) {
        viewModelScope.launch {
            repository.updateSortOrder(profileId, sortOrder)
        }
    }

    fun updateGroupColor(id: String, colorTag: Int) {
        viewModelScope.launch {
            connectionGroupDao.getById(id)?.let {
                connectionGroupDao.upsert(it.copy(colorTag = colorTag))
            }
        }
    }

    /** Set (or clear, id=null) the group's default identity (#360). */
    fun setGroupIdentity(groupId: String, identityId: String?) {
        viewModelScope.launch {
            connectionGroupDao.getById(groupId)?.let {
                connectionGroupDao.upsert(it.copy(identityId = identityId))
            }
        }
    }

    /**
     * Returns true if the profile can connect without interactive dialogs.
     * VNC/RDP/SMB are excluded (they navigate to non-terminal screens).
     * SSH/Mosh/ET require a saved password or SSH keys.
     */
    /**
     * Build the pre-connect "knock" hook for a profile, or `null` if the
     * profile has no knock sequence configured (or the saved sequence
     * fails to parse — we keep that as a no-op rather than blocking the
     * connect, since the parser already gates the save button and an
     * unparseable string here means hand-edited / corrupted state).
     *
     * The returned suspend lambda fires the SPA packet and/or knock and writes
     * a one-line summary into [verboseLogger]. On failure it ALSO writes a
     * FAILED row to the ordinary connection log — these gates are non-fatal, so
     * without that a packet that never left is invisible and the connection
     * dies later as a plain read timeout against a port nothing ever opened
     * (#557). It still returns normally: the real connect attempt is left to
     * surface the actual symptom (timeout / connection refused / etc.), because
     * aborting here would mask cases where the firewall already opened the port
     * from a prior successful knock.
     */
    @androidx.annotation.VisibleForTesting
    internal fun buildKnockHook(
        profile: ConnectionProfile,
        verboseLogger: SshVerboseLogger?,
    ): (suspend () -> Unit)? {
        val spa = parseSpaConfig(profile)
        val sequence = KnockSequence.parse(
            profile.portKnockSequence,
            delayMs = profile.portKnockDelayMs,
        ).getOrNull()
        if (spa == null && sequence == null) return null
        return {
            // SPA runs first — it's the packet that opens the port. A knock
            // sequence, if also configured, stays a legacy fallback.
            if (spa != null) {
                recordSpaResult(profile.id, verboseLogger, spa, spaSender.send(profile.host, spa))
            }
            if (sequence != null) {
                recordKnockResult(profile.id, verboseLogger, sequence, portKnocker.knock(profile.host, sequence))
            }
        }
    }

    /** Parse a profile's SPA fields into a [SpaConfig], or null when SPA is disabled/invalid. */
    private fun parseSpaConfig(profile: ConnectionProfile): SpaConfig? =
        SpaConfig.parse(
            key = profile.spaKey,
            keyIsBase64 = profile.spaKeyBase64,
            hmacKey = profile.spaHmacKey,
            hmacKeyIsBase64 = profile.spaHmacKeyBase64,
            accessSpec = profile.spaAccessSpec,
            allowMode = profile.spaAllowMode,
            explicitIp = profile.spaExplicitIp,
            spaPort = profile.spaPort,
        ).getOrNull()

    private suspend fun recordSpaResult(
        profileId: String,
        verboseLogger: SshVerboseLogger?,
        config: SpaConfig,
        result: SpaResult,
    ) {
        val line = if (result.ok) {
            "[spa] ${config.accessSpec} -> sent ${result.packetLen}B in ${result.totalDurationMs}ms"
        } else {
            "[spa] ${config.accessSpec} -> failed after ${result.totalDurationMs}ms: ${result.error?.message}"
        }
        Log.d(TAG, line)
        verboseLogger?.logInfo(line)
        if (!result.ok) recordGateFailure(profileId, line)
    }

    private suspend fun recordKnockResult(
        profileId: String,
        verboseLogger: SshVerboseLogger?,
        sequence: KnockSequence,
        result: KnockResult,
    ) {
        val line = if (result.ok) {
            "[knock] ${sequence.format()} -> ok in ${result.totalDurationMs}ms"
        } else {
            "[knock] ${sequence.format()} -> failed after ${result.totalDurationMs}ms " +
                "(sent ${result.sentSteps}/${sequence.steps.size}): ${result.error?.message}"
        }
        Log.d(TAG, line)
        verboseLogger?.logInfo(line)
        if (!result.ok) recordGateFailure(profileId, line)
    }

    /**
     * Surface a failed pre-connect gate (SPA packet, port knock) in the NORMAL
     * connection log, not only the verbose one.
     *
     * These gates are deliberately non-fatal: the connect proceeds even when
     * the packet never left. That means a failure produces no error of its own
     * and the connection dies later as an ordinary connect timeout against a
     * port that was never opened — indistinguishable from the network being
     * down (#557). The step that guards the connection should not need a debug
     * setting switched on before anyone can discover it didn't happen.
     *
     * Correcting the claim this comment shipped with: a closed port does *not*
     * produce `SocketTimeoutException: Read timed out`. That message is a read
     * timeout on an already-established socket, so it means the opposite — the
     * port was open and something answered. See [SshConnectDiagnosis], which
     * now tells the two apart in the error the user actually sees.
     *
     * A FAILED row here can legitimately be followed by CONNECTED: the gate
     * failed, the connect was attempted regardless, and it may still succeed
     * (a knock is a no-op when the port is already open). The row records the
     * step, not the verdict on the session.
     */
    private suspend fun recordGateFailure(profileId: String, line: String) {
        connectionLogRepository.logEvent(
            profileId = profileId,
            status = ConnectionLog.Status.FAILED,
            details = line,
        )
    }

    /**
     * One-shot port-knock against [host] using a freshly-parsed [sequenceText].
     * Used by the connection-edit dialog's "Test knock" button to verify
     * the user's knockd config without committing the profile or
     * attempting a real service connect.
     *
     * Returns `(ok, message)` for the UI to render. Never throws.
     */
    suspend fun testKnock(
        host: String,
        sequenceText: String,
        delayMs: Int,
    ): Pair<Boolean, String> {
        val parsed = KnockSequence.parse(sequenceText, delayMs)
        val seq = parsed.getOrElse {
            return false to appContext.getString(
                R.string.connections_knock_invalid_sequence, it.message ?: "",
            )
        } ?: return false to appContext.getString(R.string.connections_knock_empty)
        if (host.isBlank()) {
            return false to appContext.getString(R.string.connections_knock_host_blank)
        }
        val result = portKnocker.knock(host, seq)
        return if (result.ok) {
            true to appContext.getString(
                R.string.connections_knock_success,
                result.sentSteps,
                result.totalDurationMs.toInt(),
            )
        } else {
            false to appContext.getString(
                R.string.connections_knock_failed,
                result.totalDurationMs.toInt(),
                result.error?.message ?: "unknown",
            )
        }
    }

    /**
     * One-shot SPA send against [host] using a pre-validated [config]. Used by
     * the connection-edit dialog's "Test SPA" button. Returns `(ok, message)`
     * for the UI; never throws.
     */
    suspend fun testSpa(host: String, config: SpaConfig): Pair<Boolean, String> {
        if (host.isBlank()) {
            return false to appContext.getString(R.string.connections_spa_host_blank)
        }
        val result = spaSender.send(host, config)
        return if (result.ok) {
            true to appContext.getString(
                R.string.connections_spa_success,
                result.packetLen,
                result.totalDurationMs.toInt(),
            )
        } else {
            false to appContext.getString(
                R.string.connections_spa_failed,
                result.totalDurationMs.toInt(),
                result.error?.message ?: "unknown",
            )
        }
    }

    private fun canAutoConnect(profile: ConnectionProfile, keys: List<SshKey>): Boolean = when {
        profile.isLocal -> true
        profile.isGuest -> true
        profile.isReticulum -> true
        profile.isRclone -> !profile.rcloneRemoteName.isNullOrBlank()
        // Connect only on explicit tap: a BT link is slow/blocking and needs the
        // adapter powered + the device in range (#406).
        profile.isBtSerial -> false
        // Connect only on explicit tap: BLE discovery + GATT connect is slow and
        // the device may be out of range.
        profile.isBleSerial -> false
        // Connect only on explicit tap: the device must be plugged in and the
        // USB permission prompt answered (#408).
        profile.isUsbSerial -> false
        profile.isVnc -> false
        profile.isRdp -> false
        profile.isSpice -> false
        profile.isGlkvm -> false
        profile.isSmb -> false
        profile.isSaf -> false
        profile.isEmail -> false
        profile.isOpenai -> false
        profile.isEternalTerminal || profile.isMosh || profile.isSsh ->
            !profile.sshPassword.isNullOrBlank() || (!profile.ignoreSavedKeys && keys.isNotEmpty()) || profile.keyId != null
        else -> false
    }

    /**
     * Launch all auto-connectable profiles in a group concurrently.
     * Skips already-connected profiles and profiles requiring interactive auth.
     */
    fun launchGroup(groupId: String) {
        if (_groupLaunchState.value != null) return

        viewModelScope.launch {
            val allProfiles = connections.value.filter { it.groupId == groupId }
            val statuses = profileStatuses.value
            val keys = sshKeys.value

            val disconnected = allProfiles.filter { statuses[it.id] != ProfileStatus.CONNECTED }
            val launchable = disconnected.filter { canAutoConnect(it, keys) }
            val skipped = disconnected.size - launchable.size

            if (launchable.isEmpty()) return@launch

            _groupLaunchState.value = GroupLaunchState(
                groupId = groupId,
                total = launchable.size,
                completed = 0,
                succeeded = 0,
                skipped = skipped,
                connectingIds = launchable.map { it.id }.toSet(),
            )

            val deferreds = launchable.map { profile ->
                async {
                    val success = try {
                        connectSilent(profile)
                        true
                    } catch (e: Exception) {
                        Log.e(TAG, "Group launch failed for ${LogRedact.of(profile.label)}: ${e.message}")
                        false
                    }
                    _groupLaunchState.update { state ->
                        state?.copy(
                            connectingIds = state.connectingIds - profile.id,
                            completed = state.completed + 1,
                            succeeded = state.succeeded + if (success) 1 else 0,
                        )
                    }
                    success
                }
            }

            val outcomes = deferreds.map { it.await() }
            val successCount = outcomes.count { it }

            if (successCount > 0) {
                launchable.firstOrNull()?.let { _navigateToTerminal.value = it.id }
            }

            delay(1500)
            _groupLaunchState.value = null
        }
    }

    fun reorderConnections(orderedIds: List<String>) {
        viewModelScope.launch {
            orderedIds.forEachIndexed { index, id ->
                repository.updateSortOrder(id, index)
            }
        }
    }

    fun duplicateConnection(id: String) {
        viewModelScope.launch {
            val profile = connections.value.find { it.id == id } ?: return@launch
            val newId = java.util.UUID.randomUUID().toString()
            val newLabel = "${profile.label} (copy)"
            val clonedTunnelId = tunnelConfigRepository.findByOwner(profile.id)?.let { owned ->
                tunnelConfigRepository.upsertEmbedded(
                    profileId = newId,
                    type = owned.type,
                    label = newLabel,
                    configText = owned.configText,
                )
            }
            val copy = profile.copy(
                id = newId,
                label = newLabel,
                lastConnected = null,
                tunnelConfigId = clonedTunnelId ?: profile.tunnelConfigId,
            )
            repository.save(
                sortOrderAfterSiblings(copy, existing = null, connections.value)
                    ?.let { copy.copy(sortOrder = it) }
                    ?: copy,
            )
        }
    }

    fun deleteConnection(
        id: String,
        authTitle: String = "Delete locked connection",
        authSubtitle: String? = null,
    ) {
        viewModelScope.launch {
            val key = sh.haven.core.data.preferences.ProtectedItemKey.connection(id)
            val profile = repository.getById(id)
            if (preferencesRepository.isItemLocked(key)) {
                val authorized = sh.haven.core.data.preferences.ProtectedItemKey.authorizeProtectedMutation(
                    currentlyLocked = true,
                    biometricGate = biometricGate,
                    promptTitle = authTitle,
                    promptSubtitle = authSubtitle ?: (profile?.label ?: id),
                )
                if (!authorized) return@launch
            }
            sessionManagerRegistry.disconnectProfile(id)
            sshSessionManager.teardownTunnelDependent(id)
            desktopSessionRegistry.closeHandle(id)?.invoke()
            localSessionManager.desktopManager.stopAll()
            updateServiceNotification()
            repository.delete(id)
            tunnelConfigRepository.deleteByOwner(id)
            preferencesRepository.clearCollapsedParentProfile(id)
            preferencesRepository.clearProtectedItem(key)
            // Symmetric cleanup (#839): drop the underlying rclone.conf section
            // when deleting the last RCLONE profile pointing at it so re-importing
            // later does not see an orphaned remote in config/listremotes.
            val remoteName = profile
                ?.takeIf { it.connectionType == "RCLONE" }
                ?.rcloneRemoteName
                ?.takeIf { it.isNotBlank() }
            if (remoteName != null) {
                val stillShared = repository.getAll().any {
                    it.id != id && it.connectionType == "RCLONE" && it.rcloneRemoteName == remoteName
                }
                if (!stillShared) {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            rcloneClient.initialize()
                            if (remoteName in rcloneClient.listRemotes()) {
                                rcloneClient.deleteRemote(remoteName)
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Try connecting with key auth (no password dialog). On failure, show password dialog.
     */
    /**
     * Dial [profile] as a one-off that never touches the database (#751).
     * The flag is set here rather than trusting the caller so no path can
     * accidentally dial a non-ephemeral profile through this entry point and
     * have it treated as saved (or vice versa). The PasswordDialog hides its
     * Remember tick for the resulting fallback prompt, and
     * [answerPasswordFallback] downgrades rememberPassword to null, so the
     * persist helpers never upsert the throwaway row.
     */
    fun connectEphemeral(profile: ConnectionProfile) {
        connect(profile.copy().also { it.ephemeral = true }, password = "")
    }

    fun connectWithKey(profile: ConnectionProfile) {
        if (profile.username.isBlank() && (profile.isSsh || profile.isReticulum)) {
            // Route through the prompt dialog so the user can supply a username first.
            _passwordFallback.value = profile
            return
        }
        connect(profile, password = "", keyOnly = true)
    }

    /**
     * Clear the saved SSH password for [profileId] (#121b). Mirror of the
     * existing `repository.save(profile.copy(sshPassword = password))`
     * remember-password path at line 1810 — same DAO call, just nulled.
     */
    fun forgetPassword(profileId: String) {
        viewModelScope.launch {
            val profile = repository.getById(profileId) ?: return@launch
            repository.save(profile.copy(sshPassword = null))
        }
    }

    fun dismissPasswordFallback() {
        _passwordFallback.value = null
        // If the dialog was opened for a tunnel-mode dependent (#121a),
        // dismissing means "skip this connect" — clear the pending
        // dependent so the next password dialog (e.g. an explicit SSH
        // login) doesn't accidentally trigger a tunnel retry.
        _pendingTunnelDependent.value = null
        _pendingDependentPassword.value = null
        _pendingDependentRememberPassword.value = null
    }

    /**
     * Answer the active password / key-passphrase fallback prompt with
     * [password] (and optional [username] / [rememberPassword]) and re-drive
     * the stalled connect — the same logic the dialog's onConnect runs. Used by
     * both the UI dialog and the MCP `answer_auth_prompt` verb. No-op when no
     * prompt is pending.
     */
    fun answerPasswordFallback(
        password: String,
        username: String? = null,
        rememberPassword: Boolean = false,
    ) {
        val profile = _passwordFallback.value ?: return
        val pending = _pendingTunnelDependent.value
        if (pending != null) {
            // Tunnel-mode (#121a): the prompt was opened for a VNC/RDP/SMB
            // dependent whose jump host needs a password — route to the
            // tunnel-replay path.
            connectTunnelDependentAfterAuth(
                jumpProfile = profile,
                dependentProfile = pending,
                password = password,
                rememberPassword = rememberPassword,
                dependentPassword = _pendingDependentPassword.value ?: "",
                dependentRememberPassword = _pendingDependentRememberPassword.value,
            )
        } else {
            connect(
                profile,
                password,
                // An ephemeral one-off (#751) has no row to remember into —
                // null keeps the persist helpers from upserting the
                // throwaway profile into the database.
                rememberPassword = if (profile.ephemeral) null else rememberPassword,
                usernameOverride = username,
            )
        }
        dismissPasswordFallback()
    }

    /**
     * Returns the jump host profile if it needs a password prompt before
     * the tunnel auto-connect can proceed (#121a). "Needs a prompt" means
     * the profile has no saved password, no assigned key, and no SSH key
     * in the keystore — software, FIDO or security-chip — that JSch could
     * try as a fallback. Returns null when at least one credential path is
     * available — the existing silent auto-connect handles those.
     */
    // internal for unit test (FIDO-jump-host-no-prompt regression, #286).
    internal suspend fun jumpHostNeedsPasswordPrompt(
        jumpProfileId: String,
    ): ConnectionProfile? {
        // A live jump session already exists → reuse it silently, no prompt.
        // Without this, the post-auth replay of connectVnc/connectRdp/connectSmb
        // re-prompts forever when the entered password wasn't saved ("remember"
        // off): the prompt check fires before connectJumpHost's connected-session
        // reuse, so it never sees that auth already succeeded — an endless
        // password loop, and cancelling left the now-open SSH session orphaned
        // (#121, KoriKraut). Also covers the case where the user already opened
        // the jump host in a Terminal tab.
        val alreadyConnected = sshSessionManager.getSessionsForProfile(jumpProfileId)
            .any { it.status == SshSessionManager.SessionState.Status.CONNECTED }
        if (alreadyConnected) return null

        val jp = repository.getById(jumpProfileId) ?: return null
        if (!jp.sshPassword.isNullOrBlank()) return null
        // "Use password only" — keys (explicit or keystore) are never offered,
        // so the prompt is the only credential path; fire it (#121).
        if (jp.ignoreSavedKeys) return jp
        if (jp.keyId != null) return null
        // connectJumpHost wires the FIDO authenticator + live prompter and
        // resolves the profile's full auth spec (#286), so recognise the
        // credentials it can complete WITHOUT a typed jump-host password and
        // don't pre-empt them with a prompt.
        val specs = jp.authMethodSpecs
        // An explicit spec key, or a live keyboard-interactive / TOTP round.
        if (specs.any {
                it is ConnectionProfile.AuthMethodSpec.KeyboardInteractive ||
                    it is ConnectionProfile.AuthMethodSpec.Totp ||
                    (it is ConnectionProfile.AuthMethodSpec.Key && it.keyId != null)
            }
        ) return null
        // The same pool shape the auth path reads (getAllDecryptedDetailed,
        // #559): declined keys are none of our business here, but the
        // hardware pools classify correctly instead of collapsing to bytes.
        val detailed = sshKeyRepository.getAllDecryptedDetailed()
        // An offer-enabled security-chip key joins the auto-offer pool via
        // KeystoreSshIdentity (resolveAnyUsableKeys appends it after the
        // software bundle), so it is a credential path the silent
        // auto-connect can complete — the #531 sibling: counting only the
        // byte-keyed pools pre-prompted for a password the connect never
        // needed.
        if (detailed.hardware.any { it.enabledForAuth }) return null
        val keys = detailed.keys.filter { it.enabledForAuth }
        // An offer-enabled sk-key: FIDO needs only a touch, and since #531
        // resolveAuthMethod auto-offers the FIDO pool with no spec needed —
        // so an enrolled key suppresses the prompt unconditionally (#286
        // covered only the explicit "Any hardware key" spec).
        if (keys.any { it.keyType.startsWith("sk-") }) return null
        // A usable unencrypted software key also suppresses the prompt; a
        // provider-held key doesn't — `resolveAnyUsableKeys` never offers one,
        // so counting it here suppressed the prompt and then had nothing to
        // connect with.
        if (keys.any { !it.isEncrypted && holdsLoadablePrivateKey(it.keyType) }) return null
        return jp
    }

    /**
     * After the password dialog resolves for a tunnel-mode prompt, save
     * the password (if requested) and replay the dependent connect.
     * Calling [connectJumpHost] with the entered password establishes
     * the SSH session up front; the subsequent dependent connect then
     * finds and reuses that session via the existing-session lookup at
     * [connectJumpHost]'s `firstOrNull { CONNECTED }` branch.
     */
    fun connectTunnelDependentAfterAuth(
        jumpProfile: ConnectionProfile,
        dependentProfile: ConnectionProfile,
        password: String,
        rememberPassword: Boolean?,
        // #729: a terminal-SSH dependent re-drives with the password (and
        // remember tick) its own dialog already collected; the jump failure
        // happened before the dependent's auth ever ran.
        dependentPassword: String = "",
        dependentRememberPassword: Boolean? = null,
    ) {
        viewModelScope.launch {
            try {
                if (rememberPassword == true && password.isNotBlank()) {
                    repository.save(jumpProfile.copy(sshPassword = password))
                }
                connectJumpHost(
                    jumpProfile.id,
                    password,
                    tunnelOwnerProfileId = dependentProfile.id,
                )
                connect(
                    dependentProfile,
                    password = dependentPassword,
                    rememberPassword = dependentRememberPassword,
                )
            } catch (e: Exception) {
                Log.e(TAG, "Tunnel-auth retry failed: ${e.message}", e)
                // A mistyped password lands here — re-open the prompt (user-driven,
                // cancellable) instead of dead-ending on a raw JSch message.
                // #729: keep the dependent's already-typed password queued
                // across retries — a repeated jump-leg failure must not lose
                // what the target's dialog collected the first time.
                handleTunnelJumpFailure(
                    e,
                    dependentProfile,
                    jumpProfile.id,
                    dependentPassword = dependentPassword,
                    dependentRememberPassword = dependentRememberPassword,
                )
            }
        }
    }

    /**
     * Surface a jump-host connect failure — the VNC/RDP/SMB-over-SSH tunnel
     * paths (#121a) and, since #729, a terminal-SSH dependent whose jump leg
     * failed. On an authentication failure with a recoverable credential path,
     * re-open the password prompt wired to [connectTunnelDependentAfterAuth] so
     * the user can enter or retry a password — mirroring the direct SSH tap's
     * key→password fallback — instead of dead-ending on a raw "Auth cancel for
     * methods 'password'" message (#121). Network and other failures fall
     * through to a clean [_error] string. Classification matches
     * [connectSsh]'s catch block.
     */
    // internal for unit test (#559: a declined key unlock must not surface
    // as an auth failure and re-open the password prompt).
    internal suspend fun handleTunnelJumpFailure(
        e: Exception,
        dependentProfile: ConnectionProfile,
        sshProfileId: String,
        // #729: a terminal-SSH dependent routes its jump failure through the
        // same replay path as the tunnel flows; its [_error] label differs.
        errorPrefix: String = "SSH tunnel",
        dependentPassword: String = "",
        dependentRememberPassword: Boolean? = null,
    ) {
        if (isKeyRefusal(e)) {
            // Same rule as connectSsh (#559): the user declined a key
            // ceremony on the jump host (software-key unlock, or the
            // security-chip sign prompt). The message contains
            // "authentication", so the classifier below would read it as an
            // auth failure and re-open the password prompt — offering another
            // way in after a refusal. Report the decline and stop.
            _error.value = (e.message ?: "").ifBlank { "Key unlock was declined" }
            return
        }
        val msg = e.message ?: ""
        val isNetworkError = e.isSshNetworkError()
        val isAuthMessage = !isNetworkError && (
            msg.contains("Auth fail", ignoreCase = true) ||
            msg.contains("Auth cancel", ignoreCase = true) ||
            msg.contains("authentication", ignoreCase = true) ||
            msg.contains("publickey", ignoreCase = true) ||
            // #729 follow-up: JSch throws "Incorrect passphrase provided."
            // synchronously from addIdentity when an encrypted key's stored
            // passphrase is wrong or stale (e.g. after a backup restore). The
            // direct path classifies it as recoverable and prompts (#292);
            // without this the jump leg dead-ended on the raw JSch string
            // instead of opening the jump's own prompt.
            msg.contains("passphrase", ignoreCase = true)
        )
        val jumpProfile = if (isAuthMessage) repository.getById(sshProfileId) else null
        if (jumpProfile != null) {
            Log.d(TAG, "Jump-host auth failed; prompting for password (${LogRedact.of(jumpProfile.label)})")
            _pendingTunnelDependent.value = dependentProfile
            _pendingDependentPassword.value = dependentPassword
            _pendingDependentRememberPassword.value = dependentRememberPassword
            _passwordFallback.value = jumpProfile
        } else {
            _error.value = "${errorPrefix}: ${msg.ifBlank { "connection failed" }}"
        }
    }

    fun connect(
        profile: ConnectionProfile,
        password: String,
        keyOnly: Boolean = false,
        rememberPassword: Boolean? = null,
        usernameOverride: String? = null,
        sessionName: String? = null,
        startupCommand: String? = null,
    ) {
        // Identity resolution (#360): for SSH-family profiles, substitute the
        // effective identity's username/password/key just before dialing, so
        // the whole downstream auth machinery sees ordinary inline
        // credentials. A no-op (returns the profile unchanged) when no
        // identity is assigned or resolvable, so existing per-host
        // credentials behave exactly as before. Needs a DAO read → suspend.
        if (profile.isSsh || profile.isReticulum) {
            viewModelScope.launch {
                val resolved = sshIdentityRepository.applyTo(profile)
                // If the caller didn't already carry a typed password, adopt
                // the identity's / profile's saved login password ONLY when the
                // profile is not key-auth (#381). Otherwise a stored login/sudo
                // password gets threaded into resolveAuthMethods as a key
                // passphrase or causes resolveAuthMethod to skip auto-key offer.
                val effectivePassword = jumpConnectPassword(
                    typedPassword = password,
                    jumpUsesKeyAuth = profileUsesKeyAuth(resolved),
                    savedSshPassword = resolved.sshPassword,
                )
                connectAfterIdentity(resolved, effectivePassword, keyOnly, rememberPassword, usernameOverride, sessionName, startupCommand)
            }
            return
        }
        connectAfterIdentity(profile, password, keyOnly, rememberPassword, usernameOverride, sessionName, startupCommand)
    }

    /** Post-identity dispatch: USB-drive preflight, then [connectInner]. */
    private fun connectAfterIdentity(
        profile: ConnectionProfile,
        password: String,
        keyOnly: Boolean,
        rememberPassword: Boolean?,
        usernameOverride: String?,
        sessionName: String?,
        startupCommand: String? = null,
    ) {
        // USB-drive bookmarks (#287): the "USB: …" connection's VM stops on
        // eject/sleep/app-restart, leaving the profile pointing at a dead
        // loopback port. connectionPreflight re-opens it (and refreshes the
        // profile's port/key) before dialing — a no-op for every other
        // profile, so this only adds a coroutine hop for USB-drive bookmarks.
        if (profile.usbDriveSerial != null) {
            viewModelScope.launch {
                when (val result = connectionPreflight.beforeConnect(profile)) {
                    is sh.haven.core.data.repository.ConnectionPreflight.Result.Block ->
                        _error.value = result.message
                    is sh.haven.core.data.repository.ConnectionPreflight.Result.Proceed ->
                        connectInner(result.profile, password, keyOnly, rememberPassword, usernameOverride, sessionName, startupCommand)
                }
            }
            return
        }
        connectInner(profile, password, keyOnly, rememberPassword, usernameOverride, sessionName, startupCommand)
    }

    private fun connectInner(
        profile: ConnectionProfile,
        password: String,
        keyOnly: Boolean = false,
        rememberPassword: Boolean? = null,
        usernameOverride: String? = null,
        sessionName: String? = null,
        startupCommand: String? = null,
    ) {
        if (profile.isLocal) {
            connectLocal(profile)
            return
        }
        if (profile.isGuest) {
            connectGuest(profile)
            return
        }
        if (profile.isSaf) {
            // SAF "local folder" locations (#415) have no connection to open — they're
            // browsed straight from the Files tab. No-op so a connect-by-id path (MCP
            // connect_profile, a deep link) can't misroute this host-less profile to SSH.
            return
        }
        if (profile.isBtSerial) {
            connectBtSerial(profile)
            return
        }
        if (profile.isBleSerial) {
            connectBleSerial(profile)
            return
        }
        if (profile.isUsbSerial) {
            connectUsbSerial(profile)
            return
        }
        if (profile.isVnc) {
            connectVnc(profile)
            return
        }
        if (profile.isRdp) {
            connectRdp(profile, password, rememberPassword)
            return
        }
        if (profile.isSpice) {
            connectSpice(profile)
            return
        }
        if (profile.isGlkvm) {
            val effectiveUser = usernameOverride?.takeIf { it.isNotBlank() } ?: profile.username
            connectGlkvm(profile, effectiveUser, password, rememberPassword)
            return
        }
        if (profile.isSmb) {
            connectSmb(profile, password, rememberPassword)
            return
        }
        if (profile.isRclone) {
            connectRclone(profile)
            return
        }
        if (profile.isEmail) {
            connectEmail(profile)
            return
        }
        if (profile.isOpenai) {
            connectOpenAI(profile)
            return
        }
        if (profile.isReticulum) {
            connectReticulum(profile)
            return
        }
        if (profile.isTls) {
            connectTls(profile)
            return
        }
        // Before the SSH fallback below: telnet has no username and no host key,
        // so falling through would prompt for a credential it never uses.
        if (profile.isTelnet) {
            connectTelnet(profile)
            return
        }
        // SSH-family: if the saved profile has no username, the user must supply one
        // at connect time via the prompt dialog. Resolve here, then thread the runtime
        // value through to the connect routines as a per-call override — the persisted
        // profile must not be mutated, since the whole point of leaving it blank is to
        // reuse one connection entry for many users.
        val runtimeUsername = usernameOverride?.takeIf { it.isNotBlank() }
        if (profile.username.isBlank() && runtimeUsername == null) {
            _passwordFallback.value = profile
            return
        }
        if (profile.isEternalTerminal) {
            connectEternalTerminal(profile, password, keyOnly, usernameOverride = runtimeUsername, startupCommand = startupCommand)
            return
        }
        if (profile.isMosh) {
            connectMosh(
                profile,
                password,
                keyOnly,
                usernameOverride = runtimeUsername,
                preselectedSessionName = sessionName,
                startupCommand = startupCommand,
            )
            return
        }
        // NetBird SSH JWT auth (#875): a NetBird SSH server authenticates a
        // JWT (OIDC device flow) as the SSH password. Resolve it before
        // connecting and hand it to connectSsh as the password.
        if (profile.tunnelConfigId != null &&
            sh.haven.core.tunnel.NetbirdSshJwt.isEnabledFromOptionsText(profile.sshOptions)
        ) {
            viewModelScope.launch {
                _connectingProfileId.value = profile.id
                _error.value = null
                try {
                    val jwt = withContext(Dispatchers.IO) {
                        tunnelResolver.resolveNetbirdSshJwt(profile) { uri ->
                            sh.haven.core.stepca.OidcAuthClient.DefaultLauncher(appContext)
                                .launch(Uri.parse(uri))
                        }
                    }
                    if (jwt.isNullOrBlank()) {
                        _error.value = "NetBird SSH auth needs a NetBird tunnel on this connection"
                        _connectingProfileId.value = null
                        return@launch
                    }
                    connectSsh(
                        profile, jwt, keyOnly = false, rememberPassword = false,
                        usernameOverride = runtimeUsername, preselectedSessionName = sessionName,
                    )
                } catch (e: Exception) {
                    _error.value = "NetBird SSH sign-in failed: ${e.message}"
                    _connectingProfileId.value = null
                }
            }
            return
        }
        connectSsh(profile, password, keyOnly, rememberPassword, usernameOverride = runtimeUsername, preselectedSessionName = sessionName)
    }

    private fun connectVnc(profile: ConnectionProfile) {
        val host = profile.host
        val port = profile.vncPort ?: profile.port
        val password = profile.vncPassword
        val username = profile.vncUsername
        viewModelScope.launch {
            repository.markConnected(profile.id)
            val sshProfileId = profile.vncSshProfileId
            if (profile.vncSshForward && sshProfileId != null) {
                // If the jump host has no saved credential and no key
                // JSch could try, prompt for a password up front instead
                // of silently failing the auto-connect (#121a).
                val needsPrompt = jumpHostNeedsPasswordPrompt(sshProfileId)
                if (needsPrompt != null) {
                    _pendingTunnelDependent.value = profile
                    _passwordFallback.value = needsPrompt
                    return@launch
                }
                // Auto-connect SSH tunnel host (reuses existing session if
                // available), mirroring the RDP path. The VNC screen itself
                // uses this sshSessionId to open the local forward.
                try {
                    _connectingProfileId.value = profile.id
                    val (sshSessionId, _) = connectJumpHost(
                        sshProfileId, "", tunnelOwnerProfileId = profile.id,
                    )
                    _navigateToVnc.value = VncNavigation(
                        host, port, password, username,
                        sshForward = true,
                        sshSessionId = sshSessionId,
                        profileId = profile.id,
                        colorDepth = profile.vncColorDepth,
                        // Knock not honoured on the SSH-forward path, but
                        // pass it through so the field stays a single
                        // source of truth at the call site.
                        portKnockSequence = profile.portKnockSequence,
                        portKnockDelayMs = profile.portKnockDelayMs,
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to connect SSH tunnel host for VNC", e)
                    handleTunnelJumpFailure(e, profile, sshProfileId)
                } finally {
                    _connectingProfileId.value = null
                }
            } else {
                _navigateToVnc.value = VncNavigation(
                    host, port, password, username,
                    sshForward = profile.vncSshForward,
                    profileId = profile.id,
                    colorDepth = profile.vncColorDepth,
                    portKnockSequence = profile.portKnockSequence,
                    portKnockDelayMs = profile.portKnockDelayMs,
                )
            }
        }
    }

    private fun connectRdp(
        profile: ConnectionProfile,
        password: String,
        rememberPassword: Boolean? = null,
    ) {
        val host = profile.host
        val port = profile.rdpPort
        val username = profile.rdpUsername ?: profile.username
        val rdpPassword = password.ifBlank { profile.rdpPassword ?: "" }
        val domain = profile.rdpDomain ?: ""
        viewModelScope.launch {
            if (rememberPassword == true && !profile.ephemeral && rdpPassword.isNotBlank()) {
                repository.save(profile.copy(rdpPassword = rdpPassword))
            }
            repository.markConnected(profile.id)
            val sshProfileId = profile.rdpSshProfileId
            if (profile.rdpSshForward && sshProfileId != null) {
                val needsPrompt = jumpHostNeedsPasswordPrompt(sshProfileId)
                if (needsPrompt != null) {
                    _pendingTunnelDependent.value = profile
                    _pendingDependentPassword.value = rdpPassword
                    _pendingDependentRememberPassword.value = rememberPassword
                    _passwordFallback.value = needsPrompt
                    return@launch
                }
                // Auto-connect SSH tunnel host (reuses existing session if available)
                try {
                    _connectingProfileId.value = profile.id
                    // Pass empty password — SSH profile uses its own auth (key or password)
                    val (sshSessionId, _) = connectJumpHost(
                        sshProfileId, "", tunnelOwnerProfileId = profile.id,
                    )
                    _navigateToRdp.value = RdpNavigation(
                        host, port, username, rdpPassword, domain,
                        sshForward = true,
                        sshSessionId = sshSessionId,
                        profileId = profile.id,
                        useNla = profile.rdpUseNla,
                        useKerberos = profile.rdpUseKerberos,
                        kdcUrl = profile.rdpKdcUrl,
                        colorDepth = profile.rdpColorDepth,
                        portKnockSequence = profile.portKnockSequence,
                        portKnockDelayMs = profile.portKnockDelayMs,
                        keyboardLayout = profile.keyboardLayout,
                        enableClipboard = profile.rdpClipboard,
                        audioMode = profile.rdpAudioMode,
                        sharedFolderUri = profile.rdpSharedFolderUri,
                        enableLocation = profile.rdpLocation,
                        enableCamera = profile.rdpCamera,
                        enableMicrophone = profile.rdpMicrophone,
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to connect SSH tunnel host for RDP", e)
                    handleTunnelJumpFailure(
                        e,
                        profile,
                        sshProfileId,
                        dependentPassword = rdpPassword,
                        dependentRememberPassword = rememberPassword,
                    )
                } finally {
                    _connectingProfileId.value = null
                }
            } else {
                _navigateToRdp.value = RdpNavigation(
                    host,
                    port,
                    username,
                    rdpPassword,
                    domain,
                    profile.rdpSshForward,
                    profileId = profile.id,
                    useNla = profile.rdpUseNla,
                    useKerberos = profile.rdpUseKerberos,
                    kdcUrl = profile.rdpKdcUrl,
                    colorDepth = profile.rdpColorDepth,
                    portKnockSequence = profile.portKnockSequence,
                    portKnockDelayMs = profile.portKnockDelayMs,
                    keyboardLayout = profile.keyboardLayout,
                    enableClipboard = profile.rdpClipboard,
                    audioMode = profile.rdpAudioMode,
                    sharedFolderUri = profile.rdpSharedFolderUri,
                    enableLocation = profile.rdpLocation,
                    enableCamera = profile.rdpCamera,
                    enableMicrophone = profile.rdpMicrophone,
                )
            }
        }
    }

    private fun connectSpice(profile: ConnectionProfile) {
        val host = profile.host
        val port = profile.spicePort ?: profile.port
        val password = profile.spicePassword
        viewModelScope.launch {
            repository.markConnected(profile.id)
            val sshProfileId = profile.spiceSshProfileId
            if (profile.spiceSshForward && sshProfileId != null) {
                val needsPrompt = jumpHostNeedsPasswordPrompt(sshProfileId)
                if (needsPrompt != null) {
                    _pendingTunnelDependent.value = profile
                    _passwordFallback.value = needsPrompt
                    return@launch
                }
                try {
                    _connectingProfileId.value = profile.id
                    val (sshSessionId, _) = connectJumpHost(
                        sshProfileId, "", tunnelOwnerProfileId = profile.id,
                    )
                    _navigateToSpice.value = SpiceNavigation(
                        host, port, password,
                        sshForward = true,
                        sshSessionId = sshSessionId,
                        profileId = profile.id,
                        keyboardLayout = profile.keyboardLayout,
                        compression = profile.spiceCompression,
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to connect SSH tunnel host for SPICE", e)
                    handleTunnelJumpFailure(e, profile, sshProfileId)
                } finally {
                    _connectingProfileId.value = null
                }
            } else {
                _navigateToSpice.value = SpiceNavigation(
                    host, port, password,
                    sshForward = profile.spiceSshForward,
                    profileId = profile.id,
                    keyboardLayout = profile.keyboardLayout,
                    compression = profile.spiceCompression,
                )
            }
        }
    }

    private fun connectGlkvm(
        profile: ConnectionProfile,
        user: String?,
        password: String?,
        rememberPassword: Boolean? = null,
    ) {
        val effectiveUser = user?.ifBlank { "admin" } ?: "admin"
        val effectivePassword = password?.takeIf { it.isNotBlank() }
            ?: profile.glkvmPassword?.takeIf { it.isNotBlank() }
        // kvmd rejects an empty `passwd` field with HTTP 400 ValidatorError
        // ("The argument is not a valid passwd characters"). Prompt for the web
        // UI password when none is stored yet (unless already connected, where
        // re-tapping only switches focus to the open Desktop tab).
        if (effectivePassword == null &&
            desktopSessionRegistry.statuses.value[profile.id] != sh.haven.core.data.desktop.DesktopStatus.CONNECTED
        ) {
            _passwordFallback.value = profile
            return
        }
        val host = profile.host
        val port = profile.glkvmPort ?: 443
        viewModelScope.launch {
            if (rememberPassword == true && !profile.ephemeral && effectivePassword != null) {
                repository.save(
                    profile.copy(
                        username = effectiveUser,
                        glkvmPassword = effectivePassword,
                    ),
                )
            }
            repository.markConnected(profile.id)
            val sshProfileId = profile.glkvmSshProfileId
            if (profile.glkvmSshForward && sshProfileId != null) {
                val needsPrompt = jumpHostNeedsPasswordPrompt(sshProfileId)
                if (needsPrompt != null) {
                    _pendingTunnelDependent.value = profile
                    _pendingDependentPassword.value = effectivePassword
                    _pendingDependentRememberPassword.value = rememberPassword
                    _passwordFallback.value = needsPrompt
                    return@launch
                }
                try {
                    _connectingProfileId.value = profile.id
                    val (sshSessionId, _) = connectJumpHost(
                        sshProfileId, "", tunnelOwnerProfileId = profile.id,
                    )
                    _navigateToGlkvm.value = GlkvmNavigation(
                        host, port, effectiveUser, effectivePassword,
                        targetLayout = profile.glkvmTargetLayout,
                        sshForward = true,
                        sshSessionId = sshSessionId,
                        profileId = profile.id,
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to connect SSH tunnel host for GLKVM", e)
                    handleTunnelJumpFailure(
                        e,
                        profile,
                        sshProfileId,
                        dependentPassword = effectivePassword ?: "",
                        dependentRememberPassword = rememberPassword,
                    )
                } finally {
                    _connectingProfileId.value = null
                }
            } else {
                _navigateToGlkvm.value = GlkvmNavigation(
                    host, port, effectiveUser, effectivePassword,
                    targetLayout = profile.glkvmTargetLayout,
                    sshForward = profile.glkvmSshForward,
                    profileId = profile.id,
                )
            }
        }
    }

    private fun connectSmb(
        profile: ConnectionProfile,
        password: String,
        rememberPassword: Boolean? = null,
    ) {
        val host = profile.host
        val port = profile.smbPort
        val shareName = profile.smbShare ?: return
        val smbUsername = profile.username
        val smbPassword = password.ifBlank { profile.smbPassword ?: "" }
        val domain = profile.smbDomain ?: ""
        viewModelScope.launch {
            if (rememberPassword == true && !profile.ephemeral && smbPassword.isNotBlank()) {
                repository.save(profile.copy(smbPassword = smbPassword))
            }
            repository.markConnected(profile.id)
            // Hoisted out of try so the catch block can see them when
            // cleaning up after a connect failure (#121).
            var sshClientCloseable: java.io.Closeable? = null
            var tunnelPort: Int? = null
            try {
                _connectingProfileId.value = profile.id
                val sshProfileId = profile.smbSshProfileId

                if (profile.smbSshForward && sshProfileId != null) {
                    val needsPrompt = jumpHostNeedsPasswordPrompt(sshProfileId)
                    if (needsPrompt != null) {
                        _pendingTunnelDependent.value = profile
                        _passwordFallback.value = needsPrompt
                        _connectingProfileId.value = null
                        return@launch
                    }
                    // Isolate the jump-host connect: an auth failure here is the
                    // SSH credential, not the SMB share's — route it to the
                    // password prompt rather than the SMB-auth error path (#121).
                    val sshSessionId = try {
                        connectJumpHost(sshProfileId, "", tunnelOwnerProfileId = profile.id).first
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to connect SSH tunnel host for SMB", e)
                        handleTunnelJumpFailure(e, profile, sshProfileId)
                        _connectingProfileId.value = null
                        return@launch
                    }
                    val sshClient = sshSessionManager.sessions.value[sshSessionId]?.client
                        ?: throw IllegalStateException("SSH tunnel session not found")
                    // Set up local port forward: random port -> remoteHost:smbPort
                    tunnelPort = withContext(Dispatchers.IO) {
                        sshClient.setPortForwardingL("127.0.0.1", 0, host, port)
                    }
                    sshClientCloseable = sshClient
                    Log.d(TAG, "SMB SSH tunnel: 127.0.0.1:$tunnelPort -> ${LogRedact.host(host, port)}")
                }

                // WireGuard / Tailscale routing — only used when not going
                // through SSH RemoteForward. SSH-forward already provides
                // tunneled connectivity via 127.0.0.1:<localPort>, and
                // routing the SMB profile's own tunnelConfigId through the
                // SSH session would be a double-hop. (#149)
                val socketFactory = if (sshClientCloseable == null) {
                    tunnelResolver.socketFactory(profile)
                } else {
                    null
                }

                // Knock against the SMB host only when going direct. When
                // tunneled via SSH RemoteForward the SMB server sees
                // packets from the SSH host's IP, so a knock from the
                // Android client wouldn't reach the right firewall —
                // the SSH session is already gating access in that case.
                if (sshClientCloseable == null) {
                    buildKnockHook(profile, verboseLogger = null)?.invoke()
                }

                val sessionId = smbSessionManager.registerSession(profile.id, profile.label)
                withContext(Dispatchers.IO) {
                    smbSessionManager.connectSession(
                        sessionId, host, port, shareName, smbUsername, smbPassword, domain,
                        sshClient = sshClientCloseable,
                        tunnelPort = tunnelPort,
                        socketFactory = socketFactory,
                    )
                }
                _navigateToSmb.value = profile.id
            } catch (e: Exception) {
                Log.e(TAG, "Failed to connect SMB", e)
                // Connect-failure cleanup — same pattern as the VNC/RDP
                // path in DesktopViewModel (#121). On failure neither the
                // local port forward nor the SSH tunnel-dependent set
                // unwound on its own, leaving the SSH session green-dotted
                // in the connections list and the next retry racing
                // against stale state.
                if (tunnelPort != null && sshClientCloseable is SshClient) {
                    try {
                        withContext(Dispatchers.IO) {
                            sshClientCloseable.delPortForwardingL("127.0.0.1", tunnelPort!!)
                        }
                    } catch (cleanupErr: Throwable) {
                        Log.w(TAG, "SMB tunnel cleanup failed after connect error", cleanupErr)
                    }
                }
                sshSessionManager.releaseTunnelDependent(profile.id)
                _error.value = "SMB: ${e.message}"
            } finally {
                _connectingProfileId.value = null
            }
        }
    }

    /**
     * Cancel an in-flight OAuth flow for [profile]. Best-effort: marks
     * the underlying rclone session ERROR so the UI clears the spinner;
     * the gomobile worker thread keeps running in the background until
     * app restart (rclone-android has no cancellation primitive).
     */
    fun cancelPendingOAuth(profile: ConnectionProfile) {
        rcloneSessionManager.getSessionsForProfile(profile.id).forEach {
            rcloneSessionManager.cancelPendingOAuth(it.sessionId)
        }
        // #839: marking the manager session is not enough on the stored-token
        // refresh path — connectRclone's connectSession call is still blocking
        // and its finally (which clears this) only runs when that returns.
        // Drop the UI wait state now so Cancel always stops the spinner.
        if (_connectingProfileId.value == profile.id) {
            _connectingProfileId.value = null
        }
    }

    /**
     * Force a fresh OAuth flow on an rclone profile by dropping the
     * stored remote in rclone's config, then running the normal connect
     * path (which sees no remote and starts OAuth via
     * [RcloneSessionManager.connectSession]). Use this when stored
     * tokens have gone stale and silent refresh is failing — saves the
     * user from delete-and-re-add the entire Haven profile (#108).
     *
     * Disconnects any live session first so the existing connection's
     * state doesn't survive the re-auth and confuse the next connect.
     */
    fun reauthRcloneProfile(profile: ConnectionProfile) {
        val remoteName = profile.rcloneRemoteName ?: return
        viewModelScope.launch {
            // Tear down any live rclone session for this profile before
            // we drop the underlying config. Otherwise the stale
            // session sits in CONNECTED with credentials that no
            // longer exist.
            rcloneSessionManager.removeAllSessionsForProfile(profile.id)
            val deleted = withContext(Dispatchers.IO) {
                try {
                    rcloneClient.deleteRemote(remoteName)
                    true
                } catch (e: Exception) {
                    Log.w(TAG, "deleteRemote('$remoteName') failed before re-auth: ${e.message}")
                    false
                }
            }
            if (!deleted) {
                // The stored remote survived, so the connect path below
                // would find it, see it still answers with the OLD token,
                // and mark it connected without ever starting a fresh
                // sign-in — re-authenticate silently doing nothing (#697).
                // Fail loudly instead.
                _error.value = "Couldn't drop the stored '$remoteName' credentials — re-authentication aborted. Try again, or delete and re-add the connection if it repeats."
                return@launch
            }
            connectRclone(profile)
        }
    }

    private fun connectRclone(profile: ConnectionProfile) {
        val remoteName = profile.rcloneRemoteName ?: return
        val provider = profile.rcloneProvider ?: ""
        viewModelScope.launch {
            repository.markConnected(profile.id)
            try {
                _connectingProfileId.value = profile.id
                // Route rclone's HTTP traffic through the per-profile
                // tunnel's SOCKS5 listener if one is configured (#149).
                // Set BEFORE the first RPC for this remote — rclone
                // caches HTTP clients per-fs, so a later swap wouldn't
                // take effect.
                val socksAddr = tunnelResolver.socksEndpoint(profile)
                rcloneClient.setProxy(socksAddr?.let { "socks5://${it.hostString}:${it.port}" })
                val sessionId = rcloneSessionManager.registerSession(profile.id, profile.label)
                withContext(Dispatchers.IO) {
                    rcloneSessionManager.connectSession(sessionId, remoteName, provider)
                }
                // If connected immediately (no OAuth needed), navigate to Files
                if (rcloneSessionManager.isProfileConnected(profile.id)) {
                    _navigateToRclone.value = profile.id
                }
                // Otherwise OAuth is in progress — the session will become
                // CONNECTED when the user completes the browser flow.
                // Watch for both terminal states: CONNECTED → navigate;
                // ERROR → surface the rclone error message as a toast so
                // the user isn't stuck on a silent spinner if OAuth fails
                // (browser dismissed, no browser app installed, bad
                // client_id, network blip during token exchange, etc).
                else {
                    launch {
                        rcloneSessionManager.sessions.collect { sessions ->
                            val ours = sessions.values.firstOrNull { it.profileId == profile.id }
                                ?: return@collect
                            when (ours.status) {
                                RcloneSessionManager.SessionState.Status.CONNECTED -> {
                                    _navigateToRclone.value = profile.id
                                    return@collect
                                }
                                RcloneSessionManager.SessionState.Status.ERROR -> {
                                    _error.value = ours.errorMessage
                                        ?: "rclone connection failed — see Settings → Connection log"
                                    _connectingProfileId.value = null
                                    return@collect
                                }
                                else -> Unit
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to connect rclone remote", e)
                _error.value = "rclone: ${e.message}"
            } finally {
                _connectingProfileId.value = null
            }
        }
    }

    /**
     * Connect an EMAIL (IMAP/SMTP) profile. Mirrors [connectRclone] with the
     * pre-connect SPA/knock layer: IMAP/SMTP runs over the JVM Jakarta Mail
     * engine routed through the per-profile tunnel's [javax.net.SocketFactory]
     * when configured (failing closed if a tunnel yields no factory).
     */
    private fun connectEmail(profile: ConnectionProfile) {
        viewModelScope.launch {
            _connectingProfileId.value = profile.id
            val verbose = SshVerboseLogger()
            val startedAt = System.currentTimeMillis()
            try {
                repository.markConnected(profile.id)

                // Pre-connect SPA/knock (R1) — guards the user's tunnel ingress
                // (profile.host) before any tunnel/transport resolves, for every
                // email provider. The receipt lands in this profile's log.
                buildKnockHook(profile, verbose)?.invoke()

                val username = (profile.emailUsername ?: profile.username).trim()
                val password = profile.emailPassword.orEmpty()
                if (username.isBlank() || password.isBlank()) {
                    throw IllegalStateException("Email username and password are required.")
                }

                if (profile.emailProvider?.equals("proton", ignoreCase = true) == true) {
                    throw IllegalStateException(
                        "Proton Mail support has been removed — edit this profile to use IMAP/SMTP instead.",
                    )
                }
                val params = buildImapParams(profile, username, password)

                val sessionId = mailSessionManager.registerSession(profile.id, profile.label, MailEngine.IMAP)

                mailSessionManager.connectSession(sessionId, params)

                _navigateToEmail.value = profile.id
                connectionLogRepository.logEvent(
                    profileId = profile.id,
                    status = ConnectionLog.Status.CONNECTED,
                    durationMs = System.currentTimeMillis() - startedAt,
                    details = "IMAP mail connected",
                    verboseLog = verbose.drain(),
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to connect email profile", e)
                _error.value = "Email: ${e.message}"
                connectionLogRepository.logEvent(
                    profileId = profile.id,
                    status = ConnectionLog.Status.FAILED,
                    durationMs = System.currentTimeMillis() - startedAt,
                    details = e.message,
                    verboseLog = verbose.drain(),
                )
            } finally {
                _connectingProfileId.value = null
            }
        }
    }

    /**
     * Connect an OPENAI profile: tunnel resolve (fail closed, R7) → register
     * session → `GET /v1/models` verify (populates the model list) → navigate
     * to the chat screen. No credential prompt: the API key lives on the
     * profile, and a keyless endpoint (llama-server) is legitimate.
     */
    private fun connectOpenAI(profile: ConnectionProfile) {
        viewModelScope.launch {
            _connectingProfileId.value = profile.id
            val startedAt = System.currentTimeMillis()
            try {
                repository.markConnected(profile.id)
                // AI route carrier first: the SSH forward / mesh bridge must
                // be listening before the endpoint is probed through it. An
                // unrouted profile gets [AiRouteSetup.Direct] and falls
                // straight through to the per-profile tunnel resolution.
                val route = setupAiRoute(profile)
                if (route is AiRouteSetup.PasswordPrompt) {
                    // Password prompt raised for the carrier's jump host; the
                    // user's answer replays connect via the tunnel-dependent
                    // path. Nothing failed — leave the dialog standing.
                    _connectingProfileId.value = null
                    return@launch
                }
                val params = buildOpenAiParams(profile, route as AiRouteSetup)
                val sessionId = openAiSessionManager.registerSession(profile.id, profile.label)
                openAiSessionManager.connectSession(sessionId, params)
                _navigateToChat.value = profile.id
                connectionLogRepository.logEvent(
                    profileId = profile.id,
                    status = ConnectionLog.Status.CONNECTED,
                    durationMs = System.currentTimeMillis() - startedAt,
                    details = "OpenAI endpoint connected (${openAiSessionManager.modelsForProfile(profile.id).size} models" +
                        ((route as? AiRouteSetup.Routed)?.let { ", routed via ${it.routeType} carrier" } ?: "") + ")",
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to connect OpenAI endpoint", e)
                // Route setup failures are surfaced by their own path (the
                // password prompt, or a specific carrier message) — don't
                // paper over them with the generic endpoint error.
                if (e !is AiRouteSilentFailure) {
                    _error.value = "AI endpoint: ${e.message}"
                }
                connectionLogRepository.logEvent(
                    profileId = profile.id,
                    status = ConnectionLog.Status.FAILED,
                    durationMs = System.currentTimeMillis() - startedAt,
                    details = e.message,
                )
            } finally {
                _connectingProfileId.value = null
            }
        }
    }

    private fun connectTls(profile: ConnectionProfile) {
        viewModelScope.launch {
            _connectingProfileId.value = profile.id
            val startedAt = System.currentTimeMillis()
            try {
                if (!profile.ephemeral) {
                    repository.markConnected(profile.id)
                }
                val tunnelId = profile.tunnelConfigId
                    ?: tunnelConfigRepository.findByOwner(profile.id)?.id
                    ?: throw java.io.IOException("No TLS (stunnel) configuration saved for \"${profile.label}\"")
                val rules = portForwardRepository.observeForProfile(profile.id).first()
                val state = stunnelProfileSessionManager.connect(
                    profileId = profile.id,
                    label = profile.label,
                    tunnelConfigId = tunnelId,
                    rules = rules,
                )
                updateServiceNotification()
                connectionLogRepository.logEvent(
                    profileId = profile.id,
                    status = ConnectionLog.Status.CONNECTED,
                    durationMs = System.currentTimeMillis() - startedAt,
                    details = "TLS (stunnel) connected (${state.activeForwards.size} port forward(s) active)",
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to connect TLS (stunnel) profile", e)
                _error.value = "TLS (stunnel): ${e.message}"
                connectionLogRepository.logEvent(
                    profileId = profile.id,
                    status = ConnectionLog.Status.FAILED,
                    durationMs = System.currentTimeMillis() - startedAt,
                    details = e.message,
                )
            } finally {
                _connectingProfileId.value = null
            }
        }
    }

    /**
     * Open a plaintext telnet session (#964). No credential, no host key and no
     * local PTY: the server's telnetd allocates the shell, so all this has to do
     * is dial the socket and hand the byte stream to the terminal.
     */
    private fun connectTelnet(profile: ConnectionProfile) {
        viewModelScope.launch {
            val existing = telnetSessionManager.getSessionsForProfile(profile.id)
            if (existing.any { it.status == sh.haven.core.telnet.TelnetSessionManager.SessionState.Status.CONNECTED }) {
                _navigateToTerminal.value = profile.id
                return@launch
            }
            _connectingProfileId.value = profile.id
            _error.value = null
            val startedAt = System.currentTimeMillis()
            val sessionId = telnetSessionManager.registerSession(
                profileId = profile.id,
                label = profile.label,
                host = profile.host,
                port = profile.port,
            )
            try {
                val dialer = tunnelResolver.socketDialer(profile)
                telnetSessionManager.connectSession(sessionId, socketDialer = dialer) // opens the socket (IO)
                repository.markConnected(profile.id)
                connectionLogRepository.logEvent(
                    profile.id,
                    ConnectionLog.Status.CONNECTED,
                    durationMs = System.currentTimeMillis() - startedAt,
                    details = "telnet ${profile.host}:${profile.port} up (plaintext, no encryption)",
                )
                startForegroundServiceIfNeeded()
                _navigateToTerminal.value = profile.id
            } catch (e: Exception) {
                val reason = telnetFailureHint(e)
                Log.e(TAG, "connectTelnet failed: $reason", e)
                connectionLogRepository.logEvent(
                    profile.id,
                    ConnectionLog.Status.FAILED,
                    durationMs = System.currentTimeMillis() - startedAt,
                    details = "telnet connect to ${profile.host}:${profile.port} failed: $reason",
                )
                telnetSessionManager.removeSession(sessionId)
                _error.value = reason
                userMessageBus.error("${profile.label}: $reason")
            } finally {
                _connectingProfileId.value = null
            }
        }
    }

    /**
     * Switched on exception type rather than message text: the socket layer's
     * wording varies by API level, and a bare `ECONNREFUSED` tells the user
     * nothing about telnetd.
     */
    private fun telnetFailureHint(e: Exception): String = when (e) {
        is java.net.ConnectException ->
            "the server refused the connection — telnetd may not be listening on that port"
        is java.net.SocketTimeoutException ->
            "the server did not answer within the connect timeout"
        is java.net.UnknownHostException ->
            "that host name could not be resolved"
        is java.io.EOFException ->
            "the server closed the connection"
        else -> e.message ?: e.javaClass.simpleName
    }

    /** One live AI route carrier per routed OPENAI profile (in-memory). */
    private sealed interface AiRouteSetup {
        /** Unrouted profile — dial per-profile tunnel or direct as usual. */
        data object Direct : AiRouteSetup
        /** Carrier's jump host raised the password prompt; connect aborts and replays. */
        data object PasswordPrompt : AiRouteSetup
        /** Carrier established; the endpoint dials this loopback bind. */
        data class Routed(val routeType: String, val factory: sh.haven.core.tunnel.LoopbackSocketFactory) : AiRouteSetup
    }

    /** Route setup failure whose message was already surfaced to the user. */
    private class AiRouteSilentFailure(message: String) : Exception(message)

    /**
     * Establish the AI route carrier for a routed OPENAI profile. SSH
     * mirrors [connectSmb]'s tunnel setup (jump-host auth incl. the
     * password-prompt replay, LOCAL forward on a random port, tunnel lease);
     * Reticulum mirrors [sh.haven.app.agent.McpTools]'s forward activation.
     *
     * Reticulum carriers must already be connected — a forward-only consumer
     * can't keep the RNS stack alive without a session of its own, and
     * silently dialling the carrier would spawn a visible terminal tab. So
     * the route fails closed with an instruction rather than auto-dialling.
     */
    private suspend fun setupAiRoute(profile: ConnectionProfile): AiRouteSetup {
        val routeType = profile.aiRouteType
        val carrierId = profile.aiRouteProfileId
        if (!sh.haven.core.openai.AiRoute.isRouted(routeType, carrierId)) {
            if (routeType != null && !sh.haven.core.openai.AiRoute.isKnownRouteType(routeType)) {
                throw IllegalStateException("Unknown AI route carrier type '$routeType' — refusing to connect.")
            }
            return AiRouteSetup.Direct
        }
        // A retry (password replay, or a second connect without a
        // disconnect in between) must not mint a second forward — the old
        // one would leak until the carrier goes away.
        aiRouteRegistry.release(profile.id)
        val carrier = repository.getById(carrierId ?: return AiRouteSetup.Direct)
            ?: throw IllegalStateException("AI route carrier profile not found")
        val (targetHost, targetPort) = sh.haven.core.openai.AiRoute
            .endpointHostPort(profile.host, profile.port)
        return when (routeType) {
            "SSH" -> setupSshAiRoute(profile, carrier, targetHost, targetPort)
            "RETICULUM" -> setupReticulumAiRoute(profile, carrier, targetHost, targetPort)
            else -> AiRouteSetup.Direct // unreachable — isRouted checked above
        }
    }

    private suspend fun setupSshAiRoute(
        profile: ConnectionProfile,
        carrier: ConnectionProfile,
        targetHost: String,
        targetPort: Int,
    ): AiRouteSetup {
        if (!carrier.isSsh) {
            throw IllegalStateException("AI route carrier '${carrier.label}' is not an SSH profile")
        }
        val needsPrompt = jumpHostNeedsPasswordPrompt(carrier.id)
        if (needsPrompt != null) {
            // Same tunnel-mode prompt the VNC/RDP/SMB rows use (#121a): the
            // answer replays connect(dependent) through
            // [connectTunnelDependentAfterAuth].
            _pendingTunnelDependent.value = profile
            _passwordFallback.value = needsPrompt
            return AiRouteSetup.PasswordPrompt
        }
        val sshSessionId = try {
            connectJumpHost(carrier.id, "", tunnelOwnerProfileId = profile.id).first
        } catch (e: Exception) {
            Log.e(TAG, "Failed to connect AI route carrier (SSH)", e)
            handleTunnelJumpFailure(e, profile, carrier.id)
            throw AiRouteSilentFailure("AI route carrier connect failed: ${e.message}")
        }
        val sshClient = sshSessionManager.sessions.value[sshSessionId]?.client
            ?: throw IllegalStateException("AI route carrier session not found")
        val tunnelPort = withContext(Dispatchers.IO) {
            sshClient.setPortForwardingL("127.0.0.1", 0, targetHost, targetPort)
        }
        val lease = sshSessionManager.acquireTunnelLease(
            sshSessionId,
            profile.id,
            tunnelPort,
            onParentGone = {
                // Carrier session gone (user disconnect, network death,
                // jump cascade): every route the carrier carried is dead —
                // release them and fail their sessions rather than leaving
                // a green dot over a dead forward. Runs on the removeSession
                // caller thread.
                viewModelScope.launch { aiRouteRegistry.carrierGone(carrier.id) }
            },
        )
        aiRouteRegistry.register(
            sh.haven.core.openai.AiRouteRegistry.Handle(
                ownerProfileId = profile.id,
                carrierProfileId = carrier.id,
                release = { lease.close() },
                onUnreachable = {
                    openAiSessionManager.failSessionsForProfile(
                        profile.id,
                        "AI route SSH carrier session ended — the routed endpoint is unreachable.",
                    )
                },
            ),
        )
        Log.d(TAG, "AI route (SSH): 127.0.0.1:$tunnelPort -> ${LogRedact.host(targetHost, targetPort)} via ${LogRedact.of(carrier.label)}")
        return AiRouteSetup.Routed("SSH", sh.haven.core.tunnel.LoopbackSocketFactory(tunnelPort))
    }

    private suspend fun setupReticulumAiRoute(
        profile: ConnectionProfile,
        carrier: ConnectionProfile,
        targetHost: String,
        targetPort: Int,
    ): AiRouteSetup {
        if (!carrier.isReticulum) {
            throw IllegalStateException("AI route carrier '${carrier.label}' is not a Reticulum profile")
        }
        // Fail closed when the carrier isn't live: a forward registered
        // against a carrier with zero sessions dies with the RNS stack
        // teardown, and auto-dialling the carrier here would open a
        // terminal tab the user never asked for.
        val connected = reticulumSessionManager.getSessionsForProfile(carrier.id)
            .firstOrNull { it.status == ReticulumSessionManager.SessionState.Status.CONNECTED }
            ?: throw IllegalStateException(
                "Reticulum carrier '${carrier.label}' is not connected — connect it first (the mesh stack cannot be started for a chat route alone).",
            )
        val bound = reticulumForwardServer.startLocalForward(
            carrier.id, connected.destinationHash, "127.0.0.1", 0, targetHost, targetPort,
        )
        aiRouteRegistry.register(
            sh.haven.core.openai.AiRouteRegistry.Handle(
                ownerProfileId = profile.id,
                carrierProfileId = carrier.id,
                release = { reticulumForwardServer.stopForward(carrier.id, bound) },
                onUnreachable = {
                    openAiSessionManager.failSessionsForProfile(
                        profile.id,
                        "AI route Reticulum carrier session ended — the routed endpoint is unreachable.",
                    )
                },
            ),
        )
        Log.d(TAG, "AI route (Reticulum): 127.0.0.1:$bound -> ${LogRedact.host(targetHost, targetPort)} via ${LogRedact.of(carrier.label)}")
        return AiRouteSetup.Routed("RETICULUM", sh.haven.core.tunnel.LoopbackSocketFactory(bound))
    }

    /** Tear down the AI route carrier [profileId] owns, if any. Idempotent. */
    private fun releaseAiRoute(profileId: String) = aiRouteRegistry.release(profileId)

    /**
     * AI route teardown from the disconnect path: release the routes
     * [profileId] owns (it's the endpoint) and cascade the ones it carries
     * (it's the carrier — the routed endpoints' sessions must not sit green
     * over a dead forward).
     */
    private fun teardownAiRoutesFor(profileId: String) {
        aiRouteRegistry.teardownFor(profileId)
    }

    /**
     * AI-endpoint transport: route HTTP through the AI route carrier when
     * one is configured (never also through the profile's own tunnel — the
     * carrier IS the transport, and stacking both is a double-hop), else
     * through the per-profile tunnel via a JVM [javax.net.SocketFactory].
     * Fail closed (R7) when a configured route yields no factory.
     */
    private suspend fun buildOpenAiParams(
        profile: ConnectionProfile,
        route: AiRouteSetup,
    ): OpenAiConnectParams {
        val dial = if (route is AiRouteSetup.Routed) {
            sh.haven.core.openai.AiRoute.dialFactory(
                routed = true,
                routeFactory = route.factory,
                tunnelFactory = null,
                tunnelConfigured = false,
            )
        } else {
            val tunnelFactory = tunnelResolver.socketFactory(profile)
            sh.haven.core.openai.AiRoute.dialFactory(
                routed = false,
                routeFactory = null,
                tunnelFactory = tunnelFactory,
                tunnelConfigured = profile.tunnelConfigId != null,
            )
        }
        val factory = when (dial) {
            is sh.haven.core.openai.AiRoute.Dial.Refused -> throw IllegalStateException(dial.reason)
            is sh.haven.core.openai.AiRoute.Dial.Via -> dial.factory
        }
        return OpenAiConnectParams(
            baseUrl = profile.openaiBaseUrl,
            pathPrefix = profile.openaiPathPrefix?.trim()?.ifBlank { null },
            apiKey = profile.openaiApiKey?.ifBlank { null },
            protocol = sh.haven.core.openai.AiProtocol.fromStored(profile.aiProtocol),
            socketFactory = factory,
            tunnelConfigured = route !is AiRouteSetup.Routed && profile.tunnelConfigId != null,
            routeType = (route as? AiRouteSetup.Routed)?.routeType,
        )
    }

    /**
     * IMAP transport: route IMAP/SMTP through the per-profile tunnel via a JVM
     * [javax.net.SocketFactory]. Fail closed (R7) when a tunnel is configured
     * but yields no factory; a null factory with no tunnel is a normal direct
     * connection.
     */
    private suspend fun buildImapParams(
        profile: ConnectionProfile,
        username: String,
        password: String,
    ): MailConnectParams.Imap {
        val server = profile.emailServer?.trim().orEmpty()
        if (server.isBlank()) throw IllegalStateException("IMAP server is required.")
        val factory = tunnelResolver.socketFactory(profile)
        if (profile.tunnelConfigId != null && factory == null) {
            throw IllegalStateException(
                "Tunnel configured but provides no socket factory — refusing to connect IMAP directly.",
            )
        }
        return MailConnectParams.Imap(
            username = username,
            password = password,
            server = server,
            port = profile.emailPort,
            smtpPort = profile.emailSmtpPort,
            tls = profile.emailTls,
            // SMTP host (smtp.gmail.com vs imap.gmail.com); null falls back to `server`.
            smtpServer = profile.emailSmtpServer?.trim()?.ifBlank { null },
            socketFactory = factory,
        )
    }

    val desktopSetupState: StateFlow<sh.haven.core.local.ProotManager.DesktopSetupState> =
        localSessionManager.prootManager.desktopState

    /** Desktop process states from DesktopManager. */
    val desktopStates: StateFlow<Map<sh.haven.core.local.ProotManager.DesktopEnvironment, sh.haven.core.local.DesktopManager.DesktopInstance>> =
        localSessionManager.desktopManager.desktops

    /** All installed desktop environments. */
    val installedDesktops: Set<sh.haven.core.local.ProotManager.DesktopEnvironment>
        get() = localSessionManager.prootManager.installedDesktops

    /** Currently-active distro id (e.g. "alpine-3.21", "debian-bookworm"). */
    val activeDistroId: StateFlow<String> =
        localSessionManager.prootManager.activeDistroIdFlow

    /** Rootfs install progress for the active distro (NotInstalled/Downloading/Extracting/Ready/Error). */
    val rootfsSetupState: StateFlow<sh.haven.core.local.ProotManager.SetupState> =
        localSessionManager.prootManager.state

    /** Distros installed on this device (filesystem-derived). */
    val installedDistros: List<sh.haven.core.local.proot.Distro>
        get() = localSessionManager.prootManager.installedDistros

    /** Catalog distros that could be added (arch-compatible, not installed). */
    val availableDistros: List<sh.haven.core.local.proot.Distro>
        get() = localSessionManager.prootManager.availableDistros

    /** Switch the active distro — affects which rootfs subsequent DE ops use. */
    fun switchActiveDistro(distroId: String) {
        localSessionManager.prootManager.setActiveDistroId(distroId)
    }

    /**
     * Guest-wide "share device storage" preference (#301, #849). Surfaced
     * here so a LOCAL profile's editor can reach it without the desktop
     * screen. Global, not per-profile: applies to every local shell on the
     * next launch. Mirrors DesktopViewModel.shareStorageWithGuest.
     */
    val shareStorageWithGuest: StateFlow<Boolean> =
        localSessionManager.prootManager.shareStorageWithGuestFlow

    fun setShareStorageWithGuest(enabled: Boolean) {
        localSessionManager.prootManager.setShareStorageWithGuest(enabled)
    }

    /**
     * Delete a distro's rootfs. Reclaims the disk space and is the
     * recovery path when an install lands in a broken state. If the
     * deleted distro was active, ProotManager switches to the first
     * remaining installed one. Also stops any running DEs on the
     * deleted distro since their rootfs is about to disappear.
     */
    fun deleteDistro(distroId: String) {
        val pm = localSessionManager.prootManager
        // Stop any DEs running on the doomed distro before pulling
        // the rootfs out from under them.
        if (pm.activeDistroId == distroId) {
            localSessionManager.desktopManager.stopAll()
        }
        pm.deleteDistro(distroId)
    }

    /**
     * Make [distro] the active distro and install its rootfs. The
     * common path for "+ Add another distro" — selecting one already
     * installed just switches to it via [switchActiveDistro]; this
     * action both switches AND triggers the download/extract flow.
     *
     * If the rootfs install fails the active distro reverts to the
     * previous selection so the user isn't left with an "active but
     * missing" distro where Haven thinks no rootfs is installed.
     */
    fun addDistro(distro: sh.haven.core.local.proot.Distro) {
        val pm = localSessionManager.prootManager
        val previousActive = pm.activeDistroId
        pm.setActiveDistroId(distro.id)
        viewModelScope.launch {
            try {
                pm.installRootfs()
                val state = pm.state.value
                if (state is sh.haven.core.local.ProotManager.SetupState.Error) {
                    Log.w(TAG, "addDistro: ${distro.id} install failed (${state.message}), reverting to $previousActive")
                    pm.setActiveDistroId(previousActive)
                }
            } catch (e: Exception) {
                Log.e(TAG, "addDistro: ${distro.id} install threw", e)
                pm.setActiveDistroId(previousActive)
            }
        }
    }

    /** Install a desktop environment (packages only, does not auto-start). */
    fun setupDesktop(
        vncPassword: String,
        de: sh.haven.core.local.ProotManager.DesktopEnvironment = sh.haven.core.local.ProotManager.DesktopEnvironment.XFCE4,
        addons: Set<sh.haven.core.local.ProotManager.DesktopAddon> = emptySet(),
    ) {
        viewModelScope.launch {
            val prootManager = localSessionManager.prootManager
            prootManager.setupDesktop(vncPassword, de)

            // Install optional desktop add-ons (panel, file manager, etc.)
            if (addons.isNotEmpty() && prootManager.desktopState.value is sh.haven.core.local.ProotManager.DesktopSetupState.Complete) {
                prootManager.installAddons(addons)
            }

            Log.d(TAG, "Desktop setup result: ${prootManager.desktopState.value}")
            // Don't reset state here — let the dialog observe Complete and auto-dismiss
        }
    }

    /** Uninstall a desktop environment. */
    fun uninstallDesktop(de: sh.haven.core.local.ProotManager.DesktopEnvironment) {
        viewModelScope.launch {
            try {
                // Stop if running
                localSessionManager.desktopManager.stopDesktop(de)
                localSessionManager.prootManager.uninstallDesktop(de)
                localSessionManager.prootManager.resetDesktopState()
            } catch (e: Exception) {
                Log.e(TAG, "uninstallDesktop failed for ${LogRedact.of(de.label)}", e)
                _error.value = "Uninstall failed: ${e.message}"
            }
        }
    }

    /** Prompt for desktop VNC password when no stored password is available. */
    data class DesktopVncPasswordPrompt(
        val de: sh.haven.core.local.ProotManager.DesktopEnvironment,
        val port: Int,
    )
    private val _desktopVncPasswordPrompt = MutableStateFlow<DesktopVncPasswordPrompt?>(null)
    val desktopVncPasswordPrompt: StateFlow<DesktopVncPasswordPrompt?> = _desktopVncPasswordPrompt.asStateFlow()

    fun onDesktopVncPasswordEntered(password: String) {
        val prompt = _desktopVncPasswordPrompt.value ?: return
        _desktopVncPasswordPrompt.value = null
        // Save for next time
        localSessionManager.prootManager.storedVncPassword = password
        _navigateToVnc.value = VncNavigation("localhost", prompt.port, password)
    }

    fun dismissDesktopVncPasswordPrompt() {
        _desktopVncPasswordPrompt.value = null
    }

    /** Start a desktop environment and navigate to viewer. */
    fun startDesktop(de: sh.haven.core.local.ProotManager.DesktopEnvironment) {
        viewModelScope.launch {
            val desktopManager = localSessionManager.desktopManager
            val shellCmd = preferencesRepository.waylandShellCommand.first()
            Log.d(TAG, "startDesktop: ${LogRedact.of(de.label)} shell=$shellCmd")
            withContext(Dispatchers.IO) {
                desktopManager.startDesktop(de, shellCmd)
            }
            val state = desktopManager.desktops.value[de]
            Log.d(TAG, "startDesktop: state after start = ${state?.state}")
            if (de.isNative) {
                delay(2000)
                _navigateToWayland.value = true
            } else {
                val port = desktopManager.getVncPort(de) ?: 5901
                Log.d(TAG, "startDesktop: VNC port=$port")
                // Look up VNC password: stored from setup, then saved profiles
                val pwd = localSessionManager.prootManager.storedVncPassword
                    ?: connections.value
                        .find { it.isVnc && it.host == "localhost" }
                        ?.vncPassword
                Log.d(TAG, "startDesktop: waiting for VNC server on port $port...")
                // Wait up to 8s for VNC port to become available
                val ready = withContext(Dispatchers.IO) {
                    repeat(16) {
                        try {
                            java.net.Socket("127.0.0.1", port).close()
                            return@withContext true
                        } catch (_: Exception) {
                            delay(500)
                        }
                    }
                    false
                }
                if (ready) {
                    if (pwd == null) {
                        // No stored password — prompt the user (VNC may or may not need auth,
                        // but it's better to ask than to fail silently)
                        Log.d(TAG, "startDesktop: VNC needs auth but no password stored, prompting")
                        _desktopVncPasswordPrompt.value = DesktopVncPasswordPrompt(de, port)
                    } else {
                        Log.d(TAG, "startDesktop: VNC server ready, navigating to localhost:$port")
                        _navigateToVnc.value = VncNavigation("localhost", port, pwd)
                    }
                } else {
                    Log.e(TAG, "startDesktop: VNC server not listening on port $port after 8s")
                    _error.value = "Desktop failed to start — VNC server not responding"
                    desktopManager.stopDesktop(de)
                }
            }
        }
    }

    /** Stop a running desktop environment. */
    fun stopDesktop(de: sh.haven.core.local.ProotManager.DesktopEnvironment) {
        viewModelScope.launch(Dispatchers.IO) {
            localSessionManager.desktopManager.stopDesktop(de)
        }
    }

    fun resetDesktopSetupState() {
        localSessionManager.prootManager.resetDesktopState()
    }

    fun setWaylandShellCommand(command: String) {
        viewModelScope.launch {
            preferencesRepository.setWaylandShellCommand(command)
        }
    }

    /** True if any PRoot desktop environment is installed. */
    val isDesktopInstalled: Boolean
        get() = localSessionManager.prootManager.hasAnyDesktopInstalled

    /** True if PRoot rootfs is installed and ready for desktop use. */
    val isRootfsReady: Boolean
        get() = localSessionManager.prootManager.isReady

    private val _launchingDesktop = MutableStateFlow(false)
    val launchingDesktop: StateFlow<Boolean> = _launchingDesktop.asStateFlow()

    fun consumeNavigateToWayland() {
        _navigateToWayland.value = false
    }

    // (connectLocalTerminal removed in 3c — local shells are added via
    //  Connection + → LOCAL transport, same as every other backend.
    //  Existing "Local Shell" profiles created by the old topbar button
    //  remain in the list and continue to work.)

    private fun connectLocal(profile: ConnectionProfile) {
        viewModelScope.launch {
            // Skip if already connected
            val existing = localSessionManager.getSessionsForProfile(profile.id)
            if (existing.any { it.status == LocalSessionManager.SessionState.Status.CONNECTED }) {
                _navigateToTerminal.value = profile.id
                return@launch
            }

            _connectingProfileId.value = profile.id
            _error.value = null

            val shellMode = profile.resolvedLocalShellMode
            if (shellMode == ConnectionProfile.LocalShellMode.PROOT) {
                // If proot binary is available but rootfs isn't installed, download it first
                val prootManager = localSessionManager.prootManager
                if (prootManager.prootBinary != null && !prootManager.isRootfsInstalled) {
                    Log.d(TAG, "PRoot available but rootfs not installed — downloading...")
                    prootManager.installRootfs()
                    if (prootManager.state.value is sh.haven.core.local.ProotManager.SetupState.Error) {
                        val err = prootManager.state.value as sh.haven.core.local.ProotManager.SetupState.Error
                        Log.w(TAG, "Rootfs install failed: ${err.message}, falling back to plain shell")
                    }
                }
            }

            if (shellMode == ConnectionProfile.LocalShellMode.SHIZUKU) {
                try {
                    localSessionManager.ensureShizukuReady()
                } catch (e: Exception) {
                    Log.e(TAG, "connectLocal Shizuku readiness failed: ${e.message}", e)
                    if (!profile.ephemeral) {
                        connectionLogRepository.logEvent(profile.id, ConnectionLog.Status.FAILED, details = e.message)
                    }
                    _error.value = e.message ?: "Shizuku shell failed"
                    _connectingProfileId.value = null
                    return@launch
                }
            }

            val sessionId = localSessionManager.registerSession(
                profileId = profile.id,
                label = profile.label,
                useAndroidShell = shellMode == ConnectionProfile.LocalShellMode.ANDROID_SHELL,
                prootDistroId = profile.prootDistroId,
                localShellMode = shellMode,
                localShellRoot = profile.localShellRoot,
                localWorkingDir = profile.localWorkingDir,
                localColorPrompt = profile.localColorPrompt,
                localCustomPs1 = profile.localCustomPs1,
                localShellCommand = profile.localShellCommand,
            )
            try {
                localSessionManager.connectSession(sessionId)
                if (!profile.ephemeral) {
                    repository.markConnected(profile.id)
                    connectionLogRepository.logEvent(profile.id, ConnectionLog.Status.CONNECTED)
                }
                startForegroundServiceIfNeeded()
                _navigateToTerminal.value = profile.id
            } catch (e: Exception) {
                Log.e(TAG, "connectLocal failed: ${e.message}", e)
                if (!profile.ephemeral) {
                    connectionLogRepository.logEvent(profile.id, ConnectionLog.Status.FAILED, details = e.message)
                }
                localSessionManager.updateStatus(sessionId, LocalSessionManager.SessionState.Status.ERROR)
                localSessionManager.removeSession(sessionId)
                _error.value = e.message ?: "Local terminal failed"
            } finally {
                _connectingProfileId.value = null
            }
        }
    }

    /**
     * Connect a UML guest profile: stage the rootfs on first use, register the
     * session, and navigate — the kernel itself boots when the terminal tab
     * calls [sh.haven.core.local.uml.UmlGuestManager.createTerminalSession],
     * mirroring how connectLocal's shell only execs on tab attach.
     */
    private fun connectGuest(profile: ConnectionProfile) {
        viewModelScope.launch {
            val existing = umlGuestManager.getSessionsForProfile(profile.id)
            if (existing.any { it.status == sh.haven.core.local.uml.UmlGuestManager.SessionState.Status.CONNECTED }) {
                _navigateToTerminal.value = profile.id
                return@launch
            }
            _connectingProfileId.value = profile.id
            _error.value = null
            try {
                if (!umlGuestManager.isAvailable()) {
                    throw IllegalStateException(
                        "This build does not include the Linux guest payload")
                }
                umlGuestManager.ensureRootfs()
            } catch (e: Exception) {
                Log.e(TAG, "connectGuest setup failed: ${e.message}", e)
                connectionLogRepository.logEvent(
                    profile.id, ConnectionLog.Status.FAILED, details = e.message)
                _error.value = e.message ?: "Guest rootfs staging failed"
                _connectingProfileId.value = null
                return@launch
            }
            val sessionId = umlGuestManager.registerSession(profile.id, profile.label)
            try {
                umlGuestManager.connectSession(sessionId)
                repository.markConnected(profile.id)
                connectionLogRepository.logEvent(profile.id, ConnectionLog.Status.CONNECTED)
                startForegroundServiceIfNeeded()
                _navigateToTerminal.value = profile.id
            } catch (e: Exception) {
                Log.e(TAG, "connectGuest failed: ${e.message}", e)
                connectionLogRepository.logEvent(profile.id, ConnectionLog.Status.FAILED, details = e.message)
                umlGuestManager.updateStatus(sessionId, sh.haven.core.local.uml.UmlGuestManager.SessionState.Status.ERROR)
                umlGuestManager.removeSession(sessionId)
                _error.value = e.message ?: "Guest failed to start"
            } finally {
                _connectingProfileId.value = null
            }
        }
    }

    /**
     * Connect a Bluetooth-serial (SPP) profile (#406): open the RFCOMM link to the
     * paired device, then navigate to the terminal — TerminalViewModel's session
     * collector builds the tab once the session is CONNECTED. Mirrors [connectLocal].
     */
    private fun connectBtSerial(profile: ConnectionProfile) {
        viewModelScope.launch {
            val existing = btSerialSessionManager.getSessionsForProfile(profile.id)
            if (existing.any { it.status == sh.haven.core.btserial.BtSerialSessionManager.SessionState.Status.CONNECTED }) {
                _navigateToTerminal.value = profile.id
                return@launch
            }
            _connectingProfileId.value = profile.id
            _error.value = null
            val addr = profile.btDeviceAddress
            val startedAt = System.currentTimeMillis()
            val sessionId = btSerialSessionManager.registerSession(
                profileId = profile.id,
                label = profile.label,
                deviceAddress = addr,
            )
            try {
                btSerialSessionManager.connectSession(sessionId) // opens RFCOMM (blocking, on IO)
                repository.markConnected(profile.id)
                connectionLogRepository.logEvent(
                    profile.id,
                    ConnectionLog.Status.CONNECTED,
                    durationMs = System.currentTimeMillis() - startedAt,
                    details = "Bluetooth serial (SPP/RFCOMM) link up to $addr",
                )
                startForegroundServiceIfNeeded()
                _navigateToTerminal.value = profile.id
            } catch (e: Exception) {
                val reason = btSerialFailureHint(e)
                Log.e(TAG, "connectBtSerial failed: $reason", e)
                connectionLogRepository.logEvent(
                    profile.id,
                    ConnectionLog.Status.FAILED,
                    durationMs = System.currentTimeMillis() - startedAt,
                    details = "Bluetooth serial connect to $addr failed: $reason",
                )
                btSerialSessionManager.removeSession(sessionId)
                _error.value = reason
                // App-global toast: the connect may have been driven from a screen
                // other than Connections (MCP, workspace launch), where _error is
                // never shown. UserMessageBus renders over any screen (#406).
                userMessageBus.error("${profile.label}: $reason")
            } finally {
                _connectingProfileId.value = null
            }
        }
    }

    /**
     * Turn a raw RFCOMM connect exception into something a user can act on, so the
     * connection log (Settings → connection log, exportable) is self-diagnosable
     * rather than showing an opaque "read failed" (#406).
     */
    private fun btSerialFailureHint(e: Exception): String {
        val msg = e.message ?: e.javaClass.simpleName
        return when {
            e is SecurityException || msg.contains("BLUETOOTH_CONNECT", ignoreCase = true) ->
                "Bluetooth permission not granted — open this connection's editor and grant it."
            msg.contains("socket might closed", ignoreCase = true) ||
                msg.contains("read ret: -1", ignoreCase = true) ||
                msg.contains("timeout", ignoreCase = true) ->
                "the device didn't answer — is the adapter powered on and in range? ($msg)"
            msg.contains("Service discovery failed", ignoreCase = true) ->
                "the device isn't offering a Bluetooth serial (SPP) service ($msg)"
            msg.contains("refused", ignoreCase = true) ||
                msg.contains("host is down", ignoreCase = true) ||
                msg.contains("unreachable", ignoreCase = true) ->
                "the device is unreachable ($msg)"
            msg.contains("Bluetooth adapter", ignoreCase = true) ->
                "no Bluetooth adapter on this phone"
            else -> msg
        }
    }

    /**
     * Connect a BLE-serial profile: open the GATT link to the peripheral MAC
     * (auto-detecting the Nordic UART Service or HM-10), then navigate to the
     * terminal — TerminalViewModel's session collector builds the tab. Mirrors
     * [connectBtSerial]; BLE UART is a separate GATT transport from Classic SPP.
     */
    private fun connectBleSerial(profile: ConnectionProfile) {
        viewModelScope.launch {
            val existing = bleSerialSessionManager.getSessionsForProfile(profile.id)
            if (existing.any { it.status == sh.haven.core.bleserial.BleSerialSessionManager.SessionState.Status.CONNECTED }) {
                _navigateToTerminal.value = profile.id
                return@launch
            }
            _connectingProfileId.value = profile.id
            _error.value = null
            val addr = profile.bleDeviceAddress
            val startedAt = System.currentTimeMillis()
            val sessionId = bleSerialSessionManager.registerSession(
                profileId = profile.id,
                label = profile.label,
                deviceAddress = addr,
            )
            try {
                bleSerialSessionManager.connectSession(sessionId) // GATT connect (blocking, on IO)
                repository.markConnected(profile.id)
                connectionLogRepository.logEvent(
                    profile.id,
                    ConnectionLog.Status.CONNECTED,
                    durationMs = System.currentTimeMillis() - startedAt,
                    details = "BLE serial (GATT) link up to $addr",
                )
                startForegroundServiceIfNeeded()
                _navigateToTerminal.value = profile.id
            } catch (e: Exception) {
                val reason = bleSerialFailureHint(e)
                Log.e(TAG, "connectBleSerial failed: $reason", e)
                connectionLogRepository.logEvent(
                    profile.id,
                    ConnectionLog.Status.FAILED,
                    durationMs = System.currentTimeMillis() - startedAt,
                    details = "BLE serial connect to $addr failed: $reason",
                )
                bleSerialSessionManager.removeSession(sessionId)
                _error.value = reason
                userMessageBus.error("${profile.label}: $reason")
            } finally {
                _connectingProfileId.value = null
            }
        }
    }

    /** Human-actionable BLE-serial connect failure, for the connection log. */
    private fun bleSerialFailureHint(e: Exception): String {
        val msg = e.message ?: e.javaClass.simpleName
        return when {
            e is SecurityException || msg.contains("BLUETOOTH", ignoreCase = true) ->
                "Bluetooth permission not granted — open this connection's editor and grant it."
            msg.contains("timed out", ignoreCase = true) ||
                msg.contains("disconnected before ready", ignoreCase = true) ->
                "the peripheral didn't answer — is it powered on and in range? ($msg)"
            msg.contains("No BLE-UART service", ignoreCase = true) ->
                "this device isn't offering a known BLE-UART service (Nordic UART / HM-10) ($msg)"
            msg.contains("Bluetooth is off", ignoreCase = true) -> "turn Bluetooth on and retry"
            msg.contains("adapter", ignoreCase = true) -> "no Bluetooth adapter on this phone"
            else -> msg
        }
    }

    /**
     * Connect a USB-serial profile (#408): resolve the plugged-in device by its
     * vendorId:productId, request USB permission (system dialog) if needed, open
     * the serial port at the profile's baud, then navigate to the terminal —
     * TerminalViewModel's session collector builds the tab. Mirrors
     * [connectBtSerial]; USB is the boundary proot can't cross, so it's native.
     */
    private fun connectUsbSerial(profile: ConnectionProfile) {
        viewModelScope.launch {
            val existing = usbSerialSessionManager.getSessionsForProfile(profile.id)
            if (existing.any { it.status == sh.haven.core.usbserial.UsbSerialSessionManager.SessionState.Status.CONNECTED }) {
                _navigateToTerminal.value = profile.id
                return@launch
            }
            _connectingProfileId.value = profile.id
            _error.value = null
            val key = profile.usbDeviceKey
            val startedAt = System.currentTimeMillis()
            val sessionId = usbSerialSessionManager.registerSession(
                profileId = profile.id,
                label = profile.label,
                deviceKey = key,
                params = sh.haven.core.usbserial.UsbSerialParams.fromConfigString(
                    profile.usbBaudRate,
                    profile.usbSerialConfig,
                ),
            )
            try {
                // Resolve the attached device to get its deviceName, then request
                // USB permission BEFORE opening — the port open fails without it.
                // UsbBroker only grants permission here; the serial port opens it.
                val info = usbBroker.listDevices().firstOrNull {
                    "%04x:%04x".format(it.vendorId, it.productId) == key
                } ?: throw IllegalStateException("USB device $key is not plugged in")
                if (!usbBroker.requestPermission(info.deviceName)) {
                    throw IllegalStateException("USB permission denied")
                }
                usbSerialSessionManager.connectSession(sessionId) // opens the port (IO)
                repository.markConnected(profile.id)
                connectionLogRepository.logEvent(
                    profile.id,
                    ConnectionLog.Status.CONNECTED,
                    durationMs = System.currentTimeMillis() - startedAt,
                    details = "USB serial ${info.productName ?: key} up at ${profile.usbBaudRate} baud",
                )
                startForegroundServiceIfNeeded()
                _navigateToTerminal.value = profile.id
            } catch (e: Exception) {
                val reason = usbSerialFailureHint(e)
                Log.e(TAG, "connectUsbSerial failed: $reason", e)
                connectionLogRepository.logEvent(
                    profile.id,
                    ConnectionLog.Status.FAILED,
                    durationMs = System.currentTimeMillis() - startedAt,
                    details = "USB serial connect to $key failed: $reason",
                )
                usbSerialSessionManager.removeSession(sessionId)
                _error.value = reason
                userMessageBus.error("${profile.label}: $reason")
            } finally {
                _connectingProfileId.value = null
            }
        }
    }

    private fun usbSerialFailureHint(e: Exception): String {
        val msg = e.message ?: e.javaClass.simpleName
        return when {
            msg.contains("not plugged in", ignoreCase = true) ->
                "the device isn't plugged in — connect it, then allow the USB prompt"
            msg.contains("permission", ignoreCase = true) ->
                "USB permission was denied — reconnect and tap Allow on the prompt"
            msg.contains("No serial driver", ignoreCase = true) ->
                "not a recognised USB-serial adapter (CDC-ACM / CH34x / FTDI / CP21xx) ($msg)"
            msg.contains("no ports", ignoreCase = true) ->
                "the adapter exposes no serial port ($msg)"
            else -> msg
        }
    }

    /**
     * Persist or clear the remembered SSH password/passphrase after a successful
     * connect. Skips multi-user profiles (a runtime-prompted username) — persisting
     * one user's password would bleed it into other sessions. Called from both the
     * direct connect path and the session-picker path (#290), since the latter
     * returns before the inline save block would otherwise run.
     */
    // internal for unit test (#582: a failed credential save must not escape
    // and cancel a session the server has already authenticated).
    internal suspend fun persistRememberedPassword(
        profile: ConnectionProfile,
        password: String,
        rememberPassword: Boolean?,
        multiUserProfile: Boolean,
        skipHostPassword: Boolean = false,
    ) {
        try {
            persistRememberedPasswordOrThrow(
                profile,
                password,
                rememberPassword,
                multiUserProfile,
                skipHostPassword,
            )
        } catch (e: Exception) {
            // #582: this runs AFTER the server has authenticated us and the
            // session channel is open. Letting it throw unwound connectSsh,
            // which reported a failed connection and disconnected a session the
            // server had already recorded as opened — the user saw a failure
            // and no terminal, and the server was left holding an orphan.
            //
            // Remembering a password is a convenience. It cannot be allowed to
            // cancel a login that already worked, whatever the reason it fails
            // (a Keystore that will not serve its key is only the reported one).
            Log.e(TAG, "could not persist the remembered credential; keeping the session", e)
            _error.value = appContext.getString(R.string.connections_error_credential_not_saved)
        }
    }

    /** The actual persistence. Throws; [persistRememberedPassword] is the guard. */
    private suspend fun persistRememberedPasswordOrThrow(
        profile: ConnectionProfile,
        password: String,
        rememberPassword: Boolean?,
        multiUserProfile: Boolean,
        skipHostPassword: Boolean = false,
    ) {
        if (multiUserProfile) return

        // For an encrypted-key profile the entered secret is the KEY
        // PASSPHRASE, not the host password — resolveExplicitKey feeds
        // `password` to JSch as the passphrase. Persist it on the KEY
        // (#290 store) rather than profile.sshPassword. Storing it on the
        // profile mislabels it "<host> — SSH password" in the credential
        // audit (#290 follow-up) and duplicates the passphrase into every
        // host that shares the key; the per-key store is reused across all
        // of them and labelled correctly. resolveExplicitKey already reads
        // getStoredPassphrase when no passphrase is supplied, so this slots
        // straight into the existing auto-unlock path.
        val keyId = profile.keyId?.takeIf { !profile.ignoreSavedKeys }
        val encryptedKeyId = keyId
            ?.let { sshKeyRepository.getById(it) }
            ?.takeIf { it.isEncrypted }
            ?.let { keyId }
        if (encryptedKeyId != null) {
            if (rememberPassword == true && password.isNotBlank()) {
                sshKeyRepository.setStoredPassphrase(encryptedKeyId, password)
            } else if (rememberPassword == false) {
                sshKeyRepository.setStoredPassphrase(encryptedKeyId, null)
            }
            // Migrate away from the conflated slot on legacy single-factor
            // encrypted-key profiles (#290), without wiping a deliberate host
            // login password on multi-factor SSH profiles (#892).
            val usesSeparateHostPassword = profile.authMethodSpecs.any {
                it is ConnectionProfile.AuthMethodSpec.Password ||
                    it is ConnectionProfile.AuthMethodSpec.Totp ||
                    it is ConnectionProfile.AuthMethodSpec.KeyboardInteractive
            }
            if (rememberPassword != null && profile.sshPassword != null && !usesSeparateHostPassword) {
                repository.save(profile.copy(sshPassword = null))
            }
            return
        }

        if (skipHostPassword) return

        if (rememberPassword == true && password.isNotBlank()) {
            repository.save(profile.copy(sshPassword = password))
        } else if (rememberPassword == false && profile.sshPassword != null) {
            repository.save(profile.copy(sshPassword = null))
        }
    }

    // internal for unit test (#559: a declined key unlock must not surface
    // as an auth failure and pop the password fallback).
    internal fun connectSsh(
        profile: ConnectionProfile,
        password: String,
        keyOnly: Boolean,
        rememberPassword: Boolean? = null,
        usernameOverride: String? = null,
        preselectedSessionName: String? = null,
        allowRediscovery: Boolean = true,
    ) {
        val effectiveUsername = usernameOverride?.takeIf { it.isNotBlank() } ?: profile.username
        if (profile.ephemeral) {
            ephemeralProfiles[profile.id] = profile
        }
        viewModelScope.launch {
            _connectingProfileId.value = profile.id
            _error.value = null
            resetSshAuthBannerForConnect()

            val verboseEnabled = preferencesRepository.verboseLoggingEnabled.first()
            val verboseLogger = if (verboseEnabled) SshVerboseLogger() else null
            // Reuse a live SSH connection to this profile instead of dialing a
            // second flow. A 2nd dial over a WireGuard/Tailscale tunnel can't be
            // serviced by some peers (a FRITZ!Box drops the 2nd concurrent
            // WG→LAN flow), and one SSH connection carrying several tmux/zellij
            // sessions is the canonical model anyway. Scoped to tunnel-routed
            // profiles so direct connections keep independent-per-tab semantics.
            // awaitReusableClient (not getSshClientForProfile) also waits for an
            // in-flight connect to the same profile — closing the app-launch race
            // where this restore runs before the MCP carrier reaches CONNECTED.
            val engineProfile = resolveEffectiveEngineProfile(profile)
            val reuseClient = if (profile.tunnelConfigId != null) {
                sshSessionManager.awaitReusableClient(profile.id)
            } else null
            val client = reuseClient ?: clientFactory(engineProfile).apply {
                fidoAuthenticator = this@ConnectionsViewModel.fidoAuthenticator
                hardwareKeySigner = this@ConnectionsViewModel.keystoreSshKeySigner
                openKeychainClients = OpenKeychainClientFactory.from(appContext)
                this.verboseLogger = verboseLogger
            }
            val sessionId = sshSessionManager.registerSession(profile.id, profile.label, client)

            // Track whether we auto-created the jump session (for cleanup on failure)
            var autoCreatedJumpSessionId: String? = null
            var isFidoAuth = false
            var effectiveProfile = profile
            var kiPasswordPersisted = false
            var promptedViaKiInThisConnect = false
            try {
                // If profile has a jump host, establish that connection first.
                // Skipped when reusing — the live client already rode its jump.
                val jumpProfileId = if (reuseClient == null) profile.jumpProfileId else null
                val jumpSessionId = if (jumpProfileId != null) {
                    try {
                        // #729 follow-up: pass "", not the target's typed
                        // password. connectJumpHost threads this value into
                        // resolveAuthMethods, which reuses it as the KEY
                        // passphrase too — so handing it the TARGET's password
                        // made a key-auth jump try to decrypt its own
                        // passphrase-protected key with the wrong secret and
                        // fail "Incorrect passphrase provided." before the
                        // jump's own prompt could appear (the #381 borrow rule
                        // only applies to the jump's saved login password,
                        // never to a dependent's credential). "" lets the jump
                        // resolve its OWN credentials — stored key passphrase,
                        // or its saved password for a password-auth jump — and
                        // a failure then routes to the jump's own prompt below.
                        val (jid, reused) = connectJumpHost(jumpProfileId, "")
                        if (!reused) autoCreatedJumpSessionId = jid
                        jid
                    } catch (e: Exception) {
                        // #729: the jump leg failed auth. It used to fall
                        // through to this catch block's generic handling, which
                        // opened the password dialog against the TARGET profile
                        // — remembering there saved the jump's password onto the
                        // target, so the jump hop kept prompting on every
                        // connect ("the prompt appears even when Remember
                        // password is enabled"). Route it through the #121a
                        // replay instead: prompt for the jump profile's OWN
                        // credentials (remembered there), then re-drive this
                        // dependent connect with the password already typed for
                        // it.
                        // #757: the dependent session was already registered
                        // (CONNECTING) above. The replay re-drives connect()
                        // from scratch, which registers a fresh one — so this
                        // one must be taken out here, or it leaks as a phantom
                        // "active" session (the ongoing notification counts
                        // CONNECTING, and registerSession's reaper only takes
                        // DISCONNECTED/ERROR, so retries piled up). The
                        // network-error branch already did this; the auth
                        // branch inherited the omission from 5d682a40b.
                        sshSessionManager.updateStatus(sessionId, SshSessionManager.SessionState.Status.ERROR)
                        sshSessionManager.removeSession(sessionId)
                        if (!e.isSshNetworkError()) {
                            handleTunnelJumpFailure(
                                e,
                                dependentProfile = profile,
                                sshProfileId = jumpProfileId,
                                errorPrefix = "Jump host",
                                dependentPassword = password,
                                dependentRememberPassword = rememberPassword,
                            )
                        } else {
                            _error.value = "Jump host: ${e.message?.ifBlank { "connection failed" }}"
                        }
                        return@launch
                    }
                } else null

                if (jumpSessionId != null) {
                    sshSessionManager.setJumpSessionId(sessionId, jumpSessionId)
                }

                val sshSessionMgr = withContext(Dispatchers.IO) {
                    // A profile RemoteCommand is itself the program to run, so
                    // session-manager discovery and post-login keystrokes must
                    // not prepend another shell command to it.
                    val sshSessionMgr = if (profile.remoteCommand.isNullOrBlank()) {
                        resolveSessionManager(profile)
                    } else {
                        SessionManager.NONE
                    }
                    val cmdOverride = profile.sessionCommandOverride?.takeIf { it.isNotBlank() }
                    ?: preferencesRepository.sessionCommandOverride.first()
                    if (reuseClient != null) {
                        // Reuse path: the SSH connection is already up, so no
                        // dial, auth, host-key check or reconnect provider — the
                        // primary session owns all of those. Store a bookkeeping
                        // config with reconnect OFF (the primary's reconnect
                        // re-establishes the shared client) and a fresh empty
                        // Password so tearDown's auth-zeroing can never reach
                        // back into the primary's live credential.
                        Log.i(TAG, "Reusing live SSH connection to ${LogRedact.of(profile.label)} for a second session (no new dial)")
                        val config = ConnectionConfig(
                            host = profile.host,
                            port = profile.port,
                            username = effectiveUsername,
                            authMethod = ConnectionConfig.AuthMethod.Password(""),
                            sshOptions = effectiveSshOptions(engineProfile.sshOptions),
                            remoteCommand = profile.remoteCommand,
                            requestPty = profile.requestPty,
                            reconnectPolicy = ConnectionConfig.ReconnectPolicy(autoReconnect = false),
                        )
                        sshSessionManager.storeConnectionConfig(sessionId, config, sshSessionMgr, cmdOverride, profile.postLoginCommand, profile.postLoginBeforeSessionManager)
                    } else {
                        val authMethod = resolveAuthMethods(profile, password)
                        isFidoAuth = authMethod.containsFidoKey()
                        val config = ConnectionConfig(
                            host = profile.host,
                            port = profile.port,
                            username = effectiveUsername,
                            authMethod = authMethod,
                            sshOptions = effectiveSshOptions(engineProfile.sshOptions),
                            forwardAgent = profile.forwardAgent,
                            displayName = profile.label,
                            remoteCommand = profile.remoteCommand,
                            requestPty = profile.requestPty,
                            addressFamily = profile.addressFamilyForSsh,
                            bindAddress = profile.bindAddress,
                            agentIdentities = agentIdentitiesFor(profile),
                            reconnectPolicy = profile.reconnectPolicy,
                        )

                        // Proxy precedence: jump host > Route-through (tunnel /
                        // SOCKS / HTTP). Jump host needs a live SSH session so it
                        // stays inline; everything else delegates to TunnelResolver.
                        val proxy = if (jumpSessionId != null) {
                            sshSessionManager.createProxyJump(jumpSessionId)
                                ?: throw Exception("Jump host session not usable for tunneling")
                        } else {
                            tunnelResolver.havenProxy(profile)
                        }
                        Log.d(TAG, "Connecting to ${LogRedact.host(config.host, config.port)} (proxy=${proxy != null})")
                        activeConnectingSshClient = client
                        try {
                            connectWithTofu(
                                client = client,
                                config = config,
                                proxy = proxy,
                                keyboardInteractivePrompter = keyboardInteractivePrompter,
                                totpCodeProvider = buildTotpCodeProvider(profile),
                                confirmOtp = profile.totpConfirmBeforeSend,
                                preConnect = buildKnockHook(profile, verboseLogger),
                                autoAccept = profile.usbDriveSerial != null,
                                rememberPasswordProfile = profile,
                                multiUserProfile = usernameOverride != null,
                                onKiPrompted = { promptedViaKiInThisConnect = true },
                                onKiPasswordPersisted = {
                                    effectiveProfile = it
                                    kiPasswordPersisted = true
                                },
                            )
                            _sshAuthBanner.value = null
                            // A server that only offers the SHA-1 ssh-rsa host key
                            // connects via the legacy fallback (see
                            // LegacyHostKeyFallback). Say so: the user should know
                            // the handshake was weakened, and why.
                            if (client.usedLegacyHostKeyFallback) {
                                _warning.value = LegacyHostKeyFallback.degradedWarning(
                                    config.host,
                                    config.port,
                                )
                            }
                        } catch (e: HostKeyAuthFailure) {
                            _sshAuthBanner.value = null
                            // KEX succeeded but auth failed — still run the TOFU
                            // prompt on first contact (Haven#75 follow-up) then
                            // rethrow the underlying JSch auth error so the catch
                            // block below can trigger the password-fallback UX.
                            if (!sshAuthBannerCancelled) {
                                runTofuVerification(e.hostKey, clientToDisconnectOnReject = null, autoAccept = profile.usbDriveSerial != null)
                            }
                            throw e.cause ?: e
                        } finally {
                            activeConnectingSshClient = null
                            _sshAuthBanner.value = null
                        }

                        sshSessionManager.storeConnectionConfig(sessionId, config, sshSessionMgr, cmdOverride, profile.postLoginCommand, profile.postLoginBeforeSessionManager)
                        // Re-resolve the profile's tunnel/proxy on auto-reconnect,
                        // reading the current row from ConnectionRepository so
                        // proxy/tunnel edits take effect on reconnect (#777).
                        // Jump-host sessions reconnect via createProxyJump instead,
                        // so only register for the non-jump (havenProxy) case.
                        if (jumpSessionId == null) {
                            sshSessionManager.setReconnectProxyProvider(sessionId) {
                                val current = if (profile.ephemeral) profile else (repository.getById(profile.id) ?: profile)
                                tunnelResolver.havenProxy(current)
                            }
                        }
                    }
                    sshSessionMgr
                }

                // Drain verbose log now (before session picker might return from the coroutine)
                drainVerboseOrBanner(verboseLogger)?.let { pendingVerboseLogs[sessionId] = it }

                // Agent-supplied session name (connect_profile sessionName): attach
                // or create it directly and skip the interactive picker, which the
                // agent can't tap. tmux/zellij "new-session -A -s <name>" attaches
                // if the session exists and creates it otherwise.
                if (preselectedSessionName != null) {
                    sshSessionManager.setChosenSessionName(sessionId, preselectedSessionName)
                }

                // If session manager supports listing, check for existing sessions.
                // Guard before calling listCommandOn so SessionManager.NONE, tunnelOnly
                // profiles, and single-shell network appliances (#938) never open an
                // `exec` channel before the interactive `shell` channel.
                val listCmd = if (!profile.tunnelOnly && preselectedSessionName == null && sshSessionMgr != SessionManager.NONE) {
                    sshSessionMgr.listCommandOn(client)
                } else {
                    null
                }
                if (listCmd != null) {
                    val existingSessions = withContext(Dispatchers.IO) {
                        try {
                            val result = client.execCommand(listCmd)
                            if (result.exitStatus == 0) {
                                SessionManager.parseSessionList(sshSessionMgr, result.stdout)
                            } else emptyList()
                        } catch (_: Exception) {
                            emptyList()
                        }
                    }
                    // #938: If an unknown single-channel SSH appliance tore down the
                    // transport when we opened the optional pre-shell `exec` probe,
                    // re-establish the transport once with session-manager wrapping
                    // bypassed rather than failing `openShellChannel` with "session is down".
                    if (!client.isConnected && !promptedViaKiInThisConnect) {
                        val storedCfg = sshSessionManager.getSession(sessionId)?.connectionConfig
                        if (storedCfg != null) {
                            Log.w(TAG, "Remote closed SSH transport on pre-shell exec probe for ${LogRedact.of(profile.label)}; reconnecting directly to shell (#938)")
                            sshSessionManager.setBypassSessionManager(sessionId, true)
                            withContext(Dispatchers.IO) {
                                val recoveryProxy = if (jumpSessionId != null) {
                                    sshSessionManager.createProxyJump(jumpSessionId)
                                } else {
                                    tunnelResolver.havenProxy(profile)
                                }
                                connectWithTrustedHostKey(
                                    client = client,
                                    config = storedCfg,
                                    hostLabel = profile.host,
                                    proxy = recoveryProxy,
                                    preConnect = buildKnockHook(profile, verboseLogger),
                                )
                            }
                        }
                    }
                    if (existingSessions.isNotEmpty()) {
                        // Parse previously open sessions from the pipe-delimited lastSessionName
                        val previousNames = profile.lastSessionName
                            ?.split("|")
                            ?.filter { it.isNotBlank() && it in existingSessions }
                            ?: emptyList()
                        // #290: auth already succeeded (the list command ran above), so
                        // persist the remembered passphrase NOW — the session-picker early
                        // return below exits before the post-finishConnect save block. If the
                        // user later cancels the picker, the saved passphrase is still valid
                        // and the "remember" intent was already given, so keeping it is fine.
                        persistRememberedPassword(
                            effectiveProfile,
                            password,
                            rememberPassword,
                            usernameOverride != null,
                            skipHostPassword = kiPasswordPersisted,
                        )
                        _sessionSelection.value = SessionSelection(
                            sessionId = sessionId,
                            profileId = profile.id,
                            managerLabel = sshSessionMgr.label,
                            sessionNames = existingSessions,
                            previousSessionNames = previousNames,
                            manager = sshSessionMgr,
                            suggestedNewName = generateUniqueSessionName(profile.label, existingSessions),
                        )
                        _connectingProfileId.value = null
                        return@launch // UI will call onSessionSelected() to continue
                    }
                }

                // No existing sessions or no session manager — proceed directly
                finishConnect(
                    sessionId,
                    profile.id,
                    verboseLog = pendingVerboseLogs.remove(sessionId) ?: drainVerboseOrBanner(verboseLogger),
                )

                // Save or clear remembered password after successful connect.
                persistRememberedPassword(
                    effectiveProfile,
                    password,
                    rememberPassword,
                    usernameOverride != null,
                    skipHostPassword = kiPasswordPersisted,
                )

                // Auto-deploy SSH key for VM connections after first password connect
                if (password.isNotBlank()) {
                    maybeAutoDeployKey(profile, password)
                }
            } catch (e: Exception) {
                val cancelledByBanner = sshAuthBannerCancelled
                sshAuthBannerCancelled = false
                Log.e(TAG, "connectSsh failed for ${LogRedact.of(profile.label)}: ${e.message}", e)
                connectionLogRepository.logEvent(
                    profile.id,
                    ConnectionLog.Status.FAILED,
                    details = if (cancelledByBanner) "Cancelled by user" else e.message,
                    verboseLog = pendingVerboseLogs.remove(sessionId) ?: drainVerboseOrBanner(verboseLogger),
                )
                sshSessionManager.updateStatus(sessionId, SshSessionManager.SessionState.Status.ERROR)
                sshSessionManager.removeSession(sessionId)
                // Clean up auto-created jump session if the final host failed
                autoCreatedJumpSessionId?.let { jid ->
                    Log.d(TAG, "Cleaning up auto-created jump session $jid")
                    sshSessionManager.removeSession(jid)
                }
                if (cancelledByBanner) {
                    return@launch
                }
                val msg = e.message ?: ""
                val isNetworkError = e.isSshNetworkError()
                val isAuthMessage = !isNetworkError && (
                    msg.contains("Auth fail", ignoreCase = true) ||
                    msg.contains("Auth cancel", ignoreCase = true) ||
                    msg.contains("authentication", ignoreCase = true) ||
                    msg.contains("publickey", ignoreCase = true)
                )
                // #292: JSch throws "Incorrect passphrase provided." synchronously
                // from addIdentity when an assigned encrypted key's passphrase
                // (a saved host password fed in as the passphrase, blank, or a
                // stale stored #290 value) fails to decrypt it. That string is
                // not an "Auth fail"-style message and the saved-password tap
                // path runs with keyOnly=false, so without this branch it
                // dead-ends to an error toast instead of the passphrase prompt.
                val isPassphraseError = !isNetworkError &&
                    msg.contains("passphrase", ignoreCase = true)
                val isAuthError = keyOnly && isAuthMessage && !promptedViaKiInThisConnect
                if (isKeyRefusal(e)) {
                    // The user was asked for a key's biometric ack and said no
                    // (or could not be asked) — a software-key unlock decline,
                    // or the security-chip sign ceremony being refused/timing
                    // out/failing on invalidation. Say so and stop.
                    //
                    // This branch has to come first because the message
                    // contains the word "authentication", which the classifier
                    // below reads as an auth FAILURE and answers with the
                    // password-fallback prompt. Offering another way in is a
                    // politer version of the #559 bug itself: the answer to a
                    // refusal is not "try a different credential".
                    _error.value = msg.ifBlank { "Key unlock was declined" }
                } else if (isFidoAuth && (isAuthError || (keyOnly && !isNetworkError))) {
                    val fidoDetail = fidoAuthenticator.lastAssertionError
                    _error.value = if (fidoDetail != null) {
                        "Security key: $fidoDetail"
                    } else {
                        msg.ifBlank { "Security key authentication failed" }
                    }
                } else if (isAuthError) {
                    Log.d(TAG, "Auth failed, showing password fallback for ${LogRedact.of(profile.label)}")
                    _passwordFallback.value = profile
                } else if (keyOnly && !isNetworkError && msg.isBlank()) {
                    _passwordFallback.value = profile
                } else if (isPassphraseError) {
                    Log.d(TAG, "Encrypted-key passphrase failed — prompting (#292)")
                    _passwordFallback.value = profile
                } else if (promptedViaKiInThisConnect && msg.contains("Auth cancel", ignoreCase = true)) {
                    // User tapped Cancel in KeyboardInteractiveDialog (#892) — stop quietly.
                    _error.value = null
                } else if ((!keyOnly || promptedViaKiInThisConnect) && isAuthMessage) {
                    _error.value = "Authentication failed — check username and password"
                } else {
                    // #376: a network error on a private address may just mean
                    // DHCP moved the device. If exactly one machine on the
                    // subnet presents this profile's known host key, follow it
                    // and retry once (allowRediscovery=false stops recursion).
                    val newHost = if (isNetworkError && allowRediscovery) {
                        runCatching { hostRediscovery.rediscover(profile) }.getOrNull()
                    } else null
                    if (newHost != null) {
                        val persisted = hostRediscoveryMode(profile.sshOptions) == HostRediscoveryMode.PERSIST
                        val infoText = if (persisted) {
                            "${profile.label}: address updated ${profile.host} → $newHost (matched host key)"
                        } else {
                            "${profile.label}: connected via $newHost (${profile.host} kept; matched host key)"
                        }
                        userMessageBus.emit(
                            sh.haven.core.data.message.UserMessage(
                                infoText,
                                sh.haven.core.data.message.UserMessage.Severity.INFO,
                            ),
                        )
                        connectSsh(
                            profile.copy(host = newHost), password, keyOnly, rememberPassword,
                            usernameOverride, preselectedSessionName, allowRediscovery = false,
                        )
                    } else {
                        _error.value = msg.ifBlank { "Connection failed" }
                    }
                }
            } finally {
                _connectingProfileId.value = null
            }
        }
    }

    private fun connectReticulum(profile: ConnectionProfile) {
        val destinationHash = profile.destinationHash ?: return
        viewModelScope.launch {
            _connectingProfileId.value = profile.id
            _error.value = null

            val sessionId = reticulumSessionManager.registerSession(
                profileId = profile.id,
                label = profile.label,
                destinationHash = destinationHash,
            )

            try {
                val configDir = File(appContext.filesDir, "reticulum").apply { mkdirs() }.absolutePath

                val dialer = tunnelResolver.socketDialer(profile)
                withContext(Dispatchers.IO) {
                    reticulumSessionManager.connectSession(
                        sessionId = sessionId,
                        configDir = configDir,
                        host = profile.reticulumHost,
                        port = profile.reticulumPort,
                        ifacNetname = profile.reticulumNetworkName,
                        ifacNetkey = profile.reticulumPassphrase,
                        socketDialer = dialer,
                    )
                }

                repository.markConnected(profile.id)
                connectionLogRepository.logEvent(profile.id, ConnectionLog.Status.CONNECTED)
                startForegroundServiceIfNeeded()
                _navigateToTerminal.value = profile.id
            } catch (e: Exception) {
                reticulumSessionManager.updateStatus(
                    sessionId,
                    ReticulumSessionManager.SessionState.Status.ERROR,
                )
                reticulumSessionManager.removeSession(sessionId)
                _error.value = e.message ?: "Reticulum connection failed"
            } finally {
                _connectingProfileId.value = null
            }
        }
    }

    /**
     * Phase-1 SSH bootstrap shared by the four Mosh/ET connect paths:
     * build the client, resolve jump-host-over-proxy, connect, and verify
     * host trust. Interactive connects get the keyboard-interactive/TOTP
     * hooks and the TOFU flow — including a TOFU pass over the captured
     * key when auth fails mid-handshake, so the trust decision isn't lost
     * behind the auth error. Silent group-launch connects have no prompt
     * hooks and fail closed on unknown or changed host keys (#5).
     */
    private suspend fun bootstrapMoshEtSsh(
        profile: ConnectionProfile,
        password: String,
        config: ConnectionConfig,
        verboseLogger: SshVerboseLogger?,
        interactive: Boolean,
    ): SshConnection = withContext(Dispatchers.IO) {
        val engineProfile = resolveEffectiveEngineProfile(profile)
        val effectiveConfig = if (engineProfile.sshOptions != profile.sshOptions) {
            config.copy(sshOptions = effectiveSshOptions(engineProfile.sshOptions))
        } else {
            config
        }
        val sshClient = clientFactory(engineProfile).apply {
            fidoAuthenticator = this@ConnectionsViewModel.fidoAuthenticator
            hardwareKeySigner = this@ConnectionsViewModel.keystoreSshKeySigner
            openKeychainClients = OpenKeychainClientFactory.from(appContext)
            this.verboseLogger = verboseLogger
        }

        // Jump host takes priority, then SOCKS/HTTP proxy
        val jumpProfileId = profile.jumpProfileId
        val proxy = if (jumpProfileId != null) {
            val (jid, _) = connectJumpHost(
                jumpProfileId,
                password,
                tunnelOwnerProfileId = if (profile.useEternalTerminal) profile.id else null,
            )
            sshSessionManager.createProxyJump(jid)
        } else {
            tunnelResolver.havenProxy(profile)
        }

        if (interactive) {
            activeConnectingSshClient = sshClient
            try {
                connectWithTofu(
                    client = sshClient,
                    config = effectiveConfig,
                    proxy = proxy,
                    keyboardInteractivePrompter = keyboardInteractivePrompter,
                    totpCodeProvider = buildTotpCodeProvider(profile),
                    confirmOtp = profile.totpConfirmBeforeSend,
                    preConnect = buildKnockHook(profile, verboseLogger),
                    rememberPasswordProfile = profile,
                )
                _sshAuthBanner.value = null
            } catch (e: HostKeyAuthFailure) {
                _sshAuthBanner.value = null
                if (!sshAuthBannerCancelled) {
                    runTofuVerification(e.hostKey, clientToDisconnectOnReject = null)
                }
                throw e.cause ?: e
            } finally {
                activeConnectingSshClient = null
                _sshAuthBanner.value = null
            }
        } else {
            connectWithTrustedHostKey(
                client = sshClient,
                config = effectiveConfig,
                hostLabel = profile.host,
                proxy = proxy,
                preConnect = buildKnockHook(profile, verboseLogger),
            )
        }
        sshClient
    }

    // internal for unit test (#559: a declined key unlock must not surface
    // as an auth failure and pop the password fallback).
    internal fun connectEternalTerminal(
        profile: ConnectionProfile,
        password: String,
        keyOnly: Boolean,
        usernameOverride: String? = null,
        startupCommand: String? = null,
    ) {
        val effectiveUsername = usernameOverride?.takeIf { it.isNotBlank() } ?: profile.username
        if (profile.ephemeral) {
            ephemeralProfiles[profile.id] = profile
        }
        viewModelScope.launch {
            _connectingProfileId.value = profile.id
            _error.value = null

            val sessionId = etSessionManager.registerSession(
                profileId = profile.id,
                label = profile.label,
            )

            val verboseEnabled = preferencesRepository.verboseLoggingEnabled.first()
            val verboseLogger = if (verboseEnabled) SshVerboseLogger() else null

            var isFidoAuth = false
            try {
                // Phase 1: SSH bootstrap — connect, verify host key
                val client = withContext(Dispatchers.IO) {
                    val authMethod = resolveAuthMethods(profile, password)
                    isFidoAuth = authMethod is ConnectionConfig.AuthMethod.FidoKey
                    val config = moshEtBootstrapConfig(
                        profile, authMethod, agentIdentitiesFor(profile),
                        username = effectiveUsername,
                        reconnectPolicy = profile.reconnectPolicy,
                        sshOptions = effectiveSshOptions(profile.sshOptions),
                    )
                    bootstrapMoshEtSsh(profile, password, config, verboseLogger, interactive = true)
                }

                // Phase 2: Resolve session manager, check for existing sessions
                val smgr = resolveSessionManager(profile)

                val effectiveStartupCommand = startupCommand ?: profile.remoteCommand?.takeIf { it.isNotBlank() }
                if (effectiveStartupCommand != null) {
                    if (profile.requestPty) {
                        finishEtConnect(
                            sessionId = sessionId,
                            profile = profile,
                            client = client,
                            manager = smgr,
                            chosenSessionName = null,
                            verboseLogger = verboseLogger,
                            startupCommand = effectiveStartupCommand,
                        )
                    } else {
                        userMessageBus.emit(
                            sh.haven.core.data.message.UserMessage(
                                "remoteCommand ignored on Eternal Terminal",
                                sh.haven.core.data.message.UserMessage.Severity.WARNING
                            )
                        )
                        finishEtConnect(
                            sessionId = sessionId,
                            profile = profile,
                            client = client,
                            manager = smgr,
                            chosenSessionName = null,
                            verboseLogger = verboseLogger,
                            startupCommand = null,
                        )
                    }
                    return@launch
                }

                val existingSessions = withContext(Dispatchers.IO) {
                    listExistingMultiplexerSessions(smgr) { client.execCommand(it) }
                }
                // The session this profile was last on is still running: go
                // straight back to it. The ET transport is new but the shell
                // inside the multiplexer is exactly where the user left it —
                // that, not transport resumption, is what survives an app
                // restart (#371).
                val autoAttach = autoAttachSessionName(profile, existingSessions)
                if (autoAttach == null && existingSessions.isNotEmpty()) {
                    etPendingClient = client
                    etPendingProfile = profile
                    etPendingVerboseLogger = verboseLogger
                    _sessionSelection.value = SessionSelection(
                        sessionId = sessionId,
                        profileId = profile.id,
                        managerLabel = smgr.label,
                        sessionNames = existingSessions,
                        manager = smgr,
                        transportType = "ET",
                        suggestedNewName = generateUniqueSessionName(profile.label, existingSessions),
                    )
                    _connectingProfileId.value = null
                    return@launch // UI will call onSessionSelected() to continue
                }

                // Re-attach to the remembered session, or (nothing remembered
                // and nothing running) start a fresh one.
                finishEtConnect(sessionId, profile, client, smgr, autoAttach, verboseLogger = verboseLogger)
            } catch (e: Exception) {
                Log.e(TAG, "connectEternalTerminal failed for ${LogRedact.of(profile.label)}: ${e.message}", e)
                connectionLogRepository.logEvent(profile.id, ConnectionLog.Status.FAILED, details = e.message, verboseLog = verboseLogger?.drain())
                etPendingClient?.disconnect()
                etPendingClient = null
                etPendingProfile = null
                etPendingVerboseLogger = null
                etSessionManager.updateStatus(sessionId, EtSessionManager.SessionState.Status.ERROR)
                etSessionManager.removeSession(sessionId)
                if (!etSessionManager.isProfileConnected(profile.id)) {
                    if (profile.jumpProfileId != null) {
                        runCatching { sshSessionManager.teardownTunnelDependent(profile.id) }
                    }
                    runCatching { tunnelResolver.release(profile.id) }
                }
                val msg = e.message ?: ""
                val isAuthMessage =
                    msg.contains("Auth fail", ignoreCase = true) ||
                        msg.contains("Auth cancel", ignoreCase = true) ||
                        msg.contains("authentication", ignoreCase = true) ||
                        msg.contains("publickey", ignoreCase = true)
                val isAuthError = keyOnly && isAuthMessage
                if (isKeyRefusal(e)) {
                    // Same rule as connectSsh (#559), and first for the same
                    // reason: the message contains "authentication", which the
                    // classifier below reads as an auth failure and answers
                    // with the password fallback. A declined key unlock — or a
                    // refused/failed security-chip ceremony — is reported, not
                    // answered with another way in.
                    _error.value = msg.ifBlank { "Key unlock was declined" }
                } else if (isFidoAuth && (isAuthError || (keyOnly && msg.isBlank()))) {
                    val fidoDetail = fidoAuthenticator.lastAssertionError
                    _error.value = if (fidoDetail != null) "Security key: $fidoDetail"
                    else msg.ifBlank { "Security key authentication failed" }
                } else if (isAuthError || (keyOnly && msg.isBlank())) {
                    _passwordFallback.value = profile
                } else if (!keyOnly && isAuthMessage) {
                    _error.value = "Authentication failed — check username and password"
                } else {
                    _error.value = msg.ifBlank { "Eternal Terminal connection failed" }
                }
            } finally {
                _connectingProfileId.value = null
            }
        }
    }

    // internal for unit test (#559: a declined key unlock must not surface
    // as an auth failure and pop the password fallback).
    internal fun connectMosh(
        profile: ConnectionProfile,
        password: String,
        keyOnly: Boolean,
        usernameOverride: String? = null,
        preselectedSessionName: String? = null,
        startupCommand: String? = null,
    ) {
        val effectiveUsername = usernameOverride?.takeIf { it.isNotBlank() } ?: profile.username
        if (profile.ephemeral) {
            ephemeralProfiles[profile.id] = profile
        }
        viewModelScope.launch {
            _connectingProfileId.value = profile.id
            _error.value = null

            val sessionId = moshSessionManager.registerSession(
                profileId = profile.id,
                label = profile.label,
            )

            val verboseEnabled = preferencesRepository.verboseLoggingEnabled.first()
            val verboseLogger = if (verboseEnabled) SshVerboseLogger() else null

            var isFidoAuth = false
            try {
                // Phase 1: SSH bootstrap — connect, verify host key
                val client = withContext(Dispatchers.IO) {
                    val authMethod = resolveAuthMethods(profile, password)
                    isFidoAuth = authMethod is ConnectionConfig.AuthMethod.FidoKey
                    val config = moshEtBootstrapConfig(
                        profile, authMethod, agentIdentitiesFor(profile),
                        username = effectiveUsername,
                        reconnectPolicy = profile.reconnectPolicy,
                        sshOptions = effectiveSshOptions(profile.sshOptions),
                    )
                    bootstrapMoshEtSsh(profile, password, config, verboseLogger, interactive = true)
                }

                // Phase 2: Resolve session manager, check for existing sessions
                val smgr = resolveSessionManager(profile)

                // Profile RemoteCommand is passed through mosh-server's `--`
                // exactly like a deep-link startup command. It replaces the
                // default remote shell before its startup files can run.
                val effectiveStartupCommand = startupCommand ?: profile.remoteCommand?.takeIf { it.isNotBlank() }
                // Deep-link / profile RemoteCommand: skip interactive picker when session or command given.
                if (preselectedSessionName != null || effectiveStartupCommand != null) {
                    finishMoshConnect(
                        sessionId = sessionId,
                        profileId = profile.id,
                        serverHost = profile.host,
                        client = client,
                        manager = smgr,
                        chosenSessionName = preselectedSessionName,
                        verboseLogger = verboseLogger,
                        startupCommand = effectiveStartupCommand,
                    )
                    return@launch
                }

                val existingSessions = withContext(Dispatchers.IO) {
                    listExistingMultiplexerSessions(smgr) { client.execCommand(it) }
                }
                // The session this profile was last on is still running: go
                // straight back to it. A mosh-server can't be re-attached by a
                // new client — it ignores one even with the right key (#371) —
                // but the multiplexer session behind it survives the app, so
                // re-attaching to that is what puts the user back where they
                // left off.
                val autoAttach = autoAttachSessionName(profile, existingSessions)
                if (autoAttach == null && existingSessions.isNotEmpty()) {
                    // Keep SSH client alive for mosh-server exec after user picks
                    moshPendingClient = client
                    moshPendingHost = profile.host
                    moshPendingVerboseLogger = verboseLogger
                    _sessionSelection.value = SessionSelection(
                        sessionId = sessionId,
                        profileId = profile.id,
                        managerLabel = smgr.label,
                        sessionNames = existingSessions,
                        manager = smgr,
                        transportType = "MOSH",
                        suggestedNewName = generateUniqueSessionName(profile.label, existingSessions),
                    )
                    _connectingProfileId.value = null
                    return@launch // UI will call onSessionSelected() to continue
                }

                // Re-attach to the remembered session, or (nothing remembered
                // and nothing running) start a fresh one.
                finishMoshConnect(sessionId, profile.id, profile.host, client, smgr, autoAttach, verboseLogger = verboseLogger)
            } catch (e: Exception) {
                Log.e(TAG, "connectMosh failed for ${LogRedact.of(profile.label)}: ${e.message}", e)
                connectionLogRepository.logEvent(profile.id, ConnectionLog.Status.FAILED, details = e.message, verboseLog = verboseLogger?.drain())
                moshPendingClient?.disconnect()
                moshPendingClient = null
                moshPendingHost = null
                moshPendingVerboseLogger = null
                moshSessionManager.updateStatus(sessionId, MoshSessionManager.SessionState.Status.ERROR)
                moshSessionManager.removeSession(sessionId)
                val msg = e.message ?: ""
                val isAuthMessage =
                    msg.contains("Auth fail", ignoreCase = true) ||
                        msg.contains("Auth cancel", ignoreCase = true) ||
                        msg.contains("authentication", ignoreCase = true) ||
                        msg.contains("publickey", ignoreCase = true)
                val isAuthError = keyOnly && isAuthMessage
                if (isKeyRefusal(e)) {
                    // Same rule as connectSsh (#559), and first for the same
                    // reason: the message contains "authentication", which the
                    // classifier below reads as an auth failure and answers
                    // with the password fallback. A declined key unlock — or a
                    // refused/failed security-chip ceremony — is reported, not
                    // answered with another way in.
                    _error.value = msg.ifBlank { "Key unlock was declined" }
                } else if (isFidoAuth && (isAuthError || (keyOnly && msg.isBlank()))) {
                    val fidoDetail = fidoAuthenticator.lastAssertionError
                    _error.value = if (fidoDetail != null) "Security key: $fidoDetail"
                    else msg.ifBlank { "Security key authentication failed" }
                } else if (isAuthError || (keyOnly && msg.isBlank())) {
                    _passwordFallback.value = profile
                } else if (msg.contains("mosh-server not found", ignoreCase = true) ||
                    msg.contains("command not found", ignoreCase = true) && msg.contains("mosh", ignoreCase = true)
                ) {
                    _showMoshSetupGuide.value = true
                } else if (msg.contains("mosh-client binary not found", ignoreCase = true)) {
                    _showMoshClientMissing.value = true
                } else if (!keyOnly && isAuthMessage) {
                    _error.value = "Authentication failed — check username and password"
                } else {
                    _error.value = msg.ifBlank { "Mosh connection failed" }
                }
            } finally {
                _connectingProfileId.value = null
            }
        }
    }

    /**
     * Called from the session picker dialog when user selects a session.
     * @param sessionName The name to attach to, or null to create a new session.
     */
    /**
     * Restore multiple previous sessions by opening one tab per session name.
     * The first session uses the existing SSH connection; additional sessions
     * ride the same connection as extra shell channels via
     * [sh.haven.core.ssh.SshSessionAttacher] — one SSH connection carrying
     * several multiplexer sessions, the same model as a manual new tab —
     * instead of dialing (and re-authenticating) once per name.
     */
    fun restorePreviousSessions(sessionId: String, sessionNames: List<String>) {
        val sel = _sessionSelection.value
        _sessionSelection.value = null
        if (sel == null || sessionNames.isEmpty()) return

        val profileId = sel.profileId
        viewModelScope.launch {
            _connectingProfileId.value = profileId
            try {
                // First session uses the already-open SSH connection
                var anyReady = false
                sshSessionManager.setChosenSessionName(sessionId, sessionNames.first())
                anyReady = finishConnect(sessionId, profileId, silent = true) || anyReady

                // A failed name doesn't abort the rest — restore what we can
                // and report the last failure.
                var lastFailure: String? = null
                for (name in sessionNames.drop(1)) {
                    when (val r = sshSessionAttacher.ensureAttached(profileId, name)) {
                        is sh.haven.core.ssh.SshSessionAttacher.Result.Attached,
                        is sh.haven.core.ssh.SshSessionAttacher.Result.AlreadyLive,
                        -> anyReady = true
                        is sh.haven.core.ssh.SshSessionAttacher.Result.NoLiveConnection ->
                            lastFailure = "connection is not up"
                        is sh.haven.core.ssh.SshSessionAttacher.Result.Failed ->
                            lastFailure = r.message
                    }
                }
                lastFailure?.let { _error.value = "Restore failed: $it" }
                // Navigate only if at least one session reached a live terminal
                // (a host with no session manager closes the shell immediately).
                if (anyReady) _navigateToTerminal.value = profileId
            } catch (e: Exception) {
                Log.e(TAG, "Restore sessions failed", e)
                _error.value = "Restore failed: ${e.message}"
            } finally {
                _connectingProfileId.value = null
            }
        }
    }

    /**
     * "Plain shell" path from the session picker — finish connection
     * without invoking the configured session manager (tmux / zellij /
     * screen). Lets a user open a one-off bare bash on a profile that's
     * normally wrapped in a multiplexer, e.g. for a quick check that
     * shouldn't disturb the long-running session.
     *
     * Only applies to SSH sessions today — Mosh and ET each require a
     * remote-side helper that's tied to their session-manager wrapping,
     * so a "plain" path on those transports would mean a different shape
     * of connection.
     */
    fun onPlainShellSelected(sessionId: String) {
        val sel = _sessionSelection.value
        _sessionSelection.value = null
        if (sel?.transportType != "SSH" && sel?.transportType != null) {
            // Only meaningful for SSH right now; fall through to the
            // normal "create new session" flow on Mosh/ET so users
            // don't end up with a silently-no-op button.
            onSessionSelected(sessionId, null)
            return
        }
        val profileId = sel?.profileId ?: sshSessionManager.getSession(sessionId)?.profileId ?: return
        viewModelScope.launch {
            _connectingProfileId.value = profileId
            try {
                sshSessionManager.setBypassSessionManager(sessionId, true)
                sshSessionManager.setChosenSessionName(sessionId, "shell")
                finishConnect(sessionId, profileId)
            } catch (e: Exception) {
                sshSessionManager.updateStatus(sessionId, SshSessionManager.SessionState.Status.ERROR)
                _error.value = e.message ?: "Connection failed"
                sshSessionManager.closeShellOrRemoveSession(sessionId)
            } finally {
                _connectingProfileId.value = null
            }
        }
    }

    fun onSessionSelected(sessionId: String, sessionName: String?) {
        val sel = _sessionSelection.value
        _sessionSelection.value = null

        if (sel?.transportType == "MOSH") {
            // Mosh path: finish mosh connection with chosen session name
            val client = moshPendingClient
            val serverHost = moshPendingHost ?: ""
            val pendingLogger = moshPendingVerboseLogger
            moshPendingClient = null
            moshPendingHost = null
            moshPendingVerboseLogger = null
            if (client == null) {
                _error.value = "Mosh SSH connection lost"
                moshSessionManager.removeSession(sessionId)
                return
            }
            val profileId = sel.profileId
            // "Create new session" → null sessionName. Generate a unique name
            // here (matching the SSH path below) so each new-session click
            // really creates a new session instead of attaching multiple
            // participants to a session named after the connection. (#113)
            val effectiveName = sessionName ?: generateUniqueSessionName(
                moshSessionManager.sessions.value[sessionId]?.label ?: sessionId.take(8),
                sel.sessionNames,
            )
            viewModelScope.launch {
                _connectingProfileId.value = profileId
                try {
                    finishMoshConnect(sessionId, profileId, serverHost, client, sel.manager, effectiveName, verboseLogger = pendingLogger)
                } catch (e: Exception) {
                    client.disconnect()
                    moshSessionManager.updateStatus(sessionId, MoshSessionManager.SessionState.Status.ERROR)
                    _error.value = e.message ?: "Mosh connection failed"
                    moshSessionManager.removeSession(sessionId)
                } finally {
                    _connectingProfileId.value = null
                }
            }
            return
        }

        if (sel?.transportType == "ET") {
            // ET path: finish ET connection with chosen session name
            val client = etPendingClient
            val profile = etPendingProfile
            val pendingLogger = etPendingVerboseLogger
            etPendingClient = null
            etPendingProfile = null
            etPendingVerboseLogger = null
            if (client == null || profile == null) {
                _error.value = "ET SSH connection lost"
                etSessionManager.removeSession(sessionId)
                return
            }
            val profileId = sel.profileId
            // Same fix as Mosh above: generate a unique session name when the
            // user picks "Create new session" so each click really creates a
            // new session rather than re-attaching to one named after the
            // connection. (#113)
            val effectiveName = sessionName ?: generateUniqueSessionName(
                etSessionManager.sessions.value[sessionId]?.label ?: sessionId.take(8),
                sel.sessionNames,
            )
            viewModelScope.launch {
                _connectingProfileId.value = profileId
                try {
                    finishEtConnect(sessionId, profile, client, sel.manager, effectiveName, verboseLogger = pendingLogger)
                } catch (e: Exception) {
                    client.disconnect()
                    etSessionManager.updateStatus(sessionId, EtSessionManager.SessionState.Status.ERROR)
                    _error.value = e.message ?: "Eternal Terminal connection failed"
                    etSessionManager.removeSession(sessionId)
                    if (!etSessionManager.isProfileConnected(profile.id)) {
                        if (profile.jumpProfileId != null) {
                            runCatching { sshSessionManager.teardownTunnelDependent(profile.id) }
                        }
                        runCatching { tunnelResolver.release(profile.id) }
                    }
                } finally {
                    _connectingProfileId.value = null
                }
            }
            return
        }

        // SSH path
        val profileId = sel?.profileId ?: sshSessionManager.getSession(sessionId)?.profileId ?: return
        viewModelScope.launch {
            _connectingProfileId.value = profileId
            try {
                val effectiveName = sessionName ?: generateUniqueSessionName(
                    sshSessionManager.getSession(sessionId)?.label ?: sessionId.take(8),
                    sel?.sessionNames ?: emptyList(),
                )
                sshSessionManager.setChosenSessionName(sessionId, effectiveName)
                finishConnect(sessionId, profileId)
            } catch (e: Exception) {
                sshSessionManager.updateStatus(sessionId, SshSessionManager.SessionState.Status.ERROR)
                _error.value = e.message ?: "Connection failed"
                sshSessionManager.closeShellOrRemoveSession(sessionId)
            } finally {
                _connectingProfileId.value = null
            }
        }
    }

    /**
     * Kill a remote session (tmux/zellij/screen) and refresh the session list.
     */
    fun killRemoteSession(sessionName: String) {
        val sel = _sessionSelection.value ?: return
        if (sel.manager.killCommand == null) return
        val client = when (sel.transportType) {
            "MOSH" -> moshPendingClient
            "ET" -> etPendingClient
            else -> sshSessionManager.getSession(sel.sessionId)?.client
        }
        if (client == null) return

        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val killCmd = sel.manager.killCommandOn(client, sessionName) ?: return@withContext
                    client.execCommand(killCmd)
                }
                // Refresh the session list
                val listCmd = sel.manager.listCommandOn(client) ?: return@launch
                val updated = withContext(Dispatchers.IO) {
                    try {
                        val result = client.execCommand(listCmd)
                        if (result.exitStatus == 0) {
                            SessionManager.parseSessionList(sel.manager, result.stdout)
                        } else emptyList()
                    } catch (_: Exception) {
                        emptyList()
                    }
                }
                if (updated.isNotEmpty()) {
                    _sessionSelection.value = sel.copy(sessionNames = updated)
                } else {
                    _sessionSelection.value = null
                }
            } catch (e: Exception) {
                _error.value = "Failed to kill session: ${e.message}"
            }
        }
    }

    /**
     * Rename a remote session (tmux/screen/byobu) and refresh the session list.
     */
    fun renameRemoteSession(oldName: String, newName: String) {
        val sel = _sessionSelection.value ?: return
        val renameCmd = sel.manager.renameCommand?.invoke(oldName, newName) ?: return
        val client = when (sel.transportType) {
            "MOSH" -> moshPendingClient
            "ET" -> etPendingClient
            else -> sshSessionManager.getSession(sel.sessionId)?.client
        }
        if (client == null) return

        viewModelScope.launch {
            try {
                val renameResult = withContext(Dispatchers.IO) {
                    client.execCommand(renameCmd)
                }
                val renameSucceeded = renameResult.exitStatus == 0
                if (!renameSucceeded) {
                    Log.w(TAG, "renameRemoteSession failed: exit=${renameResult.exitStatus} stderr='${renameResult.stderr}'")

                    _error.value = renameResult.stderr.ifBlank { "Rename failed (exit ${renameResult.exitStatus})" }
                }
                // Give the session manager a moment to propagate the rename
                kotlinx.coroutines.delay(500)
                // Refresh the session list
                val listCmd = sel.manager.listCommandOn(client) ?: return@launch
                val updated = withContext(Dispatchers.IO) {
                    try {
                        val result = client.execCommand(listCmd)
                        if (result.exitStatus == 0) {
                            SessionManager.parseSessionList(sel.manager, result.stdout)
                        } else emptyList()
                    } catch (_: Exception) {
                        emptyList()
                    }
                }
                if (renameSucceeded) {
                    propagateSessionRename(sel.profileId, oldName, newName)
                }
                val newPrev = renameInList(sel.previousSessionNames, oldName, newName)
                _sessionSelection.value = sel.copy(
                    sessionNames = updated,
                    previousSessionNames = newPrev,
                )
            } catch (e: Exception) {
                _error.value = "Failed to rename session: ${e.message}"
            }
        }
    }

    /**
     * After a successful remote rename, update the cached session name everywhere
     * Haven still references the old name: the profile's stored `lastSessionName`
     * (used for restore-on-reconnect), and any live SSH session record on this
     * profile whose `chosenSessionName` matches. Tab labels follow via syncSessions.
     */
    private suspend fun propagateSessionRename(profileId: String, oldName: String, newName: String) {
        val oldSan = sanitizeSessionName(oldName)
        val newSan = sanitizeSessionName(newName)
        if (oldSan == newSan) return
        val profile = repository.getById(profileId) ?: return
        profile.lastSessionName?.takeIf { it.isNotBlank() }?.let { current ->
            val parts = current.split("|")
            if (oldSan in parts) {
                val updated = parts.map { if (it == oldSan) newSan else it }.joinToString("|")
                if (updated != current) repository.save(profile.copy(lastSessionName = updated))
            }
        }
        sshSessionManager.sessions.value.values
            .filter { it.profileId == profileId && sanitizeSessionName(it.chosenSessionName ?: "") == oldSan }
            .forEach { sshSessionManager.setChosenSessionName(it.sessionId, newName) }
    }

    private fun renameInList(names: List<String>, oldName: String, newName: String): List<String> {
        val oldSan = sanitizeSessionName(oldName)
        return names.map { if (sanitizeSessionName(it) == oldSan) newName else it }
    }

    private fun sanitizeSessionName(name: String): String =
        SessionManager.sanitizeSessionName(name)

    /**
     * Generate a session name that doesn't conflict with existing remote sessions.
     * Appends "-2", "-3", etc. if the base name is already taken.
     */
    private fun generateUniqueSessionName(label: String, remoteNames: List<String>): String {
        val base = sanitizeSessionName(label)
        val existing = remoteNames.toSet()
        if (base !in existing) return base
        var i = 2
        while ("$base-$i" in existing) i++
        return "$base-$i"
    }

    fun dismissSessionPicker() {
        val sel = _sessionSelection.value ?: return
        _sessionSelection.value = null
        when (sel.transportType) {
            "MOSH" -> {
                val client = moshPendingClient
                moshPendingClient = null
                moshPendingHost = null
                moshPendingVerboseLogger = null
                viewModelScope.launch(Dispatchers.IO) { runCatching { client?.disconnect() } }
                moshSessionManager.removeSession(sel.sessionId)
            }
            "ET" -> {
                val client = etPendingClient
                etPendingClient = null
                etPendingProfile = null
                etPendingVerboseLogger = null
                viewModelScope.launch(Dispatchers.IO) { runCatching { client?.disconnect() } }
                etSessionManager.removeSession(sel.sessionId)
            }
            else -> {
                sshSessionManager.closeShellOrRemoveSession(sel.sessionId)
            }
        }
    }

    /**
     * Connect to a jump host profile, reusing an existing connected session if available.
     * Returns Pair(sessionId, reused) — reused=true if an existing session was used.
     */
    /**
     * Seam for tests to observe the jump leg's dial (#690). Production keeps
     * the plain JSch client, matching the pre-existing construction.
     */
    /**
     * Seam for tests to stand in the target leg's client (#751 ephemeral
     * connect coverage). Production keeps the factory the pre-existing code
     * used, with the same engine selection.
     */
    internal var clientFactory: (ConnectionProfile) -> SshConnection = {
        SshConnectionFactory.create(sshEngineFromOptionsText(it.sshOptions))
    }

    /**
     * Auto-select [sh.haven.core.ssh.SshEngine.SSHLIB] in memory when [profile]
     * has no explicit `HavenSshEngine` directive, no JSch-only local bind
     * address, and authenticates with a post-quantum / hybrid `ssh-mldsa*`
     * software key that JSch cannot load (#939).
     */
    internal suspend fun resolveEffectiveEngineProfile(profile: ConnectionProfile): ConnectionProfile {
        if (profile.ignoreSavedKeys || !profile.bindAddress.isNullOrBlank()) return profile
        if (sh.haven.core.ssh.explicitSshEngineFromOptionsText(profile.sshOptions) != null) return profile

        val specs = profile.authMethodSpecs
        val candidateKeys: List<sh.haven.core.data.db.entities.SshKey> = when {
            specs.any { it is ConnectionProfile.AuthMethodSpec.AnyHardwareKey } -> return profile
            specs.any { it is ConnectionProfile.AuthMethodSpec.Key } -> {
                val keySpecs = specs.filterIsInstance<ConnectionProfile.AuthMethodSpec.Key>()
                val resolved = mutableListOf<sh.haven.core.data.db.entities.SshKey>()
                for (ks in keySpecs) {
                    if (ks.keyId != null) {
                        val k = runCatching { sshKeyRepository.getById(ks.keyId!!) }.getOrNull() ?: continue
                        resolved += k
                    } else {
                        val all = runCatching { sshKeyRepository.observeAll().first() }
                            .getOrDefault(emptyList())
                            .filter { it.enabledForAuth && it.label != sh.haven.core.data.db.entities.SshKey.USB_DRIVE_VM_LABEL }
                        if (all.isEmpty() || !all.all { sh.haven.core.ssh.isSshlibOnlyKeyType(it.keyType) }) {
                            return profile
                        }
                        resolved += all
                    }
                }
                resolved
            }
            profile.keyId != null ->
                listOfNotNull(runCatching { sshKeyRepository.getById(profile.keyId!!) }.getOrNull())
            profile.sshPassword.isNullOrEmpty() -> {
                val all = runCatching { sshKeyRepository.observeAll().first() }
                    .getOrDefault(emptyList())
                    .filter { it.enabledForAuth && it.label != sh.haven.core.data.db.entities.SshKey.USB_DRIVE_VM_LABEL }
                if (all.isEmpty() || !all.all { sh.haven.core.ssh.isSshlibOnlyKeyType(it.keyType) }) {
                    return profile
                }
                all
            }
            else -> return profile
        }

        if (candidateKeys.isEmpty()) return profile
        if (!candidateKeys.all { sh.haven.core.ssh.isSshlibOnlyKeyType(it.keyType) }) return profile
        if (candidateKeys.any { it.hardwareAlias != null || it.certificateBytes != null }) return profile

        return profile.copy(
            sshOptions = sh.haven.core.ssh.setSshEngineDirectiveInOptions(
                profile.sshOptions.orEmpty(),
                sh.haven.core.ssh.SshEngine.SSHLIB,
            ),
        )
    }

    /**
     * Optional override for tests to stand in the jump leg's client (#690).
     * When null (production), [connectJumpHost] calls [clientFactory] with
     * [resolveEffectiveEngineProfile] so explicit `HavenSshEngine sshlib` and
     * auto-selected `ssh-mldsa*` jump hosts use sshlib instead of JSch.
     */
    internal var jumpClientFactory: (() -> SshConnection)? = null

    internal suspend fun connectJumpHost(
        jumpProfileId: String,
        password: String,
        tunnelOwnerProfileId: String? = null,
    ): Pair<String, Boolean> {
        // Reuse existing connected session for this jump profile
        val existing = sshSessionManager.getSessionsForProfile(jumpProfileId)
            .firstOrNull { it.status == SshSessionManager.SessionState.Status.CONNECTED }
        if (existing != null) {
            Log.d(TAG, "Reusing existing jump host session ${existing.sessionId}")
            // Reused session might have been opened directly by the user
            // (terminal) — record the new dependent without flipping the
            // tunnelOpened flag, so disconnecting the dependent later won't
            // also tear down a session the user wants kept alive.
            if (tunnelOwnerProfileId != null) {
                sshSessionManager.attachTunnelDependent(existing.sessionId, tunnelOwnerProfileId)
            }
            return existing.sessionId to true
        }

        val jumpProfile = repository.getById(jumpProfileId)
            ?: throw Exception("Jump host profile not found")

        // Auto-connect paths (VNC/RDP/SMB-over-SSH-tunnel) call us with an
        // empty password — they don't have one to pass. Fall back to the
        // jump-host profile's saved sshPassword so password-auth jumps
        // actually succeed instead of bouncing off "Auth cancel for methods
        // public key,password" (#121, KoriKraut). Explicit SSH-side jump
        // chains keep the user-typed password they passed in.
        //
        // #381 (BlackDex): but only when the jump authenticates with a
        // PASSWORD. resolveAuthMethods threads this value through as the KEY
        // passphrase too, so borrowing the saved login password for a
        // key-auth jump hands it to a passphrase-protected key (whose real
        // passphrase is stored separately, #290/#377) as its passphrase —
        // the key then can't be decrypted and is never offered, so the jump
        // leg fails "Auth fail for methods 'publickey'" even though a direct
        // connect (which passes "") works. For key-auth jumps keep "" so the
        // key resolves via its stored passphrase, exactly like a direct
        // connect.
        val effectivePassword = jumpConnectPassword(
            typedPassword = password,
            jumpUsesKeyAuth = profileUsesKeyAuth(jumpProfile),
            savedSshPassword = jumpProfile.sshPassword,
        )

        Log.d(TAG, "Auto-connecting jump host: ${LogRedact.of(jumpProfile.label)} (${LogRedact.host(jumpProfile.host, jumpProfile.port)})")
        // #381: a jump-host connect used to log nothing to the in-app
        // connection log and never wired a verbose SSH logger, so an auth
        // failure on the jump leg went only to logcat with no detail on WHY
        // (which key/signature the server rejected). Wire the same verbose
        // logger the direct path uses and persist the result below, so a
        // failed jump is diagnosable from Settings → View connection log.
        val jumpVerbose = if (preferencesRepository.verboseLoggingEnabled.first()) SshVerboseLogger() else null
        // Resolve the jump profile's effective engine so explicit
        // `HavenSshEngine sshlib` and auto-selected `ssh-mldsa*` keys use
        // sshlib on auto-connected jump legs too, matching direct connects.
        val effectiveJumpProfile = resolveEffectiveEngineProfile(jumpProfile)
        // Wire the verbose logger and signing ceremonies the direct path uses —
        // a jump host with a security-key, chip key, or OpenKeychain auth
        // method works without re-wiring it here (#286, #732).
        val jumpClient = (jumpClientFactory?.invoke() ?: clientFactory(effectiveJumpProfile).apply {
            fidoAuthenticator = this@ConnectionsViewModel.fidoAuthenticator
            hardwareKeySigner = this@ConnectionsViewModel.keystoreSshKeySigner
            openKeychainClients = OpenKeychainClientFactory.from(appContext)
        }).apply {
            verboseLogger = jumpVerbose
        }
        val jumpSessionId = sshSessionManager.registerSession(jumpProfileId, "Jump: ${jumpProfile.label}", jumpClient)

        try {
            withContext(Dispatchers.IO) {
                // Plural resolver so a jump host (the SSH leg under SPICE/VNC/RDP)
                // honours its full auth-methods spec — "Any hardware key", AND
                // chains, etc. — not just the legacy single keyId. Falls back to
                // the singular path for simple/legacy profiles. (#286)
                val authMethod = resolveAuthMethods(jumpProfile, effectivePassword)
                val config = ConnectionConfig(
                    host = jumpProfile.host,
                    port = jumpProfile.port,
                    username = jumpProfile.username,
                    authMethod = authMethod,
                    sshOptions = effectiveSshOptions(effectiveJumpProfile.sshOptions),
                    addressFamily = jumpProfile.addressFamilyForSsh,
                    reconnectPolicy = jumpProfile.reconnectPolicy,
                )
                // #690: the jump leg must ride the JUMP profile's own
                // Route-through tunnel. The direct path resolves
                // tunnelResolver.havenProxy(profile) for its dial; the jump
                // leg used to dial with no proxy at all, so a jump server
                // only reachable over Tailscale/WireGuard failed here even
                // though connecting to that same profile directly worked.
                val jumpProxy = tunnelResolver.havenProxy(jumpProfile)
                Log.d(TAG, "Jump host SSH connecting... (proxy=${jumpProxy != null})")
                activeConnectingSshClient = jumpClient
                try {
                    connectWithTofu(
                        client = jumpClient,
                        config = config,
                        proxy = jumpProxy,
                        keyboardInteractivePrompter = keyboardInteractivePrompter,
                        totpCodeProvider = buildTotpCodeProvider(jumpProfile),
                        confirmOtp = jumpProfile.totpConfirmBeforeSend,
                        preConnect = buildKnockHook(jumpProfile, jumpVerbose),
                        rejectedOnNewHostMessage = "Jump host key rejected by user",
                        rejectedOnChangeMessage = "Jump host key change rejected by user",
                        rememberPasswordProfile = jumpProfile,
                    )
                    _sshAuthBanner.value = null
                } catch (e: HostKeyAuthFailure) {
                    _sshAuthBanner.value = null
                    if (!sshAuthBannerCancelled) {
                        runTofuVerification(
                            e.hostKey,
                            clientToDisconnectOnReject = null,
                            rejectedOnNewHostMessage = "Jump host key rejected by user",
                            rejectedOnChangeMessage = "Jump host key change rejected by user",
                        )
                    }
                    throw e.cause ?: e
                } finally {
                    activeConnectingSshClient = null
                    _sshAuthBanner.value = null
                }

                sshSessionManager.storeConnectionConfig(jumpSessionId, config, SessionManager.NONE)
                // Re-resolve the jump profile's tunnel/proxy on auto-reconnect,
                // reading the current row from ConnectionRepository (#690, #777).
                sshSessionManager.setReconnectProxyProvider(jumpSessionId) {
                    val current = repository.getById(jumpProfile.id) ?: jumpProfile
                    tunnelResolver.havenProxy(current)
                }
            }

            sshSessionManager.updateStatus(jumpSessionId, SshSessionManager.SessionState.Status.CONNECTED)
            Log.d(TAG, "Jump host connected: ${LogRedact.of(jumpProfile.label)} ($jumpSessionId), isConnected=${jumpClient.isConnected}")
            connectionLogRepository.logEvent(jumpProfileId, ConnectionLog.Status.CONNECTED, verboseLog = drainVerboseOrBanner(jumpVerbose))
            // Newly-opened tunnel session: bind it to its owner so the
            // session is torn down when the owner disconnects (#121).
            if (tunnelOwnerProfileId != null) {
                sshSessionManager.markTunnelOpened(jumpSessionId, tunnelOwnerProfileId)
            } else {
                sshSessionManager.markJumpOpened(jumpSessionId)
            }
            // #613: if the jump/carrier SSH profile has a forwarded USB device
            // configured (e.g. a VNC/SPICE session tunneling through this SSH
            // host to reach a QEMU/KVM guest), export it over USB/IP (:3240)
            // and usbredir (:4000) on the carrier session too.
            val jumpUsbVidPid = jumpProfile.usbForwardVidPid
            if (!jumpUsbVidPid.isNullOrBlank() && !usbForwardHandles.containsKey(jumpSessionId)) {
                viewModelScope.launch(Dispatchers.IO) {
                    if (sshSessionManager.getSession(jumpSessionId) == null) return@launch
                    usbipForwarder.attach(jumpSessionId, jumpUsbVidPid) { msg ->
                        userMessageBus.emit(
                            sh.haven.core.data.message.UserMessage(msg, sh.haven.core.data.message.UserMessage.Severity.INFO),
                        )
                    }?.let { usbForwardHandles[jumpSessionId] = it }
                }
            }
            return jumpSessionId to false
        } catch (e: Exception) {
            // Auth failure (or anything else) used to leave the registered
            // session orphaned in the active-sessions list — undismissable,
            // and one accumulates per retry (#121, KoriKraut: "5 active
            // sessions"). Mark it ERROR and unregister before re-throwing.
            Log.e(TAG, "Jump host connect failed for ${LogRedact.of(jumpProfile.label)}: ${e.message}", e)
            connectionLogRepository.logEvent(jumpProfileId, ConnectionLog.Status.FAILED, details = e.message, verboseLog = drainVerboseOrBanner(jumpVerbose))
            sshSessionManager.updateStatus(jumpSessionId, SshSessionManager.SessionState.Status.ERROR)
            sshSessionManager.removeSession(jumpSessionId)
            throw e
        }
    }

    private suspend fun finishConnect(sessionId: String, profileId: String, verboseLog: String? = pendingVerboseLogs.remove(sessionId), silent: Boolean = false): Boolean {
        // Tunnel-only profiles (#150 Phase B, #919 Quick Connect -N): bring up
        // the transport, register port forwards, but skip shell allocation and
        // the terminal navigation. Session lives in the background just for its
        // forwards — autossh-style when paired with the auto-reconnect policy
        // from Phase A. Ephemeral Quick Connect profiles have no DB row, so fall
        // back to [ephemeralProfiles].
        val storedOrEphemeralProfile = ephemeralProfiles[profileId] ?: repository.getById(profileId)
        val tunnelOnly = storedOrEphemeralProfile?.tunnelOnly == true

        // Open the shell and AWAIT a definitive outcome — mark CONNECTED /
        // navigate only on a confirmed live terminal. A shell that closes
        // immediately (no session manager on the host) is reported here, not
        // discovered later by a timer, so the user gets a clear error and is
        // never stranded on the wrong tab. Tunnel-only sessions have no shell.
        if (!tunnelOnly) {
            val outcome = withContext(Dispatchers.IO) {
                sshSessionManager.openShellAndAwaitReady(sessionId)
            }
            when (outcome) {
                is sh.haven.core.ssh.ShellOutcome.Ready -> { /* proceed below */ }
                is sh.haven.core.ssh.ShellOutcome.ShellClosed -> {
                    connectionLogRepository.logEvent(profileId, ConnectionLog.Status.FAILED, details = "shell closed (exit ${outcome.exitStatus})", verboseLog = verboseLog)
                    sshSessionManager.closeShellOrRemoveSession(sessionId)
                    userMessageBus.error("Shell closed — is your session manager (tmux/zellij/screen) installed on this host?")
                    return false
                }
                is sh.haven.core.ssh.ShellOutcome.Failed -> {
                    connectionLogRepository.logEvent(profileId, ConnectionLog.Status.FAILED, details = outcome.reason, verboseLog = verboseLog)
                    sshSessionManager.closeShellOrRemoveSession(sessionId)
                    userMessageBus.error(outcome.reason.ifBlank { "Failed to open the remote shell" })
                    return false
                }
            }
        }

        // Apply enabled port forward rules (best-effort; not gated on shell health).
        // Skipped for connection-reuse sessions — the primary session already
        // holds these forwards on the shared SSH client, so re-binding them here
        // only produces "port already registered" failures.
        if (!sshSessionManager.isClientShared(sessionId) &&
            sshSessionManager.getSession(sessionId)?.activeForwards.isNullOrEmpty()
        ) {
            withContext(Dispatchers.IO) {
                val mcpEndpointId = preferencesRepository.mcpTunnelEndpointProfileId.first()
                val rules = (portForwardRepository.getEnabledForProfile(profileId) + ephemeralPortForwards[profileId].orEmpty())
                    // One :8730 owner per host: when this profile is the designated
                    // always-on (headless) MCP endpoint, the dedicated McpTunnelManager
                    // tunnel owns the -R 8730 — skip the per-connection rule so the two
                    // don't collide on the remote sshd bind.
                    .filterNot { mcpEndpointId == profileId && it.isMcpReverseTunnel() }
                val profileForMedia = ephemeralProfiles[profileId] ?: repository.getById(profileId)
                val forwardX11 = sh.haven.core.ssh.sshForwardX11FromOptionsText(profileForMedia?.sshOptions)
                val forwardPulse = sh.haven.core.ssh.sshForwardPulseAudioFromOptionsText(profileForMedia?.sshOptions)
                val localX11Port = if (forwardX11) {
                    localSessionManager.desktopManager.ensureLocalX11TcpPort()
                } else {
                    sh.haven.core.ssh.SSH_X11_DEFAULT_LOCAL_PORT
                }
                val explicitForwards = rules.map { it.toForwardInfo() }
                val mediaForwards = sh.haven.core.ssh.buildMediaPortForwards(
                    forwardX11 = forwardX11,
                    localX11Port = localX11Port,
                    forwardPulseAudio = forwardPulse,
                    localPulsePort = sh.haven.core.local.AudioBridge.NATIVE_TCP_PORT,
                ).filterNot { media ->
                    explicitForwards.any { it.type == media.type && it.bindPort == media.bindPort }
                }
                val allForwards = explicitForwards + mediaForwards
                if (allForwards.isNotEmpty()) {
                    sshSessionManager.applyPortForwards(
                        sessionId,
                        allForwards,
                    )
                }
            }
        }
        // If disconnect(profileId) / removeSession(sessionId) raced while
        // openShellAndAwaitReady or applyPortForwards was running, abort now so
        // we don't log a false CONNECTED event, restart the foreground service,
        // or navigate to a removed session.
        if (sshSessionManager.wasSessionRemoved(sessionId)) {
            Log.d(TAG, "finishConnect aborted for $sessionId — session was removed during setup")
            return false
        }
        sshSessionManager.updateStatus(sessionId, SshSessionManager.SessionState.Status.CONNECTED)
        if (!ephemeralProfiles.containsKey(profileId)) {
            repository.markConnected(profileId)
        }
        // USB/IP auto-forward (Slice 1) and one-tap PulseAudio bridge startup (#605):
        // off the connect path and best-effort so package install / USB attach never
        // blocks or fails the SSH login.
        viewModelScope.launch(Dispatchers.IO) {
            val profile = repository.getById(profileId) ?: return@launch
            if (!profile.isSsh) return@launch
            if (sshSessionManager.getSession(sessionId) == null) return@launch
            if (sh.haven.core.ssh.sshForwardPulseAudioFromOptionsText(profile.sshOptions)) {
                localSessionManager.audioBridge.start()
                val audioStatus = localSessionManager.audioBridge.status.value
                if (audioStatus.state == sh.haven.core.local.AudioBridge.State.ERROR) {
                    userMessageBus.emit(
                        sh.haven.core.data.message.UserMessage(
                            "PulseAudio forwarding: ${audioStatus.error ?: "failed to start local audio bridge"}",
                            sh.haven.core.data.message.UserMessage.Severity.INFO,
                        ),
                    )
                }
            }
            val vidPid = profile.usbForwardVidPid
            if (!vidPid.isNullOrBlank()) {
                usbipForwarder.attach(sessionId, vidPid) { msg ->
                    userMessageBus.emit(
                        sh.haven.core.data.message.UserMessage(msg, sh.haven.core.data.message.UserMessage.Severity.INFO),
                    )
                }?.let { usbForwardHandles[sessionId] = it }
            }
        }
        // Persist all open session names for this profile (pipe-delimited)
        if (!ephemeralProfiles.containsKey(profileId)) {
            sshSessionManager.getSession(sessionId)?.let { session ->
                if (session.sessionManager != SessionManager.NONE) {
                    // Collect session names from all sessions for this profile
                    val allNames = sshSessionManager.sessions.value.values
                        .filter { it.profileId == profileId && it.chosenSessionName != null }
                        .map { sanitizeSessionName(it.chosenSessionName!!) }
                        .toMutableList()
                    // Add the current session if not already included
                    val currentName =
                        sanitizeSessionName(session.chosenSessionName ?: session.label ?: sessionId.take(8))
                    if (currentName !in allNames) allNames.add(currentName)
                    repository.getById(profileId)?.let { profile ->
                        repository.save(profile.copy(lastSessionName = allNames.joinToString("|")))
                    }
                }
            }
        }
        val authDetail = sshSessionManager.getConnectionConfigForProfile(profileId)?.first?.let { config ->
            fun label(m: ConnectionConfig.AuthMethod): String = when (m) {
                is ConnectionConfig.AuthMethod.Password -> "password"
                is ConnectionConfig.AuthMethod.PrivateKey -> "key"
                is ConnectionConfig.AuthMethod.PrivateKeys -> "key"
                is ConnectionConfig.AuthMethod.FidoKey -> "FIDO2"
                is ConnectionConfig.AuthMethod.ProviderKey -> "provider key"
                is ConnectionConfig.AuthMethod.HardwareKey -> "security-chip key"
                is ConnectionConfig.AuthMethod.Multi -> m.methods.joinToString("+") { label(it) }
            }
            label(config.authMethod)
        }
        connectionLogRepository.logEvent(profileId, ConnectionLog.Status.CONNECTED, details = authDetail, verboseLog = verboseLog)
        startForegroundServiceIfNeeded()
        if (!silent && !tunnelOnly) {
            // Shell confirmed live above, so a terminal tab will materialise —
            // safe to navigate. No optimistic-navigate + recovery poll.
            _navigateToTerminal.value = profileId
        }
        return true
    }

    /**
     * Finish mosh connection: exec mosh-server on SSH, parse MOSH CONNECT,
     * disconnect SSH, spawn mosh-client with session manager initial command.
     */
    private suspend fun finishMoshConnect(
        sessionId: String,
        profileId: String,
        serverHost: String,
        client: SshConnection,
        manager: SessionManager,
        chosenSessionName: String?,
        silent: Boolean = false,
        verboseLogger: SshVerboseLogger? = null,
        startupCommand: String? = null,
    ) {
        val moshConnect = withContext(Dispatchers.IO) {
            val customMoshCmd = repository.getById(profileId)?.moshServerCommand?.takeIf { it.isNotBlank() }
            val baseMoshCmd = customMoshCmd ?: "mosh-server new -s -c 256 -l LANG=en_US.UTF-8"
            // Tin/ATP clean attach: mosh-server execs COMMAND instead of $SHELL — no nested tmux orphan.
            val moshCmd = if (!startupCommand.isNullOrBlank()) "$baseMoshCmd -- $startupCommand" else baseMoshCmd
            Log.d(TAG, "Running mosh-server bootstrap: $moshCmd")
            val result = client.execCommand(moshCmd)

            // Keep SSH client alive for SFTP — don't disconnect

            val connectLine = (result.stdout + "\n" + result.stderr)
                .lines()
                .firstOrNull { it.startsWith("MOSH CONNECT") }
                ?: run {
                    client.disconnect()
                    val stderr = result.stderr.trim()
                    val out = result.stdout.trim()
                    // Distinguish a genuinely-missing binary from one that's
                    // installed but failed to start (most commonly a non-UTF-8
                    // locale in the non-interactive SSH exec environment, which
                    // mosh-server refuses to run under). Misreporting the latter
                    // as "not installed" hid the real cause (#297).
                    if (moshServerLooksMissing(result.exitStatus, stderr)) {
                        throw Exception(
                            "mosh-server not found. Install it on the remote host " +
                                "(e.g. apt install mosh)."
                        )
                    }
                    val detail = stderr.ifBlank { out }.take(300)
                        .ifBlank { "(no output; mosh-server exited ${result.exitStatus})" }
                    val hint = moshLocaleWorkaroundHint(customMoshCmd != null, stderr)
                    throw Exception("mosh-server failed to start:\n$detail$hint")
                }

            val parts = connectLine.split(" ")
            if (parts.size < 4) {
                client.disconnect()
                throw Exception("Unexpected mosh-server output: $connectLine")
            }

            Triple(serverHost, parts[2].toInt(), parts[3])
        }

        val (serverIp, moshPort, moshKey) = moshConnect
        Log.d(TAG, "MOSH CONNECT parsed: $serverIp:$moshPort")

        // Build session manager command with chosen or default session name.
        // When startupCommand was passed to mosh-server via `--`, do NOT also inject keystrokes.
        val smCmd = manager.command
        var effectiveSessionName: String? = null
        if (startupCommand == null && smCmd != null) {
            val rawName = chosenSessionName
                ?: moshSessionManager.sessions.value[sessionId]?.label
                ?: sessionId.take(8)
            val sanitized = sanitizeSessionName(rawName)
            effectiveSessionName = sanitized
            moshSessionManager.setInitialCommand(sessionId, smCmd(sanitized))
        }

        val transportLogBuffer = if (verboseLogger != null) java.util.concurrent.ConcurrentLinkedQueue<String>() else null

        // Mosh-over-tunnel (issue #164): when the profile selects a
        // WireGuard or Tailscale tunnel, route the UDP socket through
        // it. udpSocketSupplier returns null for direct profiles or
        // for backends that can't carry UDP (Cloudflare Access,
        // legacy SOCKS) — in which case Mosh falls through to a raw
        // DatagramSocket exactly as it did before this change.
        val socketProvider: sh.haven.mosh.network.UdpSocketProvider? = run {
            val profile = repository.getById(profileId) ?: return@run null
            val supplier = tunnelResolver.udpSocketSupplier(profile) ?: return@run null
            sh.haven.mosh.network.UdpSocketProvider {
                sh.haven.feature.connections.mosh.TunneledUdpAdapter(supplier())
            }
        }

        // #539: a tunneled UDP socket's WriteTo requires a literal IP — the
        // tunnel's netstack cannot resolve MagicDNS/hostnames per packet.
        // The SSH bootstrap already dialled through the same tunnel, so use
        // the peer address it actually connected to. Fail fast with a real
        // error when neither the profile host nor the bootstrap can produce
        // a literal — the old behaviour retried forever while logging one
        // line in twenty (symptom identical to #164).
        val udpServerIp = if (socketProvider != null) {
            moshTunnelDestination(serverIp, client.tunnelPeerAddress)
                ?: throw Exception(
                    "Mosh over this tunnel needs a literal IP destination, but " +
                        "the host is a name ($serverIp) and the tunnel did not " +
                        "report the address it connected to. Use the server's " +
                        "in-tunnel IP as the profile host.",
                )
        } else serverIp
        if (udpServerIp != serverIp) {
            Log.d(TAG, "MOSH tunnel destination: ${LogRedact.of(serverIp)} -> ${LogRedact.of(udpServerIp)} (bootstrap-resolved)")
        }

        withContext(Dispatchers.IO) {
            moshSessionManager.connectSession(
                sessionId = sessionId,
                serverIp = udpServerIp,
                moshPort = moshPort,
                moshKey = moshKey,
                cols = 80,
                rows = 24,
                sshClient = client,
                verboseBuffer = transportLogBuffer,
                socketProvider = socketProvider,
            )
        }

        repository.markConnected(profileId)
        if (effectiveSessionName != null) {
            repository.getById(profileId)?.let { profile ->
                repository.save(profile.copy(lastSessionName = effectiveSessionName))
            }
        }
        connectionLogRepository.logEvent(profileId, ConnectionLog.Status.CONNECTED, verboseLog = verboseLogger?.drain())
        startForegroundServiceIfNeeded()
        if (!silent) {
            _navigateToTerminal.value = profileId
        }
    }

    /**
     * Finish ET connection: exec etterminal on SSH, parse IDPASSKEY,
     * connect to etserver, set session manager initial command.
     */
    private suspend fun finishEtConnect(
        sessionId: String,
        profile: ConnectionProfile,
        client: SshConnection,
        manager: SessionManager,
        chosenSessionName: String?,
        silent: Boolean = false,
        verboseLogger: SshVerboseLogger? = null,
        startupCommand: String? = null,
    ) {
        val etPort = profile.etPort
        val (etClientId, etPasskey) = withContext(Dispatchers.IO) {
            val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
            fun randomAlphaNum(len: Int) = String(CharArray(len) { chars.random() })
            val proposedId = "XXX" + randomAlphaNum(13)
            val proposedKey = randomAlphaNum(32)
            val term = "xterm-256color"

            val etCmd = "echo '${proposedId}/${proposedKey}_${term}' | etterminal"
            Log.d(TAG, "ET bootstrap: running etterminal via SSH")
            val result = client.execCommand(etCmd)
            val output = result.stdout + "\n" + result.stderr

            val marker = "IDPASSKEY:"
            val markerPos = output.indexOf(marker)
            if (markerPos < 0) {
                client.disconnect()
                throw Exception(
                    "etterminal not found or failed on remote host. " +
                        "Install with: apt install et\n" +
                        "Output: ${output.take(200)}"
                )
            }
            val idPasskey = output.substring(markerPos + marker.length).trim().take(49)
            val parts = idPasskey.split("/", limit = 2)
            if (parts.size != 2 || parts[0].length != 16 || parts[1].length != 32) {
                client.disconnect()
                throw Exception("Unexpected etterminal output: $idPasskey")
            }
            Pair(parts[0], parts[1])
        }

        val serverHost = profile.host
        Log.d(TAG, "ET bootstrap: got clientId=${etClientId.take(6)}... connecting to $serverHost:$etPort")

        // Build session manager command with chosen or default session name
        val smCmd = manager.command
        var effectiveSessionName: String? = null
        if (startupCommand != null) {
            etSessionManager.setInitialCommand(sessionId, startupCommand)
        } else if (smCmd != null) {
            val rawName = chosenSessionName
                ?: etSessionManager.sessions.value[sessionId]?.label
                ?: sessionId.take(8)
            val sanitized = sanitizeSessionName(rawName)
            effectiveSessionName = sanitized
            etSessionManager.setInitialCommand(sessionId, smCmd(sanitized))
        }

        val etTransportLogBuffer = if (verboseLogger != null) java.util.concurrent.ConcurrentLinkedQueue<String>() else null
        val jumpId = profile.jumpProfileId
        val targetHost: String
        val targetPort: Int
        val socketDialer: ((String, Int, Int) -> java.net.Socket)?
        val tunnelLease: java.io.Closeable?
        if (jumpId != null) {
            val (jumpSessionId, _) = connectJumpHost(jumpId, "", tunnelOwnerProfileId = profile.id)
            val jumpClient = sshSessionManager.sessions.value[jumpSessionId]?.client
                ?: sshSessionManager.getSession(jumpSessionId)?.client
                ?: throw IllegalStateException("Jump host SSH session not connected")
            val forwardedPort = withContext(Dispatchers.IO) {
                try {
                    jumpClient.setPortForwardingL("127.0.0.1", 0, profile.host, etPort)
                } catch (e: Exception) {
                    runCatching { client.disconnect() }
                    throw e
                }
            }
            targetHost = "127.0.0.1"
            targetPort = forwardedPort
            socketDialer = null
            val sshLease = sshSessionManager.acquireTunnelLease(
                sessionId = jumpSessionId,
                dependentProfileId = profile.id,
                localForwardPort = forwardedPort,
            ) {
                viewModelScope.launch { etSessionManager.removeSession(sessionId) }
            }
            tunnelLease = java.io.Closeable { sshLease.close() }
            Log.d(TAG, "ET jump forward: 127.0.0.1:$forwardedPort -> ${LogRedact.host(profile.host, etPort)} via $jumpSessionId")
        } else {
            targetHost = profile.host
            targetPort = etPort
            socketDialer = tunnelResolver.socketDialer(profile)
            tunnelLease = null
        }

        val onPhase2Error: (String, String?) -> Unit = { errMsg, transportLog ->
            viewModelScope.launch {
                val detail = "ET transport (${profile.host}:$etPort): $errMsg"
                connectionLogRepository.logEvent(
                    profile.id,
                    ConnectionLog.Status.FAILED,
                    details = detail,
                    verboseLog = transportLog,
                )
                if (!silent) {
                    userMessageBus.emit(
                        sh.haven.core.data.message.UserMessage(
                            "${profile.label}: Eternal Terminal transport failed ($errMsg)",
                            sh.haven.core.data.message.UserMessage.Severity.ERROR,
                        )
                    )
                }
                if (!etSessionManager.isProfileConnected(profile.id)) {
                    runCatching { tunnelResolver.release(profile.id) }
                }
            }
        }

        withContext(Dispatchers.IO) {
            etSessionManager.connectSession(
                sessionId = sessionId,
                serverHost = targetHost,
                etPort = targetPort,
                clientId = etClientId,
                passkey = etPasskey,
                sshClient = client,
                verboseBuffer = etTransportLogBuffer,
                socketDialer = socketDialer,
                tunnelLease = tunnelLease,
                onTransportError = onPhase2Error,
            )
        }

        repository.markConnected(profile.id)
        if (effectiveSessionName != null) {
            // Guard with getById like finishMoshConnect: an ephemeral one-off
            // connect (#751) has no row, and save() upserts — it would INSERT
            // the throwaway profile into the database.
            repository.getById(profile.id)?.let { persisted ->
                repository.save(persisted.copy(lastSessionName = effectiveSessionName))
            }
        }
        connectionLogRepository.logEvent(profile.id, ConnectionLog.Status.CONNECTED, verboseLog = verboseLogger?.drain())
        startForegroundServiceIfNeeded()
        if (!silent) {
            _navigateToTerminal.value = profile.id
        }
    }

    /**
     * Resolve the auth method for a connection profile.
     * If the profile has an assigned key, use it.
     * Otherwise if keys exist and password is empty, try the first available key.
     * Falls back to password auth.
     */
    /**
     * Resolve the profile's ordered [ConnectionProfile.authMethodSpecs] into a
     * connect-time auth method (#166). One method → that method (preserving the
     * pre-#166 single-method behaviour exactly); several → a
     * [ConnectionConfig.AuthMethod.Multi] so a `publickey,password`-style chain
     * completes in one attempt. Keyboard-interactive specs carry no credential
     * (the prompter handles them live), so they don't add to the list.
     */
    private suspend fun resolveAuthMethods(
        profile: ConnectionProfile,
        password: String,
    ): ConnectionConfig.AuthMethod {
        // "Use password only" overrides any key element in the chain — keys are
        // never offered (#121). resolveAuthMethod enforces the same for single
        // specs and the legacy/explicit-key callers.
        if (profile.ignoreSavedKeys) return ConnectionConfig.AuthMethod.Password(password)
        val specs = profile.authMethodSpecs
        // A single key spec ("KEY:<id>" or "KEY" = any saved key) must be
        // honoured directly. Previously only non-null keyId returned here, so a
        // lone Key(null) spec fell through to resolveAuthMethod where a stored
        // sshPassword made `if (password.isEmpty())` false and dropped all keys.
        (specs.singleOrNull() as? ConnectionProfile.AuthMethodSpec.Key)?.let { keySpec ->
            val keyAuth = if (keySpec.keyId != null) {
                resolveExplicitKey(keySpec.keyId!!, password)
            } else {
                resolveAnySavedKeysPool()
            }
            keyAuth?.let { return it }
        }
        // A lone "Any hardware key" must resolve to the FIDO pool, not fall to
        // resolveAuthMethod (which only knows password / any-software-key).
        if (specs.singleOrNull() is ConnectionProfile.AuthMethodSpec.AnyHardwareKey) {
            return resolveAnyHardwareKeys() ?: ConnectionConfig.AuthMethod.Password(password)
        }
        if (specs.size <= 1) return resolveAuthMethod(profile, password)

        val methods = specs.mapNotNull { spec ->
            when (spec) {
                is ConnectionProfile.AuthMethodSpec.Password ->
                    ConnectionConfig.AuthMethod.Password(
                        password.ifEmpty { profile.sshPassword.orEmpty() },
                    )
                is ConnectionProfile.AuthMethodSpec.Key ->
                    if (spec.keyId != null) resolveExplicitKey(spec.keyId!!, password)
                    else resolveAnySavedKeysPool()
                ConnectionProfile.AuthMethodSpec.AnyHardwareKey -> resolveAnyHardwareKeys()
                ConnectionProfile.AuthMethodSpec.KeyboardInteractive -> null
                // TOTP is auto-filled into the live keyboard-interactive
                // round (#178), not registered as a JSch credential.
                is ConnectionProfile.AuthMethodSpec.Totp -> null
            }
        }.toMutableList()
        // #892: when a multi-factor profile includes TOTP or KeyboardInteractive
        // (e.g. [Key, TOTP]) and has a saved host login password, seed
        // Password(fallbackPw) even without an explicit Password spec so PAM
        // "Password:" rounds and 3-factor SSH password rounds auto-answer from
        // the saved password without conflating it with any key passphrase.
        val fallbackPw = password.ifEmpty { profile.sshPassword.orEmpty() }
        if (fallbackPw.isNotEmpty() &&
            specs.none { it is ConnectionProfile.AuthMethodSpec.Password } &&
            specs.any {
                it is ConnectionProfile.AuthMethodSpec.Totp ||
                    it is ConnectionProfile.AuthMethodSpec.KeyboardInteractive
            }
        ) {
            methods += ConnectionConfig.AuthMethod.Password(fallbackPw)
        }
        return when {
            methods.isEmpty() -> ConnectionConfig.AuthMethod.Password(password)
            methods.size == 1 -> methods.single()
            else -> ConnectionConfig.AuthMethod.Multi(methods)
        }
    }

    /**
     * Build a live TOTP code provider for [profile] if its auth chain
     * carries a `TOTP` element with a resolvable stored secret (#178).
     * The secret is decrypted once here and captured in the closure; the
     * code itself is generated on each invocation so it's current for the
     * window the server validates. Returns null when the profile has no
     * TOTP element or the referenced secret is missing/undecryptable —
     * the keyboard-interactive prompt then falls through to the dialog.
     */
    private suspend fun buildTotpCodeProvider(profile: ConnectionProfile): (() -> String)? {
        val totpSpec = profile.authMethodSpecs
            .filterIsInstance<ConnectionProfile.AuthMethodSpec.Totp>()
            .firstOrNull() ?: return null
        // Explicit id, else the single stored secret if there's exactly one.
        val specId = totpSpec.secretId
        val secret = when {
            !specId.isNullOrEmpty() -> totpSecretRepository.getById(specId)
            else -> totpSecretRepository.getAll().singleOrNull()
        } ?: return null
        val plain = totpSecretRepository.getDecryptedSecret(secret.id) ?: return null
        val algorithm = runCatching { sh.haven.core.security.Totp.Algorithm.valueOf(secret.algorithm) }
            .getOrDefault(sh.haven.core.security.Totp.Algorithm.SHA1)
        return {
            sh.haven.core.security.Totp.generate(
                secretBase32 = plain,
                algorithm = algorithm,
                digits = secret.digits,
                periodSeconds = secret.periodSeconds,
            )
        }
    }

    // internal for unit test (#531 sk-key auto-offer).
    internal suspend fun resolveAuthMethod(
        profile: ConnectionProfile,
        password: String,
    ): ConnectionConfig.AuthMethod {
        // "Use password only" — never offer keys (explicit or keystore), so a
        // password-only server gets the password prompt instead of failed key
        // attempts (#121).
        if (profile.ignoreSavedKeys) {
            return ConnectionConfig.AuthMethod.Password(password)
        }

        // Profile has an explicit key assigned
        val keyId = profile.keyId
        if (keyId != null) {
            resolveExplicitKey(keyId, password)?.let { return it }
        }

        // No explicit key but keys are available — try every key the
        // server might accept. Software keys go first: SshClient's
        // deferred any-hardware-key detection then skips the up-front
        // token prompt, and the FIDO ceremony only runs for an sk-key
        // the server actually accepts the offer of (#531).
        if (password.isEmpty() || profileUsesKeyAuth(profile)) {
            resolveAnySavedKeysPool()?.let { return it }
        }

        return ConnectionConfig.AuthMethod.Password(password)
    }

    private suspend fun resolveAnySavedKeysPool(): ConnectionConfig.AuthMethod? {
        val software = resolveAnyUsableKeys()
        val hardware = resolveAnyHardwareKeys()
        return when {
            software != null && hardware != null ->
                ConnectionConfig.AuthMethod.Multi(listOf(software, hardware))
            software != null -> software
            hardware != null -> hardware
            else -> null
        }
    }

    /**
     * Stop the connect if the user declined to unlock any key.
     *
     * The "try every key" paths walk the whole keyring, so without this
     * a declined prompt just removed one key from the list and the
     * connect carried on with the rest (#559). One decline is enough:
     * the user was asked and said no, and there is no reading of that
     * which means "go ahead with a different credential".
     */
    private fun failIfAnyDeclined(result: DecryptedKeys) {
        result.declined.firstOrNull()?.let { throw KeyUnlockDeclinedException(it.reason) }
    }

    /**
     * True when [e] means "a key ceremony was refused or could not run":
     * a declined software-key unlock ([KeyUnlockDeclinedException], thrown
     * pre-connect), or the security-chip sign ceremony being refused / timed
     * out / invalidated ([HardwareKeySignDeclinedException] /
     * [HardwareKeyInvalidatedException], thrown from inside the JSch auth —
     * RuntimeExceptions are the only kind JSch rethrows raw instead of
     * folding them into a generic "Auth fail"). All connect paths treat
     * these the same: report and stop, never offer another credential (#559).
     */
    // internal for unit test (the #559 classification pin for the chip
    // ceremony exceptions, ConnectionsViewModelSessionTest).
    internal fun isKeyRefusal(e: Exception): Boolean =
        e is KeyUnlockDeclinedException ||
            e is HardwareKeySignDeclinedException ||
            e is HardwareKeyInvalidatedException

    /**
     * Resolve a specific saved key into an auth method, running the
     * cert-renewal gate and handling FIDO2 / encrypted keys. Returns null
     * if the key is missing or its bytes can't be decrypted, and callers
     * fall through. [password] is used as the passphrase for an encrypted
     * key.
     *
     * A **declined** unlock is not a fall-through: it throws
     * [KeyUnlockDeclinedException] so the connect stops before a socket
     * is opened. Falling through on a decline is what #559 reported —
     * the user pressed back on the prompt and Haven connected anyway,
     * using whatever else the profile had (another key, a stored
     * password, keyboard-interactive). The key itself was never
     * unlocked, so nothing leaked; what failed was the promise that no
     * connection is attempted without the ack.
     */
    private suspend fun resolveExplicitKey(
        keyId: String,
        password: String,
    ): ConnectionConfig.AuthMethod? {
        // Fetch row metadata first (no biometric prompt yet) so the
        // cert-renewal gate can run before we trigger the biometric prompt
        // and the JSch connect. (#133 phase 2b)
        val originalKey = sshKeyRepository.getById(keyId)
        val key = if (originalKey != null) certRenewalGate.ensureFresh(originalKey) else null
        if (key != null && key.hardwareAlias != null) {
            // Hardware-resident: no local bytes exist to fetch or prompt for —
            // the biometric ceremony happens per signature inside
            // KeystoreSshIdentity, only after the server accepts this key.
            // Cert is public material, same fetch as the software path.
            Log.d(TAG, "Using security-chip key: ${key.keyType}" +
                if (key.certificateBytes != null) " (with certificate)" else "")
            return ConnectionConfig.AuthMethod.HardwareKey(
                // hardwareAlias is immutable once minted (rows are born
                // hardware or software; the repository never rewrites it),
                // so the null-checked value cannot go stale between here
                // and the signing ceremony.
                alias = key.hardwareAlias!!,
                publicKeyOpenSsh = key.publicKeyOpenSsh,
                fingerprintSha256 = key.fingerprintSha256,
                keyLabel = key.label,
                certBytes = sshKeyRepository.getCertificateBytes(keyId),
            )
        }
        val keyBytes = if (key != null) {
            when (val material = sshKeyRepository.fetchKeyMaterial(keyId)) {
                is KeyMaterial.Available -> material.bytes
                is KeyMaterial.Declined -> throw KeyUnlockDeclinedException(material.reason)
                KeyMaterial.Missing -> null
                // Unreachable: a row with a hardwareAlias returned above,
                // and only such rows dispatch to Hardware.
                is KeyMaterial.Hardware -> null
            }
        } else {
            null
        }
        if (keyBytes != null && key != null) {
            // Cert is public material so the same fetch works for both
            // software and FIDO2 paths; null = plain pubkey auth.
            val certBytes = sshKeyRepository.getCertificateBytes(keyId)
            if (key.keyType.startsWith("sk-")) {
                Log.d(TAG, "Using FIDO2 SK key: ${key.keyType}" +
                    if (certBytes != null) " (with certificate)" else "")
                return ConnectionConfig.AuthMethod.FidoKey(
                    skKeyData = keyBytes,
                    certBytes = certBytes,
                    keyLabel = key.label,
                )
            }
            // A key held by another app (#487): the bytes are a reference to
            // it, not key material, so they go through verbatim exactly as
            // an SK credential handle does.
            if (key.keyType == OpenKeychainKeyData.KEY_TYPE) {
                Log.d(TAG, "Using a provider-held key: ${LogRedact.of(key.label)}")
                return ConnectionConfig.AuthMethod.ProviderKey(
                    keyData = keyBytes,
                    keyLabel = key.label,
                )
            }
            // For encrypted keys, pass the original encrypted bytes + passphrase.
            // JSch decrypts at auth time — key never stored in plaintext.
            // When the caller supplied no passphrase, fall back to the opt-in
            // per-key stored passphrase (#290) so one encrypted key works across
            // all profiles without prompting. A wrong/stale stored value just
            // fails auth and surfaces the existing fallback prompt.
            val effectivePassword = if (key.isEncrypted && password.isBlank()) {
                sshKeyRepository.getStoredPassphrase(keyId).orEmpty()
            } else {
                password
            }
            val passphrase = if (key.isEncrypted) effectivePassword.toCharArray() else CharArray(0)
            return ConnectionConfig.AuthMethod.PrivateKey(
                keyBytes = if (key.isEncrypted) keyBytes else rawKeyToPem(keyBytes, key.keyType),
                passphrase = passphrase,
                certificateBytes = certBytes,
            )
        }
        return null
    }

    /**
     * Every usable saved key, or null if none — the fallback when a profile
     * has no explicit key assigned. Software keys become a
     * [ConnectionConfig.AuthMethod.PrivateKeys] "try them all" bundle;
     * hardware-resident keys (security chip, `hardwareAlias != null`) become
     * individual [ConnectionConfig.AuthMethod.HardwareKey] methods appended
     * AFTER the software bundle, so JSch offers software keys first and the
     * hardware biometric ceremony only fires when the server wants a chip
     * key (and the software keys failed). Within each group, row order
     * (the software pool keeps the repository's order, then each hardware
     * key in the repository's order).
     *
     * Includes plaintext keys AND passphrase-protected keys whose passphrase
     * is stored (#290/#381): the encrypted bytes + stored passphrase ride
     * along so JSch decrypts at auth time, exactly like a pinned key. An
     * encrypted key with NO stored passphrase is skipped (nothing to decrypt
     * it with unattended). Biometric-protected software keys are included
     * (each prompts via its keystore gate in [getAllDecryptedDetailed]);
     * hardware keys prompt per signature later, by design.
     *
     * #381: previously this offered ONLY unencrypted keys, so a user whose only
     * key is passphrase-protected (the shape #290/#377 encourage) got no key
     * offered unless they pinned it to every profile by hand.
     *
     * FIDO2/SK keys (`sk-ssh-ed25519@openssh.com` etc.) are excluded: their
     * `privateKeyBytes` hold a credential handle, not loadable private-key
     * material, so PEM-encoding one throws "Invalid Key" — and a hardware key
     * shouldn't be silently tried (with a touch prompt) on every connect. SK
     * keys are used only when explicitly assigned to a profile, where
     * [resolveExplicitKey] resolves them to a [ConnectionConfig.AuthMethod.FidoKey].
     */
    private suspend fun resolveAnyUsableKeys(): ConnectionConfig.AuthMethod? {
        val detailed = sshKeyRepository.getAllDecryptedDetailed().also(::failIfAnyDeclined)
        val entries = detailed.keys
            .filter { holdsLoadablePrivateKey(it.keyType) && it.enabledForAuth }
            .mapNotNull { key ->
                if (key.isEncrypted) {
                    // Only usable unattended if its passphrase is stored (#290).
                    val stored = sshKeyRepository.getStoredPassphrase(key.id)
                    if (stored.isNullOrEmpty()) return@mapNotNull null
                    ConnectionConfig.AuthMethod.PrivateKeys.KeyEntry(
                        label = key.label,
                        // Encrypted PEM as-is; JSch decrypts with the passphrase.
                        keyBytes = key.privateKeyBytes,
                        certificateBytes = key.certificateBytes,
                        passphrase = stored.toByteArray(Charsets.UTF_8),
                    )
                } else {
                    ConnectionConfig.AuthMethod.PrivateKeys.KeyEntry(
                        label = key.label,
                        keyBytes = rawKeyToPem(key.privateKeyBytes, key.keyType),
                        // Carry the attached cert so a CA-only server accepts this
                        // key even without an explicit profile assignment. (#185)
                        certificateBytes = key.certificateBytes,
                    )
                }
            }
        val hardwareKeys = detailed.hardware
            .filter { it.enabledForAuth }
            .map { key ->
                ConnectionConfig.AuthMethod.HardwareKey(
                    alias = key.hardwareAlias!!,
                    publicKeyOpenSsh = key.publicKeyOpenSsh,
                    fingerprintSha256 = key.fingerprintSha256,
                    keyLabel = key.label,
                    certBytes = key.certificateBytes,
                )
            }
        val methods = buildList {
            if (entries.isNotEmpty()) add(ConnectionConfig.AuthMethod.PrivateKeys(keys = entries))
            addAll(hardwareKeys)
        }
        if (methods.isEmpty()) return null
        return if (methods.size == 1) methods.single() else ConnectionConfig.AuthMethod.Multi(methods)
    }

    /**
     * Every enrolled hardware/FIDO (`sk-*`) key as an either-of pool — each a
     * [ConnectionConfig.AuthMethod.FidoKey] with `anyOf = true`, so [SshClient]
     * asks the user to present whichever one they have and offers only that
     * (#237). Backs the "Any hardware key" auth option. Null if none enrolled.
     * Unlike [resolveExplicitKey] (which yields a single required key) and
     * unlike pinning/listing keys (require-all), this is convenience OR-auth.
     * sk-key bytes are a credential handle, not loadable material, so they're
     * passed verbatim (no PEM wrap, unlike [resolveAnyUsableKeys]).
     */
    private suspend fun resolveAnyHardwareKeys(): ConnectionConfig.AuthMethod? {
        val keys = sshKeyRepository.getAllDecryptedDetailed()
            .also(::failIfAnyDeclined)
            .keys
            .filter { it.keyType.startsWith("sk-") && it.enabledForAuth }
        if (keys.isEmpty()) return null
        val fidoKeys = keys.map { key ->
            ConnectionConfig.AuthMethod.FidoKey(
                skKeyData = key.privateKeyBytes,
                certBytes = key.certificateBytes,
                keyLabel = key.label,
                anyOf = true,
            )
        }
        return if (fidoKeys.size == 1) fidoKeys.single()
        else ConnectionConfig.AuthMethod.Multi(fidoKeys)
    }

    /**
     * Resolved agent-forwarding identities for a profile, plus diagnostics
     * needed to warn the user when the forwarded agent would be empty (e.g.
     * all stored SSH keys are passphrase-protected or none are stored at all).
     */
    internal data class AgentIdentitiesResult(
        val keys: List<ConnectionConfig.AgentIdentity>,
        val skippedLockedCount: Int,
        val hadNoStoredKeys: Boolean,
        val forwardAgentEnabled: Boolean,
    ) {
        /**
         * User-visible warning if [forwardAgentEnabled] is true but [keys] ended
         * up empty. Returns null otherwise — no warning needed either when
         * forwarding is disabled, or when at least one usable key was found.
         */
        val warningMessage: String?
            get() {
                if (!forwardAgentEnabled || keys.isNotEmpty()) return null
                return when {
                    skippedLockedCount > 0 -> buildString {
                        append("Agent forwarding enabled but all ")
                        append(skippedLockedCount)
                        append(" stored SSH key")
                        if (skippedLockedCount != 1) append("s are")
                        else append(" is")
                        append(" passphrase-protected with no stored passphrase; the forwarded agent will be empty. ")
                        append("Store the passphrase on the key (Keys tab) to forward it.")
                    }
                    hadNoStoredKeys -> "Agent forwarding enabled but no SSH keys are stored in Haven; the forwarded agent will be empty."
                    else -> null
                }
            }
    }

    /**
     * Pure helper — computes the agent-forwarding result for [profile]
     * without any side effects. Kept separate from [agentIdentitiesFor] so
     * the warning logic can be unit-tested.
     */
    internal suspend fun computeAgentIdentities(profile: ConnectionProfile): AgentIdentitiesResult {
        if (!profile.forwardAgent) {
            return AgentIdentitiesResult(
                keys = emptyList(),
                skippedLockedCount = 0,
                hadNoStoredKeys = false,
                forwardAgentEnabled = false,
            )
        }
        val allKeys = sshKeyRepository.getAllDecryptedDetailed()
        val enabled = allKeys.keys.filter { it.enabledForAuth }
        val keys = mutableListOf<ConnectionConfig.AgentIdentity>()
        // #602: FIDO2/SK keys are forwardable through a hardware-backed
        // identity (AgentSafeIdentity over FidoIdentity): each signature from
        // the remote runs a CTAP assertion, so presence is proven per use
        // rather than delegated to a stored secret. Their privateKeyBytes are
        // a credential handle, so they carry skKeyData and skip the PEM path.
        for (key in enabled.filter { it.keyType.startsWith("sk-") }) {
            keys += ConnectionConfig.AgentIdentity(
                label = key.label,
                keyBytes = key.privateKeyBytes,
                skKeyData = key.privateKeyBytes,
                certBytes = key.certificateBytes,
            )
        }
        // Security-chip keys forward the same way (AgentSafeIdentity over
        // KeystoreSshIdentity): each forwarded sign request runs the
        // biometric ceremony on this phone, so the remote cannot get a
        // signature the user didn't just authorize.
        for (key in allKeys.hardware.filter { it.enabledForAuth }) {
            keys += ConnectionConfig.AgentIdentity(
                label = key.label,
                keyBytes = ByteArray(0),
                hardwareAlias = key.hardwareAlias!!,
                hardwarePublicKeyOpenSsh = key.publicKeyOpenSsh,
                certBytes = key.certificateBytes,
            )
        }
        val candidates = enabled.filter { holdsLoadablePrivateKey(it.keyType) }
        var skippedLocked = 0
        for (key in candidates) {
            if (!key.isEncrypted) {
                keys += ConnectionConfig.AgentIdentity(
                    label = key.label,
                    keyBytes = rawKeyToPem(key.privateKeyBytes, key.keyType),
                    certBytes = key.certificateBytes,
                )
                continue
            }
            // Passphrase-protected key: forwardable when the passphrase is
            // stored on the key (#290 opt-in). Pass the ORIGINAL encrypted
            // container + passphrase — same contract as the auth path — and
            // JSch decrypts at add time so ChannelAgentForwarding exposes it.
            // No stored passphrase → skip (JSch would silently drop it) and
            // count for the warning. (#377)
            val passphrase = sshKeyRepository.getStoredPassphrase(key.id)
            if (passphrase != null) {
                keys += ConnectionConfig.AgentIdentity(
                    label = key.label,
                    keyBytes = key.privateKeyBytes,
                    passphrase = passphrase.toByteArray(Charsets.UTF_8),
                    certBytes = key.certificateBytes,
                )
            } else {
                skippedLocked++
            }
        }
        return AgentIdentitiesResult(
            keys = keys,
            skippedLockedCount = skippedLocked,
            hadNoStoredKeys = allKeys.keys.isEmpty() && allKeys.hardware.isEmpty(),
            forwardAgentEnabled = true,
        )
    }

    /**
     * Build the list of identities to expose via SSH agent forwarding for
     * [profile]. Side-effectfully publishes a non-fatal warning to [warning]
     * when agent forwarding is enabled but the forwarded agent would end up
     * empty (e.g. all stored SSH keys are passphrase-protected, or none are
     * stored at all) — the connection itself still proceeds, the warning is
     * shown via snackbar so the user isn't left guessing why `ssh-add -l` on
     * the remote returns nothing.
     *
     * Passphrase-protected keys are forwarded when their passphrase is stored
     * on the key (#290 opt-in) — JSch decrypts at add time. Without a stored
     * passphrase they are skipped: ChannelAgentForwarding has no hook for
     * prompting at sign-request time. (#377) FIDO2/SK keys ARE forwarded
     * (#602): the per-signature CTAP touch IS the sign-time prompt.
     */
    private suspend fun agentIdentitiesFor(profile: ConnectionProfile): List<ConnectionConfig.AgentIdentity> {
        val result = computeAgentIdentities(profile)
        result.warningMessage?.let {
            if (agentWarningShownFor.add(profile.id)) {
                _warning.value = it
            }
        }
        return result.keys
    }

    /**
     * Convert raw private key bytes to PEM format that JSch can parse.
     * Delegates to SshKeyExporter which handles all formats correctly:
     * - PEM/OpenSSH: pass through
     * - Ed25519 32-byte seed: OpenSSH format (JSch can't parse PKCS#8 for Ed25519)
     * - PKCS#8 DER (RSA/ECDSA): wrapped in PEM
     */
    private fun rawKeyToPem(rawBytes: ByteArray, keyType: String): ByteArray {
        return SshKeyExporter.toPem(rawBytes, keyType)
    }

    /**
     * Ensure a connected session for a profile has a shell channel open.
     * Jump host sessions are connected but have no shell until the user opens one.
     * Runs the full session manager (tmux/screen) detection flow.
     */
    fun ensureShellForProfile(profileId: String) {
        val session = sshSessionManager.getSessionsForProfile(profileId)
            .firstOrNull { it.status == SshSessionManager.SessionState.Status.CONNECTED }
            ?: return
        if (sshSessionManager.isLiveTerminal(session.sessionId)) {
            // Shell open AND a terminal is attached — navigate directly. (A
            // dead/absent channel falls through to (re)open below, rather than
            // navigating to a tab that will never appear.)
            _navigateToTerminal.value = profileId
            return
        }

        viewModelScope.launch {
            _connectingProfileId.value = profileId
            try {
                // A RemoteCommand is the program for the channel itself; do
                // not replace it with a configured multiplexer command here.
                val profile = repository.getById(profileId)
                val sshSessionMgr = if (profile?.remoteCommand.isNullOrBlank()) {
                    resolveSessionManager(profile)
                } else {
                    SessionManager.NONE
                }
                val cmdOverride = profile?.sessionCommandOverride?.takeIf { it.isNotBlank() }
                    ?: preferencesRepository.sessionCommandOverride.first()
                val config = session.connectionConfig
                if (config != null) {
                    sshSessionManager.storeConnectionConfig(session.sessionId, config, sshSessionMgr, cmdOverride, profile?.postLoginCommand, profile?.postLoginBeforeSessionManager ?: false)
                }

                // Check for existing tmux/screen sessions
                val listCmd = sshSessionMgr.listCommandOn(session.client)
                if (listCmd != null) {
                    val existingSessions = withContext(Dispatchers.IO) {
                        try {
                            val result = session.client.execCommand(listCmd)
                            if (result.exitStatus == 0) {
                                SessionManager.parseSessionList(sshSessionMgr, result.stdout)
                            } else emptyList()
                        } catch (_: Exception) {
                            emptyList()
                        }
                    }
                    if (existingSessions.isNotEmpty()) {
                        _sessionSelection.value = SessionSelection(
                            sessionId = session.sessionId,
                            profileId = profileId,
                            managerLabel = sshSessionMgr.label,
                            sessionNames = existingSessions,
                            manager = sshSessionMgr,
                        )
                        _connectingProfileId.value = null
                        return@launch
                    }
                }

                finishConnect(session.sessionId, profileId)
            } catch (e: Exception) {
                _error.value = e.message ?: "Failed to open shell"
            } finally {
                _connectingProfileId.value = null
            }
        }
    }

    // --- Port Forward Management ---

    fun portForwardRules(profileId: String): StateFlow<List<PortForwardRule>> =
        portForwardRepository.observeForProfile(profileId)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun savePortForwardRule(rule: PortForwardRule) {
        viewModelScope.launch {
            val session = sshSessionManager.getSessionsForProfile(rule.profileId)
                .firstOrNull { it.status == SshSessionManager.SessionState.Status.CONNECTED }

            // If editing an existing rule on a live session, remove the old forward first
            if (session != null) {
                val oldForward = session.activeForwards.firstOrNull { it.ruleId == rule.id }
                if (oldForward != null) {
                    withContext(Dispatchers.IO) {
                        sshSessionManager.removePortForward(session.sessionId, oldForward)
                    }
                }
            }

            portForwardRepository.save(rule)

            // Activate the new/updated forward on the live SSH or TLS session
            if (session != null && rule.enabled) {
                withContext(Dispatchers.IO) {
                    sshSessionManager.applyPortForwards(session.sessionId, listOf(rule.toForwardInfo()))
                }
            }
            val tlsSession = stunnelProfileSessionManager.getSessionForProfile(rule.profileId)
            if (tlsSession?.status == sh.haven.core.tunnel.StunnelProfileSessionManager.SessionState.Status.CONNECTED) {
                runCatching { stunnelProfileSessionManager.upsertRule(rule.profileId, rule) }
                    .onFailure { e -> _error.value = e.message ?: "Failed to bind TLS port forward" }
            }
        }
    }

    fun deletePortForwardRule(ruleId: String, profileId: String) {
        viewModelScope.launch {
            // Deactivate on live SSH or TLS session if connected
            val session = sshSessionManager.getSessionsForProfile(profileId)
                .firstOrNull { it.status == SshSessionManager.SessionState.Status.CONNECTED }
            if (session != null) {
                val forward = session.activeForwards.firstOrNull { it.ruleId == ruleId }
                if (forward != null) {
                    withContext(Dispatchers.IO) {
                        sshSessionManager.removePortForward(session.sessionId, forward)
                    }
                }
            }
            val tlsSession = stunnelProfileSessionManager.getSessionForProfile(profileId)
            if (tlsSession?.status == sh.haven.core.tunnel.StunnelProfileSessionManager.SessionState.Status.CONNECTED) {
                runCatching { stunnelProfileSessionManager.removeRule(profileId, ruleId) }
            }
            portForwardRepository.delete(ruleId)
        }
    }

    /**
     * Identifies the MCP reverse-tunnel rule: a `-R` forward mapping
     * [MCP_REVERSE_TUNNEL_PORT] on the server back to the same port on
     * the phone's loopback.
     */
    private fun PortForwardRule.isMcpReverseTunnel(): Boolean =
        type == PortForwardRule.Type.REMOTE &&
            bindPort == MCP_REVERSE_TUNNEL_PORT &&
            targetPort == MCP_REVERSE_TUNNEL_PORT &&
            targetHost == "127.0.0.1"

    /** True if [profileId] carries the MCP reverse-tunnel port-forward rule. */
    suspend fun hasMcpReverseTunnel(profileId: String): Boolean =
        portForwardRepository.observeForProfile(profileId).first()
            .any { it.isMcpReverseTunnel() }

    /**
     * Bring [profileId]'s MCP reverse-tunnel rule in line with [enabled]:
     * create the `-R 8730:127.0.0.1:8730` rule when enabling and it's
     * missing, delete it when disabling. Reuses [savePortForwardRule] /
     * [deletePortForwardRule] so a connected session is updated live.
     */
    fun reconcileMcpReverseTunnel(profileId: String, enabled: Boolean) {
        viewModelScope.launch {
            val existing = portForwardRepository.observeForProfile(profileId).first()
                .firstOrNull { it.isMcpReverseTunnel() }
            when {
                enabled && existing == null -> savePortForwardRule(
                    PortForwardRule(
                        profileId = profileId,
                        type = PortForwardRule.Type.REMOTE,
                        bindAddress = "127.0.0.1",
                        bindPort = MCP_REVERSE_TUNNEL_PORT,
                        targetHost = "127.0.0.1",
                        targetPort = MCP_REVERSE_TUNNEL_PORT,
                        enabled = true,
                    ),
                )
                !enabled && existing != null ->
                    deletePortForwardRule(existing.id, profileId)
            }
        }
    }

    private fun PortForwardRule.toForwardInfo() = SshSessionManager.PortForwardInfo(
        ruleId = id,
        type = when (type) {
            PortForwardRule.Type.LOCAL -> SshSessionManager.PortForwardType.LOCAL
            PortForwardRule.Type.REMOTE -> SshSessionManager.PortForwardType.REMOTE
            PortForwardRule.Type.DYNAMIC -> SshSessionManager.PortForwardType.DYNAMIC
        },
        bindAddress = bindAddress,
        bindPort = bindPort,
        targetHost = targetHost,
        targetPort = targetPort,
    )

    fun disconnect(profileId: String) {
        // Drain transport logs before disconnecting (Mosh/ET capture logs in-session)
        val moshLog = moshSessionManager.getSessionsForProfile(profileId)
            .mapNotNull { it.moshSession?.drainTransportLog() }
            .joinToString("\n").ifEmpty { null }
        val etLog = etSessionManager.getSessionsForProfile(profileId)
            .mapNotNull { it.etSession?.drainTransportLog() }
            .joinToString("\n").ifEmpty { null }
        val transportLog = listOfNotNull(moshLog, etLog).joinToString("\n").ifEmpty { null }

        viewModelScope.launch { connectionLogRepository.logEvent(profileId, ConnectionLog.Status.DISCONNECTED, verboseLog = transportLog) }
        // Tear down any USB/IP auto-forward this profile holds before the SSH
        // client goes away (Slice 1). Best-effort; the remote device also detaches
        // when the forward's socket closes.
        sshSessionManager.getSessionsForProfile(profileId).forEach { session ->
            usbForwardHandles.remove(session.sessionId)?.let { handle ->
                viewModelScope.launch(Dispatchers.IO) {
                    usbipForwarder.teardown(session.sessionId, handle) { msg ->
                        userMessageBus.emit(
                            sh.haven.core.data.message.UserMessage(msg, sh.haven.core.data.message.UserMessage.Severity.INFO),
                        )
                    }
                }
            }
        }
        // AI route teardown: release this profile's own route carrier (it's
        // the OPENAI endpoint) and cascade the routes it carries (it's the
        // carrier — routed endpoints fail closed rather than sitting green
        // over a dead forward). Before the registry so the carrier's
        // transports can't vanish first and leave the forward orphaned.
        teardownAiRoutesFor(profileId)
        sessionManagerRegistry.disconnectProfile(profileId)
        // Tear down this profile's tunnel-dependent resources: close its VNC/
        // RDP Desktop tab (via the lease's parent-gone callback) AND release
        // its SSH dependent. Closing the tab here is required because when the
        // carrying SSH is a shared / user-opened session (e.g. a terminal the
        // VNC reused) it legitimately survives, so the SSH-teardown cascade
        // alone would leave the tab open over a now-detached tunnel (#121).
        sshSessionManager.teardownTunnelDependent(profileId)
        // If tearing down a tunnel dependent closed a carrier jump session that
        // held a USB forward (#613), clean up its forwarder handle too.
        val liveSessionIds = sshSessionManager.sessions.value.keys
        usbForwardHandles.keys.toList()
            .filterNot { it in liveSessionIds }
            .forEach { closedSessionId ->
                usbForwardHandles.remove(closedSessionId)?.let { handle ->
                    viewModelScope.launch(Dispatchers.IO) {
                        usbipForwarder.teardown(closedSessionId, handle) { msg ->
                            userMessageBus.emit(
                                sh.haven.core.data.message.UserMessage(msg, sh.haven.core.data.message.UserMessage.Severity.INFO),
                            )
                        }
                    }
                }
            }
        // Direct (non-tunnelled) VNC/RDP/SPICE tabs have no SSH tunnel lease
        // to cascade through — close them via the tab's registered close
        // handle, matching McpTools.disconnectProfile (#437).
        desktopSessionRegistry.closeHandle(profileId)?.invoke()
        // Drop the WireGuard / Tailscale refcount this profile may have
        // acquired via TunnelResolver. No-op if the profile didn't go
        // through a tunnel; otherwise the underlying tunnel closes only
        // when its last dependent disconnects (#149).
        viewModelScope.launch { tunnelResolver.release(profileId) }
        ephemeralProfiles.remove(profileId)
        ephemeralPortForwards.remove(profileId)
        localSessionManager.desktopManager.stopAll()
        updateServiceNotification()
    }

    private fun updateServiceNotification() {
        if (sessionManagerRegistry.hasActiveSessions()) {
            startForegroundServiceIfNeeded()
        } else {
            val intent = Intent(appContext, SshConnectionService::class.java)
            appContext.stopService(intent)
        }
    }

    fun dismissError() {
        _error.value = null
    }

    fun showError(message: String) {
        _error.value = message
    }

    fun dismissWarning() {
        _warning.value = null
    }

    private val _deploySuccess = MutableStateFlow(false)
    val deploySuccess: StateFlow<Boolean> = _deploySuccess.asStateFlow()

    fun dismissDeploySuccess() {
        _deploySuccess.value = false
    }

    /**
     * Auto-deploy the first SSH key to a localhost/VM profile after a successful
     * password-based connect. Only fires if keys exist and haven't been deployed yet.
     */
    internal fun maybeAutoDeployKey(profile: ConnectionProfile, password: String) {
        val isLocalVm = profile.host in listOf("localhost", "127.0.0.1") ||
            profile.host == localVmStatus.value.directIp
        if (!isLocalVm) return

        viewModelScope.launch {
            val keys = sshKeyRepository.observeAll().first()
            if (keys.isEmpty()) return@launch

            // Check if key is already deployed by trying key auth
            // (security-chip keys can be in the pool resolveAuthMethod builds,
            // so the signer must be wired before connect).
            val engineProfile = resolveEffectiveEngineProfile(profile)
            val testClient = clientFactory(engineProfile).apply {
                fidoAuthenticator = this@ConnectionsViewModel.fidoAuthenticator
                hardwareKeySigner = keystoreSshKeySigner
                openKeychainClients = OpenKeychainClientFactory.from(appContext)
            }
            try {
                val keyAuth = resolveAuthMethod(profile, "")
                if (keyAuth is ConnectionConfig.AuthMethod.Password) return@launch // no keys to deploy
                val config = ConnectionConfig(
                    host = profile.host,
                    port = profile.port,
                    username = profile.username,
                    authMethod = keyAuth,
                    sshOptions = effectiveSshOptions(engineProfile.sshOptions),
                    addressFamily = profile.addressFamilyForSsh,
                    bindAddress = profile.bindAddress,
                )
                withContext(Dispatchers.IO) {
                    val proxy = tunnelResolver.havenProxy(profile)
                    connectWithTrustedHostKey(testClient, config, profile.host, proxy = proxy)
                }
                // Key auth succeeded — already deployed
                testClient.disconnect()
                return@launch
            } catch (_: Exception) {
                testClient.disconnect()
            }

            // Key auth failed — deploy the first key
            val key = keys.first()
            val deployClient = clientFactory(profile).apply {
                fidoAuthenticator = this@ConnectionsViewModel.fidoAuthenticator
                hardwareKeySigner = keystoreSshKeySigner
                openKeychainClients = OpenKeychainClientFactory.from(appContext)
            }
            try {
                val config = ConnectionConfig(
                    host = profile.host,
                    port = profile.port,
                    username = profile.username,
                    authMethod = ConnectionConfig.AuthMethod.Password(password),
                    sshOptions = effectiveSshOptions(profile.sshOptions),
                    addressFamily = profile.addressFamilyForSsh,
                    bindAddress = profile.bindAddress,
                )
                withContext(Dispatchers.IO) {
                    val proxy = tunnelResolver.havenProxy(profile)
                    connectWithTrustedHostKey(deployClient, config, profile.host, proxy = proxy)
                }

                val pubKey = key.publicKeyOpenSsh.trim()
                val command = "mkdir -p ~/.ssh && chmod 700 ~/.ssh && " +
                    "grep -qF '${pubKey.substringAfterLast(' ')}' ~/.ssh/authorized_keys 2>/dev/null || " +
                    "echo '${pubKey}' >> ~/.ssh/authorized_keys && " +
                    "chmod 600 ~/.ssh/authorized_keys"

                val result = withContext(Dispatchers.IO) {
                    deployClient.execCommand(command)
                }
                if (result.exitStatus == 0) {
                    _deploySuccess.value = true
                    Log.d(TAG, "Auto-deployed SSH key to ${LogRedact.host(profile.host, profile.port)}")
                }
            } catch (e: Exception) {
                Log.d(TAG, "Auto-deploy key failed (non-fatal): ${e.message}")
            } finally {
                deployClient.disconnect()
            }
        }
    }

    fun deployKey(profile: ConnectionProfile, keyId: String, password: String) {
        viewModelScope.launch {
            _error.value = null
            val key = sshKeyRepository.getById(keyId)
            if (key == null) {
                _error.value = "SSH key not found"
                return@launch
            }

            // resolveAuthMethods can fold a security-chip key (or a pinned
            // FIDO key) into the chain — the factory wires both ceremonies.
            val engineProfile = resolveEffectiveEngineProfile(profile)
            val client = clientFactory(engineProfile).apply {
                fidoAuthenticator = this@ConnectionsViewModel.fidoAuthenticator
                hardwareKeySigner = keystoreSshKeySigner
                openKeychainClients = OpenKeychainClientFactory.from(appContext)
            }
            // The deploy connection has to honour the profile's "Route through"
            // jump host, WireGuard tunnel, or legacy SOCKS/HTTP proxy — same
            // precedence the regular connect path uses (#143). If we
            // auto-create a jump session here we tear it down on failure to
            // avoid leaving an orphan jump connection behind.
            var autoCreatedJumpSessionId: String? = null
            try {
                // Authenticate the deploy connection with the profile's own
                // configured auth (existing SSH key, key+password chain, …) —
                // not a forced password. This is the ssh-copy-id case: use a
                // credential the server already trusts to append the new key,
                // so deploying to a key-only / YubiKey-only server works. The
                // password is only consumed if the profile's chain includes a
                // password element (or for a key passphrase / jump host).
                val config = ConnectionConfig(
                    host = profile.host,
                    port = profile.port,
                    username = profile.username,
                    authMethod = resolveAuthMethods(profile, password),
                    sshOptions = effectiveSshOptions(engineProfile.sshOptions),
                    addressFamily = profile.addressFamilyForSsh,
                    bindAddress = profile.bindAddress,
                )
                val proxy = withContext(Dispatchers.IO) {
                    resolveDeployProxy(profile, password) { autoCreated ->
                        autoCreatedJumpSessionId = autoCreated
                    }
                }
                try {
                    connectWithTofu(
                        client = client,
                        config = config,
                        proxy = proxy,
                        preConnect = buildKnockHook(profile, verboseLogger = null),
                    )
                } catch (e: HostKeyAuthFailure) {
                    runTofuVerification(e.hostKey, clientToDisconnectOnReject = null)
                    throw e.cause ?: e
                }

                val pubKey = key.publicKeyOpenSsh.trim()
                val command = "mkdir -p ~/.ssh && chmod 700 ~/.ssh && " +
                    "echo '${pubKey}' >> ~/.ssh/authorized_keys && " +
                    "chmod 600 ~/.ssh/authorized_keys"

                val result = client.execCommand(command)
                if (result.exitStatus != 0) {
                    _error.value = "Deploy failed: ${result.stderr.ifBlank { "exit ${result.exitStatus}" }}"
                } else {
                    _deploySuccess.value = true
                }
            } catch (e: Exception) {
                _error.value = "Deploy failed: ${e.message ?: "unknown error"}"
                autoCreatedJumpSessionId?.let { sshSessionManager.removeSession(it) }
            } finally {
                client.disconnect()
            }
        }
    }

    /**
     * Build the proxy chain a deploy / probe connect should use to honour
     * the profile's "Route through" setting. Same precedence as the live
     * connect path: jump host > WireGuard tunnel > legacy SOCKS/HTTP proxy.
     * Reuses an existing connected jump session when one is open, otherwise
     * stands up a new one and reports its session id via [onAutoCreatedJump]
     * so the caller can tear it down if the dependent operation fails.
     */
    private suspend fun resolveDeployProxy(
        profile: ConnectionProfile,
        password: String,
        onAutoCreatedJump: (String) -> Unit,
    ): HavenProxy? {
        val jumpProfileId = profile.jumpProfileId
        if (jumpProfileId != null) {
            val (jumpSessionId, reused) = connectJumpHost(jumpProfileId, password)
            if (!reused) onAutoCreatedJump(jumpSessionId)
            return sshSessionManager.createProxyJump(jumpSessionId)
                ?: throw Exception("Jump host session not usable for tunneling")
        }
        return tunnelResolver.havenProxy(profile)
    }

    private fun startForegroundServiceIfNeeded() {
        val intent = Intent(appContext, SshConnectionService::class.java)
        appContext.startForegroundService(intent)
    }

    private data class QuickConnectParsed(
        val profile: ConnectionProfile,
        val forwards: List<PortForwardRule> = emptyList(),
    )

    private fun resolveQuickConnect(input: String): QuickConnectParsed? {
        val trimmed = input.trim()
        if (trimmed.equals("shizuku", ignoreCase = true) || trimmed.equals("shizuku://", ignoreCase = true)) {
            return QuickConnectParsed(
                profile = ConnectionProfile(
                    label = "Shizuku Shell",
                    host = "localhost",
                    port = 0,
                    username = "",
                    connectionType = "LOCAL",
                    localShellMode = ConnectionProfile.LocalShellMode.SHIZUKU.name,
                ).also { it.ephemeral = true },
            )
        }
        val cmd = ConnectionConfig.parseQuickConnectCommand(input) ?: return null
        val label = if (cmd.username.isNotBlank()) "${cmd.username}@${cmd.host}" else cmd.host
        val profile = ConnectionProfile(
            label = label,
            host = cmd.host,
            port = cmd.port,
            username = cmd.username,
            tunnelOnly = cmd.tunnelOnly,
        ).also { it.ephemeral = true }
        val forwards = cmd.forwards.map { fwd ->
            PortForwardRule(
                profileId = profile.id,
                type = when (fwd.type) {
                    ConnectionConfig.QuickConnectForwardType.LOCAL -> PortForwardRule.Type.LOCAL
                    ConnectionConfig.QuickConnectForwardType.REMOTE -> PortForwardRule.Type.REMOTE
                    ConnectionConfig.QuickConnectForwardType.DYNAMIC -> PortForwardRule.Type.DYNAMIC
                },
                bindAddress = fwd.bindAddress,
                bindPort = fwd.bindPort,
                targetHost = fwd.targetHost,
                targetPort = fwd.targetPort,
            )
        }
        return QuickConnectParsed(profile = profile, forwards = forwards)
    }

    fun parseQuickConnect(input: String): ConnectionProfile? =
        resolveQuickConnect(input)?.profile

    /**
     * Parse [input] and stage its ephemeral profile + `-D`/`-L`/`-R` port-forward
     * rules for the upcoming one-off connect (#919).
     */
    fun prepareQuickConnect(input: String): ConnectionProfile? {
        val parsed = resolveQuickConnect(input) ?: return null
        ephemeralProfiles[parsed.profile.id] = parsed.profile
        if (parsed.forwards.isNotEmpty()) {
            ephemeralPortForwards[parsed.profile.id] = parsed.forwards
        }
        return parsed.profile
    }

    private fun UserPreferencesRepository.SessionManager.toSshSessionManager(): SessionManager =
        when (this) {
            UserPreferencesRepository.SessionManager.NONE -> SessionManager.NONE
            UserPreferencesRepository.SessionManager.TMUX -> SessionManager.TMUX
            UserPreferencesRepository.SessionManager.ZELLIJ -> SessionManager.ZELLIJ
            UserPreferencesRepository.SessionManager.SCREEN -> SessionManager.SCREEN
            UserPreferencesRepository.SessionManager.BYOBU -> SessionManager.BYOBU
            UserPreferencesRepository.SessionManager.HERDR -> SessionManager.HERDR
            UserPreferencesRepository.SessionManager.PSMUX -> SessionManager.PSMUX
            UserPreferencesRepository.SessionManager.RMUX -> SessionManager.RMUX
        }

    private suspend fun resolveSessionManager(profile: ConnectionProfile?): SessionManager {
        val override = profile?.sessionManager
        return if (override != null) {
            try {
                SessionManager.valueOf(override)
            } catch (_: IllegalArgumentException) {
                preferencesRepository.sessionManager.first().toSshSessionManager()
            }
        } else {
            preferencesRepository.sessionManager.first().toSshSessionManager()
        }
    }

    // --- Silent (non-interactive) connect methods for group launch ---

    /**
     * Connect a profile without interactive dialogs. Throws on failure.
     * Does not set _connectingProfileId or emit _navigateToTerminal.
     */
    private suspend fun connectSilent(profile: ConnectionProfile) {
        when {
            profile.isLocal -> connectLocalSilent(profile)
            profile.isGuest -> connectGuestSilent(profile)
            profile.isRclone -> connectRcloneSilent(profile)
            profile.isReticulum -> connectReticulumSilent(profile)
            profile.isEternalTerminal -> connectEtSilent(profile)
            profile.isMosh -> connectMoshSilent(profile)
            profile.isSsh -> connectSshSilent(profile)
            else -> throw UnsupportedOperationException(
                "Silent group launch is not supported for connection type ${profile.connectionType}",
            )
        }
    }

    private suspend fun connectLocalSilent(profile: ConnectionProfile) {
        val existing = localSessionManager.getSessionsForProfile(profile.id)
        if (existing.any { it.status == LocalSessionManager.SessionState.Status.CONNECTED }) {
            return
        }

        val shellMode = profile.resolvedLocalShellMode
        val prootManager = localSessionManager.prootManager
        if (shellMode == ConnectionProfile.LocalShellMode.PROOT) {
            profile.prootDistroId?.takeIf { it.isNotBlank() }?.let { distroId ->
                if (prootManager.activeDistroId != distroId) {
                    prootManager.setActiveDistroId(distroId)
                }
            }
            if (prootManager.prootBinary != null && !prootManager.isRootfsInstalled) {
                prootManager.installRootfs()
            }
        } else if (shellMode == ConnectionProfile.LocalShellMode.SHIZUKU) {
            try {
                localSessionManager.ensureShizukuReady()
            } catch (e: Exception) {
                connectionLogRepository.logEvent(profile.id, ConnectionLog.Status.FAILED, details = e.message)
                throw e
            }
        }

        val sessionId = localSessionManager.registerSession(
            profileId = profile.id,
            label = profile.label,
            useAndroidShell = shellMode == ConnectionProfile.LocalShellMode.ANDROID_SHELL,
            prootDistroId = profile.prootDistroId,
            localShellMode = shellMode,
            localShellRoot = profile.localShellRoot,
            localWorkingDir = profile.localWorkingDir,
            localColorPrompt = profile.localColorPrompt,
            localCustomPs1 = profile.localCustomPs1,
            localShellCommand = profile.localShellCommand,
        )
        try {
            localSessionManager.connectSession(sessionId)
            repository.markConnected(profile.id)
            connectionLogRepository.logEvent(profile.id, ConnectionLog.Status.CONNECTED)
            startForegroundServiceIfNeeded()
        } catch (e: Exception) {
            Log.e(TAG, "connectLocalSilent failed: ${e.message}", e)
            connectionLogRepository.logEvent(profile.id, ConnectionLog.Status.FAILED, details = e.message)
            localSessionManager.updateStatus(sessionId, LocalSessionManager.SessionState.Status.ERROR)
            localSessionManager.removeSession(sessionId)
            throw e
        }
    }

    private suspend fun connectGuestSilent(profile: ConnectionProfile) {
        val existing = umlGuestManager.getSessionsForProfile(profile.id)
        if (existing.any { it.status == sh.haven.core.local.uml.UmlGuestManager.SessionState.Status.CONNECTED }) {
            return
        }
        if (!umlGuestManager.isAvailable()) {
            throw IllegalStateException("This build does not include the Linux guest payload")
        }
        umlGuestManager.ensureRootfs()
        val sessionId = umlGuestManager.registerSession(profile.id, profile.label)
        try {
            umlGuestManager.connectSession(sessionId)
            repository.markConnected(profile.id)
            connectionLogRepository.logEvent(profile.id, ConnectionLog.Status.CONNECTED)
            startForegroundServiceIfNeeded()
        } catch (e: Exception) {
            connectionLogRepository.logEvent(profile.id, ConnectionLog.Status.FAILED, details = e.message)
            umlGuestManager.updateStatus(sessionId, sh.haven.core.local.uml.UmlGuestManager.SessionState.Status.ERROR)
            umlGuestManager.removeSession(sessionId)
            throw e
        }
    }

    private suspend fun connectRcloneSilent(profile: ConnectionProfile) {
        val remoteName = profile.rcloneRemoteName
            ?: throw IllegalStateException("No rclone remote configured for ${profile.label}")
        val provider = profile.rcloneProvider ?: ""
        val socksAddr = tunnelResolver.socksEndpoint(profile)
        rcloneClient.setProxy(socksAddr?.let { "socks5://${it.hostString}:${it.port}" })
        val sessionId = rcloneSessionManager.registerSession(profile.id, profile.label)
        withContext(Dispatchers.IO) {
            rcloneSessionManager.connectSession(sessionId, remoteName, provider)
        }
        repository.markConnected(profile.id)
    }

    private suspend fun connectReticulumSilent(profile: ConnectionProfile) {
        val destinationHash = profile.destinationHash
            ?: throw Exception("No destination hash for ${profile.label}")

        val sessionId = reticulumSessionManager.registerSession(
            profileId = profile.id,
            label = profile.label,
            destinationHash = destinationHash,
        )

        try {
            val configDir = File(appContext.filesDir, "reticulum").apply { mkdirs() }.absolutePath
            val dialer = tunnelResolver.socketDialer(profile)
            withContext(Dispatchers.IO) {
                reticulumSessionManager.connectSession(
                    sessionId = sessionId,
                    configDir = configDir,
                    host = profile.reticulumHost,
                    port = profile.reticulumPort,
                    ifacNetname = profile.reticulumNetworkName,
                    ifacNetkey = profile.reticulumPassphrase,
                    socketDialer = dialer,
                )
            }
            repository.markConnected(profile.id)
            connectionLogRepository.logEvent(profile.id, ConnectionLog.Status.CONNECTED)
            startForegroundServiceIfNeeded()
        } catch (e: Exception) {
            reticulumSessionManager.updateStatus(sessionId, ReticulumSessionManager.SessionState.Status.ERROR)
            reticulumSessionManager.removeSession(sessionId)
            throw e
        }
    }

    private suspend fun connectSshSilent(profile: ConnectionProfile) {
        val password = jumpConnectPassword(
            typedPassword = "",
            jumpUsesKeyAuth = profileUsesKeyAuth(profile),
            savedSshPassword = profile.sshPassword,
        )
        val engineProfile = resolveEffectiveEngineProfile(profile)
        val verboseEnabled = preferencesRepository.verboseLoggingEnabled.first()
        val verboseLogger = if (verboseEnabled) SshVerboseLogger() else null
        val client = SshConnectionFactory.create(sshEngineFromOptionsText(engineProfile.sshOptions)).apply {
            fidoAuthenticator = this@ConnectionsViewModel.fidoAuthenticator
            hardwareKeySigner = this@ConnectionsViewModel.keystoreSshKeySigner
            openKeychainClients = OpenKeychainClientFactory.from(appContext)
            this.verboseLogger = verboseLogger
        }
        val sessionId = sshSessionManager.registerSession(profile.id, profile.label, client)
        var autoCreatedJumpSessionId: String? = null

        try {
            val jumpProfileId = profile.jumpProfileId
            val jumpSessionId = if (jumpProfileId != null) {
                val (jid, reused) = connectJumpHost(jumpProfileId, password)
                if (!reused) autoCreatedJumpSessionId = jid
                jid
            } else null

            if (jumpSessionId != null) {
                sshSessionManager.setJumpSessionId(sessionId, jumpSessionId)
            }

            withContext(Dispatchers.IO) {
                val authMethod = resolveAuthMethods(profile, password)
                val config = ConnectionConfig(
                    host = profile.host,
                    port = profile.port,
                    username = profile.username,
                    authMethod = authMethod,
                    sshOptions = effectiveSshOptions(engineProfile.sshOptions),
                    forwardAgent = profile.forwardAgent,
                    displayName = profile.label,
                    remoteCommand = profile.remoteCommand,
                    requestPty = profile.requestPty,
                    addressFamily = profile.addressFamilyForSsh,
                    bindAddress = profile.bindAddress,
                    reconnectPolicy = profile.reconnectPolicy,
                    agentIdentities = agentIdentitiesFor(profile),
                )
                val proxy = if (jumpSessionId != null) {
                    sshSessionManager.createProxyJump(jumpSessionId)
                        ?: throw Exception("Jump host session not usable for tunneling")
                } else {
                    tunnelResolver.havenProxy(profile)
                }
                // Silent TOFU is fail-closed: a background / workspace connect
                // never silently trusts an unknown OR changed host key, and
                // verifies during KEX before sending credentials (#5).
                connectWithTrustedHostKey(
                    client = client,
                    config = config,
                    hostLabel = profile.host,
                    proxy = proxy,
                    preConnect = buildKnockHook(profile, verboseLogger),
                )

                val sshSessionMgr = if (profile.remoteCommand.isNullOrBlank()) {
                    resolveSessionManager(profile)
                } else {
                    SessionManager.NONE
                }
                val cmdOverride = profile.sessionCommandOverride?.takeIf { it.isNotBlank() }
                    ?: preferencesRepository.sessionCommandOverride.first()
                sshSessionManager.storeConnectionConfig(sessionId, config, sshSessionMgr, cmdOverride, profile.postLoginCommand, profile.postLoginBeforeSessionManager)
                if (jumpSessionId == null) {
                    sshSessionManager.setReconnectProxyProvider(sessionId) {
                        val current = repository.getById(profile.id) ?: profile
                        tunnelResolver.havenProxy(current)
                    }
                }
            }

            verboseLogger?.drain()?.let { pendingVerboseLogs[sessionId] = it }

            // Restore last session name if persisted, so the session manager
            // command (tmux -A, zellij --create, screen -dRR) reattaches to it.
            profile.lastSessionName?.let {
                sshSessionManager.setChosenSessionName(sessionId, it)
            }
            finishConnect(sessionId, profile.id, verboseLog = verboseLogger?.drain(), silent = true)
        } catch (e: Exception) {
            Log.e(TAG, "connectSshSilent failed for ${LogRedact.of(profile.label)}: ${e.message}", e)
            connectionLogRepository.logEvent(profile.id, ConnectionLog.Status.FAILED, details = e.message, verboseLog = verboseLogger?.drain())
            sshSessionManager.updateStatus(sessionId, SshSessionManager.SessionState.Status.ERROR)
            sshSessionManager.removeSession(sessionId)
            autoCreatedJumpSessionId?.let { sshSessionManager.removeSession(it) }
            throw e
        }
    }

    private suspend fun connectMoshSilent(profile: ConnectionProfile) {
        val password = jumpConnectPassword(
            typedPassword = "",
            jumpUsesKeyAuth = profileUsesKeyAuth(profile),
            savedSshPassword = profile.sshPassword,
        )
        val sessionId = moshSessionManager.registerSession(profileId = profile.id, label = profile.label)
        val verboseEnabled = preferencesRepository.verboseLoggingEnabled.first()
        val verboseLogger = if (verboseEnabled) SshVerboseLogger() else null

        try {
            val client = withContext(Dispatchers.IO) {
                val authMethod = resolveAuthMethods(profile, password)
                val config = moshEtBootstrapConfig(
                    profile, authMethod, agentIdentitiesFor(profile),
                    sshOptions = effectiveSshOptions(profile.sshOptions),
                )
                bootstrapMoshEtSsh(profile, password, config, verboseLogger, interactive = false)
            }

            val smgr = if (profile.remoteCommand.isNullOrBlank()) resolveSessionManager(profile) else SessionManager.NONE
            finishMoshConnect(
                sessionId,
                profile.id,
                profile.host,
                client,
                smgr,
                profile.lastSessionName,
                silent = true,
                verboseLogger = verboseLogger,
                startupCommand = profile.remoteCommand?.takeIf { it.isNotBlank() },
            )
        } catch (e: Exception) {
            Log.e(TAG, "connectMoshSilent failed for ${LogRedact.of(profile.label)}: ${e.message}", e)
            connectionLogRepository.logEvent(profile.id, ConnectionLog.Status.FAILED, details = e.message, verboseLog = verboseLogger?.drain())
            moshSessionManager.updateStatus(sessionId, MoshSessionManager.SessionState.Status.ERROR)
            moshSessionManager.removeSession(sessionId)
            throw e
        }
    }

    private suspend fun connectEtSilent(profile: ConnectionProfile) {
        val password = jumpConnectPassword(
            typedPassword = "",
            jumpUsesKeyAuth = profileUsesKeyAuth(profile),
            savedSshPassword = profile.sshPassword,
        )
        val sessionId = etSessionManager.registerSession(profileId = profile.id, label = profile.label)
        val verboseEnabled = preferencesRepository.verboseLoggingEnabled.first()
        val verboseLogger = if (verboseEnabled) SshVerboseLogger() else null

        try {
            val client = withContext(Dispatchers.IO) {
                val authMethod = resolveAuthMethods(profile, password)
                val config = moshEtBootstrapConfig(
                    profile, authMethod, agentIdentitiesFor(profile),
                    sshOptions = effectiveSshOptions(profile.sshOptions),
                )
                bootstrapMoshEtSsh(profile, password, config, verboseLogger, interactive = false)
            }

            val smgr = resolveSessionManager(profile)
            val effectiveStartupCommand = profile.remoteCommand?.takeIf { it.isNotBlank() }
            if (effectiveStartupCommand != null) {
                if (profile.requestPty) {
                    finishEtConnect(
                        sessionId = sessionId,
                        profile = profile,
                        client = client,
                        manager = smgr,
                        chosenSessionName = profile.lastSessionName,
                        silent = true,
                        verboseLogger = verboseLogger,
                        startupCommand = effectiveStartupCommand,
                    )
                } else {
                    userMessageBus.emit(
                        sh.haven.core.data.message.UserMessage(
                            "remoteCommand ignored on Eternal Terminal",
                            sh.haven.core.data.message.UserMessage.Severity.WARNING
                        )
                    )
                    finishEtConnect(
                        sessionId = sessionId,
                        profile = profile,
                        client = client,
                        manager = smgr,
                        chosenSessionName = profile.lastSessionName,
                        silent = true,
                        verboseLogger = verboseLogger,
                        startupCommand = null,
                    )
                }
            } else {
                finishEtConnect(sessionId, profile, client, smgr, profile.lastSessionName, silent = true, verboseLogger = verboseLogger)
            }
        } catch (e: Exception) {
            Log.e(TAG, "connectEtSilent failed for ${LogRedact.of(profile.label)}: ${e.message}", e)
            connectionLogRepository.logEvent(profile.id, ConnectionLog.Status.FAILED, details = e.message, verboseLog = verboseLogger?.drain())
            etSessionManager.updateStatus(sessionId, EtSessionManager.SessionState.Status.ERROR)
            etSessionManager.removeSession(sessionId)
            if (!etSessionManager.isProfileConnected(profile.id)) {
                if (profile.jumpProfileId != null) {
                    runCatching { sshSessionManager.teardownTunnelDependent(profile.id) }
                }
                runCatching { tunnelResolver.release(profile.id) }
            }
            throw e
        }
    }
}

/**
 * Is this mosh-server exec failure a genuinely-missing binary (→ show the
 * install guide) rather than an installed-but-failed start (→ surface the
 * real stderr)? (#297)
 *
 * The not-found phrases are matched only on stderr LINES that also mention
 * mosh-server. A bare `contains("No such file")` misclassified the most
 * common startup failure — the locale error `"locale: Cannot set LC_CTYPE to
 * default locale: No such file or directory"` — as "not installed", which
 * re-masked exactly the stderr the v5.60.7 fix was meant to surface (the
 * reporter kept seeing the setup guide on v5.61.0 and v5.68.7).
 *
 * Covered shell wordings, all naming the binary on the same line:
 *   bash: `bash: mosh-server: command not found`
 *   zsh:  `zsh: command not found: mosh-server`
 *   dash: `sh: 1: mosh-server: not found`
 *   exec: `sh: /usr/bin/mosh-server: No such file or directory`
 * plus exit 127, the shell's canonical command-not-found status.
 */
internal fun moshServerLooksMissing(exitStatus: Int, stderr: String): Boolean {
    if (exitStatus == 127) return true
    return stderr.lineSequence().any { line ->
        line.contains("mosh-server", ignoreCase = true) &&
            (
                line.contains("command not found", ignoreCase = true) ||
                    line.contains("No such file", ignoreCase = true) ||
                    line.contains("not found", ignoreCase = true)
                )
    }
}

/**
 * When a mosh-server start fails on a missing UTF-8 locale, append a line
 * pointing at Haven's own workaround: force a locale in the connection's
 * custom mosh-server command, fixing it on-device without touching the server
 * (#297 — the reporter noted the surfaced stderr suggests server-side
 * `locale-gen` but not this in-app option).
 *
 * Returns "" (no hint) unless the failure looks locale-related AND they're on
 * the DEFAULT command — telling someone whose own custom command just failed
 * to "set a custom command" would be wrong, and their command may already
 * carry a locale override that failed for a different reason.
 */
internal fun moshLocaleWorkaroundHint(hasCustomCommand: Boolean, stderr: String): String {
    if (hasCustomCommand || !stderr.contains("locale", ignoreCase = true)) return ""
    return "\n\nOr set this connection's mosh-server command to force a UTF-8 " +
        "locale: LC_ALL=C.UTF-8 mosh-server new -s -c 256"
}


/**
 * Whether a stored key's `privateKeyBytes` are private-key material Haven can
 * load, rather than a reference to a key held somewhere else.
 *
 * Two kinds fail that: FIDO2/SK keys (`sk-ssh-ed25519@openssh.com` and
 * friends), whose bytes are a credential handle, and provider-held keys
 * (#487), whose bytes name a key inside OpenKeychain. PEM-encoding either
 * throws "Invalid Key", neither can be forwarded as a software agent
 * identity, and signing with one puts a prompt in front of the user.
 *
 * Shared because the two callers had written the same rule out separately and
 * one of them had lost the provider half, so an OpenKeychain key was being
 * offered to JSch's agent repository on every connect and rejected with
 * `JSchException: invalid privatekey` (#487). Keeping it in one place is what
 * stops that happening again — a second copy is what caused it.
 */
internal fun holdsLoadablePrivateKey(keyType: String): Boolean =
    !keyType.startsWith("sk-") && keyType != OpenKeychainKeyData.KEY_TYPE

/**
 * Whether [host] is an IP literal — the only form a tunneled UDP socket's
 * per-packet send can accept (#539). Names cannot contain ':', so any ':'
 * means an IPv6 literal; otherwise dotted-quad.
 */
internal fun isIpLiteral(host: String): Boolean =
    host.contains(':') || host.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))

/**
 * The UDP destination for a tunneled mosh session (#539). The profile host
 * is used when it is already a literal; otherwise the address the SSH
 * bootstrap's tunnel dial actually connected to ([SshClient.tunnelPeerAddress])
 * — the tunnel-resolved form of a MagicDNS or DNS name. Null when neither
 * yields a literal: the caller must fail the connect rather than let the
 * transport retry a send that can never succeed.
 */
internal fun moshTunnelDestination(host: String, tunnelPeer: String?): String? = when {
    isIpLiteral(host) -> host
    tunnelPeer != null && isIpLiteral(tunnelPeer) -> tunnelPeer
    else -> null
}
