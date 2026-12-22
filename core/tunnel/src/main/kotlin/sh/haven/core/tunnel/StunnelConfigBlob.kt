package sh.haven.core.tunnel

import org.json.JSONObject
import java.util.Base64

/**
 * Protocol spoken on the decrypted side of the remote `stunnel` server (#937).
 */
enum class StunnelUpstreamMode {
    /**
     * Remote `stunnel` terminates TLS into a SOCKS proxy (either `stunnel`'s
     * built-in `protocol = socks` or an external SOCKS5 daemon such as `dante`,
     * `microsocks`, or `3proxy`). Haven's local listener accepts both SOCKS4/5
     * and HTTP proxy (`CONNECT` + `GET http://...`) requests on the same port.
     */
    SOCKS5,

    /**
     * Remote `stunnel` terminates TLS into an HTTP proxy (such as `squid`,
     * `tinyproxy`, or `privoxy`). Haven's local listener accepts both HTTP
     * proxy and SOCKS5 `CONNECT` requests on the same port.
     */
    HTTP_PROXY,

    /**
     * Remote `stunnel` forwards decrypted bytes to a single fixed TCP backend
     * (for example `sshd` on `127.0.0.1:22`). Haven pipes raw TCP bytes straight
     * through TLS without proxy framing.
     */
    RAW_TCP,
    ;

    companion object {
        fun fromStorage(raw: String?): StunnelUpstreamMode =
            when (raw?.trim()?.uppercase()) {
                "HTTP_PROXY", "HTTP", "HTTP_CONNECT" -> HTTP_PROXY
                "RAW_TCP", "RAW", "TCP" -> RAW_TCP
                else -> SOCKS5
            }

        fun parseStrict(raw: String?): StunnelUpstreamMode? =
            when (raw?.trim()?.uppercase().orEmpty()) {
                "", "SOCKS5", "SOCKS" -> SOCKS5
                "HTTP_PROXY", "HTTP", "HTTP_CONNECT" -> HTTP_PROXY
                "RAW_TCP", "RAW", "TCP" -> RAW_TCP
                else -> null
            }
    }
}

/**
 * Server certificate verification mode for a client-mode `stunnel` tunnel (#937).
 */
enum class StunnelTrustMode {
    /** System trusted CAs + hostname verification (+ optional [StunnelConfigBlob.pinnedSha256]). */
    SYSTEM_CA,

    /**
     * User-supplied PEM certificate(s) in [StunnelConfigBlob.caPem] — accepts
     * both private/self-signed CA roots/intermediates and directly pasted
     * self-signed server leaf certificates (+ optional [StunnelConfigBlob.pinnedSha256]).
     */
    CUSTOM_CA,

    /**
     * Trust by SHA-256 certificate or SPKI fingerprint ([StunnelConfigBlob.pinnedSha256])
     * without requiring a CA chain.
     */
    PINNED_CERT,
    ;

    companion object {
        fun fromStorage(raw: String?): StunnelTrustMode =
            when (raw?.trim()?.uppercase()) {
                "CUSTOM_CA", "CA_PEM" -> CUSTOM_CA
                "PINNED_CERT", "PIN", "SHA256" -> PINNED_CERT
                else -> SYSTEM_CA
            }

        fun parseStrict(raw: String?): StunnelTrustMode? =
            when (raw?.trim()?.uppercase().orEmpty()) {
                "", "SYSTEM_CA", "SYSTEM" -> SYSTEM_CA
                "CUSTOM_CA", "CA_PEM" -> CUSTOM_CA
                "PINNED_CERT", "PIN", "SHA256" -> PINNED_CERT
                else -> null
            }
    }
}

/**
 * Client certificate (mTLS) authentication mode for a client-mode `stunnel`
 * tunnel (#954).
 */
enum class StunnelClientAuthMode {
    /** Do not present a client certificate (default). */
    NONE,

    /**
     * Present a private key + certificate chain stored in the Android system
     * `KeyChain` (selected via `KeyChain.choosePrivateKeyAlias` and referenced
     * by [StunnelConfigBlob.clientKeyChainAlias]).
     */
    KEYCHAIN,

