package sh.haven.core.tunnel.mutiny

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import sh.haven.core.data.agent.PairedMutinyPeer
import sh.haven.core.data.agent.PairedMutinyPeerRepository
import sh.haven.core.tunnel.TunnelManager
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

data class MutinyMuxSession(
    val id: String,
    val name: String,
    val muxKind: String,
    val host: String?,
    val subtitle: String,
    val attached: Boolean,
    val busy: Boolean,
    val attention: Boolean,
    val exited: Boolean,
)

data class MutinyWorkspacePane(
    val windowId: Long,
    val tabId: Long,
    val tabTitle: String,
    val paneId: Long,
    val title: String,
    val cwd: String?,
)

data class MutinySessionTree(
    val peer: PairedMutinyPeer,
    val muxSessions: List<MutinyMuxSession>,
    val panes: List<MutinyWorkspacePane>,
    val scannedAtMs: Long,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("peer", peer.toRedactedJson())
        put("scannedAtMs", scannedAtMs)
        put("muxSessions", JSONArray().apply {
            for (s in muxSessions) {
                put(JSONObject().apply {
                    put("id", s.id)
                    put("name", s.name)
                    put("muxKind", s.muxKind)
                    put("host", s.host ?: JSONObject.NULL)
                    put("subtitle", s.subtitle)
                    put("attached", s.attached)
                    put("busy", s.busy)
                    put("attention", s.attention)
                    put("exited", s.exited)
                })
            }
        })
        put("panes", JSONArray().apply {
            for (p in panes) {
                put(JSONObject().apply {
                    put("windowId", p.windowId)
                    put("tabId", p.tabId)
                    put("tabTitle", p.tabTitle)
                    put("paneId", p.paneId)
                    put("title", p.title)
                    put("cwd", p.cwd ?: JSONObject.NULL)
                })
            }
        })
    }
}

data class MutinyPaneSnapshot(
    val paneId: Long?,
    val title: String,
    val cols: Int,
    val rows: Int,
    val lines: List<String>,
) {
    val screenText: String get() = lines.joinToString("\n")

    fun toJson(): JSONObject = JSONObject().apply {
        put("paneId", paneId ?: JSONObject.NULL)
        put("title", title)
        put("cols", cols)
        put("rows", rows)
        put("screenText", screenText)
    }
}

/**
 * Outbound HTTP/1.1 JSON-RPC 2.0 client dialing a desktop Mutiny `--http-bind`
 * MCP carrier over a Haven userspace tunnel (`Tunnel.dial`, zero `VpnService`)
 * or over a loopback/overlay endpoint.
 */
