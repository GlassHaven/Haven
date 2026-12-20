package sh.haven.core.ssh

import android.util.Log
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Identity
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Proxy
import com.jcraft.jsch.Session
import sh.haven.core.fido.FidoAuthenticator
import sh.haven.core.fido.FidoIdentity
import sh.haven.core.fido.SkKeyData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import sh.haven.core.redact.LogRedact


private const val TAG = "SshClient"

data class ExecResult(
    val exitStatus: Int,
    val stdout: String,
    val stderr: String,
    /**
     * True when [SshClient.execCommand] aborted the channel at its
     * `timeoutMs` deadline. [exitStatus] is then meaningless (-1) and the
     * output may be truncated or empty (the forced channel close can tear
     * the pipe mid-read).
     */
    val timedOut: Boolean = false,
)

/**
 * Wrapper around JSch providing coroutine-based SSH connectivity.
 */
class SshClient : SshConnection {
    private val jsch = JSch()
    /** Set before connecting with a FidoKey auth method. */
    override var fidoAuthenticator: FidoAuthenticator? = null
    /** Set before connecting with a HardwareKey auth method (security chip). */
    override var hardwareKeySigner: HardwareSshKeySigner? = null
    /** Set before connecting with a ProviderKey auth method (#487). */
    override var openKeychainClients: OpenKeychainClientFactory? = null
    /** Set before connect() to capture verbose SSH protocol output. */
    override var verboseLogger: SshVerboseLogger? = null
    private var session: Session? = null
    /** In-flight JSch session during [connect]/[connectBlocking], so [disconnect] can abort a blocked handshake (#781). */
    @Volatile
    private var connectingSession: Session? = null

    /**
     * True when the most recent successful connect verified the host via a
     * trusted CA-signed host certificate instead of a per-host key (#133).
     * For logging/UI; the trust decision itself is conveyed by
     * [connect]/[connectBlocking] returning null.
     */
    @Volatile
    override var hostVerifiedByCa: Boolean = false
        private set

    /**
     * True when the last [connect]/[connectBlocking] dialed through a proxy
     * or jump chain rather than direct TCP. The sshlib SFTP engine (#58)
     * needs a direct path for its dedicated connection, so [SshSessionManager]
     * consults this before routing a profile's SFTP to sshlib.
     */
    @Volatile
    override var connectedViaProxy: Boolean = false
        private set

    /**
     * The tunnel-resolved peer IP of the proxy dial that carried the last
     * successful [connect], when the chain can report one (Tailscale /
     * WireGuard tunnels — see [TunnelPeerAware]). Null for direct
     * connections, plain proxies, and jump hosts. #539: this is the literal
     * IP a tunneled mosh session must use as its UDP destination — the
     * profile's host may be a MagicDNS name only the tunnel can resolve.
     */
    @Volatile
    override var tunnelPeerAddress: String? = null
        private set

    /**
     * True when the last successful [connect]/[connectBlocking] only got
     * through by appending the SHA-1 `ssh-rsa` host key algorithm after a
     * negotiation failure — see [LegacyHostKeyFallback]. Callers surface this
     * as a warning so the weakened algorithm is visible rather than silent.
     */
    @Volatile
    override var usedLegacyHostKeyFallback: Boolean = false
        private set

    @Volatile
    override var negotiatedCrypto: SshNegotiatedCrypto? = null
        private set

    /**
     * The `server_host_key` proposal the session was using when its last
     * connect attempt failed, so [legacyRetryProposal] can extend exactly the
     * list the user configured instead of guessing at JSch's defaults.
     * Captured in [connectOnce]'s catch, before the session is torn down.
     */
    @Volatile
    private var failedHostKeyProposal: String? = null

    /** Whether the active session should set agent forwarding on newly opened shell/exec channels. */
    private var agentForwardingEnabled = false

    /** Forwarded-agent sign prompts waiting for the user on this session (see [isAlive]). */
    private val agentConfirmsWaiting = java.util.concurrent.atomic.AtomicInteger(0)

    override val isConnected: Boolean
        get() = session?.isConnected == true

    /** The underlying JSch session, for creating ProxyJump tunnels. */
    internal val jschSession: Session?
        get() = session

    /**
     * Bounded request/response liveness check. Returns false on a null /
     * disconnected session, on exception, or on timeout — the last case being
     * the one that matters: a socket that died silently in the background (no
     * RST reached us yet) still reports [isConnected] == true, so we force a
     * real round-trip over the transport and treat a stalled reply as dead.
     *
     * Bounds the wait with JSch's own [com.jcraft.jsch.Channel.connect] timeout
     * (the channel-open handshake needs a reply from the server) rather than an
     * outer [withTimeoutOrNull]: the latter cannot interrupt the blocking exec
     * I/O, so on a hard-dead socket detection slipped to ~20 s (verified on
     * device) instead of the intended bound. We also do NOT read command output
     * — the open confirmation alone proves the transport is answering — and we
     * deliberately avoid [Session.sendKeepAliveMsg], which only enqueues a write
     * and never waits for the reply, so it never observes a missing answer.
     */
    override suspend fun isAlive(timeoutMs: Long): Boolean = withContext(Dispatchers.IO) {
        val sess = session ?: return@withContext false
        if (!sess.isConnected) return@withContext false
        // A forwarded-agent prompt is waiting for the user on the session
        // thread, so no reply can be read until it is answered. That is not a
        // dead socket: reconnecting here would drop the pending signature.
        if (agentConfirmsWaiting.get() > 0) return@withContext true
        runCatching {
            val channel = sess.openChannel("exec") as ChannelExec
            channel.setCommand("true")
            try {
                // Waits up to timeoutMs for the server's channel-open
                // confirmation; a silently-dead socket never answers and this
                // throws once the bound elapses.
                channel.connect(timeoutMs.toInt())
                true
            } catch (_: JSchException) {
                // RFC 4254 §5.1 (#888): when a live server rejects opening
                // another channel (e.g. OpenSSH MaxSessions=10 full when 10
                // tmux tabs share one SshClient), Session.run() decrypts
                // SSH_MSG_CHANNEL_OPEN_FAILURE, records the positive reason
                // code in channel.exitStatus, and sets channel.close = true
                // while sess.isConnected stays true. A stalled/dead socket
                // times out with exitStatus == -1 and isClosed == false (or
                // drops sess.isConnected). An authenticated server refusal
                // proves the transport just completed a round-trip.
                sess.isConnected && channel.isClosed && channel.exitStatus > 0
            } finally {
                try { channel.disconnect() } catch (_: Throwable) { /* best effort */ }
            }
        }.getOrDefault(false)
    }

    /** Flatten a possibly-[ConnectionConfig.AuthMethod.Multi] into its leaves, in order. */
    private fun flattenAuth(m: ConnectionConfig.AuthMethod): List<ConnectionConfig.AuthMethod> =
        if (m is ConnectionConfig.AuthMethod.Multi) m.methods.flatMap(::flattenAuth) else listOf(m)

    private class AppliedPasswordAuth(
        val fallbackPassword: CharArray?,
        val allowMidHandshakePasswordPrompt: Boolean,
    )

    /**
     * Register every credential in [config]'s auth method(s) on [sess]/[jsch],
     * flattening a [ConnectionConfig.AuthMethod.Multi] so a multi-factor chain
     * (`publickey,password`, …) has all its credentials available at once and
     * JSch can satisfy the server's partial-success sequence.
     *
     * When [setSessionPassword] is false (`keyboardInteractivePrompter != null`),
     * we deliberately keep `sess.setPassword(...)` unset and route the saved
     * password through [KeyboardInteractiveUserInfo] instead (#892): JSch's
     * `UserAuthKeyboardInteractive` otherwise auto-stuffs `Session.password`
     * into any single masked prompt containing `"password:"` (including
     * `"One-time password:"` OTP prompts, or sending `""` when `Password("")`
     * was empty). Identity names are unique per call so re-adds across
     * reconnects don't collide in JSch's identity repository (#166).
     */
    private fun applyAuthMethods(
        config: ConnectionConfig,
        sess: Session,
        setSessionPassword: Boolean,
    ): AppliedPasswordAuth {
        var fallbackKiPassword: CharArray? = null
        var hasExplicitPasswordAuth = false
        val flat = flattenAuth(config.authMethod)
        for (auth in flat) {
            when (auth) {
                is ConnectionConfig.AuthMethod.Multi -> { /* flattened above */ }
                is ConnectionConfig.AuthMethod.Password -> {
                    hasExplicitPasswordAuth = true
                    if (setSessionPassword) {
                        sess.setPassword(charsToUtf8Bytes(auth.password))
                    }
                    // Silently satisfy single-prompt "Password:" KI rounds and
                    // UserAuthPassword only when a non-empty password is stored
                    // (#892: empty Password("") must prompt, not send "").
                    if (auth.password.isNotEmpty()) {
                        fallbackKiPassword = auth.password
                    }
                }
                is ConnectionConfig.AuthMethod.PrivateKey -> {
                    // Pass the OpenSSH cert (when present) as the third
                    // public-key arg; JSch wraps it for CA validation. The
                    // stored cert is a raw binary blob, but JSch expects the
                    // textual `<type> <base64>` form — convert it. (#133/#185)
                    try {
                        jsch.addIdentity(
                            "haven-key-${System.nanoTime()}",
                            auth.keyBytes,
                            auth.certificateBytes?.let { SshCertificateParser.toOpenSshPublicKeyLine(it) },
                            if (auth.passphrase.isNotEmpty()) charsToUtf8Bytes(auth.passphrase) else null,
                        )
                    } catch (e: JSchException) {
                        throw SshConnectDiagnosis.rewriteKeyLoadError(e)
                    }
                }
                is ConnectionConfig.AuthMethod.PrivateKeys -> {
                    // Pass each candidate's cert (when present) as the
                    // public-key arg so a CA-only server accepts a cert-backed
                    // key even when it isn't explicitly assigned to the
                    // profile. Without this the bare pubkey is offered and the
                    // server rejects it. (#185)
                    auth.keys.forEachIndexed { i, entry ->
                        try {
                            jsch.addIdentity(
                                "haven-key-$i-${entry.label}-${System.nanoTime()}",
                                entry.keyBytes,
                                entry.certificateBytes?.let { SshCertificateParser.toOpenSshPublicKeyLine(it) },
                                // #381: an encrypted key in the pool carries its
                                // stored passphrase so JSch can decrypt it at add
                                // time; a plaintext key has null and loads as-is.
                                entry.passphrase,
                            )
                        } catch (e: Exception) {
                            // #381: one bad key (e.g. an encrypted key whose stored
                            // passphrase is stale) must not abort the whole "try
                            // every key" pool — skip it and let the others be
                            // offered. A pinned single key still surfaces its error
                            // via the PrivateKey branch above.
                            diag("Skipped pool key '${entry.label}' — ${e.javaClass.simpleName}: ${e.message}")
                        }
                    }
                }
                // SK (FIDO2) keys are collected and added together below, so a
                // profile listing several can accept whichever key the user
                // actually presents instead of insisting on the first (#237).
                is ConnectionConfig.AuthMethod.FidoKey -> { }
                is ConnectionConfig.AuthMethod.HardwareKey -> addHardwareIdentity(auth, sess)
                is ConnectionConfig.AuthMethod.ProviderKey -> addProviderIdentity(auth, sess)
            }
        }
        applyFidoAuth(
            flat.filterIsInstance<ConnectionConfig.AuthMethod.FidoKey>(),
            sess,
            deferAnyKeyDetection = anyHardwareKeyDetectionShouldDefer(flat),
        )
        return AppliedPasswordAuth(
            fallbackPassword = fallbackKiPassword,
            allowMidHandshakePasswordPrompt = hasExplicitPasswordAuth &&
                (fallbackKiPassword == null || flat.size > 1),
        )
    }

