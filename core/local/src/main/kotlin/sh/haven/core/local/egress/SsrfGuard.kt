package sh.haven.core.local.egress

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.Locale

class SsrfBlockedException(message: String) : SecurityException(message)

/**
 * Hostname and IP validation for on-device controlled egress (`EgressGateProxy`
 * and `web_fetch`).
 *
 * Security order of operations:
 * 1. [validateHostPreConsent] runs BEFORE raising any user consent dialog and
 *    performs zero DNS lookups. Private/loopback/reserved IP literals and local
 *    domain suffixes (`localhost`, `.local`, `.internal`, `.home.arpa`) fail
 *    closed immediately without prompting or leaking data via DNS.
 * 2. After human consent (`Allow once` / `Allow session`), [resolveAndValidatePublicAddresses]
 *    resolves DNS once on the host, rejects the target if ANY returned A/AAAA
 *    record maps to a non-public address (including IPv4-mapped IPv6, NAT64,
 *    6to4, Teredo, CGNAT/mesh `100.64/10`, link-local `169.254/16`, RFC 1918
 *    LAN, or loopback), and returns the pinned [InetAddress] list so the caller
 *    dials those exact addresses without a second DNS lookup (preventing DNS
 *    rebinding).
 */
object SsrfGuard {

    private val BLOCKED_HOST_EXACT = setOf(
        "localhost",
        "localhost.localdomain",
        "ip6-localhost",
        "ip6-loopback",
        "metadata",
        "metadata.google.internal",
        "instance-data",
    )

    private val BLOCKED_HOST_SUFFIXES = listOf(
        ".localhost",
        ".local",
        ".localdomain",
        ".internal",
        ".home.arpa",
        ".lan",
    )

    /**
     * Canonicalise a raw host token (strip optional IPv6 `[...]` brackets and a
     * trailing FQDN dot, lowercase ASCII). Throws [SsrfBlockedException] on
     * empty, whitespace, userinfo, path, or control characters.
     */
    fun normalizeHost(rawHost: String): String {
        val trimmed = rawHost.trim()
        if (trimmed.isEmpty()) {
            throw SsrfBlockedException("Target host is empty")
        }
        val unbracketed = if (trimmed.startsWith("[") && trimmed.endsWith("]") && trimmed.length > 2) {
            trimmed.substring(1, trimmed.length - 1)
        } else {
            trimmed
        }
        // Strip IPv6 zone index (`fe80::1%wlan0`) before checking literal bytes;
        // zone-scoped addresses are link-local anyway and must never pass.
        if ('%' in unbracketed) {
            throw SsrfBlockedException("Zone-scoped IPv6 addresses are blocked")
        }
        val cleaned = unbracketed.trimEnd('.').lowercase(Locale.ROOT)
        if (cleaned.isEmpty()) {
            throw SsrfBlockedException("Target host is empty")
        }
        for (ch in cleaned) {
            if (ch <= ' ' || ch == '@' || ch == '/' || ch == '\\' || ch == '?' || ch == '#') {
                throw SsrfBlockedException("Invalid characters in target host")
            }
        }
        return cleaned
    }

    /**
     * Zero-network pre-consent check. Throws [SsrfBlockedException] when
     * [rawHost] is a reserved local hostname or a non-public IP literal.
     * Returns the normalised host string when eligible for an egress prompt.
     */
    fun validateHostPreConsent(rawHost: String): String {
        val host = normalizeHost(rawHost)
        if (host in BLOCKED_HOST_EXACT || BLOCKED_HOST_SUFFIXES.any { host.endsWith(it) }) {
            throw SsrfBlockedException("Blocked local/internal hostname: $host")
        }
        parseIpLiteralWithoutDns(host)?.let { literalAddr ->
            blockReasonForAddress(literalAddr)?.let { reason ->
                throw SsrfBlockedException("Blocked target $host ($reason)")
            }
        }
        // Catch non-canonical IPv4 spellings (octal `0177.0.0.1`, hex `0x7f000001`,
        // single-integer `2130706433`) that some resolvers expand to loopback/LAN.
        if (looksLikeNonCanonicalIpv4Number(host)) {
            throw SsrfBlockedException("Blocked non-canonical numeric IPv4 host: $host")
        }
        return host
    }

    /**
     * Post-consent DNS resolution + SSRF validation. Every resolved record must
     * be a public global-unicast IP; returns the pinned list in resolver order.
     */
    fun resolveAndValidatePublicAddresses(
        rawHost: String,
        dnsResolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    ): List<InetAddress> {
        val host = validateHostPreConsent(rawHost)
        parseIpLiteralWithoutDns(host)?.let { literal ->
            blockReasonForAddress(literal)?.let { reason ->
                throw SsrfBlockedException("Blocked target $host ($reason)")
            }
            return listOf(literal)
        }
        val resolved = try {
            dnsResolver(host)
        } catch (e: Exception) {
            throw SsrfBlockedException("DNS resolution failed for $host: ${e.message ?: e::class.simpleName}")
        }
        if (resolved.isEmpty()) {
            throw SsrfBlockedException("DNS resolution returned no addresses for $host")
        }
        for (addr in resolved) {
            val reason = blockReasonForAddress(addr)
            if (reason != null) {
                throw SsrfBlockedException(
                    "Blocked target $host: resolved to ${addr.hostAddress} ($reason)",
                )
            }
        }
        return resolved
    }

