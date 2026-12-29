package sh.haven.app.agent

import org.json.JSONArray
import org.json.JSONObject
import sh.haven.core.data.agent.ConsentLevel
import sh.haven.core.data.agent.McpToolCategory
import sh.haven.core.data.agent.PairedMutinyPeerRepository
import sh.haven.core.mcp.McpError
import sh.haven.core.ssh.SshSessionManager
import sh.haven.core.tunnel.mutiny.MutinyPeerClient

/**
 * MCP tools for bidirectional Haven <-> Mutiny desktop terminal peering:
 * pairing/revoking desktop Mutiny peers over any Haven userspace tunnel or SSH
 * local forward, inspecting Mutiny's live session tree and panes, handing off
 * Haven terminal sessions to open in Mutiny, and throwing notices/URLs/media
 * onto Mutiny panes.
 */
internal class MutinyPeerToolProvider(
    private val peerRepository: PairedMutinyPeerRepository,
    private val mutinyPeerClient: MutinyPeerClient,
    private val sshSessionManager: SshSessionManager,
) : ToolProvider {

    override val defaultCategory: McpToolCategory = McpToolCategory.AGENT

    override fun tools(): Map<String, ToolHandler> = toolMapOf(
        "pair_mutiny_peer" to ToolHandler(
            description = "Pair Haven with a desktop Mutiny terminal (`mutiny --http-bind <ip>:<port>`) over any Haven userspace tunnel (WireGuard, Tailscale, ZeroTier, NetBird, Yggdrasil, OpenVPN, AnyConnect — zero Android VpnService needed when `tunnelId` is supplied) or an SSH local forward (`http://127.0.0.1:8730/mcp`). When `token` is omitted, sends an unauthenticated `initialize` handshake (65 s timeout) that raises Mutiny's inline Pairing Bar on the desktop and stores the minted `mty_...` bearer token Tink-encrypted at rest.",
            inputSchema = objectSchema {
                string("label", "Human-readable peer label (e.g. \"Workstation\" or \"Studio\").", required = true)
                string("url", "Mutiny HTTP MCP URL (e.g. \"http://100.64.0.10:8730/mcp\" or \"http://[200:...]:8730/mcp\").", required = true)
                string("tunnelId", "Optional Haven tunnel config ID (from list_tunnels) to dial Mutiny through in userspace.")
                string("defaultSshProfileId", "Optional Haven SSH connection profile ID for attaching native SSH tabs to desktop tmux/zellij sessions on this host.")
                string("token", "Optional pre-shared `mty_...` Bearer token; omit for interactive tap-to-pair approval on Mutiny.")
            },
            consentLevel = ConsentLevel.EVERY_CALL,
            summarise = { args ->
                "Pair Haven with Mutiny peer '${args.optString("label")}' at ${args.optString("url")}?"
            },
        ) { args -> pairMutinyPeer(args) },

        "list_mutiny_peers" to ToolHandler(
            description = "List paired desktop Mutiny peers with redacted metadata (`id`, `label`, `url`, `tunnelConfigId`, `defaultSshProfileId`, `remoteVersion`, `pairedAtMs`, `lastSeenAtMs`). Bearer tokens are never returned.",
            inputSchema = emptyObjectSchema(),
        ) { _ -> listMutinyPeers() },

        "revoke_mutiny_peer" to ToolHandler(
            description = "Remove a paired desktop Mutiny peer and delete its stored encrypted bearer token.",
            inputSchema = objectSchema {
                string("peer", "Peer ID or label from list_mutiny_peers.", required = true)
            },
            consentLevel = ConsentLevel.EVERY_CALL,
            summarise = { args -> "Revoke paired Mutiny peer '${args.optString("peer")}'?" },
        ) { args -> revokeMutinyPeer(args) },

        "get_mutiny_session_tree" to ToolHandler(
            description = "Fetch the live session tree (`tmux`/`zellij` multiplexer sessions) and open windows/tabs/panes from a paired desktop Mutiny peer.",
            inputSchema = objectSchema {
                string("peer", "Peer ID or label (optional when only one Mutiny peer is paired).")
                boolean("refresh", "Force Mutiny to rescan local/SSH multiplexer sessions before returning (default false).")
            },
        ) { args -> getMutinySessionTree(args) },

        "handoff_session_to_mutiny" to ToolHandler(
            description = "Hand off an active Haven SSH multiplexer session (by `havenSessionId`) or a named `tmux`/`zellij` session (`sessionName`) to open in a new tab, window, or split on a paired desktop Mutiny peer.",
            inputSchema = objectSchema {
                string("peer", "Peer ID or label (optional when only one Mutiny peer is paired).")
                string("havenSessionId", "Optional live Haven terminal session ID (from list_sessions); extracts its attached tmux/zellij session name automatically.")
                string("sessionName", "Explicit tmux/zellij session name on the target host (used when havenSessionId is omitted).")
                string("kind", "Multiplexer kind: \"tmux\" (default) or \"zellij\".")
                string("host", "Optional SSH host alias from Mutiny's perspective (omit when the session runs on the Mutiny workstation itself).")
                string("mode", "Where Mutiny should open the session: \"tab\" (default), \"window\", \"split-right\", or \"split-down\".")
            },
            consentLevel = ConsentLevel.ONCE_PER_SESSION,
            summarise = { args ->
                val target = args.optString("sessionName").ifBlank { args.optString("havenSessionId", "session") }
                "Hand off session '$target' to open on Mutiny?"
            },
        ) { args -> handoffSessionToMutiny(args) },

        "present_to_mutiny" to ToolHandler(
            description = "Throw a text/URL operator notice banner (`message`) or render an inline Kitty image (`remotePath` on the Mutiny workstation) onto a pane in a paired desktop Mutiny peer.",
            inputSchema = objectSchema {
                string("peer", "Peer ID or label (optional when only one Mutiny peer is paired).")
                integer("pane", "Optional target Mutiny pane ID (defaults to Mutiny's active pane).")
                string("message", "Text or URL notice banner to post on the Mutiny pane (mutually exclusive with remotePath).")
                string("remotePath", "Absolute image file path on the Mutiny host to display inline via Kitty graphics.")
            },
            consentLevel = ConsentLevel.ONCE_PER_SESSION,
            summarise = { args ->
                val summary = args.optString("remotePath").ifBlank { args.optString("message").take(60) }
                "Present '$summary' on Mutiny?"
            },
        ) { args -> presentToMutiny(args) },
    )

    private suspend fun pairMutinyPeer(args: JSONObject): JSONObject {
        val label = args.optString("label", "").trim()
            .ifEmpty { throw McpError(-32602, "Missing required string parameter: label") }
        val url = args.optString("url", "").trim()
            .ifEmpty { throw McpError(-32602, "Missing required string parameter: url") }
        val tunnelId = args.optString("tunnelId", "").ifBlank { null }
        val defaultSshId = args.optString("defaultSshProfileId", "").ifBlank { null }
        val token = args.optString("token", "").ifBlank { null }

        val paired = try {
            mutinyPeerClient.pairPeer(
                label = label,
                url = url,
                tunnelConfigId = tunnelId,
                defaultSshProfileId = defaultSshId,
                preSharedToken = token,
                clientName = "Haven (${android.os.Build.MODEL ?: "Android"})",
                clientVersion = sh.haven.app.BuildConfig.VERSION_NAME,
            )
        } catch (e: IllegalArgumentException) {
            throw McpError(-32602, e.message ?: "Invalid Mutiny peer parameters")
        } catch (e: Exception) {
            throw McpError(-32000, "Failed to pair with Mutiny: ${e.message}")
        }
        return JSONObject().put("peer", paired.toRedactedJson())
    }

    private suspend fun listMutinyPeers(): JSONObject {
        val all = peerRepository.getAll()
        return JSONObject().apply {
            put("count", all.size)
            put("peers", JSONArray().apply {
                all.forEach { put(it.toRedactedJson()) }
            })
        }
    }

    private suspend fun revokeMutinyPeer(args: JSONObject): JSONObject {
        val target = args.optString("peer", "").trim()
            .ifEmpty { throw McpError(-32602, "Missing required string parameter: peer") }
        val removed = peerRepository.remove(target)
        if (!removed) {
            throw McpError(-32602, "Mutiny peer '$target' not found")
        }
        return JSONObject().put("revoked", true).put("peer", target)
    }

    private suspend fun getMutinySessionTree(args: JSONObject): JSONObject {
        val peer = args.optString("peer", "")
        val refresh = args.optBoolean("refresh", false)
        return try {
            mutinyPeerClient.getSessionTree(peer, refresh).toJson()
        } catch (e: Exception) {
            throw McpError(-32000, "Mutiny session_tree failed: ${e.message}")
        }
    }

    private suspend fun handoffSessionToMutiny(args: JSONObject): JSONObject {
        val peer = args.optString("peer", "")
        val havenSid = args.optString("havenSessionId", "").trim()
        var resolvedKind = args.optString("kind", "").trim().lowercase().ifEmpty { null }
        var resolvedName = args.optString("sessionName", "").trim().ifEmpty { null }

        if (havenSid.isNotEmpty() && resolvedName == null) {
            val s = sshSessionManager.getSession(havenSid)
                ?: throw McpError(-32602, "Haven SSH session '$havenSid' not found")
            resolvedName = s.chosenSessionName?.takeIf { it.isNotBlank() }
            if (resolvedKind == null) {
                val mgrName = s.sessionManager.name.lowercase()
                resolvedKind = if ("zellij" in mgrName) "zellij" else "tmux"
            }
        }

        val name = resolvedName
            ?: throw McpError(-32602, "Provide `sessionName` or a mux-backed `havenSessionId`")
        if (!sh.haven.core.ssh.SessionManager.isSafeMuxName(name)) {
            throw McpError(-32602, "Invalid `sessionName`: must match [A-Za-z0-9_][A-Za-z0-9_-]{0,63}")
        }
        val kind = resolvedKind ?: "tmux"
        if (kind !in ALLOWED_MUX_KINDS) {
            throw McpError(-32602, "Invalid `kind`: '$kind' (expected 'tmux' or 'zellij')")
        }
        val mode = args.optString("mode", "tab").trim().lowercase().ifBlank { "tab" }
        if (mode !in ALLOWED_OPEN_MODES) {
            throw McpError(-32602, "Invalid `mode`: '$mode' (expected 'tab', 'window', 'split-right', or 'split-down')")
        }
        val host = args.optString("host", "").trim().ifBlank { null }
        if (host != null && (host.length > 128 || host.startsWith("-") || host.any { it.isWhitespace() || it.isISOControl() })) {
            throw McpError(-32602, "Invalid `host` alias")
        }

        return try {
            val resp = mutinyPeerClient.openSession(
                peerIdOrLabel = peer,
                name = name,
                kind = kind,
                host = host,
                mode = mode,
            )
            JSONObject()
                .put("handedOff", true)
                .put("sessionName", name)
                .put("kind", kind)
                .put("mode", mode)
                .put("mutinyResponse", resp)
        } catch (e: Exception) {
            throw McpError(-32000, "Mutiny handoff failed: ${e.message}")
        }
    }

    private suspend fun presentToMutiny(args: JSONObject): JSONObject {
        val peer = args.optString("peer", "")
        val paneId = if (args.has("pane") && !args.isNull("pane")) args.optLong("pane") else null
        val msg = args.optString("message", "").ifBlank { null }
        val remotePath = args.optString("remotePath", "").ifBlank { null }
        if ((msg == null) == (remotePath == null)) {
            throw McpError(-32602, "Provide exactly one of `message` or `remotePath`")
        }
        return try {
            if (remotePath != null) {
                val resp = mutinyPeerClient.presentMedia(peer, remotePath, paneId)
                JSONObject().put("presented", "media").put("remotePath", remotePath).put("mutinyResponse", resp)
            } else {
                val resp = mutinyPeerClient.presentNotice(peer, msg, paneId)
                JSONObject().put("presented", "notice").put("mutinyResponse", resp)
            }
        } catch (e: Exception) {
            throw McpError(-32000, "Mutiny present failed: ${e.message}")
        }
    }

    companion object {
        private val ALLOWED_MUX_KINDS = setOf("tmux", "zellij")
        private val ALLOWED_OPEN_MODES = setOf("tab", "window", "split-right", "split-down")
    }
}