    /**
     * Add the profile's SK (FIDO2) keys as JSch identities, split by intent:
     *
     * - **Required** keys ([FidoKey.anyOf] == false — pinned, or several listed
     *   to require all): every one is offered unconditionally, so a server
     *   configured for a multi-key chain (`AuthenticationMethods
     *   publickey,publickey`) can complete its rounds (the user touches each).
     * - **Any-hardware-key** pool ([FidoKey.anyOf] == true): with more than one,
     *   [FidoAuthenticator.detectPresentSkKey] asks the user to present any one
     *   and only that key is offered (either/or, #237) — so SSH's "first trusted
     *   key wins" rule doesn't force whichever key happens to be listed first.
     *   If nothing is detected (all verify-required, or none presented in time)
     *   it falls back to offering all of them in order.
     */
    private fun applyFidoAuth(
        fidoAuths: List<ConnectionConfig.AuthMethod.FidoKey>,
        sess: Session,
        deferAnyKeyDetection: Boolean = false,
    ) {
        if (fidoAuths.isEmpty()) return
        val (anyOfPool, required) = fidoAuths.partition { it.anyOf }
        // Required / pinned: offer all so a multi-key server is satisfiable.
        required.forEach { addFidoIdentity(it, sess) }
        when {
            anyOfPool.isEmpty() -> {}
            anyOfPool.size == 1 -> addFidoIdentity(anyOfPool[0], sess)
            else -> {
                if (deferAnyKeyDetection) {
                    // The pool sits behind a higher-priority software key in the
                    // ordered list: don't prompt the user to present a key up front
                    // (that jumped ahead of the primary software key, which usually
                    // succeeds on its own). Register all pool keys so JSch offers
                    // them only if the software key fails — first server-trusted
                    // one wins. Keeps detection when the pool is the primary method.
                    Log.d(TAG, "Any-hardware-key: deferred (software key precedes) — " +
                        "registering all ${anyOfPool.size} as fallback, no up-front prompt")
                    anyOfPool.forEach { addFidoIdentity(it, sess) }
                    return
                }
                val candidates = anyOfPool.map { SkKeyData.deserialize(it.skKeyData) }
                val detected = try {
                    runBlocking { fidoAuthenticator?.detectPresentSkKey(candidates, keyLabel = null) }
                } catch (e: sh.haven.core.fido.FidoCancelledException) {
                    throw e // user cancelled the key prompt — abort the connect, don't fall back
                } catch (e: Exception) {
                    Log.w(TAG, "Any-hardware-key detection failed: ${e.message}")
                    null
                }
                val chosen = detected?.let { d ->
                    anyOfPool.firstOrNull {
                        SkKeyData.deserialize(it.skKeyData).credentialId.contentEquals(d.credentialId)
                    }
                }
                if (chosen != null) {
                    Log.d(TAG, "Any-hardware-key: offering the presented SK key only")
                    addFidoIdentity(chosen, sess)
                } else {
                    Log.d(TAG, "Any-hardware-key: none detected — offering all ${anyOfPool.size} in order")
                    anyOfPool.forEach { addFidoIdentity(it, sess) }
                }
            }
        }
    }

    /**
     * The JSch `Proxy` inside a [HavenProxy], or a clear failure.
     *
     * A [HavenProxy] built from a sshlib jump session carries only a
     * direct-tcpip opener, which this engine cannot consume. Refusing loudly
     * matters: the alternative is dialing the target DIRECT, quietly skipping
     * the bastion the profile asked to go through.
     */
    private fun requireJschProxy(proxy: HavenProxy): com.jcraft.jsch.Proxy =
        proxy.jschProxy ?: throw SshIoException(
            "This profile's jump host is connected with the sshlib engine, which the JSch " +
                "engine cannot route through. Set this profile to the sshlib engine too " +
                "(add 'HavenSshEngine sshlib' to its SSH Options), or reconnect the jump " +
                "host on JSch.",
        )

    /**
     * Offer a key held by another app, signing over the SSH Authentication
     * API (#487).
     *
     * Unlike an SK key there is no detection step: the provider is asked for
     * a signature only if the server challenges this key, so nothing prompts
     * the user unless their key is actually wanted.
     *
     * [PubkeyAcceptedAlgorithms] gains the key's own algorithm. For RSA it
     * also gains the SHA-2 names: a server that has dropped `ssh-rsa` — most
     * have — accepts the same key under `rsa-sha2-256`/`512`, and the
     * provider signs whichever JSch settles on.
     */
    private fun addProviderIdentity(auth: ConnectionConfig.AuthMethod.ProviderKey, sess: Session) {
        val keyData = sh.haven.core.ssh.openkeychain.OpenKeychainKeyData.deserialize(auth.keyData)
        val factory = openKeychainClients ?: throw IllegalStateException(
            "Key '${auth.keyLabel ?: keyData.description}' is held by " +
                "${keyData.providerPackage}, but no client for it was configured on this " +
                "SshClient — set openKeychainClients before connect().",
        )
        Log.d(TAG, "Provider key: alg=${keyData.algorithm} via ${keyData.providerPackage}")
        jsch.addIdentity(
            sh.haven.core.ssh.openkeychain.OpenKeychainIdentity(
                keyData,
                factory.create(keyData.providerPackage),
            ),
            null,
        )
        val advertised = when (keyData.algorithm) {
            "ssh-rsa" -> "rsa-sha2-512,rsa-sha2-256,ssh-rsa"
            else -> keyData.algorithm
        }
        prependPubkeyAlgorithms(sess, advertised)
    }

    private fun addFidoIdentity(auth: ConnectionConfig.AuthMethod.FidoKey, sess: Session) {
        val skData = SkKeyData.deserialize(auth.skKeyData)
        Log.d(TAG, "FIDO2 SK key: alg=${skData.algorithmName}")
        val authenticator = fidoAuthenticator ?: throw IllegalStateException(
            "FIDO security-key auth has no FidoAuthenticator configured on this " +
                "SshClient (key '${auth.keyLabel}') — set fidoAuthenticator before connect()."
        )
        val fidoIdentity = FidoIdentity(skData, authenticator, auth.keyLabel)
        val identity = if (auth.certBytes != null) {
            val certKeyType = SshCertificateParser.getCertKeyType(skData.algorithmName)
            CertificateWrappedIdentity(fidoIdentity, auth.certBytes, certKeyType)
        } else fidoIdentity
        jsch.addIdentity(identity, null)
        val skAlgs = "sk-ssh-ed25519@openssh.com,sk-ecdsa-sha2-nistp256@openssh.com"
        val skCertAlgs = "sk-ssh-ed25519-cert-v01@openssh.com,sk-ecdsa-sha2-nistp256-cert-v01@openssh.com"
        val advertised = if (auth.certBytes != null) "$skCertAlgs,$skAlgs" else skAlgs
        prependPubkeyAlgorithms(sess, advertised)
    }

    /**
     * Register a security-chip key as a JSch identity. The identity signs
     * through the Keystore + BiometricPrompt ceremony ([KeystoreSshIdentity]);
     * the prompt fires only when the server accepts this key's offer, so a
     * hardware key in the "any saved key" pool doesn't demand a fingerprint
     * for servers that don't know it.
     *
     * No AgentSafeIdentity here: that wrapper converts throws to null, which
     * on the AUTH path would slide the connect to the next credential — the
     * exact #559 shape. The agent-forwarding path wraps it separately.
     */
    private fun addHardwareIdentity(auth: ConnectionConfig.AuthMethod.HardwareKey, sess: Session) {
        val signer = hardwareKeySigner ?: throw IllegalStateException(
            "Security-chip key auth has no HardwareSshKeySigner configured on this " +
                "SshClient (key '${auth.keyLabel ?: auth.alias}') — set " +
                "hardwareKeySigner before connect()."
        )
        Log.d(TAG, "Security-chip key: alias=${auth.alias}${if (auth.certBytes != null) " (with certificate)" else ""}")
        jsch.addIdentity(hardwareIdentity(auth, signer), null)
        // ecdsa-sha2-nistp256 sits in JSch's defaults, but a profile option
        // or an earlier engine may have narrowed PubkeyAcceptedAlgorithms —
        // advertise explicitly, mirroring the FIDO branch.
        val advertised = if (auth.certBytes != null) {
            "${SshCertificateParser.getCertKeyType(HARDWARE_SSH_KEY_ALG)},$HARDWARE_SSH_KEY_ALG"
        } else {
            HARDWARE_SSH_KEY_ALG
        }
        prependPubkeyAlgorithms(sess, advertised)
    }