@Singleton
class MutinyPeerClient @Inject constructor(
    private val peerRepository: PairedMutinyPeerRepository,
    private val tunnelManager: TunnelManager,
) {
    private val nextRpcId = AtomicLong(1L)

    data class ParsedMutinyUrl(
        val host: String,
        val port: Int,
        val path: String,
        val hostHeader: String,
        val canonicalUrl: String,
    )

    /**
     * Pair with a Mutiny desktop `--http-bind` endpoint via symmetric
     * unauthenticated `initialize` tap-to-pair (65 s timeout while the desktop
     * operator clicks Approve on Mutiny's inline Pairing Bar), or verify a
     * pre-shared `mty_...` [preSharedToken] when provided.
     */
    suspend fun pairPeer(
        label: String,
        url: String,
        tunnelConfigId: String? = null,
        defaultSshProfileId: String? = null,
        preSharedToken: String? = null,
        clientName: String = "Haven",
        clientVersion: String = "6.0.0",
    ): PairedMutinyPeer {
        val cleanLabel = label.trim().ifEmpty {
            throw IllegalArgumentException("Peer label must not be blank")
        }
        val cleanTunnelId = tunnelConfigId?.trim()?.ifEmpty { null }
        val cleanSshId = defaultSshProfileId?.trim()?.ifEmpty { null }
        val cleanPreToken = preSharedToken?.trim()?.ifEmpty { null }
        val parsed = parseMutinyUrl(url, viaTunnel = cleanTunnelId != null)

        val params = JSONObject().apply {
            put("protocolVersion", "2025-06-18")
            put("capabilities", JSONObject())
            put("clientInfo", JSONObject().apply {
                put("name", clientName)
                put("version", clientVersion)
            })
        }

        val result = rpcCallRaw(
            parsed = parsed,
            tunnelConfigId = cleanTunnelId,
            bearerToken = cleanPreToken,
            method = "initialize",
            params = params,
            readTimeoutMs = if (cleanPreToken == null) PAIRING_READ_TIMEOUT_MS else NORMAL_READ_TIMEOUT_MS,
        )

        val meta = result.optJSONObject("_meta")
        val mintedToken = meta?.optString("sh.mutiny/pairingToken", "")?.ifBlank { null }
        val effectiveToken = cleanPreToken ?: mintedToken
            ?: throw IOException(
                "Mutiny initialize succeeded without minting sh.mutiny/pairingToken; supply a pre-shared token or enable tap-to-pair on Mutiny",
            )
        val remotePeerId = meta?.optString("sh.mutiny/peerId", "")?.ifBlank { null }
        val remoteVersion = result.optJSONObject("serverInfo")
            ?.optString("version", "")
            ?.ifBlank { null }

        // Always mint Haven's local primary key ourselves — never trust a remote
        // server's self-reported `sh.mutiny/peerId` as our local key, or a hostile
        // peer could overwrite another paired workstation by returning its ID.
        val existingSameLabel = peerRepository.getAll()
            .firstOrNull { it.label.equals(cleanLabel, ignoreCase = true) }
        val localId = existingSameLabel?.id ?: UUID.randomUUID().toString()

        val now = System.currentTimeMillis()
        val peer = PairedMutinyPeer(
            id = localId,
            label = cleanLabel,
            url = parsed.canonicalUrl,
            bearerToken = effectiveToken,
            tunnelConfigId = cleanTunnelId,
            defaultSshProfileId = cleanSshId,
            remoteVersion = remoteVersion,
            pairedAtMs = now,
            lastSeenAtMs = now,
            remotePeerId = remotePeerId,
        )
        peerRepository.upsert(peer)
        return peer
    }

    suspend fun getSessionTree(
        peerIdOrLabel: String = "",
        refresh: Boolean = false,
    ): MutinySessionTree {
        val peer = resolvePeer(peerIdOrLabel)
        val treeResp = callMutinyTool(
            peer = peer,
            toolName = "session_tree",
            arguments = JSONObject().put("refresh", refresh),
            readTimeoutMs = 20_000,
        )
        val wsResp = runCatching {
            callMutinyTool(
                peer = peer,
                toolName = "list_workspace",
                arguments = JSONObject(),
                readTimeoutMs = NORMAL_READ_TIMEOUT_MS,
            )
        }.getOrNull()

        val treeObj = treeResp.optJSONObject("session_tree") ?: JSONObject()
        val scannedAt = treeObj.optLong("scanned_at_ms", System.currentTimeMillis())
        val muxSessions = mutableListOf<MutinyMuxSession>()
        val groups = treeObj.optJSONArray("groups") ?: JSONArray()
        for (gi in 0 until groups.length()) {
            val g = groups.optJSONObject(gi) ?: continue
            val gKind = g.optString("kind", "")
            // Skip Haven-limb mirror groups so Haven doesn't reflect its own tabs back at itself.
            if (gKind.equals("haven-limb", ignoreCase = true) || gKind.equals("haven", ignoreCase = true)) {
                continue
            }
            val items = g.optJSONArray("items") ?: continue
            for (ii in 0 until items.length()) {
                val it = items.optJSONObject(ii) ?: continue
                if (it.has("activatable") && !it.optBoolean("activatable", true)) continue
                val nodeKind = if (it.isNull("node_kind")) "" else it.optString("node_kind", "")
                if (nodeKind.equals("host_status", ignoreCase = true) ||
                    nodeKind.equals("haven_session", ignoreCase = true) ||
                    nodeKind.equals("haven_bridge", ignoreCase = true)
                ) {
                    continue
                }
                val muxKind = if (it.isNull("mux_kind")) null else it.optString("mux_kind", "").ifBlank { null }
                if (muxKind == null) continue
                val name = if (it.isNull("name")) null else it.optString("name", "").ifBlank { null }
                if (name == null) continue
                muxSessions.add(
                    MutinyMuxSession(
                        id = it.optString("id", "$muxKind:$name"),
                        name = name,
                        muxKind = muxKind,
                        host = if (it.isNull("host")) null else it.optString("host", "").ifBlank { null },
                        subtitle = if (it.isNull("subtitle")) "" else it.optString("subtitle", ""),
                        attached = it.optBoolean("attached", false),
                        busy = it.optBoolean("busy", false),
                        attention = it.optBoolean("attention", false),
                        exited = it.optBoolean("exited", false),
                    ),
                )
            }
        }

        val panes = mutableListOf<MutinyWorkspacePane>()
        val windows = wsResp?.optJSONObject("workspace")?.optJSONArray("windows") ?: JSONArray()
        for (wi in 0 until windows.length()) {
            val w = windows.optJSONObject(wi) ?: continue
            val winId = w.optLong("id", 0L)
            val tabs = w.optJSONArray("tabs") ?: continue
            for (ti in 0 until tabs.length()) {
                val t = tabs.optJSONObject(ti) ?: continue
                val tabId = t.optLong("id", 0L)
                val tabTitle = t.optString("title", "tab $tabId")
                val paneArr = t.optJSONArray("panes") ?: continue
                for (pi in 0 until paneArr.length()) {
                    val p = paneArr.optJSONObject(pi) ?: continue
                    panes.add(
                        MutinyWorkspacePane(
                            windowId = winId,
                            tabId = tabId,
                            tabTitle = tabTitle,
                            paneId = p.optLong("id", 0L),
                            title = if (p.isNull("title")) "pane" else p.optString("title", "pane"),
                            cwd = if (p.isNull("cwd")) null else p.optString("cwd", "").ifBlank { null },
                        ),
                    )
                }
            }
        }

        peerRepository.markSeen(peer.id)
        return MutinySessionTree(
            peer = peer,
            muxSessions = muxSessions,
            panes = panes,
            scannedAtMs = scannedAt,
        )
    }

    suspend fun openSession(
        peerIdOrLabel: String = "",
        name: String,
        kind: String = "tmux",
        host: String? = null,
        mode: String = "tab",
    ): JSONObject {
        val peer = resolvePeer(peerIdOrLabel)
        val args = JSONObject().apply {
            put("name", name)
            put("kind", kind)
            put("mode", mode)
            if (!host.isNullOrBlank()) put("host", host)
        }
        val res = callMutinyTool(peer, "open_session", args, readTimeoutMs = 35_000)
        peerRepository.markSeen(peer.id)
        return res
    }

    suspend fun spawnPane(
        peerIdOrLabel: String = "",
        mode: String = "tab",
        cwd: String? = null,
        initialCommand: String? = null,
    ): JSONObject {
        val peer = resolvePeer(peerIdOrLabel)
        val args = JSONObject().apply {
            put("mode", mode)
            if (!cwd.isNullOrBlank()) put("cwd", cwd)
        }
        val spawned = callMutinyTool(peer, "spawn_pane", args, readTimeoutMs = 70_000)
        val newPaneId = if (spawned.has("pane") && !spawned.isNull("pane")) {
            spawned.optLong("pane")
        } else null
        if (!initialCommand.isNullOrBlank() && newPaneId != null) {
            sendTerminalInput(
                peerIdOrLabel = peer.id,
                paneId = newPaneId,
                text = initialCommand,
                keys = listOf("enter"),
            )
        }
        peerRepository.markSeen(peer.id)
        return spawned
    }

    suspend fun readPaneSnapshot(
        peerIdOrLabel: String = "",
        paneId: Long? = null,
        maxLines: Int = 80,
    ): MutinyPaneSnapshot {
        val peer = resolvePeer(peerIdOrLabel)
        val args = JSONObject().apply {
            if (paneId != null) put("pane", paneId)
            put("max_lines", maxLines.coerceIn(5, 500))
        }
        val res = callMutinyTool(peer, "read_pane_snapshot", args, readTimeoutMs = NORMAL_READ_TIMEOUT_MS)
        val snap = res.optJSONObject("snapshot") ?: JSONObject()
        val linesArr = snap.optJSONArray("lines") ?: JSONArray()
        val lines = List(linesArr.length()) { i -> linesArr.optString(i, "") }
        peerRepository.markSeen(peer.id)
        return MutinyPaneSnapshot(
            paneId = if (snap.has("pane") && !snap.isNull("pane")) snap.optLong("pane") else paneId,
            title = snap.optString("title", ""),
            cols = snap.optInt("cols", 80),
            rows = snap.optInt("rows", 24),
            lines = lines,
        )
    }

    suspend fun sendTerminalInput(
        peerIdOrLabel: String = "",
        paneId: Long? = null,
        text: String? = null,
        keys: List<String> = emptyList(),
        bracketedPaste: Boolean = false,
        returnSnapshot: Boolean = false,
    ): MutinyPaneSnapshot? {
        val peer = resolvePeer(peerIdOrLabel)
        val args = JSONObject().apply {
            if (paneId != null) put("pane", paneId)
            if (text != null) put("text", text)
            if (keys.isNotEmpty()) {
                put("keys", JSONArray().apply { keys.forEach { put(it) } })
            }
            put("bracketed_paste", bracketedPaste)
            put("return_snapshot", returnSnapshot)
        }
        val res = callMutinyTool(peer, "send_terminal_input", args, readTimeoutMs = 70_000)
        peerRepository.markSeen(peer.id)
        val snap = res.optJSONObject("snapshot") ?: return null
        val linesArr = snap.optJSONArray("lines") ?: JSONArray()
        return MutinyPaneSnapshot(
            paneId = if (snap.has("pane") && !snap.isNull("pane")) snap.optLong("pane") else paneId,
            title = snap.optString("title", ""),
            cols = snap.optInt("cols", 80),
            rows = snap.optInt("rows", 24),
            lines = List(linesArr.length()) { i -> linesArr.optString(i, "") },
        )
    }

    suspend fun runAction(
        peerIdOrLabel: String = "",
        slug: String,
        windowId: Long? = null,
    ): JSONObject {
        val peer = resolvePeer(peerIdOrLabel)
        val args = JSONObject().apply {
            put("slug", slug)
            if (windowId != null) put("window", windowId)
        }
        val res = callMutinyTool(peer, "run_action", args, readTimeoutMs = 70_000)
        peerRepository.markSeen(peer.id)
        return res
    }

    suspend fun presentNotice(
        peerIdOrLabel: String = "",
        message: String?,
        paneId: Long? = null,
    ): JSONObject {
        val peer = resolvePeer(peerIdOrLabel)
        val args = JSONObject().apply {
            if (paneId != null) put("pane", paneId)
            if (message != null) put("message", message)
        }
        val res = callMutinyTool(peer, "present_notice", args, readTimeoutMs = 35_000)
        peerRepository.markSeen(peer.id)
        return res
    }

    suspend fun presentMedia(
        peerIdOrLabel: String = "",
        remotePath: String,
        paneId: Long? = null,
        cols: Int? = null,
        rows: Int? = null,
    ): JSONObject {
        val peer = resolvePeer(peerIdOrLabel)
        val args = JSONObject().apply {
            put("path", remotePath)
            if (paneId != null) put("pane", paneId)
            if (cols != null) put("cols", cols)
            if (rows != null) put("rows", rows)
        }
        val res = callMutinyTool(peer, "present_media", args, readTimeoutMs = 35_000)
        peerRepository.markSeen(peer.id)
        return res
    }

    private suspend fun resolvePeer(peerIdOrLabel: String): PairedMutinyPeer =
        peerRepository.getByIdOrLabel(peerIdOrLabel)
            ?: throw IOException(
                if (peerIdOrLabel.isBlank()) {
                    "No paired Mutiny peer found (or multiple peers exist — pass peerIdOrLabel)"
                } else {
                    "Mutiny peer '$peerIdOrLabel' not found"
                },
            )

    private suspend fun callMutinyTool(
        peer: PairedMutinyPeer,
        toolName: String,
        arguments: JSONObject,
        readTimeoutMs: Int,
    ): JSONObject {
        val parsed = parseMutinyUrl(peer.url, viaTunnel = peer.tunnelConfigId != null)
        val params = JSONObject()
            .put("name", toolName)
            .put("arguments", arguments)
        val rpcResult = rpcCallRaw(
            parsed = parsed,
            tunnelConfigId = peer.tunnelConfigId,
            bearerToken = peer.bearerToken,
            method = "tools/call",
            params = params,
            readTimeoutMs = readTimeoutMs,
        )
        return unwrapMutinyToolResult(toolName, rpcResult)
    }

    private fun unwrapMutinyToolResult(toolName: String, rpcResult: JSONObject): JSONObject {
        val isError = rpcResult.optBoolean("isError", false)
        val textContent = rpcResult.optJSONArray("content")
            ?.optJSONObject(0)
            ?.optString("text", "")
            .orEmpty()
        if (textContent.isNotBlank()) {
            val parsed = runCatching { JSONObject(textContent) }.getOrNull()
            if (parsed != null) {
                val status = parsed.optString("status", "")
                if (status.equals("error", ignoreCase = true) || isError) {
                    val msg = parsed.optString("message", "Mutiny tool '$toolName' failed")
                    throw IOException(msg)
                }
                return parsed
            }
        }
        if (isError) {
            throw IOException(textContent.ifBlank { "Mutiny tool '$toolName' returned isError=true" })
        }
        return rpcResult.optJSONObject("structuredContent") ?: rpcResult
    }

    internal suspend fun rpcCallRaw(
        parsed: ParsedMutinyUrl,
        tunnelConfigId: String?,
        bearerToken: String?,
        method: String,
        params: JSONObject,
        readTimeoutMs: Int,
    ): JSONObject = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", nextRpcId.getAndIncrement())
            .put("method", method)
            .put("params", params)
            .toString()
            .toByteArray(Charsets.UTF_8)

        val io = openTransport(parsed, tunnelConfigId, readTimeoutMs)
        val timedOut = AtomicBoolean(false)
        val watchdog = launch {
            delay(readTimeoutMs.toLong())
            timedOut.set(true)
            // Closing the socket/tunnel is what unblocks a thread stuck in a
            // blocking read or write. Per-read timeouts alone let a drip-feed
            // peer extend the RPC forever.
            io.close()
        }
        val (status, respText) = try {
            io.use {
                val authLine = bearerToken
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.also { tok ->
                        require('\r' !in tok && '\n' !in tok) { "Invalid newline in bearer token" }
                    }
                    ?.let { "Authorization: Bearer $it\r\n" }
                    .orEmpty()
                val head = "POST ${parsed.path} HTTP/1.1\r\n" +
                    "Host: ${parsed.hostHeader}\r\n" +
                    "Content-Type: application/json\r\n" +
                    "Accept: application/json\r\n" +
                    authLine +
                    "Content-Length: ${payload.size}\r\n" +
                    "Connection: close\r\n\r\n"
                io.out.write(head.toByteArray(Charsets.US_ASCII))
                io.out.write(payload)
                io.out.flush()
                readHttpResponse(io.inp)
            }
        } catch (e: SocketTimeoutException) {
            throw e
        } catch (e: IOException) {
            if (timedOut.get()) {
                throw SocketTimeoutException("Mutiny RPC timed out after ${readTimeoutMs}ms").apply {
                    initCause(e)
                }
            }
            throw e
        } finally {
            watchdog.cancelAndJoin()
        }

        when (status) {
            401 -> throw IOException("HTTP 401 Unauthorized from Mutiny (pairing denied/locked, or token revoked)")
            429 -> throw IOException("HTTP 429 Too Many Requests from Mutiny (another pairing prompt is already pending)")
            !in 200..299 -> throw IOException("Mutiny returned HTTP $status: ${respText.take(180)}")
        }

        val json = try {
            JSONObject(respText)
        } catch (e: Exception) {
            throw IOException("Invalid JSON-RPC response from Mutiny: ${e.message}", e)
        }
        val errObj = json.optJSONObject("error")
        if (errObj != null) {
            val msg = errObj.optString("message", "Mutiny JSON-RPC error")
            throw IOException(msg)
        }
        json.optJSONObject("result") ?: JSONObject()
    }

    private class TransportStreams(
        val inp: InputStream,
        val out: OutputStream,
        private val closer: () -> Unit,
    ) : Closeable {
        private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
        override fun close() {
            if (closed.compareAndSet(false, true)) {
                closer()
            }
        }
    }

    private suspend fun openTransport(
        parsed: ParsedMutinyUrl,
        tunnelConfigId: String?,
        readTimeoutMs: Int,
    ): TransportStreams {
        if (!tunnelConfigId.isNullOrBlank()) {
            val holdKey = "mutiny-rpc:${UUID.randomUUID()}"
            val tunnel = tunnelManager.acquire(tunnelConfigId, holdKey)
                ?: throw IOException("Configured tunnel '$tunnelConfigId' for Mutiny peer no longer exists")
            var conn: sh.haven.core.tunnel.TunneledConnection? = null
            var handedOff = false
            try {
                val dialled = withContext(Dispatchers.IO) {
                    tunnel.dial(parsed.host, parsed.port, CONNECT_TIMEOUT_MS)
                }
                conn = dialled
                dialled.setSoTimeoutMs(readTimeoutMs)
                val streams = TransportStreams(
                    inp = dialled.inputStream,
                    out = dialled.outputStream,
                    closer = {
                        runCatching { dialled.close() }
                        kotlinx.coroutines.runBlocking {
                            runCatching { tunnelManager.release(holdKey) }
                        }
                    },
                )
                handedOff = true
                return streams
            } finally {
                if (!handedOff) {
                    runCatching { conn?.close() }
                    runCatching { tunnelManager.release(holdKey) }
                }
            }
        }

        return withContext(Dispatchers.IO) {
            val sock = Socket()
            try {
                sock.connect(InetSocketAddress(parsed.host, parsed.port), CONNECT_TIMEOUT_MS)
                sock.soTimeout = readTimeoutMs
                TransportStreams(
                    inp = sock.getInputStream(),
                    out = sock.getOutputStream(),
                    closer = { runCatching { sock.close() } },
                )
            } catch (e: Throwable) {
                runCatching { sock.close() }
                throw if (e is IOException) e else IOException("Mutiny connect failed: ${e.message}", e)
            }
        }
    }

    internal fun readHttpResponse(inp: InputStream): Pair<Int, String> {
        val statusLine = readHeaderLine(inp)
            ?: throw IOException("Mutiny closed connection before HTTP status line")
        val status = statusLine.trim().split(Regex("\\s+")).getOrNull(1)?.toIntOrNull()
            ?: throw IOException("Malformed HTTP status line from Mutiny: $statusLine")

        var contentLength: Int? = null
        var sawTerminator = false
        for (i in 0 until MAX_HEADER_LINES) {
            val line = readHeaderLine(inp)
                ?: throw IOException("Unexpected EOF inside Mutiny HTTP headers")
            if (line.isEmpty()) {
                sawTerminator = true
                break
            }
            val colon = line.indexOf(':')
            if (colon <= 0) {
                throw IOException("Malformed HTTP response header line from Mutiny")
            }
            val k = line.substring(0, colon).trim().lowercase()
            val v = line.substring(colon + 1).trim()
            if (k == "transfer-encoding") {
                throw IOException("Unsupported Transfer-Encoding in Mutiny HTTP response: $v")
            }
            if (k == "content-length") {
                if (contentLength != null) {
                    throw IOException("Duplicate Content-Length header in Mutiny HTTP response")
                }
                if (v.isEmpty() || !v.all { it in '0'..'9' }) {
                    throw IOException("Invalid Content-Length: $v")
                }
                val len = v.toLongOrNull() ?: throw IOException("Invalid Content-Length: $v")
                if (len < 0 || len > MAX_RESPONSE_BYTES) {
                    throw IOException("Mutiny HTTP response exceeds $MAX_RESPONSE_BYTES byte cap")
                }
                contentLength = len.toInt()
            }
        }
        if (!sawTerminator) {
            throw IOException("Mutiny HTTP response exceeded $MAX_HEADER_LINES header lines without terminator")
        }

        val expectedLen = contentLength
        val bodyBytes = if (expectedLen != null) {
            val buf = ByteArray(expectedLen)
            var off = 0
            while (off < expectedLen) {
                val n = inp.read(buf, off, expectedLen - off)
                if (n < 0) throw IOException("Unexpected EOF reading Mutiny HTTP body ($off/$expectedLen)")
                off += n
            }
            buf
        } else {
            val out = ByteArrayOutputStream()
            val tmp = ByteArray(4096)
            while (true) {
                val n = inp.read(tmp)
                if (n < 0) break
                if (out.size() + n > MAX_RESPONSE_BYTES) {
                    throw IOException("Mutiny HTTP response exceeds $MAX_RESPONSE_BYTES byte cap")
                }
                out.write(tmp, 0, n)
            }
            out.toByteArray()
        }
        return status to String(bodyBytes, Charsets.UTF_8)
    }

    private fun readHeaderLine(inp: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var sawAny = false
        while (true) {
            val b = inp.read()
            if (b < 0) {
                return if (!sawAny) null else String(buf.toByteArray(), Charsets.UTF_8).trimEnd('\r')
            }
            sawAny = true
            if (b == '\n'.code) {
                return String(buf.toByteArray(), Charsets.UTF_8).trimEnd('\r')
            }
            if (buf.size() >= 8192) {
                throw IOException("Mutiny HTTP header line exceeds 8192 bytes")
            }
            buf.write(b)
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val NORMAL_READ_TIMEOUT_MS = 10_000
        private const val PAIRING_READ_TIMEOUT_MS = 65_000
        private const val MAX_HEADER_LINES = 64
        private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024

        fun parseMutinyUrl(raw: String, viaTunnel: Boolean): ParsedMutinyUrl {
            val url = raw.trim()
            require(url.isNotEmpty()) { "Mutiny URL must not be empty" }
            require(url.none { it.isWhitespace() || it.isISOControl() }) {
                "Mutiny URL must not contain whitespace or control characters"
            }
            require(!url.startsWith("https://", ignoreCase = true)) {
                "Mutiny's HTTP MCP listener speaks http:// over an encrypted tunnel or SSH loopback forward"
            }
            val rest = if (url.startsWith("http://", ignoreCase = true)) {
                url.substring("http://".length)
            } else {
                throw IllegalArgumentException("Mutiny URL must start with http://")
            }
            require('#' !in rest && '@' !in rest) { "Mutiny URL must not contain credentials or #fragment" }

            val slashIdx = rest.indexOf('/')
            val authority = if (slashIdx >= 0) rest.substring(0, slashIdx) else rest
            val rawPath = if (slashIdx >= 0) rest.substring(slashIdx) else "/mcp"
            val path = if (rawPath == "/" || rawPath.isEmpty()) "/mcp" else rawPath
            require(authority.isNotEmpty()) { "Mutiny URL is missing host" }

            val (host, port, bracketed) = if (authority.startsWith("[")) {
                val close = authority.indexOf(']')
                require(close > 1) { "Unterminated '[' in IPv6 Mutiny URL" }
                val v6 = authority.substring(1, close)
                val after = authority.substring(close + 1)
                val port = when {
                    after.isEmpty() -> 8730
                    after.startsWith(":") -> parsePort(after.substring(1))
                    else -> throw IllegalArgumentException("Unexpected characters after IPv6 literal: $after")
                }
                if (!viaTunnel) {
                    val parsedIp = runCatching { InetAddress.getByName(v6) }.getOrNull()
                        ?: throw IllegalArgumentException("Invalid IPv6 literal [$v6]")
                    require(isAllowedDirectPlaintextIp(parsedIp)) {
                        "Refusing plaintext HTTP to non-loopback IP [$v6]; select a Haven tunnel or use an SSH loopback forward"
                    }
                }
                Triple(v6, port, true)
            } else {
                val parts = authority.split(':')
                require(parts.size <= 2) {
                    "IPv6 literal in Mutiny URL must be enclosed in brackets, e.g. http://[200:...]:8730/mcp"
                }
                val h = parts[0]
                require(h.isNotEmpty()) { "Mutiny URL is missing host" }
                val p = if (parts.size == 2) parsePort(parts[1]) else 8730
                if (!viaTunnel) {
                    if (isIpLiteralCandidate(h)) {
                        val parsedIp = runCatching { InetAddress.getByName(h) }.getOrNull()
                            ?: throw IllegalArgumentException("Invalid IP literal $h")
                        require(isAllowedDirectPlaintextIp(parsedIp)) {
                            "Refusing plaintext HTTP to non-loopback IP $h; select a Haven tunnel or use an SSH loopback forward"
                        }
                    } else if (!h.equals("localhost", ignoreCase = true)) {
                        throw IllegalArgumentException(
                            "Select a Haven tunnel when using non-loopback hostname '$h', or pass a tunnel IP literal",
                        )
                    }
                }
                Triple(h, p, false)
            }

            val hostHeader = if (bracketed) "[$host]:$port" else "$host:$port"
            val canonicalUrl = "http://$hostHeader$path"
            return ParsedMutinyUrl(
                host = host,
                port = port,
                path = path,
                hostHeader = hostHeader,
                canonicalUrl = canonicalUrl,
            )
        }

        private fun parsePort(s: String): Int {
            val p = s.toIntOrNull() ?: throw IllegalArgumentException("Invalid TCP port '$s'")
            require(p in 1..65535) { "TCP port must be between 1 and 65535" }
            return p
        }

        private fun isIpLiteralCandidate(host: String): Boolean =
            host.all { it.isDigit() || it == '.' } || ':' in host

        internal fun isAllowedDirectPlaintextIp(addr: InetAddress): Boolean =
            // Only loopback is safe without an explicitly selected tunnel. RFC1918,
            // CGNAT, ULA, and even an overlay-looking address say nothing about the
            // actual interface or encryption carried by the route.
            addr.isLoopbackAddress
    }
}
