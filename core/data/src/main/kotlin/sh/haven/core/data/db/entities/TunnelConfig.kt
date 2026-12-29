package sh.haven.core.data.db.entities

import androidx.room.Entity
import androidx.room.PrimaryKey
import java.util.UUID

/**
 * A named tunnel configuration the user manages in settings and references
 * from a [ConnectionProfile] via `tunnelConfigId`. Follows the same
 * pattern as [SshKey] — the sensitive payload ([configText], which holds
 * a WireGuard `.conf` with a private key, or a Tailscale authkey) is
 * encrypted at rest by [sh.haven.core.data.repository.TunnelConfigRepository].
 *
 * See GH #102.
 */
@Entity(tableName = "tunnel_configs")
data class TunnelConfig(
    @PrimaryKey
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    /** String-typed on disk so Room doesn't need a custom converter. Valid
     *  values correspond to [TunnelConfigType] names. */
    val type: String,
    /** Encrypted-at-rest payload. For [TunnelConfigType.WIREGUARD] this is
     *  the raw `.conf` text; for [TunnelConfigType.TAILSCALE] it's the
     *  tsnet authkey + control-URL JSON; for [TunnelConfigType.CLOUDFLARE_ACCESS]
     *  it's the Access hostname + cached IdP JWT JSON; for
     *  [TunnelConfigType.NETBIRD] it's the setup key + management URL JSON;
     *  for [TunnelConfigType.OPENVPN] it's the `.ovpn` profile text +
     *  optional auth-user-pass credentials JSON;
     *  for [TunnelConfigType.ANYCONNECT] it's the gateway + credentials JSON;
     *  for [TunnelConfigType.ZEROTIER] it's the network ID and binary Planet
     *  in JSON, never the device's node identity. */
    val configText: ByteArray,
    val createdAt: Long = System.currentTimeMillis(),
    /**
     * If non-null, this tunnel is owned by a single [ConnectionProfile] and
     * is hidden from the standalone Tunnels list — the user manages it via
     * the SSH profile editor as a transport, not as a stand-alone tunnel.
     * Deleted with the owning profile. See GH #154.
     */
    val ownerProfileId: String? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TunnelConfig) return false
        return id == other.id
    }

    override fun hashCode(): Int = id.hashCode()
}

enum class TunnelConfigType {
    WIREGUARD,
    TAILSCALE,

    /** Cloudflare Tunnel published hostname. Per-hostname proxy that
     *  wraps SSH bytes in a WebSocket to `wss://<hostname>/` (binary
     *  frames carry raw TCP). Optional `Cf-Access-Token` header carries
     *  a JWT for Access-protected routes; without it, the route must be
     *  unprotected. The wire protocol is verified against cloudflared's
     *  `carrier/websocket.go` rather than guessed. Surfaced in the UI
     *  as "Cloudflare Tunnel". See GH #154. */
    CLOUDFLARE_ACCESS,

    /** NetBird via its client/embed userspace netstack, gomobile-bound as
     *  nbbridge. Setup-key auth, optional self-hosted management URL,
     *  optional per-tunnel Rosenpass post-quantum key exchange (#662);
     *  per-config peer identity in filesDir/netbird-<id>. No VpnService
     *  and no second app. See GH #492. */
    NETBIRD,

    /** Cisco AnyConnect / ocserv (OpenConnect server) via the gomobile-bound
     *  ocbridge: aggregate XML auth + CSTP over TLS into a private gVisor
     *  netstack. No VpnService, no Cisco app, only the profiles that pick
     *  this tunnel are routed through it. Payload is
     *  [sh.haven.core.tunnel.AnyConnectConfigBlob] JSON. */
    ANYCONNECT,

    /** OpenVPN3 Core + gVisor netstack, gomobile-bound as ovpnbridge. A
     *  pasted `.ovpn` profile plus optional auth-user-pass username/
     *  password. Same no-VpnService, no-system-routes architecture as
     *  [WIREGUARD] — a socketpair fd stands in for the tun device OpenVPN3
     *  Core would otherwise expect, pumped into a userspace netstack. */
    OPENVPN,

    /** Yggdrasil decentralized end-to-end-encrypted IPv6 mesh via yggdrasil-go,
     *  gomobile-bound as yggbridge behind a gVisor netstack. No coordination
     *  server; stable key-derived 200::/7 addressing. Manual peers
     *  (tls://host:port); the node identity lives in the config PrivateKey.
     *  Same no-VpnService userspace architecture as [WIREGUARD]/[NETBIRD] —
     *  only profiles that pick this tunnel route over the mesh. Payload is
     *  [sh.haven.core.tunnel.YggdrasilConfigBlob] JSON. */
    YGGDRASIL,

    /** ZeroTier userspace TCP/UDP stack via libzt. The encrypted config stores
     *  a Network ID plus opaque custom Planet bytes; runtime node identity is
     *  kept separately in an app-private per-config directory. */
    ZEROTIER,

    /** Client-mode `stunnel` TLS tunnel wrapping SOCKS5, HTTP proxy, or raw TCP
     *  streams in TLS 1.2/1.3 (custom SNI, system or custom/self-signed CA PEM,
     *  SHA-256 certificate pinning, and shared-context + Conscrypt session-ticket
     *  resumption). No native binary and no VpnService; exposes a localhost
     *  SOCKS5 / HTTP proxy listener and [sh.haven.core.tunnel.Tunnel.dial] for
     *  connection profiles and port forwards. Payload is
     *  [sh.haven.core.tunnel.StunnelConfigBlob] JSON. See GH #937. */
    STUNNEL,
    ;

    /** True when the userspace tunnel backend supports inbound `listenTcp(port)` for MCP hosting. */
    val supportsInboundListenTcp: Boolean
        get() = when (this) {
            WIREGUARD, TAILSCALE, NETBIRD, YGGDRASIL, ZEROTIER, OPENVPN, ANYCONNECT -> true
            CLOUDFLARE_ACCESS, STUNNEL -> false
        }

    /**
     * True when tunnel frames are end-to-end peer-encrypted inside the overlay
     * (no VPN concentrator decrypting plaintext payloads mid-path).
     */
    val isEndToEndEncryptedOverlay: Boolean
        get() = when (this) {
            WIREGUARD, TAILSCALE, NETBIRD, YGGDRASIL, ZEROTIER -> true
            OPENVPN, ANYCONNECT, CLOUDFLARE_ACCESS, STUNNEL -> false
        }

    companion object {
        fun fromStorage(value: String): TunnelConfigType =
            entries.firstOrNull { it.name == value }
                ?: error("Unknown TunnelConfigType in DB: $value")
    }
}

/** Convenience on [TunnelConfig] so callers can read [type] as the enum. */
val TunnelConfig.typeEnum: TunnelConfigType
    get() = TunnelConfigType.fromStorage(type)