    /**
     * Build the JSch identity for a security-chip key: parse the stored
     * public line, wrap the Keystore ceremony, apply the CA-cert wrapper
     * when present. The one shape both consumers register — the auth path
     * ([addHardwareIdentity], throws fail-closed) and the forwarded-agent
     * path (wraps the result in [AgentSafeIdentity] so a declined ceremony
     * answers SSH_AGENT_FAILURE instead of killing the session).
     */
    private fun hardwareIdentity(
        auth: ConnectionConfig.AuthMethod.HardwareKey,
        signer: HardwareSshKeySigner,
    ): Identity {
        var identity: Identity = KeystoreSshIdentity(
            alias = auth.alias,
            publicKeyBlob = parseHardwarePublicKeyBlob(auth.publicKeyOpenSsh),
            signer = signer,
            keyLabel = auth.keyLabel,
            // Empty (the agent path carries no fingerprint) renders as no
            // prompt detail line, exactly like the null it replaces.
            fingerprintSha256 = auth.fingerprintSha256.takeIf { it.isNotEmpty() },
        )
        if (auth.certBytes != null) {
            identity = CertificateWrappedIdentity(
                identity,
                auth.certBytes,
                SshCertificateParser.getCertKeyType(HARDWARE_SSH_KEY_ALG),
            )
        }
        return identity
    }

    /**
     * Prepend [advertised] to the session's `PubkeyAcceptedAlgorithms`.
     * Identities register their own algorithm names because a profile
     * option or an earlier engine may have narrowed the list; prepending
     * (not replacing) keeps whatever the session already accepted.
     */
    private fun prependPubkeyAlgorithms(sess: Session, advertised: String) {
        val current = sess.getConfig("PubkeyAcceptedAlgorithms") ?: ""
        sess.setConfig(
            "PubkeyAcceptedAlgorithms",
            if (current.isNotEmpty()) "$advertised,$current" else advertised,
        )
    }

    /**
     * Connect to an SSH server using the given config.
     * This suspends on Dispatchers.IO.
     * Returns the host key as a [KnownHostEntry] for TOFU verification.
     */
    override suspend fun connect(
        config: ConnectionConfig,
        connectTimeoutMs: Int,
        proxy: HavenProxy?,
        keyboardInteractivePrompter: KeyboardInteractivePrompter?,
        totpCodeProvider: (() -> String)?,
        confirmOtp: Boolean,
        preConnect: (suspend () -> Unit)?,
        trustedHostCaKeys: List<String>,
        hostKeyGate: (suspend (KnownHostEntry) -> Unit)?,
    ): KnownHostEntry? = withContext(Dispatchers.IO) {
        usedLegacyHostKeyFallback = false
        failedHostKeyProposal = null
        try {
            connectOnce(
                config = config,
                connectTimeoutMs = connectTimeoutMs,
                proxy = proxy,
                keyboardInteractivePrompter = keyboardInteractivePrompter,
                totpCodeProvider = totpCodeProvider,
                confirmOtp = confirmOtp,
                preConnect = preConnect,
                trustedHostCaKeys = trustedHostCaKeys,
                hostKeyGate = hostKeyGate,
                extraHostKeyAlgorithms = null,
            )
        } catch (e: JSchException) {
            // A server that offers only the SHA-1 ssh-rsa host key makes the
            // first attempt fail before authentication. Retry once with that
            // algorithm appended — see LegacyHostKeyFallback.
            val retry = legacyRetryProposal(config, e)
                ?: throw e
            connectOnce(
                config = config,
                connectTimeoutMs = connectTimeoutMs,
                proxy = proxy,
                keyboardInteractivePrompter = keyboardInteractivePrompter,
                totpCodeProvider = totpCodeProvider,
                confirmOtp = confirmOtp,
                preConnect = preConnect,
                trustedHostCaKeys = trustedHostCaKeys,
                hostKeyGate = hostKeyGate,
                extraHostKeyAlgorithms = retry,
            )
        }
    }

    /**
     * The `server_host_key` value to retry with, or null when this failure
     * should surface as-is. Reads the session's live proposal so user SSH
     * Options that already narrowed or widened the list are respected.
     */
    private fun legacyRetryProposal(config: ConnectionConfig, e: JSchException): String? {
        if (!LegacyHostKeyFallback.isEnabled(config.sshOptions)) return null
        // Captured inside connectOnce's catch, before the session was torn down.
        val current = failedHostKeyProposal
        val proposal = LegacyHostKeyFallback.retryProposal(e, current) ?: return null
        Log.i(TAG, "Host key negotiation failed; retrying with legacy ssh-rsa appended")
        verboseLogger?.logInfo("[haven/legacy-host-key] retrying with server_host_key=$proposal")
        usedLegacyHostKeyFallback = true
        return proposal
    }