    fun isPublicUnicastAddress(address: InetAddress): Boolean =
        blockReasonForAddress(address) == null

    /**
     * Returns `null` when [address] is a routable public unicast IP, or a short
     * human-readable block reason otherwise.
     */
    fun blockReasonForAddress(address: InetAddress): String? = when (address) {
        is Inet4Address -> blockReasonIpv4(address.address)
        is Inet6Address -> blockReasonIpv6(address.address)
        else -> {
            val raw = address.address
            when (raw?.size) {
                4 -> blockReasonIpv4(raw)
                16 -> blockReasonIpv6(raw)
                else -> "unknown address family"
            }
        }
    }

    private fun blockReasonIpv4(b: ByteArray): String? {
        if (b.size != 4) return "invalid IPv4 length"
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        val b2 = b[2].toInt() and 0xFF

        return when {
            b0 == 0 -> "unspecified 0.0.0.0/8"
            b0 == 10 -> "RFC 1918 private LAN 10.0.0.0/8"
            b0 == 100 && (b1 and 0xC0) == 64 -> "CGNAT / mesh 100.64.0.0/10"
            b0 == 127 -> "loopback 127.0.0.0/8"
            b0 == 169 && b1 == 254 -> "link-local / metadata 169.254.0.0/16"
            b0 == 172 && (b1 and 0xF0) == 16 -> "RFC 1918 private LAN 172.16.0.0/12"
            b0 == 192 && b1 == 0 && b2 == 0 -> "IETF protocol range 192.0.0.0/24"
            b0 == 192 && b1 == 0 && b2 == 2 -> "TEST-NET-1 192.0.2.0/24"
            b0 == 192 && b1 == 168 -> "RFC 1918 private LAN 192.168.0.0/16"
            b0 == 198 && (b1 == 18 || b1 == 19) -> "benchmarking 198.18.0.0/15"
            b0 == 198 && b1 == 51 && b2 == 100 -> "TEST-NET-2 198.51.100.0/24"
            b0 == 203 && b1 == 0 && b2 == 113 -> "TEST-NET-3 203.0.113.0/24"
            (b0 and 0xF0) == 224 -> "multicast 224.0.0.0/4"
            (b0 and 0xF0) == 240 -> "reserved / broadcast 240.0.0.0/4"
            else -> null
        }
    }

    private fun blockReasonIpv6(b: ByteArray): String? {
        if (b.size != 16) return "invalid IPv6 length"
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        val b2 = b[2].toInt() and 0xFF
        val b3 = b[3].toInt() and 0xFF

        // :: (unspecified) and ::1 (loopback)
        val first15Zero = (0 until 15).all { b[it].toInt() == 0 }
        if (first15Zero) {
            val last = b[15].toInt() and 0xFF
            if (last == 0) return "unspecified ::"
            if (last == 1) return "loopback ::1"
        }

        // IPv4-mapped ::ffff:0:0/96 and IPv4-compatible ::/96
        val first10Zero = (0 until 10).all { b[it].toInt() == 0 }
        if (first10Zero) {
            val b10 = b[10].toInt() and 0xFF
            val b11 = b[11].toInt() and 0xFF
            if ((b10 == 0xFF && b11 == 0xFF) || (b10 == 0 && b11 == 0)) {
                val v4 = b.copyOfRange(12, 16)
                return blockReasonIpv4(v4)?.let { "IPv4-in-IPv6 ($it)" }
            }
        }

        // NAT64 well-known 64:ff9b::/96 and local-use 64:ff9b:1::/48
        if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B) {
            val v4 = b.copyOfRange(12, 16)
            return blockReasonIpv4(v4)?.let { "NAT64 ($it)" } ?: "NAT64 translation prefix 64:ff9b::/32"
        }

        // 6to4 2002::/16 embeds IPv4 in bytes 2..5
        if (b0 == 0x20 && b1 == 0x02) {
            val v4 = b.copyOfRange(2, 6)
            return blockReasonIpv4(v4)?.let { "6to4 ($it)" }
        }

