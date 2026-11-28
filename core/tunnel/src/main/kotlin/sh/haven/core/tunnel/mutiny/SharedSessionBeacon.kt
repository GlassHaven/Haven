package sh.haven.core.tunnel.mutiny

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI

/**
 * Pure non-secret shared-session beacon helpers for bilateral Haven <-> Mutiny
 * pairing discovery inside a shared `tmux` server.
 *
 * Neither side ever writes bearer tokens, keys, or credentials into `tmux`.
 * Only the non-secret MCP endpoint URL and display label are exchanged as
 * passive `tmux` user options (`@mutiny_mcp_url` / `@mutiny_mcp_label` and
 * `@haven_mcp_url` / `@haven_mcp_label`), and discovering an unpaired peer
 * only surfaces a dismissible user-approved pairing offer — never silent
 * auto-pairing.
 */
object SharedSessionBeacon {

    data class AdvertisedPeer(
        val url: String,
        val label: String,
        val isRemoteLoopback: Boolean,
        val port: Int,
    )

    /**
     * Validate an advertised peer URL read from a shared `tmux` server.
     *
     * Refuses control chars, whitespace, non-HTTP(S) schemes, missing host/port,
     * and public-internet plaintext `http://` addresses (only loopback, RFC1918,
     * CGNAT `100.64.0.0/10`, ULA `fc00::/7`, Yggdrasil `200::/7`, or `https://`
     * are accepted).
     */
    fun validateAdvertisedUrl(raw: String): AdvertisedPeer? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > 256) return null
        if (trimmed.any { it.isISOControl() || it.isWhitespace() }) return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val rawHost = uri.host?.trim()?.removePrefix("[")?.removeSuffix("]") ?: return null
        if (rawHost.isEmpty()) return null
        val port = when {
            uri.port in 1..65535 -> uri.port
            uri.port == -1 -> if (scheme == "https") 443 else 80
            else -> return null
        }
        val isLoopback = rawHost.equals("localhost", ignoreCase = true) ||
            rawHost == "127.0.0.1" ||
            rawHost == "::1"

        if (scheme == "http" && !isLoopback) {
            val addr = parseLiteralIp(rawHost) ?: return null
            if (!isAllowedPlaintextOverlayOrPrivate(addr)) return null
        }
        return AdvertisedPeer(
            url = trimmed,
            label = "",
            isRemoteLoopback = isLoopback,
            port = port,
        )
    }

    fun sanitizeLabel(raw: String, fallback: String = "Mutiny"): String {
        val cleaned = raw.trim()
            .filter { !it.isISOControl() }
            .take(64)
            .trim()
        return cleaned.ifEmpty { fallback }
    }

    /**
     * Build a safe POSIX `sh` command that optionally advertises Haven's own
     * non-secret MCP URL/label onto the remote `tmux` server and queries
     * Mutiny's `@mutiny_mcp_url` / `@mutiny_mcp_label`.
     */
    fun buildTmuxProbeAndAdvertiseCommand(
        havenUrl: String?,
        havenLabel: String?,
    ): String {
        val parts = mutableListOf<String>()
        val validHavenUrl = havenUrl?.trim()?.takeIf { validateAdvertisedUrl(it) != null }
        if (validHavenUrl != null) {
            val safeLabel = sanitizeLabel(havenLabel.orEmpty(), fallback = "Haven")
            parts += "tmux set-option -gq @haven_mcp_url ${posixQuote(validHavenUrl)} 2>/dev/null || true"
            parts += "tmux set-option -gq @haven_mcp_label ${posixQuote(safeLabel)} 2>/dev/null || true"
        }
        parts += "tmux display-message -p '#{@mutiny_mcp_url}\t#{@mutiny_mcp_label}' 2>/dev/null || true"
        return parts.joinToString("; ")
    }

    /**
     * Parse the `url\tlabel` output from [buildTmuxProbeAndAdvertiseCommand].
     */
    fun parseMutinyBeaconOutput(stdout: String): AdvertisedPeer? {
        val line = stdout.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: return null
        val tabIdx = line.indexOf('\t')
        val urlPart = if (tabIdx >= 0) line.substring(0, tabIdx) else line
        val labelPart = if (tabIdx >= 0) line.substring(tabIdx + 1) else ""
        val parsed = validateAdvertisedUrl(urlPart) ?: return null
        return parsed.copy(label = sanitizeLabel(labelPart, fallback = "Mutiny"))
    }

    private fun posixQuote(value: String): String =
        "'" + value.replace("'", "'\"'\"'") + "'"

    private fun parseLiteralIp(host: String): InetAddress? {
        val looksIp = host.contains(':') || host.all { it.isDigit() || it == '.' }
        if (!looksIp) return null
        return runCatching { InetAddress.getByName(host) }.getOrNull()
    }

    private fun isAllowedPlaintextOverlayOrPrivate(addr: InetAddress): Boolean {
        if (addr.isLoopbackAddress) return true
        return when (addr) {
            is Inet4Address -> {
                val b = addr.address
                val b0 = b[0].toInt() and 0xFF
                val b1 = b[1].toInt() and 0xFF
                b0 == 10 ||
                    (b0 == 100 && b1 in 64..127) || // CGNAT / Tailscale / NetBird
                    (b0 == 172 && b1 in 16..31) ||
                    (b0 == 192 && b1 == 168)
            }
            is Inet6Address -> {
                val b = addr.address
                val b0 = b[0].toInt() and 0xFF
                (b0 and 0xFE) == 0xFC || // fc00::/7 ULA
                    (b0 and 0xFE) == 0x02 || // 200::/7 Yggdrasil
                    addr.isLinkLocalAddress
            }
            else -> false
        }
    }
}