    /**
     * One connect attempt. [extraHostKeyAlgorithms] is the full
     * `server_host_key` proposal to force, or null to use the session default
     * plus whatever user SSH Options set.
     */
    private suspend fun connectOnce(
        config: ConnectionConfig,
        connectTimeoutMs: Int,
        proxy: HavenProxy?,
        keyboardInteractivePrompter: KeyboardInteractivePrompter?,
        totpCodeProvider: (() -> String)?,
        confirmOtp: Boolean,
        preConnect: (suspend () -> Unit)?,
        trustedHostCaKeys: List<String>,
        hostKeyGate: (suspend (KnownHostEntry) -> Unit)?,
        extraHostKeyAlgorithms: String?,
    ): KnownHostEntry? {
        disconnect()
        hostVerifiedByCa = false
        verboseLogger?.let { jsch.setInstanceLogger(it) }

        // #519: phase timing, so a slow connect names its own cause rather
        // than arriving as an unattributed "took 1.2s".
        val timing = ConnectTiming()
        // #636: a bound socket cannot reach addresses of the other family —
        // an IPv4-bound dial to an AAAA candidate fails at connect() with a
        // bind-mismatch error nobody can act on. Pin resolution to the bound
        // address's family so the probe/filter never proposes one.
        val bindAddress = config.bindAddress?.takeIf { it.isNotBlank() }
        val resolveFamily = when {
            bindAddress == null -> config.addressFamily
            bindAddress.contains(":") -> ConnectionConfig.AddressFamily.IPV6_ONLY
            else -> ConnectionConfig.AddressFamily.IPV4_ONLY
        }
        val resolvedIp = if (proxy != null) {
            config.host
        } else {
            resolveHost(
                config.host,
                family = resolveFamily,
                port = config.port,
                // resolveHost's "IPv4-only enabled" wording would point at the
                // wrong setting here — the family is pinned by the bind, not
                // by a preference.
                familyNote = if (bindAddress == null) null else
                    " (no address of the family required by the bound local address " +
                    "($bindAddress) was found)",
            )
        }
        timing.mark("resolve")
        connectedViaProxy = proxy != null
        val sess = jsch.getSession(config.username, resolvedIp, config.port)
        if (proxy != null) sess.setProxy(requireJschProxy(proxy))
        bindAddress?.let {
            // ssh -b is a direct-connection feature: with a proxy or jump host
            // the far end dials the target, so binding the local socket would
            // pin the wrong hop — and Haven's jump Proxy ignores the factory
            // anyway. Refuse rather than silently ignoring the setting (#636).
            if (proxy != null) throw JSchException(
                "Bind address is only supported for direct connections — " +
                    "remove the proxy / jump host, or the bind address",
            )
            sess.setSocketFactory(BoundSocketFactory(it, connectTimeoutMs))
        }
        // When a pre-auth hostKeyGate is supplied (every production path),
        // enforce StrictHostKeyChecking=yes so JSch runs checkHost() before
        // sending any SSH_MSG_USERAUTH_REQUEST packets. When omitted (standalone
        // channel/exec contract tests), keep permissive capture.
        sess.setConfig("StrictHostKeyChecking", if (hostKeyGate != null) "yes" else "no")
        // #133: trusted host-CA keys activate JSch's native OpenSSH host-
        // certificate verification. A CA-signed host cert that validates makes
        // TOFU unnecessary (connect returns null); anything else runs through
        // TrustedCaHostKeyRepository.check() during KEX before UserAuth begins.
        val caRepo = installHostCaRepository(
            sess = sess,
            host = config.host,
            port = config.port,
            trustedHostCaKeys = trustedHostCaKeys,
            onHostKey = hostKeyGate?.let { gate -> { entry -> runBlocking { gate(entry) } } },
        )
        // Disable GSSAPI auth — it causes multi-second timeouts on most servers
        sess.setConfig("PreferredAuthentications", "publickey,keyboard-interactive,password")
        sess.serverAliveInterval = 15_000
        sess.serverAliveCountMax = 3

        val passwordAuth = applyAuthMethods(
            config = config,
            sess = sess,
            setSessionPassword = keyboardInteractivePrompter == null,
        )

        var timeoutExtendedForBanner = false
        if (keyboardInteractivePrompter != null) {
            sess.userInfo = KeyboardInteractiveUserInfo(
                destination = "${config.username}@${config.host}:${config.port}",
                prompter = keyboardInteractivePrompter,
                fallbackPassword = passwordAuth.fallbackPassword,
                totpCodeProvider = totpCodeProvider,
                autoSubmit = !confirmOtp,
                allowPasswordPrompt = totpCodeProvider != null || passwordAuth.allowMidHandshakePasswordPrompt,
                onBanner = { banner ->
                    Log.i(TAG, "SSH auth banner (${LogRedact.host(config.host, config.port)}): $banner")
                    verboseLogger?.logInfo("[haven/auth-banner] $banner")
                    if (extractAuthBannerUrls(banner).isNotEmpty()) {
                        // Tailscale SSH check mode (and similar browser-approval
                        // flows) sends SSH_MSG_USERAUTH_BANNER with an approval
                        // URL and holds the userauth request open on the socket
                        // while the user completes authentication in a browser.
                        // Extend the socket read timeout beyond the 10 s connect
                        // budget so JSch doesn't time out mid-approval (#781).
                        runCatching {
                            if (sess.timeout in 1 until AUTH_BANNER_URL_TIMEOUT_MS) {
                                sess.timeout = AUTH_BANNER_URL_TIMEOUT_MS
                                timeoutExtendedForBanner = true
                            }
                        }
                    }
                },
            )
        }

        // Apply user SSH options (overrides defaults above). The applier
        // translates OpenSSH directive names (KexAlgorithms, Ciphers, …)
        // to JSch's internal keys and handles +/-/^ list prefixes — see #155.
        SshOptionsApplier.apply(sess, config.sshOptions)
        // Legacy retry: applied after user options so it wins, and only on the
        // second attempt (null otherwise).
        extraHostKeyAlgorithms?.let { sess.setConfig("server_host_key", it) }

        // Port-knock hook (when configured): runs after socket params are set
        // but before JSch opens the TCP connection. Throwing here aborts the
        // connect cleanly without leaving a half-built session behind.
        timing.mark("setup")
        preConnect?.invoke()
        timing.mark("knock")

        connectingSession = sess
        try {
            sess.connect(connectTimeoutMs)
            if (timeoutExtendedForBanner) {
                runCatching { sess.timeout = connectTimeoutMs }
            }
            timing.mark("handshake")
            tunnelPeerAddress = proxy?.tunnelPeerAddress
            negotiatedCrypto = captureNegotiatedCrypto(sess)
            Log.i(TAG, "connect timing: ${timing.summary()}")
        } catch (e: JSchException) {
            // Logged on the failure path too: a connect that times out is
            // exactly the case a breakdown is wanted for.
            timing.mark("handshake")
            Log.i(TAG, "connect timing (failed): ${timing.summary()}")
            // Read before disconnect: JSch's getServerVersion() is the only
            // signal for whether the peer ever sent its identification string,
            // and it throws rather than returning null when it didn't (#557).
            val serverBanner = runCatching { sess.serverVersion }.getOrNull()
            // Capture the host key proposal this attempt used, so a legacy
            // retry extends the user's list rather than JSch's defaults.
            failedHostKeyProposal =
                runCatching { sess.getConfig("server_host_key") }.getOrNull()
            // A proxied connect that timed out waiting for the target's first
            // byte fails here as a generic "session is down" — the channel was
            // torn down under JSch to unblock it. Say what actually happened
            // instead, so the connection log names the hop that went quiet (#383).
            val jump = (proxy?.jschProxy as? ProxyJump)
            if (jump?.timedOut == true) {
                try { sess.disconnect() } catch (_: Throwable) { /* best effort */ }
                throw JSchException(jump.timeoutMessage(connectTimeoutMs), e)
            }
            caRepo?.rejectionError?.let { rejected ->
                try { sess.disconnect() } catch (_: Throwable) { /* best effort */ }
                throw rejected
            }
            // KEX may have completed before the auth step failed — e.g. encrypted
            // keys tried with null passphrase, MaxAuthTries tripped, or wrong
            // remembered password. When no pre-auth gate already ran during KEX,
            // surface the captured host key so the caller can drive TOFU.
            val capturedHostKey = tryExtractHostKey(sess, config.host, config.port)
            try { sess.disconnect() } catch (_: Throwable) { /* best effort */ }
            if (capturedHostKey != null && caRepo?.approvedByGate != true) {
                throw HostKeyAuthFailure(capturedHostKey, e)
            }
            // "Read timed out" and "socket is not established" are opposite
            // diagnoses wearing similar words; say which one this was, and
            // against which address (#557).
            throw SshConnectDiagnosis.rewrite(
                e,
                host = config.host,
                address = resolvedIp,
                port = config.port,
                timeoutMs = connectTimeoutMs,
                serverVersion = serverBanner,
                viaProxy = proxy != null,
            )
        } finally {
            connectingSession = null
            // Release any NFC field held open for the one-tap either/or sign so
            // it can't outlive this connect attempt (#237).
            fidoAuthenticator?.releaseHeldNfc()
        }
        session = sess
        registerAgentIdentities(config)
        return extractHostKey(sess, config.host, config.port, caRepo)
    }

    /**
     * Open an interactive shell channel on the current SSH session.
     * Must be called after [connect].
     *
     * Returns the channel together with its streams: they are bound before the
     * channel is connected, because JSch drops anything the remote sends before
     * `getInputStream()` has installed its pipe. Read them from the returned
     * [ShellChannel] — never re-fetch `channel.inputStream` (#382).
     */
    override fun openShellChannel(
        term: String,
        cols: Int,
        rows: Int,
    ): ShellChannel {
        val sess = session ?: throw IllegalStateException("Not connected")
        val shell = openShellOn(sess, term, cols, rows, agentForwardingEnabled)
        if (agentForwardingEnabled) diag("Shell channel opened with agent forwarding enabled")
        return shell
    }

    /**
     * Open a terminal-facing exec channel for [command]. This is the SSH
     * RemoteCommand equivalent: the server receives an exec request instead of
     * starting a login shell. Null or blank commands use [openShellChannel].
     */
    override fun openTerminalChannel(
        remoteCommand: String?,
        requestPty: Boolean,
        term: String,
        cols: Int,
        rows: Int,
    ): ShellChannel {
        val sess = session ?: throw IllegalStateException("Not connected")
        val command = remoteCommand?.takeIf { it.isNotBlank() }
        return if (command == null) {
            openShellOn(sess, term, cols, rows, agentForwardingEnabled)
        } else {
            openRemoteCommandOn(
                session = sess,
                command = command,
                requestPty = requestPty,
                term = term,
                cols = cols,
                rows = rows,
                agentForwarding = agentForwardingEnabled,
            )
        }
    }

    /**
     * Open an SFTP channel on the current SSH session.
     * Must be called after [connect].
     */
    fun openSftpChannel(): ChannelSftp {
        val sess = session ?: throw IllegalStateException("Not connected")
        val channel = sess.openChannel("sftp") as ChannelSftp
        channel.connect()
        return channel
    }

    /**
     * Open a new [sh.haven.core.ssh.sftp.SftpSession] on the current SSH
     * session — Haven-internal facade over [openSftpChannel] so callers in
     * feature- and app-modules do not import JSch types directly. Must be
     * called after [connect].
     */
    override fun openSftpSession(): sh.haven.core.ssh.sftp.SftpSession =
        sh.haven.core.ssh.sftp.JschSftpSession(openSftpChannel())

    /**
     * Execute a command on the remote host and return stdout, stderr, and exit status.
     * Must be called after [connect].
     *
     * [timeoutMs], when set, bounds the whole exec: at the deadline the
     * channel is force-disconnected (the only way to unblock the stream
     * reads — they are plain blocking IO, not cancellation-responsive) and
     * the partial result is returned with [ExecResult.timedOut] = true.
     * Null (the default) preserves the historical block-until-exit behaviour.
     */
    override suspend fun execCommand(command: String, timeoutMs: Long?): ExecResult = withContext(Dispatchers.IO) {
        val sess = session ?: throw IllegalStateException("Not connected")
        val channel = sess.openChannel("exec") as ChannelExec
        channel.setCommand(command)
        if (agentForwardingEnabled) {
            channel.setAgentForwarding(true)
            diag("Exec channel opened with agent forwarding enabled: ${command.take(64)}")
        }
        channel.inputStream = null

        val stdout = channel.inputStream
        val stderr = channel.errStream

        try {
            channel.connect()
        } catch (e: JSchException) {
            val rejectedByLiveServer = sess.isConnected && channel.isClosed && channel.exitStatus > 0
            runCatching { channel.disconnect() }
            if (rejectedByLiveServer) {
                throw SshChannelOpenRejectedException(channel.exitStatus, e)
            }
            throw e
        }

        val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
        // Drain stdout and stderr concurrently. JSch delivers both channels on
        // one session thread into bounded (~32 KB) pipes, so reading stdout to
        // EOF *before* touching stderr deadlocks when a command emits more than
        // a pipe-buffer of stderr before stdout closes. (#208 finding 11)
        val (outBytes, errBytes) = coroutineScope {
            val watchdog = timeoutMs?.let {
                async {
                    kotlinx.coroutines.delay(it)
                    timedOut.set(true)
                    // Closing the channel closes both pipe streams, which is
                    // what actually unblocks the readers below.
                    runCatching { channel.disconnect() }
                }
            }
            try {
                val errDeferred = async {
                    try {
                        stderr.readBytes()
                    } catch (e: java.io.IOException) {
                        if (timedOut.get()) ByteArray(0) else throw e
                    }
                }
                val out = try {
                    stdout.readBytes()
                } catch (e: java.io.IOException) {
                    if (timedOut.get()) ByteArray(0) else throw e
                }
                out to errDeferred.await()
            } finally {
                watchdog?.cancel()
            }
        }

        // Wait for channel to close so exitStatus is available
        while (!channel.isClosed) {
            Thread.sleep(50)
        }

        val result = ExecResult(
            exitStatus = if (timedOut.get()) -1 else channel.exitStatus,
            stdout = outBytes.decodeToString(),
            stderr = errBytes.decodeToString(),
            timedOut = timedOut.get(),
        )
        channel.disconnect()
        result
    }

