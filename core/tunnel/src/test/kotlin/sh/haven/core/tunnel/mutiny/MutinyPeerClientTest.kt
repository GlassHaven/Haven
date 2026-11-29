package sh.haven.core.tunnel.mutiny

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import sh.haven.core.data.agent.PairedMutinyPeerRepository
import sh.haven.core.data.db.entities.TunnelConfig
import sh.haven.core.data.db.entities.TunnelConfigType
import sh.haven.core.data.repository.TunnelConfigRepository
import sh.haven.core.tunnel.Tunnel
import sh.haven.core.tunnel.TunnelFactory
import sh.haven.core.tunnel.TunnelManager
import sh.haven.core.tunnel.TunneledConnection
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class MutinyPeerClientTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val xorProtector = object : PairedMutinyPeerRepository.StringProtector {
        override fun encrypt(plaintext: String): String {
            val bytes = plaintext.toByteArray(Charsets.UTF_8)
            val obf = ByteArray(bytes.size) { i -> (bytes[i].toInt() xor 0x6B).toByte() }
            return "ENC:" + java.util.Base64.getEncoder().encodeToString(obf)
        }

        override fun decrypt(ciphertext: String): String {
            val raw = java.util.Base64.getDecoder().decode(ciphertext.removePrefix("ENC:"))
            val out = ByteArray(raw.size) { i -> (raw[i].toInt() xor 0x6B).toByte() }
            return String(out, Charsets.UTF_8)
        }
    }

    @Test
    fun repositoryEncryptsBearerTokensAtRestAndRedactsSummaries() = runBlocking {
        val storeFile = tempFolder.newFile("mutiny-peers.json")
        storeFile.delete()

        val repo1 = PairedMutinyPeerRepository(
            storageFileProvider = { storeFile },
            protector = xorProtector,
        )
        repo1.upsert(
            sh.haven.core.data.agent.PairedMutinyPeer(
                id = "peer-1",
                label = "Studio",
                url = "http://[201:db8::5]:8730/mcp",
                bearerToken = "mty_super_secret_token_value",
                tunnelConfigId = "ygg-1",
                defaultSshProfileId = "ssh-studio",
                remoteVersion = "1.0.0",
                pairedAtMs = 1700000000000L,
            ),
        )

        val onDisk = storeFile.readText(Charsets.UTF_8)
        assertFalse("Plaintext mty_ token must never appear on disk: $onDisk", onDisk.contains("mty_super_secret"))

        val repo2 = PairedMutinyPeerRepository(
            storageFileProvider = { storeFile },
            protector = xorProtector,
        )
        val loaded = repo2.getByIdOrLabel("Studio")
        assertNotNull(loaded)
        assertEquals("mty_super_secret_token_value", loaded!!.bearerToken)
        assertEquals("ygg-1", loaded.tunnelConfigId)
        assertEquals("ssh-studio", loaded.defaultSshProfileId)

        val redacted = loaded.toRedactedJson().toString()
        assertFalse("Redacted JSON must never contain bearerToken: $redacted", redacted.contains("mty_super_secret"))
    }

    @Test
    fun urlValidationAllowsOnlyLoopbackPlaintextAndRequiresTunnelForEveryOtherIp() {
        for (allowed in listOf(
            "http://127.0.0.1:8730/mcp",
            "http://localhost:8730/mcp",
            "http://[::1]:8730/mcp",
        )) {
            val parsed = MutinyPeerClient.parseMutinyUrl(allowed, viaTunnel = false)
            assertEquals("/mcp", parsed.path)
        }

        for (remote in listOf(
            "http://100.64.0.10:8730/mcp",
            "http://192.168.1.50:8730/mcp",
            "http://10.8.0.2:8730/mcp",
            "http://[fd12:3456::1]:8730/mcp",
            "http://[201:abcd::9]:8730/mcp",
            "http://8.8.8.8:8730/mcp",
        )) {
            try {
                MutinyPeerClient.parseMutinyUrl(remote, viaTunnel = false)
                fail("Expected non-loopback plaintext HTTP without a tunnel to be rejected: $remote")
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message.orEmpty().contains("plaintext"))
            }

            // An explicitly selected Haven tunnel is the positive control: the same
            // destination remains usable without any direct-socket fallback.
            val viaTunnel = MutinyPeerClient.parseMutinyUrl(remote, viaTunnel = true)
            assertEquals(8730, viaTunnel.port)
        }
    }

    @Test
    fun pairSessionTreeHandoffSnapshotAndPresentRoundTripThroughTunnelWithNoClearnetFallback() = runBlocking {
        val storeFile = tempFolder.newFile("mutiny-peers-rpc.json").also { it.delete() }
        val repo = PairedMutinyPeerRepository(
            storageFileProvider = { storeFile },
            protector = xorProtector,
        )

        val lastAuthHeader = AtomicReference<String?>(null)
        val lastToolCall = AtomicReference<JSONObject?>(null)

        val fakeMutinyTunnel = object : Tunnel {
            override fun dial(host: String, port: Int, timeoutMs: Int): TunneledConnection {
                assertEquals("201:db8::42", host)
                assertEquals(8730, port)
                return serveOneFakeMutinyHttpRpc(lastAuthHeader, lastToolCall)
            }
            override fun close() {}
        }

        val yggCfg = TunnelConfig(
            id = "ygg-mesh",
            label = "Yggdrasil",
            type = TunnelConfigType.YGGDRASIL.name,
            configText = "{}".toByteArray(),
        )
        val cfgRepo = mockk<TunnelConfigRepository>()
        coEvery { cfgRepo.getById("ygg-mesh") } returns yggCfg

        val tm = TunnelManager(
            tunnelConfigRepository = cfgRepo,
            tunnelFactory = object : TunnelFactory {
                override fun create(config: TunnelConfig): Tunnel = fakeMutinyTunnel
            },
        )

        val client = MutinyPeerClient(
            peerRepository = repo,
            tunnelManager = tm,
        )

        // 1. Symmetric tap-to-pair over Yggdrasil tunnel
        val paired = client.pairPeer(
            label = "Workstation",
            url = "http://[201:db8::42]:8730/mcp",
            tunnelConfigId = "ygg-mesh",
            defaultSshProfileId = "ssh-workstation",
            clientName = "Haven (Pixel 9)",
            clientVersion = "6.0.0",
        )
        assertTrue("Local peer id must be generated by Haven", paired.id.isNotBlank() && paired.id != "peer-mutiny-1")
        assertEquals("peer-mutiny-1", paired.remotePeerId)
        assertEquals("mty_minted_by_mutiny_42", paired.bearerToken)
        assertEquals("1.0.0", paired.remoteVersion)

        // 1B. A second peer returning the SAME remote sh.mutiny/peerId must NOT overwrite Workstation!
        val second = client.pairPeer(
            label = "Studio",
            url = "http://[201:db8::42]:8730/mcp",
            tunnelConfigId = "ygg-mesh",
            clientName = "Haven (Pixel 9)",
            clientVersion = "6.0.0",
        )
        assertTrue(second.id != paired.id)
        assertEquals(2, repo.getAll().size)
        assertNotNull(repo.getByIdOrLabel("Workstation"))
        assertNotNull(repo.getByIdOrLabel("Studio"))
        repo.remove("Studio")

        // 2. Fetch session tree + workspace panes with Bearer auth
        val tree = client.getSessionTree("Workstation", refresh = true)
        assertEquals("Bearer mty_minted_by_mutiny_42", lastAuthHeader.get())
        assertEquals(1, tree.muxSessions.size)
        assertEquals("meta", tree.muxSessions.first().name)
        assertEquals("tmux", tree.muxSessions.first().muxKind)
        assertEquals(1, tree.panes.size)
        assertEquals(7L, tree.panes.first().paneId)

        // 3. Handoff session to Mutiny (`open_session`)
        client.openSession("Workstation", name = "haven-build", kind = "tmux", mode = "tab")
        assertEquals("open_session", lastToolCall.get()?.optString("name"))

        // 4. Read pane snapshot + send terminal input + present notice
        val snap = client.readPaneSnapshot("Workstation", paneId = 7L, maxLines = 40)
        assertTrue(snap.screenText.contains("cargo test"))

        client.sendTerminalInput("Workstation", paneId = 7L, text = "ls -la", keys = listOf("enter"))
        assertEquals("send_terminal_input", lastToolCall.get()?.optString("name"))

        client.presentNotice("Workstation", message = "Check PR #42", paneId = 7L)
        assertEquals("present_notice", lastToolCall.get()?.optString("name"))

        // 5. Verify fail-closed (no clearnet fallback) if tunnel config disappears!
        coEvery { cfgRepo.getById("missing-tunnel") } returns null
        repo.upsert(paired.copy(id = "broken", label = "Broken", tunnelConfigId = "missing-tunnel"))
        try {
            client.getSessionTree("Broken")
            fail("Expected IOException when configured tunnel is missing")
        } catch (_: IOException) {
            // expected — never falls back to direct socket
        }

        // 6. Strict HTTP response parser rejects negative/duplicate Content-Length, TE, and >64 headers!
        val malformedResponses = listOf(
            "HTTP/1.1 200 OK\r\nContent-Length: -1\r\n\r\n",
            "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nContent-Length: 20\r\n\r\n{}",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\n{}\r\n0\r\n\r\n",
            "HTTP/1.1 200 OK\r\n" + (1..65).joinToString("") { "X-H-$it: v\r\n" } + "\r\n",
        )
        for (raw in malformedResponses) {
            try {
                client.readHttpResponse(raw.toByteArray(Charsets.US_ASCII).inputStream())
                fail("Expected IOException for malformed response: ${raw.take(60)}")
            } catch (_: IOException) {
                // expected — never NegativeArraySizeException or header desync
            }
        }
    }

    @Test
    fun rpcDeadlineIsTotalAcrossDribbledResponse() = runBlocking {
        val server = ServerSocket(0)
        val writer = thread(isDaemon = true) {
            runCatching {
                server.accept().use { socket ->
                    val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                    reader.readLine()
                    var contentLength = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Content-Length:", ignoreCase = true)) {
                            contentLength = line.substringAfter(':').trim().toInt()
                        }
                    }
                    val requestBody = CharArray(contentLength)
                    var offset = 0
                    while (offset < contentLength) {
                        val count = reader.read(requestBody, offset, contentLength - offset)
                        if (count < 0) break
                        offset += count
                    }
                    val out = socket.getOutputStream()
                    for (chunk in listOf(
                        "HTTP/1.1 200 OK\r\n",
                        "Content-Type: application/json\r\n",
                        "Content-Length: 2\r\n",
                        "\r\n",
                        "{",
                        "}",
                    )) {
                        out.write(chunk.toByteArray(Charsets.US_ASCII))
                        out.flush()
                        Thread.sleep(50)
                    }
                }
            }
        }
        val client = MutinyPeerClient(mockk(relaxed = true), mockk(relaxed = true))
        val parsed = MutinyPeerClient.parseMutinyUrl(
            "http://127.0.0.1:${server.localPort}/mcp",
            viaTunnel = false,
        )
        val started = System.currentTimeMillis()
        try {
            client.rpcCallRaw(parsed, null, null, "ping", JSONObject(), readTimeoutMs = 200)
            fail("A drip-fed response must exceed the total RPC deadline")
        } catch (e: SocketTimeoutException) {
            val elapsed = System.currentTimeMillis() - started
            assertTrue("total deadline must fire before the response completes: ${elapsed}ms", elapsed < 1_500)
        } finally {
            runCatching { server.close() }
            writer.join(2_000)
        }
    }

    private fun serveOneFakeMutinyHttpRpc(
        lastAuthHeader: AtomicReference<String?>,
        lastToolCall: AtomicReference<JSONObject?>,
    ): TunneledConnection {
        val c2sOut = PipedOutputStream()
        val c2sIn = PipedInputStream(c2sOut, 65536)
        val s2cOut = PipedOutputStream()
        val s2cIn = PipedInputStream(s2cOut, 65536)

        thread(isDaemon = true) {
            try {
                val reader = BufferedReader(InputStreamReader(c2sIn, Charsets.UTF_8))
                val reqLine = reader.readLine() ?: return@thread
                var contentLen = 0
                var auth: String? = null
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        val k = line.substring(0, idx).trim().lowercase()
                        val v = line.substring(idx + 1).trim()
                        if (k == "content-length") contentLen = v.toInt()
                        if (k == "authorization") auth = v
                    }
                }
                lastAuthHeader.set(auth)
                val bodyChars = CharArray(contentLen)
                var off = 0
                while (off < contentLen) {
                    val n = reader.read(bodyChars, off, contentLen - off)
                    if (n <= 0) break
                    off += n
                }
                val rpc = JSONObject(String(bodyChars, 0, off))
                val id = rpc.opt("id")
                val method = rpc.optString("method")
                val params = rpc.optJSONObject("params") ?: JSONObject()

                val respJson = when {
                    !reqLine.startsWith("POST /mcp") -> {
                        writeRawHttp(s2cOut, 404, """{"error":"not found"}""")
                        return@thread
                    }
                    method == "initialize" && auth == null -> {
                        JSONObject().apply {
                            put("jsonrpc", "2.0")
                            put("id", id)
                            put("result", JSONObject().apply {
                                put("protocolVersion", "2025-06-18")
                                put("serverInfo", JSONObject().put("name", "mutiny").put("version", "1.0.0"))
                                put("_meta", JSONObject()
                                    .put("sh.mutiny/pairingToken", "mty_minted_by_mutiny_42")
                                    .put("sh.mutiny/peerId", "peer-mutiny-1"))
                            })
                        }
                    }
                    auth != "Bearer mty_minted_by_mutiny_42" -> {
                        writeRawHttp(s2cOut, 401, """{"jsonrpc":"2.0","id":null,"error":{"code":-32001,"message":"unpaired"}}""")
                        return@thread
                    }
                    method == "tools/call" -> {
                        lastToolCall.set(params)
                        val toolName = params.optString("name")
                        val ipcPayload = when (toolName) {
                            "session_tree" -> JSONObject()
                                .put("status", "ok")
                                .put("session_tree", JSONObject()
                                    .put("scanned_at_ms", 1234L)
                                    .put("groups", JSONArray().put(
                                        JSONObject()
                                            .put("id", "local")
                                            .put("kind", "local")
                                            .put("title", "Local")
                                            .put("items", JSONArray().put(
                                                JSONObject()
                                                    .put("id", "tmux:meta")
                                                    .put("node_kind", "mux-session")
                                                    .put("name", "meta")
                                                    .put("subtitle", "2 windows")
                                                    .put("mux_kind", "tmux")
                                                    .put("attached", true)
                                                    .put("activatable", true),
                                            )),
                                    )))
                            "list_workspace" -> JSONObject()
                                .put("status", "ok")
                                .put("workspace", JSONObject().put("windows", JSONArray().put(
                                    JSONObject()
                                        .put("id", 1)
                                        .put("tabs", JSONArray().put(
                                            JSONObject()
                                                .put("id", 1)
                                                .put("title", "dev")
                                                .put("panes", JSONArray().put(
                                                    JSONObject()
                                                        .put("id", 7)
                                                        .put("title", "zsh — ~/Code/mutiny")
                                                        .put("cwd", "/home/ian/Code/mutiny"),
                                                )),
                                        )),
                                )))
                            "read_pane_snapshot" -> JSONObject()
                                .put("status", "ok")
                                .put("snapshot", JSONObject()
                                    .put("pane", 7)
                                    .put("title", "zsh")
                                    .put("cols", 100)
                                    .put("rows", 30)
                                    .put("lines", JSONArray().put("$ cargo test").put("test result: ok.")))
                            else -> JSONObject().put("status", "ok")
                        }
                        JSONObject().apply {
                            put("jsonrpc", "2.0")
                            put("id", id)
                            put("result", JSONObject()
                                .put("isError", false)
                                .put("content", JSONArray().put(
                                    JSONObject().put("type", "text").put("text", ipcPayload.toString()),
                                )))
                        }
                    }
                    else -> JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", JSONObject())
                }
                writeRawHttp(s2cOut, 200, respJson.toString())
            } finally {
                runCatching { s2cOut.close() }
            }
        }

        return object : TunneledConnection {
            override val inputStream: InputStream = s2cIn
            override val outputStream: OutputStream = c2sOut
            override fun close() {
                runCatching { c2sOut.close() }
                runCatching { s2cIn.close() }
            }
        }
    }

    private fun writeRawHttp(out: OutputStream, status: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val reason = when (status) {
            200 -> "OK"
            401 -> "Unauthorized"
            429 -> "Too Many Requests"
            else -> "Error"
        }
        val head = "HTTP/1.1 $status $reason\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }
}
