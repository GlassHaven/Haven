package sh.haven.core.data.network

import java.net.InetAddress
import java.util.Locale

/**
 * Parses and evaluates per-address proxy/tunnel bypass rules (#966, #958).
 *
 * Rules are specified one per line (or comma-separated). Blank lines and `#`
 * comments are ignored; malformed lines are skipped without throwing.
 *
 * Supported patterns (each optionally suffixed with `:port`):
 * - Exact IPv4 or IPv6 literal (`127.0.0.1`, `127.0.0.1:5354`, `::1`, `[::1]:5354`)
 * - IPv4 or IPv6 CIDR range (`127.0.0.0/8`, `10.0.0.0/8`, `192.168.0.0/16:53`, `fe80::/10`)
 * - Exact hostname (`localhost`, `dns.internal:5354`)
 * - Wildcard / suffix domain (`*.local`, `.corp.lan`, `*.home.arpa:443`)
 *
 * Evaluation never triggers DNS lookups: IP rules match only numeric IP literals,
 * and hostname rules match hostnames case-insensitively.
 */
class ProxyBypassRules private constructor(
    val entries: List<Rule>,
) {
    sealed interface Rule {
        val port: Int?
        fun matches(normalizedHost: String, ipBytes: ByteArray?, targetPort: Int): Boolean
    }

    data class CidrRule(
        val networkBytes: ByteArray,
        val prefixLength: Int,
        override val port: Int? = null,
    ) : Rule {
        override fun matches(normalizedHost: String, ipBytes: ByteArray?, targetPort: Int): Boolean {
            if (port != null && targetPort != port) return false
            if (ipBytes == null || ipBytes.size != networkBytes.size) return false
            return cidrMatches(ipBytes, networkBytes, prefixLength)
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is CidrRule) return false
            return networkBytes.contentEquals(other.networkBytes) &&
                prefixLength == other.prefixLength &&
                port == other.port
        }

        override fun hashCode(): Int {
            var result = networkBytes.contentHashCode()
            result = 31 * result + prefixLength
            result = 31 * result + (port ?: 0)
            return result
        }
    }

    data class ExactHostRule(
        val hostLower: String,
        override val port: Int? = null,
    ) : Rule {
        override fun matches(normalizedHost: String, ipBytes: ByteArray?, targetPort: Int): Boolean {
            if (port != null && targetPort != port) return false
            return normalizedHost == hostLower
        }
    }

    data class SuffixHostRule(
        /** Normalized leading-dot suffix, e.g. `.local`. */
        val dotSuffixLower: String,
        override val port: Int? = null,
    ) : Rule {
        override fun matches(normalizedHost: String, ipBytes: ByteArray?, targetPort: Int): Boolean {
            if (port != null && targetPort != port) return false
            if (ipBytes != null) return false
            return normalizedHost.endsWith(dotSuffixLower) && normalizedHost.length > dotSuffixLower.length
        }
    }

    val isEmpty: Boolean get() = entries.isEmpty()

    /**
     * Returns true when [host] (and optional [port], `-1` when unknown) matches
     * any configured bypass rule and should connect directly instead of going
     * through an upstream proxy or dynamic forward tunnel.
     */
    fun isBypassed(host: String, port: Int = -1): Boolean {
        if (entries.isEmpty()) return false
        val cleaned = host.trim()
            .removeSurrounding("[", "]")
            .trimEnd('.')
            .lowercase(Locale.ROOT)
        if (cleaned.isEmpty()) return false
        val ipBytes = parseIpLiteralOrNull(cleaned)
        return entries.any { it.matches(cleaned, ipBytes, port) }
    }

    companion object {
        val EMPTY = ProxyBypassRules(emptyList())

        /**
         * Live parsed rules kept in sync with
         * [sh.haven.core.data.preferences.UserPreferencesRepository.proxyBypassRules]
         * so already-running SOCKS5 dynamic forwards (`-D`) pick up edits without
         * reconnecting (#966, #958).
         */
        @Volatile
        var active: ProxyBypassRules = EMPTY

        private val IPV4_REGEX = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")

        fun parse(raw: String?): ProxyBypassRules {
            if (raw.isNullOrBlank()) return EMPTY
            val rules = mutableListOf<Rule>()
            for (rawLine in raw.lineSequence()) {
                val uncommented = rawLine.substringBefore('#').trim()
                if (uncommented.isEmpty()) continue
                for (token in uncommented.split(',')) {
                    parseToken(token.trim())?.let { rules.add(it) }
                }
            }
            return if (rules.isEmpty()) EMPTY else ProxyBypassRules(rules)
        }

        private fun parseToken(token: String): Rule? {
            if (token.isEmpty()) return null
            val (pattern, port) = splitHostAndOptionalPort(token) ?: return null
            if (pattern.isEmpty()) return null

            // CIDR notation: `<ip>/<prefix>`
            val slashIdx = pattern.indexOf('/')
            if (slashIdx >= 0) {
                val ipPart = pattern.substring(0, slashIdx).trim().removeSurrounding("[", "]")
                val prefixPart = pattern.substring(slashIdx + 1).trim().toIntOrNull() ?: return null
                val ipBytes = parseIpLiteralOrNull(ipPart) ?: return null
                val maxBits = ipBytes.size * 8
                if (prefixPart !in 0..maxBits) return null
                return CidrRule(ipBytes, prefixPart, port)
            }

            // Exact IPv4 / IPv6 literal
            val ipBytes = parseIpLiteralOrNull(pattern)
            if (ipBytes != null) {
                return CidrRule(ipBytes, ipBytes.size * 8, port)
            }

            // Wildcard / suffix domain (`*.example.com` or `.example.com`)
            val lower = pattern.trimEnd('.').lowercase(Locale.ROOT)
            if (lower.startsWith("*.")) {
                val suffix = lower.substring(1) // ".example.com"
                if (suffix.length <= 1 || suffix.contains('*')) return null
                return SuffixHostRule(suffix, port)
            }
            if (lower.startsWith(".")) {
                if (lower.length <= 1 || lower.contains('*')) return null
                return SuffixHostRule(lower, port)
            }
            if (lower.contains('*') || lower.any { it.isWhitespace() }) return null
            return ExactHostRule(lower, port)
        }

        /**
         * Splits optional `:port` from an IPv4, bracketed `[IPv6]`, CIDR, or hostname token
         * while leaving unbracketed IPv6 addresses (`::1`, `fe80::/10`) intact.
         */
        private fun splitHostAndOptionalPort(token: String): Pair<String, Int?>? {
            if (token.startsWith("[")) {
                val close = token.indexOf(']')
                if (close <= 1) return null
                val inner = token.substring(1, close).trim()
                val tail = token.substring(close + 1).trim()
                if (tail.isEmpty()) return inner to null
                if (tail.startsWith("/")) {
                    // `[fe80::]/10` or `[fe80::]/10:53`
                    val colon = tail.lastIndexOf(':')
                    return if (colon > 0) {
                        val p = tail.substring(colon + 1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                        "$inner${tail.substring(0, colon)}" to p
                    } else {
                        "$inner$tail" to null
                    }
                }
                if (!tail.startsWith(":")) return null
                val p = tail.substring(1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                return inner to p
            }

            // Bare IPv6 or IPv6 CIDR (contains 2+ colons, no brackets): never strip a port.
            if (token.count { it == ':' } > 1) {
                return token to null
            }

            val colonIdx = token.indexOf(':')
            if (colonIdx > 0) {
                val hostPart = token.substring(0, colonIdx).trim()
                val portPart = token.substring(colonIdx + 1).trim().toIntOrNull()
                if (portPart == null || portPart !in 1..65535) return null
                return hostPart to portPart
            }
            if (colonIdx == 0) return null
            return token to null
        }

        private fun parseIpLiteralOrNull(raw: String): ByteArray? {
            val clean = raw.trim().removeSurrounding("[", "]")
            if (clean.isEmpty()) return null
            val v4 = IPV4_REGEX.matchEntire(clean)
            if (v4 != null) {
                val bytes = ByteArray(4)
                for (i in 0 until 4) {
                    val octet = v4.groupValues[i + 1].toIntOrNull() ?: return null
                    if (octet !in 0..255) return null
                    bytes[i] = octet.toByte()
                }
                return bytes
            }
            if (!clean.contains(':')) return null
            // Numeric IPv6 literal only: reject anything with non-hex/colon/dot characters so
            // InetAddress.getByName never performs a DNS lookup.
            if (!clean.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) {
                return null
            }
            return runCatching { InetAddress.getByName(clean).address }.getOrNull()
        }

        private fun cidrMatches(ip: ByteArray, net: ByteArray, prefixLength: Int): Boolean {
            val fullBytes = prefixLength / 8
            val remBits = prefixLength % 8
            for (i in 0 until fullBytes) {
                if (ip[i] != net[i]) return false
            }
            if (remBits > 0) {
                val mask = (0xFF shl (8 - remBits)) and 0xFF
                if ((ip[fullBytes].toInt() and mask) != (net[fullBytes].toInt() and mask)) {
                    return false
                }
            }
            return true
        }
    }
}