    /**
     * Connect synchronously (for use on background threads like reconnect).
     * Same as [connect] but without the coroutine wrapper.
     * Returns the host key as a [KnownHostEntry] for TOFU verification.
     */
    override fun connectBlocking(
        config: ConnectionConfig,
        connectTimeoutMs: Int,
        proxy: HavenProxy?,
        keyboardInteractivePrompter: KeyboardInteractivePrompter?,
        totpCodeProvider: (() -> String)?,
        confirmOtp: Boolean,
        preConnect: (() -> Unit)?,
        trustedHostCaKeys: List<String>,
        hostKeyGate: ((KnownHostEntry) -> Unit)?,
    ): KnownHostEntry? {
        usedLegacyHostKeyFallback = false
        failedHostKeyProposal = null
        try {
            return connectBlockingOnce(
                config = config,
                connectTimeoutMs = connectTimeoutMs,
                proxy = proxy,
                keyboardInteractivePrompter = keyboardInteractivePrompter,
                totpCodeProvider = totpCodeProvider,
                confirmOtp = confirmOtp,
                preConnect = preConnect,
                trustedHostCaKeys = trustedHostCaKeys,
                hostKeyGate = hostKeyGate,
                extraHostKeyAlgorithms = null,
            )
        } catch (e: JSchException) {
            // Mirror of the async connect() path — see LegacyHostKeyFallback.
            val retry = legacyRetryProposal(config, e) ?: throw e
            return connectBlockingOnce(
                config = config,
                connectTimeoutMs = connectTimeoutMs,
                proxy = proxy,
                keyboardInteractivePrompter = keyboardInteractivePrompter,
                totpCodeProvider = totpCodeProvider,
                confirmOtp = confirmOtp,
                preConnect = preConnect,
                trustedHostCaKeys = trustedHostCaKeys,
                hostKeyGate = hostKeyGate,
                extraHostKeyAlgorithms = retry,
            )
        }
    }

    /** One blocking connect attempt; [extraHostKeyAlgorithms] as in [connectOnce]. */
    private fun connectBlockingOnce(
        config: ConnectionConfig,
        connectTimeoutMs: Int,
        proxy: HavenProxy?,
        keyboardInteractivePrompter: KeyboardInteractivePrompter?,
        totpCodeProvider: (() -> String)?,
        confirmOtp: Boolean,
        preConnect: (() -> Unit)?,
        trustedHostCaKeys: List<String>,
        hostKeyGate: ((KnownHostEntry) -> Unit)?,
        extraHostKeyAlgorithms: String?,
    ): KnownHostEntry? {
        disconnect()
        hostVerifiedByCa = false
        verboseLogger?.let { jsch.setInstanceLogger(it) }

        // #519: phase timing, so a slow connect names its own cause rather
        // than arriving as an unattributed "took 1.2s".
        val timing = ConnectTiming()
        // #636: a bound socket cannot reach addresses of the other family —
        // an IPv4-bound dial to an AAAA candidate fails at connect() with a
        // bind-mismatch error nobody can act on. Pin resolution to the bound
        // address's family so the probe/filter never proposes one.
        val bindAddress = config.bindAddress?.takeIf { it.isNotBlank() }
        val resolveFamily = when {
            bindAddress == null -> config.addressFamily
            bindAddress.contains(":") -> ConnectionConfig.AddressFamily.IPV6_ONLY
            else -> ConnectionConfig.AddressFamily.IPV4_ONLY
        }
        val resolvedIp = if (proxy != null) {
            config.host
        } else {
            resolveHost(
                config.host,
                family = resolveFamily,
                port = config.port,
                // resolveHost's "IPv4-only enabled" wording would point at the
                // wrong setting here — the family is pinned by the bind, not
                // by a preference.
                familyNote = if (bindAddress == null) null else
                    " (no address of the family required by the bound local address " +
                    "($bindAddress) was found)",
            )
        }
        timing.mark("resolve")
        connectedViaProxy = proxy != null
        val sess = jsch.getSession(config.username, resolvedIp, config.port)
        if (proxy != null) sess.setProxy(requireJschProxy(proxy))
        bindAddress?.let {
            // ssh -b is a direct-connection feature: with a proxy or jump host
            // the far end dials the target, so binding the local socket would
            // pin the wrong hop — and Haven's jump Proxy ignores the factory
            // anyway. Refuse rather than silently ignoring the setting (#636).
            if (proxy != null) throw JSchException(
                "Bind address is only supported for direct connections — " +
                    "remove the proxy / jump host, or the bind address",
            )
            sess.setSocketFactory(BoundSocketFactory(it, connectTimeoutMs))
        }
        sess.setConfig("StrictHostKeyChecking", if (hostKeyGate != null) "yes" else "no")
        val caRepo = installHostCaRepository(
            sess = sess,
            host = config.host,
            port = config.port,
            trustedHostCaKeys = trustedHostCaKeys,
            onHostKey = hostKeyGate,
        )
        sess.setConfig("PreferredAuthentications", "publickey,keyboard-interactive,password")
        sess.serverAliveInterval = 15_000
        sess.serverAliveCountMax = 3

        val passwordAuth = applyAuthMethods(
            config = config,
            sess = sess,
            setSessionPassword = keyboardInteractivePrompter == null,
        )

        var timeoutExtendedForBanner = false
        if (keyboardInteractivePrompter != null) {
            sess.userInfo = KeyboardInteractiveUserInfo(
                destination = "${config.username}@${config.host}:${config.port}",
                prompter = keyboardInteractivePrompter,
                fallbackPassword = passwordAuth.fallbackPassword,
                totpCodeProvider = totpCodeProvider,
                autoSubmit = !confirmOtp,
                allowPasswordPrompt = totpCodeProvider != null || passwordAuth.allowMidHandshakePasswordPrompt,
                onBanner = { banner ->
                    Log.i(TAG, "SSH auth banner (${LogRedact.host(config.host, config.port)}): $banner")
                    verboseLogger?.logInfo("[haven/auth-banner] $banner")
                    if (extractAuthBannerUrls(banner).isNotEmpty()) {
                        runCatching {
                            if (sess.timeout in 1 until AUTH_BANNER_URL_TIMEOUT_MS) {
                                sess.timeout = AUTH_BANNER_URL_TIMEOUT_MS
                                timeoutExtendedForBanner = true
                            }
                        }
                    }
                },
            )
        }

        SshOptionsApplier.apply(sess, config.sshOptions)
        // Legacy retry: see the mirror in connectOnce.
        extraHostKeyAlgorithms?.let { sess.setConfig("server_host_key", it) }

        // See [connect] for the rationale on hook placement.
        timing.mark("setup")
        preConnect?.invoke()
        timing.mark("knock")

        connectingSession = sess
        try {
            sess.connect(connectTimeoutMs)
            if (timeoutExtendedForBanner) {
                runCatching { sess.timeout = connectTimeoutMs }
            }
            timing.mark("handshake")
            tunnelPeerAddress = proxy?.tunnelPeerAddress
            negotiatedCrypto = captureNegotiatedCrypto(sess)
            Log.i(TAG, "connect timing: ${timing.summary()}")
        } catch (e: JSchException) {
            timing.mark("handshake")
            Log.i(TAG, "connect timing (failed): ${timing.summary()}")
            // Read before disconnect: JSch's getServerVersion() is the only
            // signal for whether the peer ever sent its identification string,
            // and it throws rather than returning null when it didn't (#557).
            val serverBanner = runCatching { sess.serverVersion }.getOrNull()
            // Capture the host key proposal this attempt used, so a legacy
            // retry extends the user's list rather than JSch's defaults.
            failedHostKeyProposal =
                runCatching { sess.getConfig("server_host_key") }.getOrNull()
            // Mirror of the async connect() path — see the comments there.
            val jump = (proxy?.jschProxy as? ProxyJump)
            if (jump?.timedOut == true) {
                try { sess.disconnect() } catch (_: Throwable) { /* best effort */ }
                throw JSchException(jump.timeoutMessage(connectTimeoutMs), e)
            }
            caRepo?.rejectionError?.let { rejected ->
                try { sess.disconnect() } catch (_: Throwable) { /* best effort */ }
                throw rejected
            }
            val capturedHostKey = tryExtractHostKey(sess, config.host, config.port)
            try { sess.disconnect() } catch (_: Throwable) { /* best effort */ }
            if (capturedHostKey != null && caRepo?.approvedByGate != true) {
                throw HostKeyAuthFailure(capturedHostKey, e)
            }
            // "Read timed out" and "socket is not established" are opposite
            // diagnoses wearing similar words; say which one this was, and
            // against which address (#557).
            throw SshConnectDiagnosis.rewrite(
                e,
                host = config.host,
                address = resolvedIp,
                port = config.port,
                timeoutMs = connectTimeoutMs,
                serverVersion = serverBanner,
                viaProxy = proxy != null,
            )
        } finally {
            connectingSession = null
            fidoAuthenticator?.releaseHeldNfc()
        }
        session = sess
        registerAgentIdentities(config)
        return extractHostKey(sess, config.host, config.port, caRepo)
    }

    /**
     * Log a line to Android logcat *and* the JSch verbose logger so the line
     * is captured in the per-connection verbose log that ships with the
     * Connection Log entry when users enable "Verbose SSH logging". This is
     * how we make agent-forwarding diagnostics visible to end users who want
     * to share logs via the connection log viewer.
     */
    private fun diag(message: String) {
        Log.d(TAG, message)
        verboseLogger?.log(com.jcraft.jsch.Logger.INFO, "[haven/agent] $message")
    }

    /** "ks1 (lou@10.100.0.5)" or "lou@host:2222": names the connection in sign prompts. */
    private fun agentSessionLabel(config: ConnectionConfig): String {
        val target = "${config.username}@${config.host}" + if (config.port != 22) ":${config.port}" else ""
        val name = config.displayName?.trim()
        return if (name.isNullOrEmpty() || name == target) target else "$name ($target)"
    }

