package sh.haven.app.agent

import org.json.JSONArray
import org.json.JSONObject
import sh.haven.core.data.agent.ConsentLevel
import sh.haven.core.data.db.entities.TunnelConfig
import sh.haven.core.data.db.entities.TunnelConfigType
import sh.haven.core.data.repository.TunnelConfigRepository
import sh.haven.core.tunnel.TunnelManager
import sh.haven.core.tunnel.ZeroTierConfigBlob

/**
 * The saved-tunnel MCP tools (#mcp-backbone Stage 5, Layer E): CRUD over
 * WireGuard / Tailscale / Cloudflare-Access tunnel configs used for
 * Route-through on connection profiles, plus the live-tunnel refcount
 * snapshot (#149). A self-contained domain over [TunnelConfigRepository] and
 * [TunnelManager] with no shared McpTools helpers. `set_profile_routing`
 * stays in McpTools: it edits a connection profile (uses the shared
 * profileLabel/connection helpers), not a tunnel config. Encrypted config
 * blobs (wg-quick payload, Tailscale authkey, Access JWT) never cross the
 * wire; only id/label/type/createdAt are returned.
 */
internal class TunnelToolProvider(
    private val tunnelConfigRepository: TunnelConfigRepository,
    private val tunnelManager: TunnelManager,
) : ToolProvider {

    override fun tools(): Map<String, ToolHandler> = toolMapOf(
        "list_tunnels" to ToolHandler(
            description = "List saved tunnels available for Route-through on connection profiles. Returns id, label, type and createdAt, plus non-secret stunnel client authentication metadata. No configText, credentials or ZeroTier Planet bytes.",
            inputSchema = emptyObjectSchema(),
        ) { _ -> listTunnels() },

        "list_live_tunnels" to ToolHandler(
            description = "Return the live-tunnel snapshot from TunnelManager — every tunnel currently up, paired with the set of profile ids holding it. Useful for verifying refcount semantics in #149 integration tests: confirm the tunnel stays open while a sibling transport keeps it acquired, and that it tears down on the last release.",
            inputSchema = emptyObjectSchema(),
        ) { _ -> listLiveTunnels() },

        "create_tunnel" to ToolHandler(
            description = "Add a new WireGuard, Tailscale, ZeroTier, NetBird, Yggdrasil, OpenVPN, AnyConnect, stunnel (TLS), or Cloudflare Tunnel config. WIREGUARD: pass `configText` (wg-quick INI body). TAILSCALE: pass `tailscaleAuthKey` (and optional `tailscaleControlUrl` for Headscale). NETBIRD: pass `netbirdSetupKey` (and optional `netbirdManagementUrl` for a self-hosted management server, `netbirdRosenpass` for peers requiring post-quantum Rosenpass key exchange). YGGDRASIL: pass `yggdrasilPeers` (whitespace-separated outbound peer URIs like tls://host:port); optional `yggdrasilPrivateKey` (hex ed25519; empty generates a fresh identity), `yggdrasilListen` (whitespace-separated inbound peering URIs), `yggdrasilIfMTU`, and `yggdrasilGroupPassword` for a private sub-network. The mesh is a decentralized IPv6 overlay (200::/7) with no coordination server; backends dial mesh IPv6 literals through it. OPENVPN: pass `ovpnConfigText` (a full .ovpn profile); optional `ovpnUsername`/`ovpnPassword` when the profile uses auth-user-pass without inline credentials. ANYCONNECT (Cisco AnyConnect or ocserv): pass `anyconnectServer` and `anyconnectUsername`, usually `anyconnectPassword`; optional `anyconnectGroup`, a second factor via `anyconnectOtpSecret` (TOTP) or `anyconnectSecondaryPassword` (e.g. push), and `anyconnectServerCert` (pin-sha256:...) for self-signed gateways. STUNNEL (client-mode TLS wrapper for server-side stunnel, #937): pass `stunnelServer` (host or host:port, default 443); optional `stunnelSni` (custom SNI), `stunnelUpstreamMode` (SOCKS5 [default], HTTP_PROXY, or RAW_TCP), `stunnelLocalPort` (0 = ephemeral or fixed 1..65535 on 127.0.0.1), `stunnelTrustMode` (SYSTEM_CA [default], CUSTOM_CA, or PINNED_CERT), `stunnelCaPem`, `stunnelPinnedSha256` (64-hex SHA-256 or pin-sha256:<base64>), `stunnelVerifyHostname` (default true), `stunnelProxyUsername`/`stunnelProxyPassword`, `stunnelUnderlayTunnelId`, `stunnelUnderlayNetwork`, and optional mTLS client certs (`stunnelClientAuthMode`: NONE [default], KEYCHAIN + `stunnelClientKeyChainAlias`, or PKCS12 + `stunnelClientP12Base64` + optional `stunnelClientP12Password`). CLOUDFLARE_ACCESS: pass `accessHostname`; for Access-protected routes also pass `accessJwt` (from `cloudflared access token --app https://<host>`); optional `accessJumpDestination` for bastion-mode multi-target tunnels. Returns the new tunnel id, which can then be passed to set_profile_routing.",
            inputSchema = objectSchema {
                string("label", "User-facing label (also used to derive the tunnel hostname).", required = true)
                string("type", "WIREGUARD, TAILSCALE, ZEROTIER, NETBIRD, YGGDRASIL, OPENVPN, ANYCONNECT, STUNNEL, or CLOUDFLARE_ACCESS.", required = true)
                string("configText", "WireGuard wg-quick INI body. Required when type=WIREGUARD.")
                string("wireguardUnderlayNetwork", "Optional physical Android network to bind WireGuard underlay UDP sockets and endpoint DNS resolution to when the phone's default route points elsewhere (#876): WIFI, CELLULAR, or ETHERNET (omit or DEFAULT for system default route).")
                string("tailscaleAuthKey", "Tailscale single-use authkey (tskey-auth-...). Required when type=TAILSCALE.")
                string("zeroTierNetworkId", "ZeroTier network ID (exactly 16 hexadecimal characters). Required when type=ZEROTIER.")
                string("zeroTierPlanetBase64", "Standard Base64 of a binary Planet (up to ${ZeroTierConfigBlob.MAX_PLANET_BYTES} bytes). Required for ZEROTIER; use literal peer IPs.")
                string("tailscaleControlUrl", "Self-hosted Headscale coordination URL. Optional — empty defaults to controlplane.tailscale.com.")
                string("tailscaleExitNodeId", "Stable node id of a tailnet exit node to route this tunnel traffic out through (#985). Optional — empty means direct. Fetch candidates with the Tailscale exit-node list in the app dialog, or from `tailscale exit-node list` on any tailnet device.")
                string("netbirdSetupKey", "NetBird setup key from the NetBird dashboard. Required when type=NETBIRD.")
                string("netbirdManagementUrl", "Self-hosted NetBird management URL (https://...). Optional — empty defaults to the hosted management.")
                boolean("netbirdRosenpass", "Enable NetBird's post-quantum Rosenpass key exchange for this tunnel. Optional, default false; turn on when the peers you connect to require it.")
                string("netbirdUnderlayTunnelId", "Optional saved carrier tunnel id (from list_tunnels) whose SOCKS5 listener carries NetBird TCP underlay connections (management gRPC, signal gRPC, WebSocket relay, TURN-over-TCP, and OIDC device flow) when the phone is off-LAN (#876).")
                string("yggdrasilPeers", "Whitespace-separated outbound Yggdrasil peer URIs (e.g. \"tls://192.168.0.180:9001 tls://peer.example.com:443\"). Required when type=YGGDRASIL — a node with no reachable peer is isolated.")
                string("yggdrasilPrivateKey", "Yggdrasil node private key (hex ed25519). Optional — empty generates a fresh identity, but persist a key to keep the mesh IPv6 address stable across restarts.")
                string("yggdrasilListen", "Whitespace-separated inbound peering listen URIs (e.g. \"tls://0.0.0.0:0\"). Optional — needed only to accept incoming peerings from non-local nodes.")
                integer("yggdrasilIfMTU", "Yggdrasil mesh MTU. Optional — 0 uses the yggdrasil default (65535); minimum 1280.")
                string("yggdrasilGroupPassword", "Yggdrasil group password for a private sub-network. Optional — empty permits public connectivity; set the same password on all group members.")
                string("yggdrasilUnderlayTunnelId", "Optional saved carrier tunnel id (from list_tunnels) whose SOCKS5 listener carries Yggdrasil tcp:// and tls:// peer connections when the phone is off-LAN (#876).")
                string("ovpnConfigText", "Full .ovpn profile text (client, dev tun, remote, inline ca/cert/key or tls-auth blocks, ...). Required when type=OPENVPN.")
                string("ovpnUsername", "auth-user-pass username. Optional — only needed when the profile's server requires it without an inline credentials file.")
                string("ovpnPassword", "auth-user-pass password. Optional, same condition as ovpnUsername.")
                string("anyconnectServer", "AnyConnect/ocserv gateway, e.g. vpn.example.com or vpn.example.com:8443/group. Required when type=ANYCONNECT.")
                string("anyconnectUsername", "AnyConnect username. Required when type=ANYCONNECT.")
                string("anyconnectPassword", "AnyConnect password.")
                string("anyconnectGroup", "Auth group from the gateway's group list. Optional — empty keeps the server default.")
                string("anyconnectOtpSecret", "TOTP secret (base32 or otpauth:// URI) answering the gateway's second-factor prompt. Optional.")
                string("anyconnectSecondaryPassword", "Fixed answer to the second-factor prompt (e.g. push for Duo). Optional; ignored when anyconnectOtpSecret is set.")
                string("anyconnectServerCert", "Certificate pin for self-signed gateways: pin-sha256:<base64>, sha256:<hex> or sha1:<hex>. Optional.")
                string("anyconnectUnderlayTunnelId", "Optional saved carrier tunnel id (from list_tunnels) whose SOCKS5 listener carries AnyConnect/ocserv HTTPS auth and CSTP TLS connections when the phone is off-LAN (#876).")
                string("anyconnectUnderlayNetwork", "Optional physical Android network to bind direct AnyConnect/ocserv HTTPS and CSTP sockets and DNS lookups to when the phone's default route points elsewhere (#876): WIFI, CELLULAR, or ETHERNET (omit or DEFAULT for system default route; ignored when anyconnectUnderlayTunnelId is set).")
                string("accessHostname", "Cloudflare Tunnel published hostname (e.g. ssh.example.com). Required when type=CLOUDFLARE_ACCESS.")
                string("accessJwt", "Cloudflare Access JWT (`CF_Authorization` value). Optional — only needed when the Tunnel route is Access-protected.")
                string("accessTeamDomain", "Cloudflare Access team domain (myteam.cloudflareaccess.com). Optional; only meaningful for Access-protected routes.")
                integer("accessExpiresAt", "Optional explicit JWT expiry (Unix epoch seconds). Defaults to parsing the `exp` claim out of accessJwt.")
                string("accessJumpDestination", "Optional `Cf-Access-Jump-Destination` value for bastion-mode multi-target tunnels (e.g. internal-host:22).")
                string("stunnelServer", "Remote stunnel endpoint (`host`, `host:port`, `[ipv6]:port`; defaults to port 443). Required when type=STUNNEL (#937).")
                string("stunnelSni", "Optional custom TLS SNI server_name override for STUNNEL. Defaults to stunnelServer host when blank (or omitted for bare IP literals).")
                string("stunnelVerifyHost", "Optional expected server certificate hostname (`stunnel` `checkHost`) checked against X.509 SAN/CN when different from `stunnelSni` (for example when SNI routes to an internal stunnel service). Defaults to `stunnelSni` when set, otherwise `stunnelServer` host.")
                string("stunnelUpstreamMode", "Protocol behind server-side stunnel: SOCKS5 (default, supports stunnel `protocol = socks` and external SOCKS5 proxies), HTTP_PROXY, or RAW_TCP.")
                integer("stunnelLocalPort", "Optional fixed local 127.0.0.1 bind port (0 = OS-assigned ephemeral port; 1..65535 = fixed port such as 1080 or 8080).")
                string("stunnelTrustMode", "Server certificate verification mode for STUNNEL: SYSTEM_CA (default), CUSTOM_CA, or PINNED_CERT.")
                string("stunnelCaPem", "PEM-encoded trusted CA or self-signed server certificate(s). Required when stunnelTrustMode=CUSTOM_CA.")
                string("stunnelPinnedSha256", "64-hex SHA-256 certificate fingerprint (colons allowed) or `pin-sha256:<base64>` SPKI hash. Required when stunnelTrustMode=PINNED_CERT; optional additional pin in SYSTEM_CA/CUSTOM_CA.")
                boolean("stunnelVerifyHostname", "Verify X.509 SAN/CN against stunnelSni (or stunnelServer host) in CUSTOM_CA mode. Optional, default true.")
                string("stunnelProxyUsername", "Optional upstream SOCKS5 (RFC 1929) or HTTP Basic proxy username.")
                string("stunnelProxyPassword", "Optional upstream SOCKS5 (RFC 1929) or HTTP Basic proxy password.")
                string("stunnelUnderlayTunnelId", "Optional saved carrier tunnel id (from list_tunnels) whose SOCKS5 listener carries outbound stunnel TLS connections (#876).")
                string("stunnelUnderlayNetwork", "Optional physical Android network to bind direct stunnel TLS sockets to (#876): WIFI, CELLULAR, or ETHERNET (omit or DEFAULT for system default route; ignored when stunnelUnderlayTunnelId is set).")
                string("stunnelClientAuthMode", "Optional mTLS client certificate mode (#954): NONE (default), KEYCHAIN (Android KeyChain alias), or PKCS12 (embedded .p12/.pfx bundle).")
                string("stunnelClientKeyChainAlias", "Android KeyChain private-key alias. Required when stunnelClientAuthMode=KEYCHAIN.")
                string("stunnelClientP12Base64", "Base64-encoded PKCS#12 (.p12/.pfx) client certificate bundle. Required when stunnelClientAuthMode=PKCS12.")
                string("stunnelClientP12Password", "Optional password protecting stunnelClientP12Base64 (stored encrypted, never echoed back).")
            },
            consentLevel = ConsentLevel.EVERY_CALL,
            summarise = { args ->
                val type = args.optString("type")
                val label = args.optString("label", "(unnamed)")
                "Add $type tunnel \"$label\" to the keystore?"
            },
        ) { args -> createTunnel(args) },

        "delete_tunnel" to ToolHandler(
            description = "Delete a saved tunnel config by id. Profiles that referenced it via tunnelConfigId will fall through to direct dialling on next connect.",
            inputSchema = objectSchema {
                string("tunnelConfigId", "Tunnel id from list_tunnels.", required = true)
            },
            consentLevel = ConsentLevel.ONCE_PER_SESSION,
            summarise = { args -> "Delete tunnel ${args.optString("tunnelConfigId").take(8)}…?" },
        ) { args -> deleteTunnel(args) },
    )

    private suspend fun listTunnels(): JSONObject {
        val tunnels = tunnelConfigRepository.getAll()
        val arr = JSONArray()
        for (t in tunnels) {
            arr.put(JSONObject().apply {
                put("id", t.id)
                put("label", t.label)
                put("type", t.type)
                put("createdAt", t.createdAt)
                if (t.type == TunnelConfigType.STUNNEL.name) {
                    val blob = runCatching {
                        sh.haven.core.tunnel.StunnelConfigBlob.parse(t.configText)
                    }.getOrNull()
                    if (blob != null) {
                        put("clientAuthMode", blob.clientAuthMode.name)
                        if (blob.clientAuthMode == sh.haven.core.tunnel.StunnelClientAuthMode.KEYCHAIN &&
                            blob.clientKeyChainAlias.isNotBlank()
                        ) {
                            put("clientKeyChainAlias", blob.clientKeyChainAlias)
                        }
                    }
                }
            })
        }
        return JSONObject().apply {
            put("count", tunnels.size)
            put("tunnels", arr)
        }
    }

    private suspend fun listLiveTunnels(): JSONObject {
        val live = tunnelManager.liveSnapshot()
        val arr = JSONArray()
        for (entry in live) {
            arr.put(JSONObject().apply {
                put("configId", entry.configId)
                put("dependentCount", entry.dependentProfileIds.size)
                put("dependentProfileIds", JSONArray().apply {
                    entry.dependentProfileIds.forEach { put(it) }
                })
            })
        }
        return JSONObject().apply {
            put("count", live.size)
            put("liveTunnels", arr)
        }
    }

    private suspend fun createTunnel(args: JSONObject): JSONObject {
        val label = args.optString("label").ifBlank { throw IllegalArgumentException("label required") }
        val typeRaw = args.optString("type").uppercase()
        val type = when (typeRaw) {
            "WIREGUARD" -> TunnelConfigType.WIREGUARD
            "TAILSCALE" -> TunnelConfigType.TAILSCALE
            "ZEROTIER" -> TunnelConfigType.ZEROTIER
            "NETBIRD" -> TunnelConfigType.NETBIRD
            "YGGDRASIL" -> TunnelConfigType.YGGDRASIL
            "OPENVPN" -> TunnelConfigType.OPENVPN
            "ANYCONNECT" -> TunnelConfigType.ANYCONNECT
            "STUNNEL" -> TunnelConfigType.STUNNEL
            "CLOUDFLARE_ACCESS" -> TunnelConfigType.CLOUDFLARE_ACCESS
            else -> throw IllegalArgumentException(
                "type must be WIREGUARD, TAILSCALE, ZEROTIER, NETBIRD, YGGDRASIL, OPENVPN, ANYCONNECT, STUNNEL, or CLOUDFLARE_ACCESS"
            )
        }
        val configBytes: ByteArray = when (type) {
            TunnelConfigType.WIREGUARD -> {
                val wgQuick = args.optString("configText")
                val stripped = sh.haven.core.tunnel.WireguardUnderlayConfig.stripDirective(wgQuick)
                if (stripped.isBlank()) {
                    throw IllegalArgumentException("configText required for WIREGUARD type")
                }
                val rawNet = args.optString("wireguardUnderlayNetwork")
                val encoded = if (rawNet.isNotBlank()) {
                    val pref = sh.haven.core.tunnel.UnderlayNetworkPreference.parseStrict(rawNet)
                        ?: throw IllegalArgumentException(
                            "wireguardUnderlayNetwork must be DEFAULT, WIFI, CELLULAR, or ETHERNET"
                        )
                    sh.haven.core.tunnel.WireguardUnderlayConfig.withPreference(stripped, pref)
                } else {
                    wgQuick
                }
                encoded.toByteArray(Charsets.UTF_8)
            }
            TunnelConfigType.CLOUDFLARE_ACCESS -> {
                // MCP path supports unprotected Cloudflare Tunnel routes
                // (hostname only) as well as Access-protected ones
                // (additionally requiring a JWT). The in-app WebView
                // sign-in flow is interactive and can't be driven by an
                // agent — agents wanting Access auth must already hold
                // a JWT (e.g. from `cloudflared access token --app <host>`).
                val hostname = args.optString("accessHostname")
                if (hostname.isBlank()) {
                    throw IllegalArgumentException(
                        "accessHostname required for CLOUDFLARE_ACCESS type"
                    )
                }
                val jwt = args.optString("accessJwt")
                val teamDomain = args.optString("accessTeamDomain")
                val jumpDestination = args.optString("accessJumpDestination")
                val explicitExpiry = args.optLong("accessExpiresAt", 0L)
                val derivedExpiry = if (explicitExpiry > 0) {
                    explicitExpiry
                } else if (jwt.isNotBlank()) {
                    sh.haven.core.security.JwtPayload.parse(jwt)
                        ?.expiresAtSeconds ?: 0L
                } else 0L
                sh.haven.core.tunnel.CloudflareAccessConfigBlob(
                    hostname = hostname,
                    teamDomain = teamDomain,
                    jwt = jwt,
                    jwtExpiresAt = derivedExpiry,
                    jumpDestination = jumpDestination,
                ).encode()
            }
            TunnelConfigType.TAILSCALE -> {
                val authKey = args.optString("tailscaleAuthKey")
                if (authKey.isBlank()) {
                    throw IllegalArgumentException("tailscaleAuthKey required for TAILSCALE type")
                }
                val controlUrl = args.optString("tailscaleControlUrl")
                val exitNodeId = args.optString("tailscaleExitNodeId")
                sh.haven.core.tunnel.TailscaleConfigBlob(authKey, controlUrl, exitNodeId).encode()
            }
            TunnelConfigType.ZEROTIER -> {
                val networkId = args.optString("zeroTierNetworkId").trim()
                require(ZeroTierConfigBlob.validNetworkId(networkId)) {
                    "zeroTierNetworkId must be 16 hexadecimal characters and nonzero"
                }
                requireNotNull(ZeroTierConfigBlob.fromBase64(networkId, args.optString("zeroTierPlanetBase64"))) {
                    "zeroTierPlanetBase64 must encode a binary Planet of at most ${ZeroTierConfigBlob.MAX_PLANET_BYTES} bytes"
                }.encode()
            }
            TunnelConfigType.NETBIRD -> {
                val setupKey = args.optString("netbirdSetupKey")
                if (setupKey.isBlank()) {
                    throw IllegalArgumentException("netbirdSetupKey required for NETBIRD type")
                }
                val managementUrl = args.optString("netbirdManagementUrl")
                val rosenpass = args.optBoolean("netbirdRosenpass", false)
                val underlayTunnelId = args.optString("netbirdUnderlayTunnelId").trim()
                sh.haven.core.tunnel.NetbirdConfigBlob(
                    setupKey = setupKey,
                    managementURL = managementUrl,
                    rosenpass = rosenpass,
                    underlayTunnelId = underlayTunnelId,
                ).encode()
            }
            TunnelConfigType.YGGDRASIL -> {
                val peers = args.optString("yggdrasilPeers").split(Regex("\\s+")).filter { it.isNotBlank() }
                if (peers.isEmpty()) {
                    throw IllegalArgumentException(
                        "yggdrasilPeers required for YGGDRASIL type (at least one reachable peer URI, e.g. tls://host:port)"
                    )
                }
                val listen = args.optString("yggdrasilListen").split(Regex("\\s+")).filter { it.isNotBlank() }
                sh.haven.core.tunnel.YggdrasilConfigBlob(
                    privateKey = args.optString("yggdrasilPrivateKey").trim(),
                    peers = peers,
                    listen = listen,
                    ifMTU = args.optInt("yggdrasilIfMTU", 0),
                    groupPassword = args.optString("yggdrasilGroupPassword").trim(),
                    underlayTunnelId = args.optString("yggdrasilUnderlayTunnelId").trim(),
                ).encode()
            }
            TunnelConfigType.OPENVPN -> {
                val ovpnConfigText = args.optString("ovpnConfigText")
                if (ovpnConfigText.isBlank()) {
                    throw IllegalArgumentException("ovpnConfigText required for OPENVPN type")
                }
                val username = args.optString("ovpnUsername")
                val password = args.optString("ovpnPassword")
                sh.haven.core.tunnel.OpenVpnConfigBlob(ovpnConfigText, username, password).encode()
            }
            TunnelConfigType.ANYCONNECT -> {
                val server = sh.haven.core.tunnel.AnyConnectConfigBlob
                    .normalizeServer(args.optString("anyconnectServer"))
                    ?: throw IllegalArgumentException(
                        "anyconnectServer required for ANYCONNECT type (https only)"
                    )
                val username = args.optString("anyconnectUsername").trim()
                if (username.isEmpty()) {
                    throw IllegalArgumentException("anyconnectUsername required for ANYCONNECT type")
                }
                val rawNet = args.optString("anyconnectUnderlayNetwork")
                val underlayPref = sh.haven.core.tunnel.UnderlayNetworkPreference.parseStrict(rawNet)
                    ?: throw IllegalArgumentException(
                        "anyconnectUnderlayNetwork must be DEFAULT, WIFI, CELLULAR, or ETHERNET"
                    )
                sh.haven.core.tunnel.AnyConnectConfigBlob(
                    server = server,
                    username = username,
                    password = args.optString("anyconnectPassword"),
                    authGroup = args.optString("anyconnectGroup").trim(),
                    otpSecret = args.optString("anyconnectOtpSecret").trim(),
                    secondaryPassword = args.optString("anyconnectSecondaryPassword"),
                    serverCert = args.optString("anyconnectServerCert").trim(),
                    underlayTunnelId = args.optString("anyconnectUnderlayTunnelId").trim(),
                    underlayNetwork = underlayPref.storageValue,
                ).encode()
            }
            TunnelConfigType.STUNNEL -> {
                val rawServer = args.optString("stunnelServer")
                val (host, port) = sh.haven.core.tunnel.StunnelConfigBlob.parseEndpoint(rawServer)
                    ?: throw IllegalArgumentException(
                        "stunnelServer required for STUNNEL type (host or host:port, e.g. proxy.example.com:443)"
                    )
                val upstreamMode = sh.haven.core.tunnel.StunnelUpstreamMode.parseStrict(
                    args.optString("stunnelUpstreamMode"),
                ) ?: throw IllegalArgumentException(
                    "stunnelUpstreamMode must be SOCKS5, HTTP_PROXY, or RAW_TCP"
                )
                val localPort = args.optInt("stunnelLocalPort", 0)
                if (localPort !in 0..65535) {
                    throw IllegalArgumentException("stunnelLocalPort must be between 0 and 65535")
                }
                val trustMode = sh.haven.core.tunnel.StunnelTrustMode.parseStrict(
                    args.optString("stunnelTrustMode"),
                ) ?: throw IllegalArgumentException(
                    "stunnelTrustMode must be SYSTEM_CA, CUSTOM_CA, or PINNED_CERT"
                )
                val caPem = args.optString("stunnelCaPem").trim()
                if (trustMode == sh.haven.core.tunnel.StunnelTrustMode.CUSTOM_CA && caPem.isEmpty()) {
                    throw IllegalArgumentException("stunnelCaPem required when stunnelTrustMode=CUSTOM_CA")
                }
                val rawPin = args.optString("stunnelPinnedSha256").trim()
                val normalizedPin = if (rawPin.isEmpty()) {
                    ""
                } else {
                    sh.haven.core.tunnel.StunnelConfigBlob.normalizePin(rawPin)
                        ?: throw IllegalArgumentException(
                            "stunnelPinnedSha256 must be a 64-character SHA-256 hex fingerprint or pin-sha256:<base64>"
                        )
                }
                if (trustMode == sh.haven.core.tunnel.StunnelTrustMode.PINNED_CERT && normalizedPin.isEmpty()) {
                    throw IllegalArgumentException(
                        "stunnelPinnedSha256 required when stunnelTrustMode=PINNED_CERT"
                    )
                }
                val underlayPref = sh.haven.core.tunnel.UnderlayNetworkPreference.parseStrict(
                    args.optString("stunnelUnderlayNetwork"),
                ) ?: throw IllegalArgumentException(
                    "stunnelUnderlayNetwork must be DEFAULT, WIFI, CELLULAR, or ETHERNET"
                )
                val clientAuthMode = sh.haven.core.tunnel.StunnelClientAuthMode.parseStrict(
                    args.optString("stunnelClientAuthMode"),
                ) ?: throw IllegalArgumentException(
                    "stunnelClientAuthMode must be NONE, KEYCHAIN, or PKCS12"
                )
                val clientKeyChainAlias = args.optString("stunnelClientKeyChainAlias").trim()
                if (clientAuthMode == sh.haven.core.tunnel.StunnelClientAuthMode.KEYCHAIN &&
                    clientKeyChainAlias.isEmpty()
                ) {
                    throw IllegalArgumentException(
                        "stunnelClientKeyChainAlias required when stunnelClientAuthMode=KEYCHAIN"
                    )
                }
                val clientP12Base64 = args.optString("stunnelClientP12Base64").trim()
                if (clientAuthMode == sh.haven.core.tunnel.StunnelClientAuthMode.PKCS12) {
                    if (clientP12Base64.isEmpty()) {
                        throw IllegalArgumentException(
                            "stunnelClientP12Base64 required when stunnelClientAuthMode=PKCS12"
                        )
                    }
                    val decoded = runCatching {
                        java.util.Base64.getMimeDecoder().decode(clientP12Base64)
                    }.getOrNull()
                    if (decoded == null || decoded.isEmpty()) {
                        throw IllegalArgumentException(
                            "stunnelClientP12Base64 must be valid non-empty base64"
                        )
                    }
                }
                val clientP12Password = args.optString("stunnelClientP12Password")
                sh.haven.core.tunnel.StunnelConfigBlob(
                    host = host,
                    port = port,
                    sni = args.optString("stunnelSni").trim(),
                    verifyHost = args.optString("stunnelVerifyHost").trim().removeSurrounding("[", "]"),
                    upstreamMode = upstreamMode,
                    localPort = localPort,
                    trustMode = trustMode,
                    caPem = caPem,
                    pinnedSha256 = normalizedPin,
                    verifyHostname = args.optBoolean("stunnelVerifyHostname", true),
                    proxyUsername = args.optString("stunnelProxyUsername").trim(),
                    proxyPassword = args.optString("stunnelProxyPassword"),
                    underlayTunnelId = args.optString("stunnelUnderlayTunnelId").trim(),
                    underlayNetwork = underlayPref.storageValue,
                    clientAuthMode = clientAuthMode,
                    clientKeyChainAlias = if (clientAuthMode == sh.haven.core.tunnel.StunnelClientAuthMode.KEYCHAIN) clientKeyChainAlias else "",
                    clientP12Base64 = if (clientAuthMode == sh.haven.core.tunnel.StunnelClientAuthMode.PKCS12) clientP12Base64 else "",
                    clientP12Password = if (clientAuthMode == sh.haven.core.tunnel.StunnelClientAuthMode.PKCS12) clientP12Password else "",
                ).encode()
            }
        }
        val config = TunnelConfig(
            label = label,
            type = type.name,
            configText = configBytes,
        )
        tunnelConfigRepository.save(config)
        return JSONObject().apply {
            put("id", config.id)
            put("label", config.label)
            put("type", config.type)
            put("createdAt", config.createdAt)
        }
    }

    private suspend fun deleteTunnel(args: JSONObject): JSONObject {
        val id = args.optString("tunnelConfigId").ifBlank {
            throw IllegalArgumentException("tunnelConfigId required")
        }
        val existing = tunnelConfigRepository.getById(id)
            ?: return JSONObject().apply { put("deleted", false); put("reason", "not found") }
        tunnelConfigRepository.delete(id)
        // If a live tunnel depends on this config, ask TunnelManager to
        // release every dependent — they fall through to direct on next
        // connect. (The current TunnelManager API is profileId-keyed so
        // the simplest correct thing is to release each dependent.)
        tunnelManager.liveSnapshot()
            .firstOrNull { it.configId == id }
            ?.dependentProfileIds
            ?.forEach { tunnelManager.release(it) }
        return JSONObject().apply {
            put("deleted", true)
            put("id", id)
            put("label", existing.label)
        }
    }
}