    /**
     * Present an imported PKCS#12 (`.p12` / `.pfx`) bundle stored inside this
     * encrypted-at-rest [StunnelConfigBlob] ([StunnelConfigBlob.clientP12Base64]
     * + optional [StunnelConfigBlob.clientP12Password]).
     */
    PKCS12,
    ;

    companion object {
        fun fromStorage(raw: String?): StunnelClientAuthMode =
            when (raw?.trim()?.uppercase()) {
                "KEYCHAIN", "ANDROID_KEYCHAIN" -> KEYCHAIN
                "PKCS12", "P12", "PFX" -> PKCS12
                else -> NONE
            }

        fun parseStrict(raw: String?): StunnelClientAuthMode? =
            when (raw?.trim()?.uppercase().orEmpty()) {
                "", "NONE" -> NONE
                "KEYCHAIN", "ANDROID_KEYCHAIN" -> KEYCHAIN
                "PKCS12", "P12", "PFX" -> PKCS12
                else -> null
            }
    }
}

/**
 * Encrypted-at-rest JSON payload stored in
 * [sh.haven.core.data.db.entities.TunnelConfig.configText] for
 * [sh.haven.core.data.db.entities.TunnelConfigType.STUNNEL] (#937).
 *
 * Unknown JSON keys are ignored so future fields remain forward/backward
 * compatible without any Room schema migration.
 */