    /**
     * Enable agent forwarding for this session and add the configured identities to the
     * JSch-wide identity repository so JSch's ChannelAgentForwarding can answer forwarded
     * SSH_AGENTC_REQUEST_IDENTITIES / SIGN_REQUEST messages from the remote.
     *
     * Must be called AFTER [Session.connect] so the identities are never tried as
     * candidate keys during public-key auth — otherwise a profile with many stored keys
     * could trip `MaxAuthTries` and be rejected with "Too many authentication failures".
     *
     * Emits diagnostic lines via [diag] so enabling Verbose SSH logging gives
     * users enough detail to file meaningful bug reports about forwarded-agent
     * behaviour (see #75 thread).
     */
    private fun registerAgentIdentities(config: ConnectionConfig) {
        agentForwardingEnabled = config.forwardAgent
        if (!config.forwardAgent) {
            diag("forwardAgent=false — not registering any agent identities")
            return
        }
        // The primary-auth keys (added via jsch.addIdentity during the auth step)
        // are still in JSch's identity repo, and ChannelAgentForwarding exposes
        // the ENTIRE repo over the forwarded socket — so a malicious remote could
        // request signatures from the user's auth keys even when no agent
        // identities were configured. Auth is complete by now, so clear the repo
        // and re-add only the explicitly-forwarded identities. (#208 finding 3)
        try {
            jsch.identityRepository.removeAll()
        } catch (e: Throwable) {
            diag("Could not clear identity repo before agent registration: ${e.message}")
        }
        if (config.agentIdentities.isEmpty()) {
            diag(
                "forwardAgent=true but agentIdentities is empty — the forwarded " +
                    "agent channel will expose no keys (repo cleared). Typical cause: " +
                    "all stored SSH keys are passphrase-protected with no stored " +
                    "passphrase, so the caller (ConnectionsViewModel.agentIdentitiesFor) " +
                    "filtered them out. Store each key's passphrase to forward it."
            )
            logJschIdentityRepo()
            return
        }
        var registered = 0
        var skipped = 0
        config.agentIdentities.forEachIndexed { i, identity ->
            try {
                if (identity.skKeyData != null) {
                    // #602: a FIDO2/SK key. Its bytes are a credential handle,
                    // not key material, so they never go to addIdentity — a
                    // hardware-backed identity signs each forwarded request,
                    // which is also the per-signature presence prompt the
                    // remote cannot bypass.
                    val skData = SkKeyData.deserialize(identity.skKeyData)
                    val authenticator = fidoAuthenticator ?: throw IllegalStateException(
                        "forwarded SK key '${identity.label}' has no FidoAuthenticator " +
                            "configured on this SshClient",
                    )
                    // nonInteractive (#732): a forwarded request has no user
                    // driving this connect, so an absent key fails the single
                    // request fast instead of blocking the session on a
                    // presentation nobody is positioned to make.
                    var fido: Identity =
                        FidoIdentity(skData, authenticator, identity.label, nonInteractive = true)
                    if (identity.certBytes != null) {
                        val certKeyType = SshCertificateParser.getCertKeyType(skData.algorithmName)
                        fido = CertificateWrappedIdentity(fido, identity.certBytes, certKeyType)
                    }
                    // Must be the outermost wrapper: the delegate throws on a
                    // declined/failed ceremony, and an exception escaping
                    // ChannelAgentForwarding.run() kills the session, not just
                    // the request. Null = SSH_AGENT_FAILURE.
                    jsch.addIdentity(AgentSafeIdentity(fido), null)
                    registered++
                    diag(
                        "Registered agent identity #$i '${identity.label}' " +
                            "(FIDO2 SK key ${skData.algorithmName}, touch prompts on sign" +
                            (if (identity.certBytes != null) ", cert-wrapped" else "") + ")",
                    )
                    return@forEachIndexed
                }
                if (identity.hardwareAlias != null) {
                    // Security-chip key: same shape as the SK branch — the
                    // Android Keystore holds the private half, each forwarded
                    // sign request runs the biometric ceremony on this phone,
                    // and a declined/failed ceremony must answer the remote
                    // with SSH_AGENT_FAILURE rather than kill the session
                    // (AgentSafeIdentity converts the identity's throws).
                    val signer = hardwareKeySigner ?: throw IllegalStateException(
                        "forwarded security-chip key '${identity.label}' has no " +
                            "HardwareSshKeySigner configured on this SshClient",
                    )
                    val pubLine = identity.hardwarePublicKeyOpenSsh
                        ?: throw IllegalStateException(
                            "forwarded security-chip key '${identity.label}' carries no " +
                                "public key line",
                        )
                    val hw = hardwareIdentity(
                        ConnectionConfig.AuthMethod.HardwareKey(
                            alias = identity.hardwareAlias!!,
                            publicKeyOpenSsh = pubLine,
                            keyLabel = identity.label,
                            certBytes = identity.certBytes,
                        ),
                        signer,
                    )
                    // Must be the outermost wrapper: the delegate throws on a
                    // declined/failed ceremony, and an exception escaping
                    // ChannelAgentForwarding.run() kills the session, not just
                    // the request. Null = SSH_AGENT_FAILURE.
                    jsch.addIdentity(AgentSafeIdentity(hw), null)
                    registered++
                    diag(
                        "Registered agent identity #$i '${identity.label}' " +
                            "(security-chip key $HARDWARE_SSH_KEY_ALG, biometric prompt on " +
                            "sign" + (if (identity.certBytes != null) ", cert-wrapped" else "") + ")",
                    )
                    return@forEachIndexed
                }
                // Passing the passphrase makes JSch decrypt the key AT ADD
                // TIME — required for forwarding, because
                // ChannelAgentForwarding silently skips identities still
                // reporting isEncrypted(). (#377)
                // Pass the OpenSSH cert line when present so JSch wraps the
                // forwarded software key in OpenSshCertificateAwareIdentityFile,
                // matching the FIDO2 and security-chip branches above.
                jsch.addIdentity(
                    "haven-agent-$i-${identity.label}",
                    identity.keyBytes,
                    identity.certBytes?.let { SshCertificateParser.toOpenSshPublicKeyLine(it) },
                    identity.passphrase,
                )
                registered++
                diag(
                    "Registered agent identity #$i '${identity.label}' " +
                        "(${identity.keyBytes.size} bytes" +
                        (if (identity.passphrase != null) ", decrypted at add" else "") +
                        (if (identity.certBytes != null) ", cert-wrapped" else "") + ")",
                )
            } catch (e: Exception) {
                skipped++
                diag("Skipped agent identity #$i '${identity.label}' — ${e.javaClass.simpleName}: ${e.message}")
            }
        }
        diag("Agent identities: $registered registered, $skipped skipped, ${config.agentIdentities.size} requested")
        // Forwarded sign requests read Session.getIdentityRepository(). Hand
        // this session a view that asks the user (AgentSignConfirmation)
        // before each software-key signature; auth is already done, so this
        // never touches login. Each SshClient owns its own JSch, so the
        // label names the right connection.
        session?.setIdentityRepository(
            ConfirmingIdentityRepository(
                jsch.identityRepository,
                agentSessionLabel(config),
                waiting = agentConfirmsWaiting,
            ),
        )
        logJschIdentityRepo()
    }

