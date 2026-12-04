package sh.haven.core.ssh

data class ConnectionConfig(
    val host: String,
    val port: Int = 22,
    val username: String,
    val authMethod: AuthMethod = AuthMethod.Password(""),
    val sshOptions: Map<String, String> = emptyMap(),
    /** Enable SSH agent forwarding (OpenSSH `ForwardAgent`). */
    val forwardAgent: Boolean = false,
    /**
     * Profile name shown when a forwarded agent key asks for confirmation
     * (see [AgentSignConfirmation]). Null shows only user@host.
     */
    val displayName: String? = null,
    /** SSH exec request to send instead of opening an interactive shell. */
    val remoteCommand: String? = null,
    /** Whether the [remoteCommand] exec channel requests a terminal PTY. */
    val requestPty: Boolean = true,
    /**
     * Address-family preference (#137). [AddressFamily.AUTO] keeps the
     * dual-stack default; [AddressFamily.IPV4_ONLY] skips AAAA records
     * (broken-IPv6 networks); [AddressFamily.IPV6_ONLY] skips A records
     * (rarer, but real — broken-IPv4 paths exist too).
     */
    val addressFamily: AddressFamily = AddressFamily.AUTO,
    /**
     * Local address to bind the outgoing socket to — ssh -b (#636). A literal
     * IP pins multi-homed hosts to one interface; a hostname is resolved
     * first. Direct connections only: with a proxy or jump host, the far end
     * dials the target, so the engines refuse instead of binding the wrong
     * hop. Null keeps the system-chosen source address.
     */
    val bindAddress: String? = null,
    /**
     * Keys to expose via the forwarded agent channel. Only consulted when
     * [forwardAgent] is true. JSch's ChannelAgentForwarding silently skips
     * identities whose `isEncrypted()` returns true, so a passphrase-protected
     * key MUST carry its passphrase — JSch then decrypts it at addIdentity
     * time and the identity becomes forwardable (#377). Encrypted keys with
     * no available passphrase must be excluded by the caller.
     */
    val agentIdentities: List<AgentIdentity> = emptyList(),
    /**
     * Per-profile reconnect policy (#150). Defaults preserve the prior
     * always-on / 5-attempt-cap / honour-network-flip behaviour, so
     * existing call sites that don't supply a policy keep working.
     */
    val reconnectPolicy: ReconnectPolicy = ReconnectPolicy(),
) {
    init {
        require(host.isNotBlank()) { "Host must not be blank" }
        require(port in 1..65535) { "Port must be 1-65535, got $port" }
        require(username.isNotBlank()) { "Username must not be blank" }
    }

    enum class AddressFamily {
        AUTO,
        IPV4_ONLY,
        IPV6_ONLY,

        /** Prefer IPv6 but fall back to IPv4 if no IPv6 address is reachable (#855). */
        IPV6_PREFERRED,

        /** Prefer IPv4 but fall back to IPv6 if no IPv4 address is reachable (#855). */
        IPV4_PREFERRED,
    }

    /**
     * One key exposed over the forwarded agent channel.
     *
     * @param keyBytes For an unencrypted key: PEM the JSch parser accepts.
     *   For a passphrase-protected key: the ORIGINAL encrypted container
     *   (PEM/OpenSSH) exactly as stored — same contract as the auth path.
     * @param passphrase UTF-8 passphrase for an encrypted key; null for an
     *   unencrypted one. JSch decrypts at add time, so the plaintext key
     *   never round-trips through Haven's own memory.
     */
    data class AgentIdentity(
        val label: String,
        val keyBytes: ByteArray,
        val passphrase: ByteArray? = null,
        /**
         * #602: serialized SkKeyData handle for a FIDO2/SK key (the value
         * `SshKey.privateKeyBytes` holds for `sk-*` key types). Non-null means
         * [keyBytes] is NOT key material — the agent registers a hardware-
         * backed FidoIdentity instead of handing raw bytes to JSch, and each
         * signature from the remote prompts for a touch on the phone.
         */
        val skKeyData: ByteArray? = null,
        /**
         * Security-chip key (Android Keystore): non-null means the agent
         * registers a [KeystoreSshIdentity] — [keyBytes] is empty and
         * ignored, every forwarded sign request runs the biometric ceremony
         * on this phone, and a declined/failed ceremony answers the remote
         * with SSH_AGENT_FAILURE instead of killing the session
         * ([AgentSafeIdentity]).
         */
        val hardwareAlias: String? = null,
        /** Public line for [hardwareAlias] keys — the only material they have. */
        val hardwarePublicKeyOpenSsh: String? = null,
        /** Optional CA certificate pairing the SK key (#133-style cert path). */
        val certBytes: ByteArray? = null,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is AgentIdentity) return false
            return label == other.label &&
                keyBytes.contentEquals(other.keyBytes) &&
                (passphrase ?: ByteArray(0)).contentEquals(other.passphrase ?: ByteArray(0)) &&
                (skKeyData ?: ByteArray(0)).contentEquals(other.skKeyData ?: ByteArray(0)) &&
                hardwareAlias == other.hardwareAlias &&
                hardwarePublicKeyOpenSsh == other.hardwarePublicKeyOpenSsh &&
                (certBytes ?: ByteArray(0)).contentEquals(other.certBytes ?: ByteArray(0))
        }

        override fun hashCode(): Int {
            var result = label.hashCode()
            result = 31 * result + keyBytes.contentHashCode()
            result = 31 * result + (passphrase?.contentHashCode() ?: 0)
            result = 31 * result + (skKeyData?.contentHashCode() ?: 0)
            result = 31 * result + (hardwareAlias?.hashCode() ?: 0)
            result = 31 * result + (hardwarePublicKeyOpenSsh?.hashCode() ?: 0)
            result = 31 * result + (certBytes?.contentHashCode() ?: 0)
            return result
        }

        fun deepCopy(): AgentIdentity = copy(
            keyBytes = keyBytes.copyOf(),
            passphrase = passphrase?.copyOf(),
            skKeyData = skKeyData?.copyOf(),
            certBytes = certBytes?.copyOf(),
        )
    }

    /**
     * @param autoReconnect Whether to fire the backoff loop at all when
     *   a transport drops. False = the session goes straight to
     *   DISCONNECTED.
     * @param maxAttempts Cap on the backoff loop. 0 means unlimited
     *   (useful for tunnel-only profiles holding port forwards).
     * @param onNetworkChange Whether the NetworkMonitor-driven
     *   "WiFi/cellular/VPN flip" path should also trigger a reconnect.
     *   Independent of [autoReconnect] so users can opt into one
     *   without the other.
     */
    data class ReconnectPolicy(
        val autoReconnect: Boolean = true,
        val maxAttempts: Int = 5,
        val onNetworkChange: Boolean = true,
    )

    sealed interface AuthMethod {
        /**
         * True if a FIDO2 SK key appears anywhere in this method, including
         * inside a [Multi] chain. A profile that lists several security keys
         * is a `Multi([FidoKey, …])`, so a plain `is FidoKey` check misses it
         * and the auth-failure UX wrongly offers a password fallback even when
         * the server is publickey-only (#237).
         */
        fun containsFidoKey(): Boolean = when (this) {
            is FidoKey -> true
            is Multi -> methods.any { it.containsFidoKey() }
            else -> false
        }

        /**
         * Deep-copy all mutable credential arrays (`password`, `keyBytes`,
         * `passphrase`, `certificateBytes`, nested [Multi] / [PrivateKeys]
         * entries) so tearing down one session and zeroing its auth material
         * cannot corrupt another session sharing the same profile (#764).
         */
        fun deepCopy(): AuthMethod = when (this) {
            is Password -> Password(password.copyOf())
            is PrivateKey -> copy(
                keyBytes = keyBytes.copyOf(),
                passphrase = passphrase.copyOf(),
                certificateBytes = certificateBytes?.copyOf(),
            )
            is PrivateKeys -> PrivateKeys(
                keys.map { entry ->
                    entry.copy(
                        keyBytes = entry.keyBytes.copyOf(),
                        certificateBytes = entry.certificateBytes?.copyOf(),
                        passphrase = entry.passphrase?.copyOf(),
                    )
                },
            )
            is Multi -> Multi(methods.map { it.deepCopy() })
            is ProviderKey -> copy(keyData = keyData.copyOf())
            is FidoKey -> copy(skKeyData = skKeyData.copyOf(), certBytes = certBytes?.copyOf())
            is HardwareKey -> copy(certBytes = certBytes?.copyOf())
        }

        /** Zero out in-memory secret material (`password`, `keyBytes`, `passphrase`). */
        fun clearSensitiveMaterial() {
            when (this) {
                is Password -> clear()
                is PrivateKey -> {
                    keyBytes.fill(0)
                    clear()
                }
                is PrivateKeys -> keys.forEach { entry ->
                    entry.keyBytes.fill(0)
                    entry.passphrase?.fill(0)
                }
                is Multi -> methods.forEach { it.clearSensitiveMaterial() }
                is ProviderKey, is FidoKey, is HardwareKey -> {}
            }
        }

        /**
         * Several auth methods presented together in one connect attempt,
         * in [methods] order, so a server requiring a multi-factor chain
         * (e.g. `AuthenticationMethods publickey,password`) can complete it
         * — JSch registers every credential and the server drives the
         * partial-success sequence. Keyboard-interactive is always
         * available via the prompter, so it needn't appear here. Nesting a
         * [Multi] inside [methods] is flattened on apply. (#166)
         */
        data class Multi(val methods: List<AuthMethod>) : AuthMethod

        /** Password auth. Use [clear] to zero the password from memory after authentication. */
        class Password(val password: CharArray) : AuthMethod {
            constructor(passwordString: String) : this(passwordString.toCharArray())
            fun clear() { password.fill('\u0000') }
        }
        /**
         * Private-key auth. The passphrase is held as a [CharArray] so it
         * can be zeroed via [clear] after the SSH session has consumed it
         * — `String` would intern/move the value out of reach. Use the
         * String secondary constructor only at boundaries you don't
         * control (UI text fields).
         */
        data class PrivateKey(
            val keyBytes: ByteArray,
            val passphrase: CharArray = CharArray(0),
            /**
             * Optional OpenSSH certificate bytes (raw `id_xxx-cert.pub`
             * content) to pair with [keyBytes] for cert-based SSH auth
             * (#133 phase 1). When non-null, [SshClient] uses
             * `OpenSshCertificateAwareIdentityFile.newInstance` so the
             * server validates against the CA signature alongside the
             * public key.
             */
            val certificateBytes: ByteArray? = null,
        ) : AuthMethod {
            constructor(keyBytes: ByteArray, passphrase: String) :
                this(keyBytes, passphrase.toCharArray())

            fun clear() { passphrase.fill('\u0000') }

            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (other !is PrivateKey) return false
                return keyBytes.contentEquals(other.keyBytes) &&
                    passphrase.contentEquals(other.passphrase) &&
                    (certificateBytes?.contentEquals(other.certificateBytes ?: byteArrayOf())
                        ?: (other.certificateBytes == null))
            }
            override fun hashCode(): Int =
                keyBytes.contentHashCode() * 31 +
                    passphrase.contentHashCode() * 17 +
                    (certificateBytes?.contentHashCode() ?: 0)
        }
        /**
         * "Try every stored key" bundle used when no explicit key is
         * assigned to a profile. Each [KeyEntry] may carry an optional
         * OpenSSH certificate — without it, a key destined for a CA-only
         * server (`TrustedUserCAKeys`, no `authorized_keys` entry) only
         * offers its bare public key and the server rejects it with
         * `Auth fail for methods 'publickey'`. (#185)
         */
        data class PrivateKeys(val keys: List<KeyEntry>) : AuthMethod {
            /** A single candidate key, with its optional CA certificate. */
            data class KeyEntry(
                val label: String,
                val keyBytes: ByteArray,
                val certificateBytes: ByteArray? = null,
                /**
                 * UTF-8 SSH passphrase for a passphrase-protected [keyBytes]
                 * (null = the key is unencrypted). Lets the "try any saved key"
                 * pool include an encrypted key whose passphrase is stored
                 * (#381), not just plaintext keys. Passed as JSch's addIdentity
                 * passphrase, so the key is decrypted at auth time.
                 */
                val passphrase: ByteArray? = null,
            ) {
                override fun equals(other: Any?): Boolean {
                    if (this === other) return true
                    if (other !is KeyEntry) return false
                    return label == other.label &&
                        keyBytes.contentEquals(other.keyBytes) &&
                        (certificateBytes?.contentEquals(other.certificateBytes ?: byteArrayOf())
                            ?: (other.certificateBytes == null)) &&
                        (passphrase?.contentEquals(other.passphrase ?: byteArrayOf())
                            ?: (other.passphrase == null))
                }
                override fun hashCode(): Int =
                    label.hashCode() * 31 +
                        keyBytes.contentHashCode() * 17 +
                        (certificateBytes?.contentHashCode() ?: 0) * 13 +
                        (passphrase?.contentHashCode() ?: 0)
            }
        }
        /**
         * A key held by another app — signing delegated over the SSH
         * Authentication API, usually to OpenKeychain and through it to an
         * OpenPGP authentication subkey, often on a hardware token (#487).
         *
         * [keyData] is a serialised
         * [sh.haven.core.ssh.openkeychain.OpenKeychainKeyData]: which app to
         * ask, which key, and the public half to offer. Structurally this is
         * [FidoKey] with a different signer at the far end — neither carries
         * a private key.
         */
        data class ProviderKey(
            val keyData: ByteArray,
            /** Key name, shown in the provider's unlock prompt context. */
            val keyLabel: String? = null,
        ) : AuthMethod {
            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (other !is ProviderKey) return false
                return keyData.contentEquals(other.keyData) && keyLabel == other.keyLabel
            }

            override fun hashCode(): Int = keyData.contentHashCode() * 31 + (keyLabel?.hashCode() ?: 0)
        }

        /**
         * FIDO2 SK key — signing delegated to hardware security key.
         * Optional [certBytes] (raw `id_xxx-cert.pub` content) pairs the
         * hardware-resident key with a CA-issued certificate so servers
         * with `TrustedUserCAKeys` accept the connection without the
         * sk-pubkey itself appearing in `authorized_keys`. The cert path
         * for sk-keys can't reuse JSch's `OpenSshCertificateAwareIdentityFile`
         * (that wrapper assumes a software [com.jcraft.jsch.IdentityFile]);
         * [SshClient] wraps the live [FidoIdentity] in
         * [CertificateWrappedIdentity] instead.
         */
        data class FidoKey(
            val skKeyData: ByteArray,
            val certBytes: ByteArray? = null,
            /** Profile key name, surfaced in the touch prompt so the user
             * presents the right key when several are listed (#237). */
            val keyLabel: String? = null,
            /**
             * True when this key belongs to an "Any hardware key" either-of
             * pool — [SshClient] detects the presented key and offers only it.
             * False (pinned / explicitly listed) ⇒ offer it unconditionally, so
             * a chain of several required keys can satisfy a multi-key server.
             * Not part of [equals]/[hashCode] — it's a routing flag, not identity.
             */
            val anyOf: Boolean = false,
        ) : AuthMethod {
            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (other !is FidoKey) return false
                return skKeyData.contentEquals(other.skKeyData) &&
                    (certBytes?.contentEquals(other.certBytes ?: byteArrayOf())
                        ?: (other.certBytes == null))
            }
            override fun hashCode(): Int =
                skKeyData.contentHashCode() * 31 + (certBytes?.contentHashCode() ?: 0)
        }

        /**
         * Security-chip key — the private half lives in this device's
         * AndroidKeyStore under [alias] and never exists as bytes.
         * Structurally the same idea as [FidoKey]/[ProviderKey]: a handle to
         * a signer that isn't in this process. [SshClient] turns it into a
         * [KeystoreSshIdentity], and every signature runs the per-op
         * BIOMETRIC_STRONG ceremony on this phone (the prompt only fires when
         * the server actually accepts this key's offer).
         *
         * @param publicKeyOpenSsh The entity's public line
         *   (`"ecdsa-sha2-nistp256 <base64> [comment]"`) verbatim — parsed
         *   and validated at identity-construction time.
         * @param fingerprintSha256 Prompt detail line, same convention as
         *   the software-key unlock prompt.
         * @param certBytes Optional OpenSSH certificate pairing the key with
         *   a CA (#133) — wrapped via [CertificateWrappedIdentity], same as
         *   sk-keys: JSch's cert-aware IdentityFile cannot wrap a live
         *   signer.
         */
        data class HardwareKey(
            val alias: String,
            val publicKeyOpenSsh: String,
            val fingerprintSha256: String = "",
            val keyLabel: String? = null,
            val certBytes: ByteArray? = null,
        ) : AuthMethod {
            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (other !is HardwareKey) return false
                return alias == other.alias &&
                    publicKeyOpenSsh == other.publicKeyOpenSsh &&
                    fingerprintSha256 == other.fingerprintSha256 &&
                    keyLabel == other.keyLabel &&
                    (certBytes?.contentEquals(other.certBytes ?: byteArrayOf())
                        ?: (other.certBytes == null))
            }
            override fun hashCode(): Int =
                alias.hashCode() * 31 + publicKeyOpenSsh.hashCode() * 17 +
                    fingerprintSha256.hashCode() * 13 + (keyLabel?.hashCode() ?: 0) * 7 +
                    (certBytes?.contentHashCode() ?: 0)
        }
    }

    enum class QuickConnectForwardType { LOCAL, REMOTE, DYNAMIC }

    data class QuickConnectForward(
        val type: QuickConnectForwardType,
        val bindAddress: String = "127.0.0.1",
        val bindPort: Int,
        val targetHost: String = "localhost",
        val targetPort: Int = 0,
    )

    data class QuickConnectCommand(
        val host: String,
        val port: Int = 22,
        val username: String = "",
        val forwards: List<QuickConnectForward> = emptyList(),
        val tunnelOnly: Boolean = false,
    )

    companion object {
        /**
         * Parse ssh_config-style option lines ("Key Value" or "Key=Value")
         * into a map. Lines starting with # are comments.
         */
        fun parseSshOptions(text: String?): Map<String, String> {
            if (text.isNullOrBlank()) return emptyMap()
            return text.lines()
                .map { it.trim() }
                .filter { it.isNotBlank() && !it.startsWith("#") }
                .mapNotNull { line ->
                    val sep = line.indexOfFirst { it == ' ' || it == '=' }
                    if (sep > 0) {
                        val key = line.substring(0, sep).trim()
                        val value = line.substring(sep + 1).trim()
                        if (key.isNotEmpty() && value.isNotEmpty()) key to value else null
                    } else null
                }
                .toMap()
        }

        private val DISALLOWED_QUICK_CONNECT_CHARS = charArrayOf(
            ';', '|', '&', '`', '$', '\'', '"', '\n', '\r', '/', '\\',
        )

        /**
         * Parse a quick-connect string or OpenSSH-style command (#919) such as:
         * - `user@host[:port]`
         * - `ssh -D [bind_address:]port [user@]host [-p ssh_port] [-N]`
         * - `ssh -L [bind_address:]port:host:hostport [user@]host`
         * - `ssh -R [bind_address:]port:host:hostport -l user host`
         *
         * Bare words without `user@`, leading `ssh`, or SSH flags return null so
         * plain search queries in the unified Connections filter bar never trigger
         * a false Direct Connect prompt.
         */
        fun parseQuickConnectCommand(input: String): QuickConnectCommand? {
            val trimmed = input.trim()
            if (trimmed.isBlank()) return null
            if (trimmed.any { it in DISALLOWED_QUICK_CONNECT_CHARS }) return null

            val tokens = trimmed.split(Regex("""\s+""")).filter { it.isNotEmpty() }
            if (tokens.isEmpty()) return null

            var index = 0
            var explicitSsh = false
            if (tokens[0].equals("ssh", ignoreCase = true)) {
                explicitSsh = true
                index = 1
            }

            var explicitPort: Int? = null
            var flagUsername: String? = null
            var tunnelOnly = false
            val forwards = mutableListOf<QuickConnectForward>()
            var destinationToken: String? = null

            fun nextToken(): String? = if (index < tokens.size) tokens[index++] else null

            while (index < tokens.size) {
                val token = tokens[index++]
                if (token.startsWith("-")) {
                    if (token == "-" || token.startsWith("--")) return null
                    explicitSsh = true
                    var pos = 1
                    while (pos < token.length) {
                        when (token[pos]) {
                            'N' -> {
                                tunnelOnly = true
                                pos++
                            }
                            'p' -> {
                                val raw = token.substring(pos + 1).ifEmpty { nextToken() ?: return null }
                                val parsed = raw.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                                explicitPort = parsed
                                break
                            }
                            'l' -> {
                                val raw = token.substring(pos + 1).ifEmpty { nextToken() ?: return null }
                                if (raw.isBlank() || raw.contains('@')) return null
                                flagUsername = raw
                                break
                            }
                            'D' -> {
                                val raw = token.substring(pos + 1).ifEmpty { nextToken() ?: return null }
                                val fwd = parseDynamicForwardSpec(raw) ?: return null
                                forwards += fwd
                                break
                            }
                            'L' -> {
                                val raw = token.substring(pos + 1).ifEmpty { nextToken() ?: return null }
                                val fwd = parseTunnelForwardSpec(raw, QuickConnectForwardType.LOCAL) ?: return null
                                forwards += fwd
                                break
                            }
                            'R' -> {
                                val raw = token.substring(pos + 1).ifEmpty { nextToken() ?: return null }
                                val fwd = parseTunnelForwardSpec(raw, QuickConnectForwardType.REMOTE) ?: return null
                                forwards += fwd
                                break
                            }
                            else -> return null
                        }
                    }
                } else {
                    if (destinationToken != null) return null
                    destinationToken = token
                }
            }

            val dest = destinationToken?.let { parseDestinationSpec(it) } ?: return null
            val username = dest.username.ifEmpty { flagUsername.orEmpty() }
            if (!explicitSsh && username.isBlank()) return null

            val port = explicitPort ?: dest.port ?: 22
            if (port !in 1..65535) return null

            return QuickConnectCommand(
                host = dest.host,
                port = port,
                username = username,
                forwards = forwards,
                tunnelOnly = tunnelOnly,
            )
        }

        /**
         * Parse a quick-connect string like "user@host:port" or "ssh -p 2222 user@host"
         * when a non-blank username is present. Returns null if the string doesn't match.
         */
        fun parseQuickConnect(input: String): ConnectionConfig? {
            val cmd = parseQuickConnectCommand(input) ?: return null
            if (cmd.username.isBlank()) return null
            return try {
                ConnectionConfig(host = cmd.host, port = cmd.port, username = cmd.username)
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        private data class DestinationParts(
            val username: String,
            val host: String,
            val port: Int?,
        )

        private fun parseDestinationSpec(token: String): DestinationParts? {
            val atIdx = token.lastIndexOf('@')
            val username = if (atIdx >= 0) {
                val u = token.substring(0, atIdx)
                if (u.isBlank()) return null
                u
            } else {
                ""
            }
            val hostPort = if (atIdx >= 0) token.substring(atIdx + 1) else token
            if (hostPort.isBlank()) return null

            val (host, port) = splitHostAndOptionalPort(hostPort) ?: return null
            if (host.isBlank() || host.startsWith("-")) return null
            return DestinationParts(username = username, host = host, port = port)
        }

        private fun splitHostAndOptionalPort(spec: String): Pair<String, Int?>? {
            if (spec.startsWith("[")) {
                val close = spec.indexOf(']')
                if (close <= 1) return null
                val host = spec.substring(1, close)
                val rest = spec.substring(close + 1)
                if (rest.isEmpty()) return host to null
                if (!rest.startsWith(":")) return null
                val port = rest.substring(1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                return host to port
            }
            val firstColon = spec.indexOf(':')
            val lastColon = spec.lastIndexOf(':')
            if (firstColon < 0) return spec to null
            if (firstColon != lastColon) return null
            val host = spec.substring(0, firstColon)
            val port = spec.substring(firstColon + 1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            return host to port
        }

        private fun normalizeBindAddress(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed == "*") return "0.0.0.0"
            if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                val inner = trimmed.substring(1, trimmed.length - 1)
                return inner.takeIf { it.isNotBlank() }
            }
            return trimmed
        }

        private fun parseDynamicForwardSpec(spec: String): QuickConnectForward? {
            val parts = splitForwardTokens(spec) ?: return null
            return when (parts.size) {
                1 -> {
                    val port = parts[0].toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                    QuickConnectForward(
                        type = QuickConnectForwardType.DYNAMIC,
                        bindAddress = "127.0.0.1",
                        bindPort = port,
                    )
                }
                2 -> {
                    val bind = normalizeBindAddress(parts[0]) ?: return null
                    val port = parts[1].toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                    QuickConnectForward(
                        type = QuickConnectForwardType.DYNAMIC,
                        bindAddress = bind,
                        bindPort = port,
                    )
                }
                else -> null
            }
        }

        private fun parseTunnelForwardSpec(
            spec: String,
            type: QuickConnectForwardType,
        ): QuickConnectForward? {
            val parts = splitForwardTokens(spec) ?: return null
            return when (parts.size) {
                3 -> {
                    val bindPort = parts[0].toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                    val targetHost = unwrapBracketedHost(parts[1]) ?: return null
                    val targetPort = parts[2].toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                    QuickConnectForward(
                        type = type,
                        bindAddress = "127.0.0.1",
                        bindPort = bindPort,
                        targetHost = targetHost,
                        targetPort = targetPort,
                    )
                }
                4 -> {
                    val bind = normalizeBindAddress(parts[0]) ?: return null
                    val bindPort = parts[1].toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                    val targetHost = unwrapBracketedHost(parts[2]) ?: return null
                    val targetPort = parts[3].toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                    QuickConnectForward(
                        type = type,
                        bindAddress = bind,
                        bindPort = bindPort,
                        targetHost = targetHost,
                        targetPort = targetPort,
                    )
                }
                else -> null
            }
        }

        private fun unwrapBracketedHost(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                return trimmed.substring(1, trimmed.length - 1).takeIf { it.isNotBlank() }
            }
            return trimmed
        }

        private fun splitForwardTokens(spec: String): List<String>? {
            if (spec.isBlank()) return null
            val out = mutableListOf<String>()
            val current = StringBuilder()
            var inBrackets = false
            for (ch in spec) {
                when (ch) {
                    '[' -> {
                        if (inBrackets) return null
                        inBrackets = true
                        current.append(ch)
                    }
                    ']' -> {
                        if (!inBrackets) return null
                        inBrackets = false
                        current.append(ch)
                    }
                    ':' -> {
                        if (inBrackets) {
                            current.append(ch)
                        } else {
                            out += current.toString()
                            current.setLength(0)
                        }
                    }
                    else -> current.append(ch)
                }
            }
            if (inBrackets) return null
            out += current.toString()
            return out
        }
    }
}