data class StunnelConfigBlob(
    val host: String,
    val port: Int = DEFAULT_PORT,
    /** Optional TLS SNI `server_name` override; defaults to [host] when blank and [host] is a DNS name. */
    val sni: String = "",
    /**
     * Optional server certificate hostname (`stunnel` `checkHost`) checked against the
     * certificate's X.509 SAN/CN when different from [sni] (for example when SNI is used
     * by server-side `stunnel` to route traffic to an internal virtual service).
     * Defaults to [sni] when set, otherwise [host].
     */
    val verifyHost: String = "",
    val upstreamMode: StunnelUpstreamMode = StunnelUpstreamMode.SOCKS5,
    /** Local loopback bind port (`0` = OS-assigned ephemeral port; `1..65535` = fixed port on `127.0.0.1`). */
    val localPort: Int = 0,
    val trustMode: StunnelTrustMode = StunnelTrustMode.SYSTEM_CA,
    /** PEM-encoded trusted CA or self-signed server certificate(s) when [trustMode] == [StunnelTrustMode.CUSTOM_CA]. */
    val caPem: String = "",
    /** Optional (or required for [StunnelTrustMode.PINNED_CERT]) normalized 64-hex X.509 SHA-256 or `pin-sha256:<base64>`. */
    val pinnedSha256: String = "",
    /** Check SAN/CN hostname in [StunnelTrustMode.CUSTOM_CA] mode (always true in [StunnelTrustMode.SYSTEM_CA]). */
    val verifyHostname: Boolean = true,
    /** Optional upstream SOCKS5 (RFC 1929) or HTTP Basic proxy username. */
    val proxyUsername: String = "",
    /** Optional upstream SOCKS5 (RFC 1929) or HTTP Basic proxy password. */
    val proxyPassword: String = "",
    /** Optional carrier tunnel id whose SOCKS5 listener carries outbound TLS sockets (#876). */
    val underlayTunnelId: String = "",
    /** Optional physical Android network (`WIFI`, `CELLULAR`, `ETHERNET`) for direct outbound TLS sockets (#876). */
    val underlayNetwork: String = "",
    /** Client certificate (mTLS) mode (#954). */
    val clientAuthMode: StunnelClientAuthMode = StunnelClientAuthMode.NONE,
    /** Selected Android `KeyChain` alias when [clientAuthMode] == [StunnelClientAuthMode.KEYCHAIN]. */
    val clientKeyChainAlias: String = "",
    /** Base64-encoded PKCS#12 (`.p12`/`.pfx`) bytes when [clientAuthMode] == [StunnelClientAuthMode.PKCS12]. */
    val clientP12Base64: String = "",
    /** Optional password for [clientP12Base64] (stored inside the Tink-encrypted tunnel blob). */
    val clientP12Password: String = "",
) {
    /**
     * TLS `server_name` (SNI) value to send in `ClientHello`, or `""` when connecting
     * to a bare IP literal with no custom [sni] configured (RFC 6066 forbids IP literals in SNI).
     */
    fun effectiveSniHost(): String {
        val explicit = sni.trim()
        if (explicit.isNotEmpty()) return explicit
        val cleanHost = host.trim().removeSurrounding("[", "]")
        return if (cleanHost.isNotEmpty() && !isIpLiteral(cleanHost)) cleanHost else ""
    }

    /**
     * Hostname or IP literal checked by X.509 SAN/CN endpoint identification:
     * prefers explicit [verifyHost] (`stunnel` `checkHost`), then [sni], falling
     * back to [host].
     */
    fun effectiveVerifyHost(): String {
        val explicitVerify = verifyHost.trim().removeSurrounding("[", "]")
        if (explicitVerify.isNotEmpty()) return explicitVerify
        val explicitSni = sni.trim()
        if (explicitSni.isNotEmpty()) return explicitSni
        return host.trim().removeSurrounding("[", "]")
    }

    fun encode(): ByteArray {
        val json = JSONObject().apply {
            put("host", host.trim().removeSurrounding("[", "]"))
            put("port", port)
            if (sni.isNotBlank()) put("sni", sni.trim())
            if (verifyHost.isNotBlank()) put("verifyHost", verifyHost.trim().removeSurrounding("[", "]"))
            put("upstreamMode", upstreamMode.name)
            if (localPort > 0) put("localPort", localPort)
            put("trustMode", trustMode.name)
            if (caPem.isNotBlank()) put("caPem", caPem.trim())
            if (pinnedSha256.isNotBlank()) put("pinnedSha256", pinnedSha256.trim())
            if (!verifyHostname) put("verifyHostname", false)
            if (proxyUsername.isNotBlank()) put("proxyUsername", proxyUsername.trim())
            if (proxyPassword.isNotEmpty()) put("proxyPassword", proxyPassword)
            if (underlayTunnelId.isNotBlank()) put("underlayTunnelId", underlayTunnelId.trim())
            if (underlayNetwork.isNotBlank()) put("underlayNetwork", underlayNetwork.trim())
            if (clientAuthMode != StunnelClientAuthMode.NONE) {
                put("clientAuthMode", clientAuthMode.name)
                if (clientAuthMode == StunnelClientAuthMode.KEYCHAIN && clientKeyChainAlias.isNotBlank()) {
                    put("clientKeyChainAlias", clientKeyChainAlias.trim())
                }
                if (clientAuthMode == StunnelClientAuthMode.PKCS12 && clientP12Base64.isNotBlank()) {
                    put("clientP12Base64", clientP12Base64.trim())
                    if (clientP12Password.isNotEmpty()) {
                        put("clientP12Password", clientP12Password)
                    }
                }
            }
        }
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    companion object {
        const val DEFAULT_PORT = 443

        private val HEX_64 = Regex("""^[0-9a-fA-F]{64}$""")
        private val IPV4_DOTTED = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")

        fun parse(bytes: ByteArray): StunnelConfigBlob? {
            val text = String(bytes, Charsets.UTF_8).trim()
            if (!text.startsWith("{")) return null
            return try {
                val json = JSONObject(text)
                val host = json.optString("host", "").trim().removeSurrounding("[", "]")
                val port = json.optInt("port", DEFAULT_PORT)
                if (host.isEmpty() || port !in 1..65535) return null
                val localPort = json.optInt("localPort", 0)
                if (localPort !in 0..65535) return null
                val rawPin = json.optString("pinnedSha256", "").trim()
                val normalizedPin = if (rawPin.isEmpty()) "" else (normalizePin(rawPin) ?: return null)
                StunnelConfigBlob(
                    host = host,
                    port = port,
                    sni = json.optString("sni", "").trim(),
                    verifyHost = json.optString("verifyHost", "").trim().removeSurrounding("[", "]"),
                    upstreamMode = StunnelUpstreamMode.fromStorage(json.optString("upstreamMode", "SOCKS5")),
                    localPort = localPort,
                    trustMode = StunnelTrustMode.fromStorage(json.optString("trustMode", "SYSTEM_CA")),
                    caPem = json.optString("caPem", "").trim(),
                    pinnedSha256 = normalizedPin,
                    verifyHostname = json.optBoolean("verifyHostname", true),
                    proxyUsername = json.optString("proxyUsername", "").trim(),
                    proxyPassword = json.optString("proxyPassword", ""),
                    underlayTunnelId = json.optString("underlayTunnelId", "").trim(),
                    underlayNetwork = UnderlayNetworkPreference.fromStorage(
                        json.optString("underlayNetwork", ""),
                    ).storageValue,
                    clientAuthMode = StunnelClientAuthMode.fromStorage(
                        json.optString("clientAuthMode", "NONE"),
                    ),
                    clientKeyChainAlias = json.optString("clientKeyChainAlias", "").trim(),
                    clientP12Base64 = json.optString("clientP12Base64", "").trim(),
                    clientP12Password = json.optString("clientP12Password", ""),
                )
            } catch (_: Throwable) {
                null
            }
        }

        /**
         * Parse a user-entered `host`, `host:port`, `[ipv6]`, `[ipv6]:port`, or
         * `tls://host:port` / `stunnel://host:port` endpoint. Rejects `http://`.
         */
        fun parseEndpoint(input: String, defaultPort: Int = DEFAULT_PORT): Pair<String, Int>? {
            var s = input.trim()
            if (s.isEmpty()) return null
            if (s.startsWith("http://", ignoreCase = true)) return null
            for (prefix in listOf("stunnel://", "tls://", "https://")) {
                if (s.startsWith(prefix, ignoreCase = true)) {
                    s = s.substring(prefix.length)
                    break
                }
            }
            s = s.trimEnd('/')
            if (s.isEmpty() || s.contains('/') || s.any { it.isWhitespace() }) return null

            if (s.startsWith("[")) {
                val close = s.indexOf(']')
                if (close <= 1) return null
                val ipv6 = s.substring(1, close).trim()
                if (ipv6.isEmpty()) return null
                val tail = s.substring(close + 1)
                if (tail.isEmpty()) return ipv6 to defaultPort
                if (!tail.startsWith(":")) return null
                val port = tail.substring(1).toIntOrNull() ?: return null
                if (port !in 1..65535) return null
                return ipv6 to port
            }

            val firstColon = s.indexOf(':')
            val lastColon = s.lastIndexOf(':')
            if (firstColon > 0 && firstColon == lastColon) {
                val hostPart = s.substring(0, firstColon).trim()
                val portPart = s.substring(firstColon + 1).toIntOrNull() ?: return null
                if (hostPart.isEmpty() || portPart !in 1..65535) return null
                return hostPart to portPart
            }
            if (firstColon == 0) return null
            // Multiple colons without brackets -> bare IPv6 literal with defaultPort.
            return s to defaultPort
        }

        /**
         * Normalize a certificate SHA-256 fingerprint or `pin-sha256:<base64>` SPKI pin:
         * - Accepts 64 hex chars, colon-separated `AA:BB:...`, `sha256:...`, or
         *   `SHA256 Fingerprint=AA:BB:...` -> returns lowercase 64-hex string.
         * - Accepts `pin-sha256:<base64>` (32-byte SHA-256 digest) -> returns canonical
         *   `pin-sha256:<base64>`.
         * Returns null when malformed.
         */
        fun normalizePin(input: String): String? {
            var s = input.trim()
            if (s.isEmpty()) return null
            if (s.startsWith("pin-sha256:", ignoreCase = true)) {
                val b64 = s.substring("pin-sha256:".length).trim()
                if (b64.isEmpty()) return null
                val decoded = runCatching { Base64.getDecoder().decode(b64) }.getOrNull() ?: return null
                if (decoded.size != 32) return null
                return "pin-sha256:${Base64.getEncoder().encodeToString(decoded)}"
            }
            for (prefix in listOf("sha256 fingerprint=", "sha-256 fingerprint=", "sha256:", "sha-256:", "sha256=")) {
                if (s.startsWith(prefix, ignoreCase = true)) {
                    s = s.substring(prefix.length).trim()
                    break
                }
            }
            val compact = s.replace(":", "").replace(" ", "")
            if (!HEX_64.matches(compact)) return null
            return compact.lowercase()
        }

        fun isIpLiteral(host: String): Boolean {
            val clean = host.trim().removeSurrounding("[", "]")
            if (clean.contains(':')) return true
            val m = IPV4_DOTTED.matchEntire(clean) ?: return false
            return (1..4).all { idx -> (m.groupValues[idx].toIntOrNull() ?: 999) in 0..255 }
        }
    }
}