    /**
     * Dump the names of every identity currently in JSch's repository.
     * ChannelAgentForwarding answers SSH_AGENTC_REQUEST_IDENTITIES with the
     * full repo contents, so this is what the remote will actually see over
     * the forwarded agent socket. Useful for diagnosing cases where
     * `ssh-add -l` on the remote returns something different from what the
     * user configured under the "Forward SSH agent" toggle.
     */
    private fun logJschIdentityRepo() {
        try {
            val names = jsch.identityNames
            if (names.isEmpty()) {
                diag("JSch identity repo: EMPTY — forwarded agent will report no keys")
            } else {
                diag("JSch identity repo (${names.size} entries, will be exposed over forwarded agent):")
                for ((i, name) in names.withIndex()) {
                    diag("  [$i] $name")
                }
            }
        } catch (e: Throwable) {
            diag("Could not read JSch identity repo: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /**
     * Encode a `CharArray` to its UTF-8 byte representation without
     * passing through `String`. JSch's `setPassword(byte[])` and
     * `addIdentity(..., byte[] passphrase)` overloads are used so the
     * secret never lands in an immutable `String` (which can't be
     * zeroed). The returned `ByteArray` is handed to JSch, which
     * keeps a reference for the lifetime of the auth attempt — the
     * caller is responsible for clearing the source `CharArray` via
     * `AuthMethod.Password.clear()` / `AuthMethod.PrivateKey.clear()`
     * once the session is established.
     */
    private fun charsToUtf8Bytes(chars: CharArray): ByteArray {
        val cb = java.nio.CharBuffer.wrap(chars)
        val bb = Charsets.UTF_8.encode(cb)
        val limit = bb.limit()
        val out = ByteArray(limit)
        bb.get(out)
        // Best-effort wipe of the temporary ByteBuffer's backing array
        // before it goes out of scope. No-op for a direct buffer.
        if (bb.hasArray()) {
            val backing = bb.array()
            val from = bb.arrayOffset()
            java.util.Arrays.fill(backing, from, from + limit, 0.toByte())
        }
        return out
    }

    /**
     * Install a [TrustedCaHostKeyRepository] on the session when the user has
     * trusted host-CA keys configured (#133). Returns the repository so the
     * post-connect [extractHostKey] can read its state, or null when no CAs
     * are configured (today's behaviour, byte for byte).
     */
    private fun installHostCaRepository(
        sess: Session,
        host: String,
        port: Int,
        trustedHostCaKeys: List<String>,
        onHostKey: ((KnownHostEntry) -> Unit)? = null,
    ): TrustedCaHostKeyRepository? {
        if (trustedHostCaKeys.isEmpty() && onHostKey == null) return null
        val repo = TrustedCaHostKeyRepository(
            caPublicKeys = trustedHostCaKeys,
            hostname = host,
            port = port,
            sessionHostKeyProvider = { sess.hostKey },
            onHostKey = onHostKey,
        )
        if (repo.caCount == 0 && onHostKey == null) return null
        sess.setHostKeyRepository(repo)
        if (repo.caCount > 0) {
            diag("host-CA verification active: ${repo.caCount} trusted CA(s)")
        }
        return repo
    }

    /**
     * The host key for TOFU verification, or null when the host was verified
     * by a trusted CA-signed host certificate and TOFU is unnecessary.
     *
     * The null reading is deliberately narrow: the only JSch code path that
     * completes a connect without setting the session's host key is
     * Session.checkHost returning early after
     * OpenSshCertificateHostKeyVerifier validated the presented certificate
     * (signature, validity window, principals, revocation) against an
     * `@cert-authority` entry served by [TrustedCaHostKeyRepository]. That
     * reading is only trusted when our repository was actually installed and
     * its TOFU check() went unconsulted; any other missing-host-key state is
     * unexpected and fails closed.
     */
    private fun extractHostKey(
        sess: Session,
        host: String,
        port: Int,
        caRepo: TrustedCaHostKeyRepository? = null,
    ): KnownHostEntry? {
        val hk = sess.hostKey
        if (hk == null) {
            if (caRepo != null && caRepo.caCount > 0 && !caRepo.checkConsulted) {
                diag("host $host:$port verified by trusted host CA — skipping TOFU")
                hostVerifiedByCa = true
                return null
            }
            throw JSchException(
                "No host key available after connect to $host:$port (not CA-verified) — failing closed")
        }
        return KnownHostEntry(
            hostname = host,
            port = port,
            keyType = hk.type,
            // JSch HostKey.getKey() returns the base64-encoded public key
            publicKeyBase64 = hk.key,
        )
    }

    /**
     * Nullable variant used when we can't be sure KEX completed — e.g. called
     * from the catch block after a failed [Session.connect]. JSch exposes
     * [Session.getHostKey] only after the KEX init response arrives, so a
     * null return here means the failure happened earlier in the handshake
     * (connect refused, bad version, KEX alg mismatch, etc.) and there is no
     * host key for the caller to verify.
     */
    private fun tryExtractHostKey(sess: Session, host: String, port: Int): KnownHostEntry? {
        return try {
            val hk = sess.hostKey ?: return null
            KnownHostEntry(
                hostname = host,
                port = port,
                keyType = hk.type,
                publicKeyBase64 = hk.key,
            )
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Set up local port forwarding (ssh -L).
     * Returns the actual bound port (useful if bindPort is 0 for ephemeral).
     */
    override fun setPortForwardingL(bindAddress: String, localPort: Int, remoteHost: String, remotePort: Int): Int {
        val sess = session ?: throw IllegalStateException("Not connected")
        return sess.setPortForwardingL(bindAddress, localPort, remoteHost, remotePort)
    }

    /**
     * Set up remote port forwarding (ssh -R).
     */
    override fun setPortForwardingR(bindAddress: String, remotePort: Int, localHost: String, localPort: Int) {
        val sess = session ?: throw IllegalStateException("Not connected")
        sess.setPortForwardingR(bindAddress, remotePort, localHost, localPort)
    }

    /**
     * Remove a local port forward.
     */
    override fun delPortForwardingL(bindAddress: String, localPort: Int) {
        val sess = session ?: throw IllegalStateException("Not connected")
        sess.delPortForwardingL(bindAddress, localPort)
    }

    /**
     * Remove a remote port forward.
     */
    override fun delPortForwardingR(remotePort: Int) {
        val sess = session ?: throw IllegalStateException("Not connected")
        sess.delPortForwardingR(remotePort)
    }

    // --- Dynamic (SOCKS5) port forwarding (ssh -D) ---

    /** Active dynamic forwards keyed by (bindAddress, bindPort). */
    private val dynamicForwards = mutableMapOf<Pair<String, Int>, DynamicForwardServer>()

    /**
     * Start a SOCKS5 proxy server on the given local address/port. Each
     * accepted connection is tunneled through an SSH `direct-tcpip` channel.
     * Returns the port actually bound (useful if bindPort is 0).
     */
    override fun setPortForwardingDynamic(bindAddress: String, bindPort: Int): Int {
        val sess = session ?: throw IllegalStateException("Not connected")
        val server = DynamicForwardServer(sess, bindAddress, bindPort)
        val actualPort = server.start()
        synchronized(dynamicForwards) {
            // Key by the originally requested port so removal is deterministic;
            // store under both keys if 0 was requested
            dynamicForwards[bindAddress to actualPort] = server
            if (bindPort == 0) {
                dynamicForwards[bindAddress to 0] = server
            }
        }
        return actualPort
    }

    /** Stop a dynamic forward previously started with [setPortForwardingDynamic]. */
    override fun delPortForwardingDynamic(bindAddress: String, bindPort: Int) {
        synchronized(dynamicForwards) {
            val server = dynamicForwards.remove(bindAddress to bindPort)
            if (server != null) {
                // Also remove any alias entry
                dynamicForwards.entries.removeAll { it.value === server }
                try { server.close() } catch (_: Exception) {}
            }
        }
    }

    /**
     * Disconnect the current session and clear loaded identities.
     */
    override fun disconnect() {
        // Close any dynamic forward servers before tearing down the session
        synchronized(dynamicForwards) {
            dynamicForwards.values.toSet().forEach {
                try { it.close() } catch (_: Exception) {}
            }
            dynamicForwards.clear()
        }
        connectingSession?.let { runCatching { it.disconnect() } }
        connectingSession = null
        session?.disconnect()
        session = null
        agentForwardingEnabled = false
        jsch.removeAllIdentity()
    }

    override fun close() = disconnect()

    companion object {
        /**
         * Socket read timeout (5 minutes) applied during `Session.connect`
         * when an `SSH_MSG_USERAUTH_BANNER` contains an `http://` or `https://`
         * URL (e.g. Tailscale SSH `check` mode), giving the user time to open
         * the browser and complete authentication (#781).
         */
        internal const val AUTH_BANNER_URL_TIMEOUT_MS = 300_000

        /** No-op, kept for API compatibility. DNS is resolved fresh on each connection. */
        fun clearDnsCache() { }

        /**
         * Fetch a server's host key by running the SSH handshake through KEX
         * and abandoning at auth — an in-process ssh-keyscan (#376 host
         * rediscovery). "none" auth keeps the exchange short; JSch exposes the
         * key once KEX completes, so the expected auth failure still yields
         * it. Null when the host is unreachable or the handshake died before
         * KEX (refused, not an SSH server, algorithm mismatch).
         */
        fun keyScan(host: String, port: Int, timeoutMs: Int = 4_000): KnownHostEntry? = try {
            val sess = JSch().getSession("haven-keyscan", host, port)
            sess.setConfig("StrictHostKeyChecking", "no")
            sess.setConfig("PreferredAuthentications", "none")
            try {
                sess.connect(timeoutMs)
            } catch (_: JSchException) {
                // Expected: auth fails after KEX; the host key is already set.
            }
            val hk = try { sess.hostKey } catch (_: Throwable) { null }
            runCatching { sess.disconnect() }
            hk?.let {
                KnownHostEntry(hostname = host, port = port, keyType = it.type, publicKeyBase64 = it.key)
            }
        } catch (_: Exception) {
            null
        }

        /**
         * Whether the "Any hardware key" up-front detection prompt
         * ([FidoAuthenticator.detectPresentSkKey], used for a pool of >1
         * enrolled hardware keys) should be SKIPPED because a higher-priority
         * software key precedes the pool in the ordered auth list [flat].
         *
         * Without this the "present your key" prompt fired during connect
         * *setup* even when the hardware key was a secondary fallback behind a
         * software key that would have authenticated on its own — so the
         * hardware key appeared to be "chosen ahead of" the primary. When
         * deferred, the pool keys are still registered as identities (offered
         * only if the software key fails, first server-trusted one winning).
         * Detection is kept when the pool IS the first publickey (no software
         * key before it), preserving the #237 either-of touch UX.
         *
         * A preceding [Password] doesn't count: publickey is always offered
         * before password, so the pool is still the first publickey tried.
         */
        internal fun anyHardwareKeyDetectionShouldDefer(
            flat: List<ConnectionConfig.AuthMethod>,
        ): Boolean {
            val firstFido = flat.indexOfFirst { it is ConnectionConfig.AuthMethod.FidoKey }
            if (firstFido < 0) return false
            return flat.take(firstFido).any {
                it is ConnectionConfig.AuthMethod.PrivateKey ||
                    it is ConnectionConfig.AuthMethod.PrivateKeys
            }
        }

        /**
         * Resolve a hostname to an IP address string.
         * For .local hostnames, tries a direct mDNS query first (fast, ~50-100ms)
         * before falling back to the system resolver.
         * Resolved fresh each time — no application-level caching — so network
         * changes (e.g. switching between local and remote DNS) take effect
         * without restarting the app.
         */
        fun resolveHost(
            hostname: String,
            family: ConnectionConfig.AddressFamily = ConnectionConfig.AddressFamily.AUTO,
            port: Int = 0,
            familyNote: String? = null,
        ): String {
            // IPv4 literal — skip resolution. With family=IPV6_ONLY this is a
            // user choice to override their own preference; pass it through
            // and let JSch surface any failure naturally.
            if (hostname.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))) return hostname

            // .onion addresses must not be resolved locally — they require a SOCKS proxy
            if (hostname.endsWith(".onion")) return hostname

            val ip = if (hostname.endsWith(".local") || hostname.endsWith(".local.")) {
                resolveMdns(hostname) ?: resolveSystem(hostname, family, port)
            } else {
                resolveSystem(hostname, family, port)
            }

            if (ip != null) return ip

            val why = familyNote ?: when (family) {
                ConnectionConfig.AddressFamily.IPV4_ONLY ->
                    " (no A record / IPv4 address found, IPv4-only enabled)"
                ConnectionConfig.AddressFamily.IPV6_ONLY ->
                    " (no AAAA record / IPv6 address found, IPv6-only enabled)"
                ConnectionConfig.AddressFamily.AUTO,
                ConnectionConfig.AddressFamily.IPV6_PREFERRED,
                ConnectionConfig.AddressFamily.IPV4_PREFERRED -> ""
            }
            throw java.net.UnknownHostException("Could not resolve hostname: $hostname$why")
        }

        private fun resolveSystem(
            hostname: String,
            family: ConnectionConfig.AddressFamily = ConnectionConfig.AddressFamily.AUTO,
            port: Int = 0,
        ): String? {
            val addresses = try {
                // InetAddress.getAllByName has no timeout — run it in a thread with a
                // deadline. Only the DNS lookup runs under the deadline; the AUTO
                // reachability probes below run outside it (they have their own
                // per-address budget and would otherwise eat the DNS allowance).
                val future = java.util.concurrent.CompletableFuture.supplyAsync {
                    InetAddress.getAllByName(hostname).toList()
                }
                future.get(5, java.util.concurrent.TimeUnit.SECONDS)
            } catch (e: java.util.concurrent.TimeoutException) {
                Log.w(TAG, "DNS resolve timed out for ${LogRedact.of(hostname)}")
                return null
            } catch (e: Exception) {
                val cause = if (e is java.util.concurrent.ExecutionException) e.cause ?: e else e
                Log.w(TAG, "System DNS resolve failed for ${LogRedact.of(hostname)}", cause)
                return null
            }
            return when (family) {
                ConnectionConfig.AddressFamily.IPV4_ONLY ->
                    addresses.firstOrNull { it is java.net.Inet4Address }?.hostAddress
                ConnectionConfig.AddressFamily.IPV6_ONLY ->
                    addresses.firstOrNull { it is java.net.Inet6Address }?.hostAddress
                ConnectionConfig.AddressFamily.AUTO ->
                    selectAutoAddress(addresses) { addr -> probeTcp(addr, port) }?.hostAddress
                // Prefer-not-force (#855): order the preferred family first, then
                // run the same reachability selection as AUTO, so a preferred but
                // unreachable address falls back to the other family.
                ConnectionConfig.AddressFamily.IPV6_PREFERRED ->
                    selectPreferredAddress(addresses, preferIpv6 = true) { addr -> probeTcp(addr, port) }?.hostAddress
                ConnectionConfig.AddressFamily.IPV4_PREFERRED ->
                    selectPreferredAddress(addresses, preferIpv6 = false) { addr -> probeTcp(addr, port) }?.hostAddress
            }
        }

        /**
         * Pick the address to hand to the SSH engine when the family is AUTO (#566).
         *
         * The resolver's answer can hold several addresses; historically only the
         * first was used, so a dead AAAA record on a dual-stack network (or a stale
         * entry in a round-robin A set) timed out the whole connection even though a
         * working address sat in the same answer. Serial fallback in resolver order
         * (the platform already sorts per RFC 6724): the first address that answers
         * a TCP handshake wins. A single-address answer is returned without probing,
         * and if nothing answers the first address is returned so the SSH engine
         * produces its natural connect error instead of a misleading DNS one.
         */
        internal fun selectAutoAddress(
            candidates: List<InetAddress>,
            probe: (InetAddress) -> Boolean,
        ): InetAddress? {
            if (candidates.size <= 1) return candidates.firstOrNull()
            candidates.take(MAX_PROBED_ADDRESSES).forEach { addr ->
                if (probe(addr)) return addr
            }
            Log.w(TAG, "No address answered a connect probe; falling back to the first")
            return candidates.first()
        }

        /**
         * Prefer-not-force address selection (#855). Stably orders the preferred
         * family first (preserving DNS order within each family), then runs the
         * same reachability selection as [selectAutoAddress]: a preferred but
         * unreachable address falls back to a reachable one of the other family.
         */
        internal fun selectPreferredAddress(
            candidates: List<InetAddress>,
            preferIpv6: Boolean,
            probe: (InetAddress) -> Boolean,
        ): InetAddress? {
            val ordered = candidates.sortedByDescending {
                if (preferIpv6) it is java.net.Inet6Address else it is java.net.Inet4Address
            }
            return selectAutoAddress(ordered, probe)
        }

        /** Can this address complete a TCP handshake on [port] within the budget? */
        internal fun probeTcp(
            addr: InetAddress,
            port: Int,
            timeoutMs: Int = PROBE_TIMEOUT_MS,
        ): Boolean {
            if (port !in 1..65535) return true // no port to probe with — accept as-is
            return try {
                java.net.Socket().use {
                    it.connect(java.net.InetSocketAddress(addr, port), timeoutMs)
                    true
                }
            } catch (e: Exception) {
                false
            }
        }

        private const val MAX_PROBED_ADDRESSES = 4
        private const val PROBE_TIMEOUT_MS = 1500

        /**
         * Direct mDNS query for .local hostnames.
         * Sends a unicast-response mDNS query to 224.0.0.251:5353 and parses
         * the A record from the response. Timeout 1.5s (vs ~4s system fallback).
         */
        private fun resolveMdns(hostname: String): String? {
            val name = hostname.removeSuffix(".")
            return try {
                val query = buildMdnsQuery(name)
                val socket = DatagramSocket()
                socket.soTimeout = 1500
                try {
                    val mdnsAddr = InetAddress.getByName("224.0.0.251")
                    socket.send(DatagramPacket(query, query.size, mdnsAddr, 5353))
                    val buf = ByteArray(512)
                    val resp = DatagramPacket(buf, buf.size)
                    socket.receive(resp)
                    parseMdnsARecord(buf, resp.length)
                } finally {
                    socket.close()
                }
            } catch (e: Exception) {
                Log.d(TAG, "mDNS resolve failed for ${LogRedact.of(hostname)}: ${e.message}")
                null
            }
        }

        /**
         * Build a minimal DNS query packet for an A record.
         * Transaction ID = 0, QR=0 (query), QDCOUNT=1, one question for [name] type A class IN.
         */
        private fun buildMdnsQuery(name: String): ByteArray {
            val buf = ByteBuffer.allocate(256)
            // Header: ID=0, flags=0, QDCOUNT=1
            buf.putShort(0) // ID
            buf.putShort(0) // Flags (standard query)
            buf.putShort(1) // QDCOUNT
            buf.putShort(0) // ANCOUNT
            buf.putShort(0) // NSCOUNT
            buf.putShort(0) // ARCOUNT
            // Question: name labels
            for (label in name.split('.')) {
                buf.put(label.length.toByte())
                buf.put(label.toByteArray(Charsets.US_ASCII))
            }
            buf.put(0.toByte()) // terminator
            buf.putShort(1) // QTYPE = A
            buf.putShort(1) // QCLASS = IN
            return buf.array().copyOf(buf.position())
        }

        /**
         * Parse an mDNS response and extract the first A record (IPv4 address).
         */
        private fun parseMdnsARecord(data: ByteArray, length: Int): String? {
            if (length < 12) return null
            val buf = ByteBuffer.wrap(data, 0, length)
            buf.position(2) // skip ID
            buf.short // flags
            val qdCount = buf.short.toInt() and 0xFFFF
            val anCount = buf.short.toInt() and 0xFFFF
            buf.short // nscount
            buf.short // arcount

            // Skip questions
            repeat(qdCount) {
                skipDnsName(buf)
                if (buf.remaining() < 4) return null
                buf.short // qtype
                buf.short // qclass
            }

            // Parse answers
            repeat(anCount) {
                skipDnsName(buf)
                if (buf.remaining() < 10) return null
                val type = buf.short.toInt() and 0xFFFF
                buf.short // class
                buf.int   // TTL
                val rdLength = buf.short.toInt() and 0xFFFF
                if (type == 1 && rdLength == 4 && buf.remaining() >= 4) {
                    // A record — 4 bytes IPv4
                    val a = buf.get().toInt() and 0xFF
                    val b = buf.get().toInt() and 0xFF
                    val c = buf.get().toInt() and 0xFF
                    val d = buf.get().toInt() and 0xFF
                    return "$a.$b.$c.$d"
                }
                if (buf.remaining() >= rdLength) {
                    buf.position(buf.position() + rdLength)
                } else return null
            }
            return null
        }

        private fun captureNegotiatedCrypto(sess: Session): SshNegotiatedCrypto =
            SshNegotiatedCrypto(
                kexAlgorithm = runCatching { sess.kexAlgorithm }.getOrNull(),
                hostKeyAlgorithm = runCatching { sess.serverHostKeyAlgorithm }.getOrNull(),
                cipherC2s = runCatching { sess.cipherAlgorithmC2S }.getOrNull(),
                cipherS2c = runCatching { sess.cipherAlgorithmS2C }.getOrNull(),
                macC2s = runCatching { sess.macAlgorithmC2S }.getOrNull(),
                macS2c = runCatching { sess.macAlgorithmS2C }.getOrNull(),
                strictKex = runCatching { sess.isStrictKex }.getOrDefault(false),
                serverVersion = runCatching { sess.serverVersion }.getOrNull(),
            )

        private fun skipDnsName(buf: ByteBuffer) {
            while (buf.hasRemaining()) {
                val len = buf.get().toInt() and 0xFF
                if (len == 0) break
                if (len and 0xC0 == 0xC0) {
                    // Compression pointer — one more byte
                    if (buf.hasRemaining()) buf.get()
                    break
                }
                if (buf.remaining() >= len) {
                    buf.position(buf.position() + len)
                } else break
            }
        }
    }
}