        // Teredo 2001:0000::/32 embeds bitwise-inverted client IPv4 in bytes 12..15
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00) {
            val v4 = ByteArray(4) { idx -> (b[12 + idx].toInt() xor 0xFF).toByte() }
            return blockReasonIpv4(v4)?.let { "Teredo ($it)" }
        }

        // Documentation 2001:db8::/32
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x0D && b3 == 0xB8) {
            return "documentation 2001:db8::/32"
        }

        // ORCHID / ORCHIDv2 2001:10::/28 and 2001:20::/28
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && ((b3 and 0xF0) == 0x10 || (b3 and 0xF0) == 0x20)) {
            return "ORCHID 2001:10::/28"
        }

        // Unique Local fc00::/7
        if ((b0 and 0xFE) == 0xFC) return "IPv6 Unique Local fc00::/7"
        // Link-local fe80::/10
        if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return "IPv6 link-local fe80::/10"
        // Site-local fec0::/10
        if (b0 == 0xFE && (b1 and 0xC0) == 0xC0) return "IPv6 site-local fec0::/10"
        // Multicast ff00::/8
        if (b0 == 0xFF) return "IPv6 multicast ff00::/8"

        return null
    }

    /**
     * Pure literal parser (never calls DNS). Returns an [InetAddress] via
     * [InetAddress.getByAddress] only when [host] is a strict dotted-quad IPv4
     * or colon-hex IPv6 literal.
     */
    internal fun parseIpLiteralWithoutDns(host: String): InetAddress? {
        parseStrictIpv4(host)?.let { return InetAddress.getByAddress(host, it) }
        if (':' in host) {
            parseStrictIpv6(host)?.let { return InetAddress.getByAddress(host, it) }
        }
        return null
    }

    private fun looksLikeNonCanonicalIpv4Number(host: String): Boolean {
        if (':' in host) return false
        // Pure decimal integer (`2130706433`) or hex (`0x7f000001`)
        if (host.all { it.isDigit() }) return true
        if (host.startsWith("0x") && host.length > 2 && host.drop(2).all { it.isDigit() || it in 'a'..'f' }) {
            return true
        }
        // Dotted numeric labels with <4 parts (`127.1`), leading-zero octal (`0177.0.0.1`), or hex (`0x7f.1`)
        val parts = host.split('.')
        if (parts.all { p ->
                p.isNotEmpty() && (
                    p.all { it.isDigit() } ||
                        (p.startsWith("0x") && p.length > 2 && p.drop(2).all { it.isDigit() || it in 'a'..'f' })
                    )
            }
        ) {
            return parseStrictIpv4(host) == null
        }
        return false
    }

    private fun parseStrictIpv4(s: String): ByteArray? {
        val parts = s.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for (i in 0 until 4) {
            val p = parts[i]
            if (p.isEmpty() || p.length > 3 || !p.all { it.isDigit() }) return null
            if (p.length > 1 && p[0] == '0') return null // reject octal ambiguity
            val v = p.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            out[i] = v.toByte()
        }
        return out
    }

    private fun parseStrictIpv6(s: String): ByteArray? {
        if (s.isEmpty()) return null
        val doubleColonIdx = s.indexOf("::")
        if (doubleColonIdx >= 0 && s.indexOf("::", doubleColonIdx + 2) >= 0) return null

        val headStr: String
        val tailStr: String
        if (doubleColonIdx >= 0) {
            headStr = s.substring(0, doubleColonIdx)
            tailStr = s.substring(doubleColonIdx + 2)
        } else {
            headStr = s
            tailStr = ""
        }

        val headGroups = if (headStr.isEmpty()) emptyList() else headStr.split(':')
        val tailGroupsMutable = if (tailStr.isEmpty()) mutableListOf() else tailStr.split(':').toMutableList()

        // Trailing dotted IPv4 inside IPv6 (`::ffff:127.0.0.1`)
        var trailingV4: ByteArray? = null
        val lastSource = if (doubleColonIdx >= 0) tailGroupsMutable else headGroups.toMutableList()
        if (lastSource.isNotEmpty() && '.' in lastSource.last()) {
            trailingV4 = parseStrictIpv4(lastSource.last()) ?: return null
            if (doubleColonIdx >= 0) {
                tailGroupsMutable.removeAt(tailGroupsMutable.lastIndex)
            }
        }
        val effectiveHead = if (doubleColonIdx < 0 && trailingV4 != null) {
            headGroups.dropLast(1)
        } else {
            headGroups
        }

        val v4Hextets = if (trailingV4 != null) 2 else 0
        val explicitHextets = effectiveHead.size + tailGroupsMutable.size + v4Hextets
        if (doubleColonIdx >= 0) {
            if (explicitHextets >= 8) return null
        } else {
            if (explicitHextets != 8) return null
        }

        val out = ByteArray(16)
        var offset = 0
        fun writeGroup(g: String): Boolean {
            if (g.isEmpty() || g.length > 4) return false
            val v = g.toIntOrNull(16) ?: return false
            out[offset++] = ((v ushr 8) and 0xFF).toByte()
            out[offset++] = (v and 0xFF).toByte()
            return true
        }

        for (g in effectiveHead) {
            if (!writeGroup(g)) return null
        }
        if (doubleColonIdx >= 0) {
            val zerosToFill = (8 - explicitHextets) * 2
            offset += zerosToFill
        }
        for (g in tailGroupsMutable) {
            if (!writeGroup(g)) return null
        }
        if (trailingV4 != null) {
            System.arraycopy(trailingV4, 0, out, offset, 4)
            offset += 4
        }
        return if (offset == 16) out else null
    }
}
