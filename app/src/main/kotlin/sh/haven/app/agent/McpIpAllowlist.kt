package sh.haven.app.agent

import java.math.BigInteger
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * Formats an MCP endpoint URL (`http://` or `https://`), bracketing IPv6 host
 * literals (`200:...` -> `http://[200:...]:8730/mcp`) per RFC 3986.
 */
internal fun formatMcpEndpointUrl(scheme: String, host: String, port: Int): String {
    val clean = host.trim().removeSurrounding("[", "]")
    return if (':' in clean) {
        // RFC 6874: percent-encode IPv6 zone delimiter (`fe80::1%wg0` -> `fe80::1%25wg0`).
        val encoded = if ('%' in clean && "%25" !in clean) {
            clean.replace("%", "%25")
        } else {
            clean
        }
        "$scheme://[$encoded]:$port/mcp"
    } else {
        "$scheme://$clean:$port/mcp"
    }
}

/**
 * Source-IP / CIDR allowlist for Haven's tunnel MCP listener.
 *
 * - Empty allowlist (`raw` is blank): allows all peers on the bound tunnel.
 * - Non-empty allowlist: fails closed (`false`) if `remoteAddress` is null,
 *   malformed, or outside all configured IPv4/IPv6 prefixes.
 * - IPv4-mapped IPv6 addresses (`::ffff:10.0.0.5`) are canonicalized to IPv4 so
 *   IPv4 CIDR rules match dual-stack sockets transparently.
 */
internal class McpIpAllowlist private constructor(
    private val prefixes: List<Prefix>,
) {
    private sealed interface Prefix {
        fun matches(addr: InetAddress): Boolean
    }

    private class V4Prefix(private val net: Int, private val mask: Int) : Prefix {
        override fun matches(addr: InetAddress): Boolean {
            val v4 = toIpv4Bytes(addr) ?: return false
            val ipInt = ((v4[0].toInt() and 0xFF) shl 24) or
                ((v4[1].toInt() and 0xFF) shl 16) or
                ((v4[2].toInt() and 0xFF) shl 8) or
                (v4[3].toInt() and 0xFF)
            return (ipInt and mask) == net
        }
    }

    private class V6Prefix(private val net: BigInteger, private val bits: Int) : Prefix {
        override fun matches(addr: InetAddress): Boolean {
            if (addr !is Inet6Address || toIpv4Bytes(addr) != null) return false
            val ipBig = BigInteger(1, addr.address)
            if (bits == 0) return true
            val shift = 128 - bits
            return ipBig.shiftRight(shift) == net.shiftRight(shift)
        }
    }

    private object RejectAll : Prefix {
        override fun matches(addr: InetAddress): Boolean = false
    }

    val isEmpty: Boolean get() = prefixes.isEmpty()

    fun allows(remoteAddress: String?): Boolean {
        if (prefixes.isEmpty()) return true
        val parsed = parseLiteralInetAddress(remoteAddress) ?: return false
        return prefixes.any { it.matches(parsed) }
    }

    companion object {
        val ALLOW_ALL = McpIpAllowlist(emptyList())

        fun parse(raw: String): McpIpAllowlist {
            val tokens = raw.split(',', '\n', ';', ' ', '\t')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (tokens.isEmpty()) return ALLOW_ALL
            val parsed = ArrayList<Prefix>(tokens.size)
            for (tok in tokens) {
                val entry = parseEntry(tok)
                if (entry == null) {
                    // Any malformed entry in a configured allowlist fails closed rather than
                    // silently activating a narrower/different policy than the operator wrote.
                    return McpIpAllowlist(listOf(RejectAll))
                }
                parsed.add(entry)
            }
            return McpIpAllowlist(parsed)
        }

        internal fun validateEntries(raw: String): List<String> {
            val invalid = mutableListOf<String>()
            val tokens = raw.split(',', '\n', ';', ' ', '\t')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            for (tok in tokens) {
                if (parseEntry(tok) == null) invalid.add(tok)
            }
            return invalid
        }

        private fun parseEntry(token: String): Prefix? {
            val slash = token.indexOf('/')
            val ipPart = if (slash >= 0) token.substring(0, slash).trim() else token
            val bitsStr = if (slash >= 0) token.substring(slash + 1).trim() else null
            val addr = parseLiteralInetAddress(ipPart) ?: return null
            val v4Bytes = toIpv4Bytes(addr)
            return if (v4Bytes != null) {
                val bits = bitsStr?.toIntOrNull() ?: if (bitsStr == null) 32 else return null
                if (bits !in 0..32) return null
                val mask = if (bits == 0) 0 else (-1 shl (32 - bits))
                val ipInt = ((v4Bytes[0].toInt() and 0xFF) shl 24) or
                    ((v4Bytes[1].toInt() and 0xFF) shl 16) or
                    ((v4Bytes[2].toInt() and 0xFF) shl 8) or
                    (v4Bytes[3].toInt() and 0xFF)
                V4Prefix(ipInt and mask, mask)
            } else {
                val bits = bitsStr?.toIntOrNull() ?: if (bitsStr == null) 128 else return null
                if (bits !in 0..128) return null
                V6Prefix(BigInteger(1, addr.address), bits)
            }
        }

        private fun parseLiteralInetAddress(raw: String?): InetAddress? {
            val clean = raw?.trim()?.removeSurrounding("[", "]")?.substringBefore('%') ?: return null
            if (clean.isEmpty()) return null
            val v4 = IPV4_REGEX.matchEntire(clean)
            if (v4 != null) {
                val octets = v4.groupValues.drop(1).map { it.toIntOrNull() ?: return null }
                if (octets.any { it !in 0..255 }) return null
                return InetAddress.getByAddress(clean, ByteArray(4) { i -> octets[i].toByte() })
            }
            if (':' in clean && clean.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) {
                return runCatching { InetAddress.getByName(clean) }.getOrNull()
            }
            return null
        }

        private fun toIpv4Bytes(addr: InetAddress): ByteArray? {
            if (addr is Inet4Address) return addr.address
            val raw = addr.address
            if (raw.size == 16) {
                val isMapped = (0..9).all { raw[it] == 0.toByte() } &&
                    raw[10] == 0xFF.toByte() &&
                    raw[11] == 0xFF.toByte()
                if (isMapped) return raw.copyOfRange(12, 16)
            }
            return null
        }

        private val IPV4_REGEX = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")
    }
}
