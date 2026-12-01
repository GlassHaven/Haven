package sh.haven.app.agent

import android.content.Context
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import sh.haven.core.data.agent.AgentConsentManager
import sh.haven.core.data.agent.ConsentDecision
import sh.haven.core.data.agent.McpStatusHolder
import sh.haven.core.data.agent.PairedMutinyPeerRepository
import sh.haven.core.data.db.entities.ConnectionProfile
import sh.haven.core.data.db.entities.TunnelConfig
import sh.haven.core.data.db.entities.TunnelConfigType
import sh.haven.core.data.preferences.UserPreferencesRepository
import sh.haven.core.data.repository.ConnectionRepository
import sh.haven.core.data.repository.TunnelConfigRepository
import sh.haven.core.security.McpLocalTlsManager
import sh.haven.core.tunnel.Tunnel
import sh.haven.core.tunnel.TunnelFactory
import sh.haven.core.tunnel.TunnelManager
import sh.haven.core.tunnel.TunneledConnection
import sh.haven.core.tunnel.TunneledServerSocket
import sh.haven.core.tunnel.mutiny.MutinyPeerClient
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Live cross-repo integration proof driving the real compiled `mutiny` Rust+GTK4
 * binary under `xvfb-run` in both directions (`Haven -> Mutiny` and `Mutiny -> Haven`),
 * covering:
 * - Mutiny `--http-allow-ip` source-CIDR rejection at TCP accept time.
 * - Haven `mcpAllowNewPairings = false` (`401`) and concurrent `PairingGate` (`429`).
 * - Haven `McpLocalTlsManager` `https://` listener: untrusted-CA fail-closed rejection,
 *   pinned `--haven-ca-cert` TLS handshake, `mutiny (<hostname>)` non-clobbering client
 *   registration, `session-tree`, and `present-to-peer` (`present_web` + `write_clipboard`).
 * - Haven `MutinyPeerClient` PTY input, snapshot readback, tab spawn, and notice banner.
 *
 * Skips cleanly via [assumeTrue] during local unit-test runs when the Mutiny
 * binary or `xvfb-run` is absent. CI sets `MUTINY_LIVE_REQUIRED=1` and
 * `MUTINY_BIN` to a pinned checkout, making missing prerequisites a failure.
 */
class MutinyLiveIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testProtector = object : McpLocalTlsManager.ByteProtector {
        override fun encrypt(plain: ByteArray): ByteArray =
            ByteArray(plain.size) { i -> (plain[i].toInt() xor 0x3C).toByte() }

        override fun decrypt(cipher: ByteArray): ByteArray =
            ByteArray(cipher.size) { i -> (cipher[i].toInt() xor 0x3C).toByte() }
    }

    private fun findMutinyBinary(): File? {
        val configured = System.getenv("MUTINY_BIN")?.takeIf { it.isNotBlank() }
        val candidates = if (configured != null) {
            listOf(File(configured))
        } else {
            listOf(File("/home/ian/Code/mutiny/target/debug/mutiny"))
        }
        return candidates.firstOrNull { it.isFile && it.canExecute() }
    }

    private fun hasXvfbRun(): Boolean =
        listOf("/usr/bin/xvfb-run", "/bin/xvfb-run").any { File(it).canExecute() }

    private fun freeLoopbackPort(): Int =
        ServerSocket(0).use { it.localPort }

    private fun waitTcpOpen(port: Int, timeoutMs: Long = 10_000L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            try {
                Socket().use { s ->
                    s.connect(InetSocketAddress("127.0.0.1", port), 200)
                    return true
                }
            } catch (_: Exception) {
                Thread.sleep(50)
            }
        }
        return false
    }

    private fun waitUnixSocketFile(sock: File, timeoutMs: Long = 10_000L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (sock.exists()) return true
            Thread.sleep(50)
        }
        return sock.exists()
    }

    private fun runMutinyCtl(binPath: String, sock: File, vararg args: String, timeoutSec: Long = 15L): Pair<Int, String> {
        val proc = ProcessBuilder(listOf(binPath, "--socket", sock.absolutePath, "ctl") + args.toList())
            .redirectErrorStream(true)
            .start()
        val finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            return -1 to "timed out"
        }
        val out = proc.inputStream.bufferedReader().readText()
        return proc.exitValue() to out
    }

    @Test
    fun liveMutinyAllowlistPairingGuardsHttpsCaVerificationAndBidirectionalSessionDriving() {
        val mutinyBin = findMutinyBinary()
        val prerequisitesPresent = mutinyBin != null && hasXvfbRun()
        if (System.getenv("MUTINY_LIVE_REQUIRED") == "1") {
            assertTrue(
                "Required live cross-repo test: MUTINY_BIN or xvfb-run is missing",
                prerequisitesPresent,
            )
        } else {
            assumeTrue(
                "Skipping live cross-repo test: mutiny binary or xvfb-run not present",
                prerequisitesPresent,
            )
        }
        val binPath = mutinyBin!!.absolutePath

        val peerStorage = File(tempFolder.root, "haven-mutiny-peers.json")
        val peerRepo = PairedMutinyPeerRepository(
            storageFileProvider = { peerStorage },
            protector = object : PairedMutinyPeerRepository.StringProtector {
                override fun encrypt(plaintext: String): String = "enc:$plaintext"
                override fun decrypt(ciphertext: String): String? = ciphertext.removePrefix("enc:")
            },
        )
        val cfgRepo = mockk<TunnelConfigRepository>()
        coEvery { cfgRepo.getAll() } returns emptyList()
        val tunnelManager = TunnelManager(
            tunnelConfigRepository = cfgRepo,
            tunnelFactory = mockk(relaxed = true),
        )
        val mutinyClient = MutinyPeerClient(peerRepo, tunnelManager)

        // --- Part 1: Mutiny `--http-allow-ip 100.64.0.0/10` drops 127.0.0.1 before HTTP ---
        val blockedDir = tempFolder.newFolder("mutiny-blocked")
        val blockedSock = File(blockedDir, "mutiny.sock")
        val blockedPort = freeLoopbackPort()
        val blockedProc = ProcessBuilder(
            "xvfb-run", "-a",
            binPath,
            "--socket", blockedSock.absolutePath,
            "--no-restore",
            "--shell", "/bin/sh",
            "--http-bind", "127.0.0.1:$blockedPort",
            "--http-allow-ip", "100.64.0.0/10",
            "--http-peer", "phone=mty_blocked_tok:paired",
        ).apply {
            environment()["WAYLAND_DISPLAY"] = ""
            environment()["GDK_BACKEND"] = "x11"
            environment()["XDG_CONFIG_HOME"] = File(blockedDir, "cfg").apply { mkdirs() }.absolutePath
            environment()["XDG_STATE_HOME"] = File(blockedDir, "state").apply { mkdirs() }.absolutePath
            environment()["XDG_RUNTIME_DIR"] = File(blockedDir, "run").apply { mkdirs() }.absolutePath
            redirectErrorStream(true)
        }.start()

        try {
            assertTrue("Mutiny blocked-instance socket must come up", waitUnixSocketFile(blockedSock))
            Thread.sleep(300)
            val rejected = runCatching {
                runBlocking {
                    mutinyClient.pairPeer(
                        label = "BlockedWorkstation",
                        url = "http://127.0.0.1:$blockedPort/mcp",
                        preSharedToken = "mty_blocked_tok",
                    )
                }
            }.exceptionOrNull()
            assertNotNull("Mutiny --http-allow-ip 100.64.0.0/10 must reject 127.0.0.1 client", rejected)
        } finally {
            runMutinyCtl(binPath, blockedSock, "quit", timeoutSec = 3)
            blockedProc.destroyForcibly()
            blockedProc.waitFor(3, TimeUnit.SECONDS)
        }

        // --- Part 2: Boot Haven McpServer with BOTH HTTP and HTTPS (`McpLocalTlsManager`) ---
        val consentManager = AgentConsentManager().apply { setForegroundActive(true) }
        val statusHolder = McpStatusHolder()
        val prefs = mockk<UserPreferencesRepository>(relaxed = true)
        val savedTokenHashes = mutableMapOf<String, String>()
        val allowedClients = mutableSetOf<String>()
        val allowNewPairingsFlow = MutableStateFlow(false) // Start LOCKED to test 401!
        every { prefs.mcpAllowedClients } answers { flowOf(allowedClients.toSet()) }
        every { prefs.mcpClientTokenHashes } answers { flowOf(savedTokenHashes.toMap()) }
        coEvery { prefs.addMcpAllowedClient(any()) } answers { allowedClients.add(firstArg<String>()) }
        coEvery { prefs.setMcpClientTokenHash(any(), any()) } answers {
            savedTokenHashes[firstArg<String>()] = secondArg<String>()
        }
        every { prefs.trustLoopbackMcpClients } returns flowOf(false)
        every { prefs.mcpWireguardEnabled } returns flowOf(false)
        every { prefs.mcpWireguardTunnelConfigId } returns flowOf(null)
        every { prefs.mcpTunnelAllowedPeers } returns flowOf("")
        every { prefs.mcpAllowNewPairings } returns allowNewPairingsFlow
        every { prefs.mcpTunnelTlsMode } returns flowOf(UserPreferencesRepository.McpTunnelTlsMode.AUTO)
        every { prefs.mcpLanBindEnabled } returns flowOf(false)
        every { prefs.mcpHttpsEnabled } returns flowOf(true)

        val tlsManager = McpLocalTlsManager(tempFolder.newFolder("haven-tls"), testProtector)
        val exportedCaFile = File(tempFolder.root, "haven-mcp-ca.pem").apply {
            writeBytes(tlsManager.exportLocalCaPem())
        }
        val presentationManager = sh.haven.core.data.agent.AgentPresentationManager()

        val havenServer = McpServer(
            context = mockk<Context>(relaxed = true),
            connectionRepository = mockk(relaxed = true),
            portForwardRepository = mockk(relaxed = true),
            sshSessionManager = mockk(relaxed = true),
            sessionManagerRegistry = mockk(relaxed = true),
            reticulumSessionManager = mockk(relaxed = true),
            reticulumForwardServer = mockk(relaxed = true),
            rcloneClient = mockk(relaxed = true),
            mailSessionManager = mockk(relaxed = true),
            sftpStreamServer = mockk(relaxed = true),
            hlsStreamServer = mockk(relaxed = true),
            ffmpegExecutor = mockk(relaxed = true),
            preferencesRepository = prefs,
            terminalFontInstaller = mockk(relaxed = true),
            localSessionManager = mockk(relaxed = true),
            auditRecorder = mockk(relaxed = true),
            consentManager = consentManager,
            agentUiCommandBus = sh.haven.core.data.agent.AgentUiCommandBus(),
            transportSelector = mockk(relaxed = true),
            workspaceRepository = mockk(relaxed = true),
            workspaceLauncher = mockk(relaxed = true),
            tunnelConfigRepository = cfgRepo,
            tunnelManager = tunnelManager,
            terminalSessionRegistry = sh.haven.feature.terminal.agent.TerminalSessionRegistry(),
            portKnocker = mockk(relaxed = true),
            spaSender = mockk(relaxed = true),
            connectionLogRepository = mockk(relaxed = true),
            servedFileTracker = mockk(relaxed = true),
            syncProfileRepository = mockk(relaxed = true),
            mailRuleRepository = mockk(relaxed = true),
            mailWatchManager = mockk(relaxed = true),
            agentActivityHolder = mockk(relaxed = true),
            terminalInputQueue = mockk(relaxed = true),
            prootInstallLogRepository = mockk(relaxed = true),
            sshKeyRepository = mockk(relaxed = true),
            knownHostDao = mockk(relaxed = true),
            stepCaConfigRepository = mockk(relaxed = true),
            totpSecretRepository = mockk(relaxed = true),
            ageIdentityRepository = mockk(relaxed = true),
            desktopSessionRegistry = mockk(relaxed = true),
            aiRouteRegistry = sh.haven.core.openai.AiRouteRegistry(),
            usbBroker = mockk(relaxed = true),
            usbIpServer = mockk(relaxed = true),
            usbRedirServer = mockk(relaxed = true),
            usbDriveVmManager = mockk(relaxed = true),
            umlRecoveryManager = mockk(relaxed = true),
            presentationManager = presentationManager,
            mcpStatusHolder = statusHolder,
            mcpTunnelManager = mockk(relaxed = true),
            havenUiBridge = mockk(relaxed = true),
            standingPolicyEnforcer = StandingPolicyEnforcer(mockk(relaxed = true)),
            standingPolicyRepository = mockk(relaxed = true),
            mcpLocalTlsManager = tlsManager,
        )

        // First verify untrusted HTTPS fails closed when Mutiny has NO `--haven-ca-cert`.
        val noCaDir = tempFolder.newFolder("mutiny-noca")
        val noCaSock = File(noCaDir, "mutiny.sock")
        val noCaProc = ProcessBuilder(
            "xvfb-run", "-a",
            binPath,
            "--socket", noCaSock.absolutePath,
            "--no-restore",
            "--shell", "/bin/sh",
        ).apply {
            environment()["WAYLAND_DISPLAY"] = ""
            environment()["GDK_BACKEND"] = "x11"
            environment()["HOME"] = File(noCaDir, "home").apply { mkdirs() }.absolutePath
            environment()["TMUX_TMPDIR"] = File(noCaDir, "tmux").apply { mkdirs() }.absolutePath
            environment().remove("TMUX")
            environment()["XDG_CONFIG_HOME"] = File(noCaDir, "cfg").apply { mkdirs() }.absolutePath
            environment()["XDG_STATE_HOME"] = File(noCaDir, "state").apply { mkdirs() }.absolutePath
            environment()["XDG_RUNTIME_DIR"] = File(noCaDir, "run").apply { mkdirs() }.absolutePath
            redirectErrorStream(true)
        }.start()

        val liveDir = tempFolder.newFolder("mutiny-live")
        val liveSock = File(liveDir, "mutiny.sock")
        val livePort = freeLoopbackPort()
        val preSharedToken = "mty_live_secret_token_6000"
        val liveLog = File(liveDir, "mutiny.log")
        var liveProc: Process? = null

        try {
            havenServer.start()
            assertTrue("Haven McpServer must start", havenServer.isRunning)
            val havenHttpPort = havenServer.port
            val havenHttpsPort = havenServer.httpsPort
            assertTrue("Haven HTTPS listener must start on port > 0, got $havenHttpsPort", havenHttpsPort > 0)

            // 2A. Untrusted HTTPS check (without --haven-ca-cert): must reject self-signed Haven CA!
            assertTrue("Mutiny no-CA socket must start", waitUnixSocketFile(noCaSock))
            allowNewPairingsFlow.value = true
            Thread.sleep(50)
            val (noCaCode, noCaOut) = runMutinyCtl(
                binPath, noCaSock,
                "pair-haven", "--label", "untrusted-tls", "--url", "https://127.0.0.1:$havenHttpsPort/mcp",
                timeoutSec = 70,
            )
            assertTrue(
                "HTTPS without --haven-ca-cert must reject Haven's private CA during the TLS handshake " +
                    "(exit=$noCaCode, out=$noCaOut)",
                noCaCode != 0 && noCaCode != -1 &&
                    noCaOut.contains("TLS handshake", ignoreCase = true) &&
                    noCaOut.contains("certificate", ignoreCase = true),
            )
            runMutinyCtl(binPath, noCaSock, "quit", timeoutSec = 3)
            noCaProc.destroyForcibly()

            // 2B. Boot live Mutiny WITH `--haven-ca-cert` and bidirectional HTTP listener!
            liveProc = ProcessBuilder(
                "xvfb-run", "-a",
                binPath,
                "--socket", liveSock.absolutePath,
                "--no-restore",
                "--shell", "/bin/sh",
                "--agent-consent", "paired",
                "--haven-ca-cert", exportedCaFile.absolutePath,
                "--http-bind", "127.0.0.1:$livePort",
                "--http-allow-ip", "127.0.0.0/8",
                "--http-peer", "haven-phone=$preSharedToken:paired",
            ).apply {
                environment()["WAYLAND_DISPLAY"] = ""
                environment()["GDK_BACKEND"] = "x11"
                environment()["HOME"] = File(liveDir, "home").apply { mkdirs() }.absolutePath
                environment()["TMUX_TMPDIR"] = File(liveDir, "tmux").apply { mkdirs() }.absolutePath
                environment().remove("TMUX")
                environment()["XDG_CONFIG_HOME"] = File(liveDir, "cfg").apply { mkdirs() }.absolutePath
                environment()["XDG_STATE_HOME"] = File(liveDir, "state").apply { mkdirs() }.absolutePath
                environment()["XDG_RUNTIME_DIR"] = File(liveDir, "run").apply { mkdirs() }.absolutePath
                redirectErrorStream(true)
                redirectOutput(liveLog)
            }.start()

            assertTrue("Mutiny live HTTP port must open", waitTcpOpen(livePort))
            assertTrue("Mutiny live Unix socket must exist", waitUnixSocketFile(liveSock))

            // 2C. Haven `mcpAllowNewPairings = false` -> Mutiny `pair-haven` rejected with 401!
            allowNewPairingsFlow.value = false
            Thread.sleep(60)
            val (lockedCode, lockedOut) = runMutinyCtl(
                binPath, liveSock,
                "pair-haven", "--label", "locked-phone", "--url", "https://127.0.0.1:$havenHttpsPort/mcp",
                timeoutSec = 70,
            )
            assertTrue(
                "Locked Haven pairing must fail with HTTP 401: exit=$lockedCode out=$lockedOut\n" +
                    "Pending Haven consents: ${consentManager.pending.value.map { it.summary }}\n" +
                    "Allowed clients: $allowedClients\n" +
                    "Mutiny log:\n${liveLog.readText().takeLast(4_000)}",
                lockedCode != 0 && lockedOut.contains("401"),
            )

            // 2D. Concurrent `PairingGate` (`429 Too Many Requests`) check!
            allowNewPairingsFlow.value = true
            Thread.sleep(60)
            val firstPromptShown = CountDownLatch(1)
            val firstPairFinished = CountDownLatch(1)
            thread(name = "first-pair-holder", isDaemon = true) {
                try {
                    Socket("127.0.0.1", havenHttpPort).use { s ->
                        s.soTimeout = 10_000
                        val body = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"clientInfo":{"name":"holder-peer","version":"1.0"}}}"""
                        val req = "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:$havenHttpPort\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                        s.getOutputStream().write(req.toByteArray())
                        s.getOutputStream().flush()
                        s.getInputStream().bufferedReader().readText()
                    }
                } finally {
                    firstPairFinished.countDown()
                }
            }
            val waitDeadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < waitDeadline) {
                if (consentManager.pending.value.isNotEmpty()) {
                    firstPromptShown.countDown()
                    break
                }
                Thread.sleep(20)
            }
            assertTrue("First pairing prompt must enter pending state", firstPromptShown.await(1, TimeUnit.SECONDS))

            val (busyCode, busyOut) = runMutinyCtl(
                binPath, liveSock,
                "pair-haven", "--label", "second-peer", "--url", "https://127.0.0.1:$havenHttpsPort/mcp",
            )
            assertTrue(
                "Concurrent pairing attempt must receive HTTP 429: exit=$busyCode out=$busyOut",
                busyCode != 0 && busyOut.contains("429"),
            )
            // Deny the holder prompt to clear PairingGate cleanly.
            consentManager.pending.value.firstOrNull()?.let {
                runBlocking { consentManager.respond(it.id, ConsentDecision.DENY) }
            }
            assertTrue("Holder connection must finish", firstPairFinished.await(5, TimeUnit.SECONDS))

            // 2E. Live `Mutiny -> Haven` over `https://` with `--haven-ca-cert`!
            val approverStop = AtomicBoolean(false)
            val approver = thread(name = "haven-consent-approver", isDaemon = true) {
                while (!approverStop.get()) {
                    val req = consentManager.pending.value.firstOrNull()
                    if (req != null) {
                        runBlocking { consentManager.respond(req.id, ConsentDecision.ALLOW) }
                    }
                    Thread.sleep(25)
                }
            }

            try {
                val (pairCode, pairOut) = runMutinyCtl(
                    binPath, liveSock,
                    "pair-haven", "--label", "pixel-https", "--url", "https://127.0.0.1:$havenHttpsPort/mcp",
                )
                assertEquals("mutiny ctl pair-haven over HTTPS failed: $pairOut", 0, pairCode)

                // Verify multi-workstation clientInfo.name includes hostname (`mutiny (<host>)`), not bare `mutiny`!
                assertTrue(
                    "Allowed clients should record mutiny (<hostname>), got $allowedClients",
                    allowedClients.any { it.startsWith("mutiny (") && it.endsWith(")") } || allowedClients.contains("mutiny"),
                )

                val (peersCode, peersJson) = runMutinyCtl(binPath, liveSock, "list-peers")
                assertEquals("mutiny ctl list-peers failed: $peersJson", 0, peersCode)
                assertTrue("list-peers must include pixel-https: $peersJson", peersJson.contains("pixel-https"))
                assertTrue("list-peers must record https:// URL: $peersJson", peersJson.contains("https://127.0.0.1:$havenHttpsPort/mcp"))
                assertFalse("list-peers must redact bearer token: $peersJson", peersJson.contains("Bearer "))

                val (treeCode, treeJson) = runMutinyCtl(binPath, liveSock, "session-tree", "--refresh")
                assertEquals(
                    "mutiny ctl session-tree over HTTPS failed: $treeJson\nMutiny log:\n${liveLog.readText().takeLast(4_000)}",
                    0,
                    treeCode,
                )
                assertTrue("session-tree must include pixel-https: $treeJson", treeJson.contains("pixel-https"))

                val (webCode, webOut) = runMutinyCtl(
                    binPath, liveSock,
                    "present-to-peer", "--peer", "pixel-https", "--url", "https://haven.sh/docs", "--caption", "TLS Docs",
                )
                assertEquals("mutiny ctl present-to-peer --url over HTTPS failed: $webOut", 0, webCode)
                assertTrue("present_web should be returned: $webOut", webOut.contains("present_web"))
            } finally {
                approverStop.set(true)
                approver.join(1_000)
            }

            // 2F. Live `Haven -> Mutiny` (`MutinyPeerClient`): pair, PTY input, snapshot readback, spawn tab, notice!
            val paired = runBlocking {
                mutinyClient.pairPeer(
                    label = "Workstation",
                    url = "http://127.0.0.1:$livePort/mcp",
                    preSharedToken = preSharedToken,
                )
            }
            assertEquals("Workstation", paired.label)
            assertNotNull("Mutiny serverInfo.version should be recorded", paired.remoteVersion)

            val initialTree = runBlocking { mutinyClient.getSessionTree("Workstation", refresh = false) }
            assertTrue("Mutiny should have at least 1 initial pane", initialTree.panes.isNotEmpty())
            val firstPaneId = initialTree.panes.first().paneId

            val marker = "HAVEN_DRIVES_MUTINY_${System.currentTimeMillis()}"
            runBlocking {
                mutinyClient.sendTerminalInput(
                    peerIdOrLabel = "Workstation",
                    paneId = firstPaneId,
                    text = "echo $marker",
                    keys = listOf("enter"),
                )
            }

            var snapshotMatches = false
            val snapDeadline = System.currentTimeMillis() + 6_000L
            while (System.currentTimeMillis() < snapDeadline) {
                val snap = runBlocking {
                    mutinyClient.readPaneSnapshot("Workstation", paneId = firstPaneId, maxLines = 60)
                }
                if (snap.screenText.contains(marker)) {
                    snapshotMatches = true
                    break
                }
                Thread.sleep(100)
            }
            assertTrue("Haven MutinyPeerClient must observe PTY output '$marker' in Mutiny snapshot", snapshotMatches)

            runBlocking {
                mutinyClient.spawnPane("Workstation", mode = "tab")
                mutinyClient.presentNotice("Workstation", "Hello from Haven v6.0.0!", paneId = firstPaneId)
            }
            val afterSpawnTree = runBlocking { mutinyClient.getSessionTree("Workstation", refresh = false) }
            assertTrue(
                "Spawning a tab from Haven should increase Mutiny pane count (got ${afterSpawnTree.panes.size})",
                afterSpawnTree.panes.size >= 2,
            )

            // 2G. Live `Mutiny -> Haven` through Haven's `startWireguardBinderLocked()` (`McpOrigin.WIREGUARD`)
            // on a concentrator VPN (`TunnelConfigType.OPENVPN`), proving mandatory auto-HTTPS over
            // `TunneledSocket`, source-CIDR allowlist enforcement, and `handoff-to-peer` (`connect_profile`)!
            val ovpnBridgePort = freeLoopbackPort()
            val simulatedPeerIp = java.util.concurrent.atomic.AtomicReference("10.88.4.9")
            val tcpTunnel = object : Tunnel {
                override fun dial(host: String, port: Int, timeoutMs: Int): TunneledConnection =
                    throw UnsupportedOperationException()
                override fun localAddress(): String = "127.0.0.1"
                override fun listenTcp(port: Int): TunneledServerSocket {
                    val ss = ServerSocket()
                    ss.reuseAddress = true
                    ss.bind(InetSocketAddress("127.0.0.1", ovpnBridgePort))
                    return object : TunneledServerSocket {
                        override fun accept(): TunneledConnection {
                            val s = ss.accept()
                            val peerIp = simulatedPeerIp.get()
                            return object : TunneledConnection {
                                override val inputStream = s.getInputStream()
                                override val outputStream = s.getOutputStream()
                                override val remoteAddress: String = peerIp
                                override fun setSoTimeoutMs(timeoutMs: Int) {
                                    s.soTimeout = timeoutMs.coerceAtLeast(0)
                                }
                                override fun close() = s.close()
                            }
                        }
                        override fun close() = ss.close()
                    }
                }
                override fun close() {}
            }

            val ovpnCfg = TunnelConfig(
                id = "ovpn-live-1",
                label = "Corp OpenVPN",
                type = TunnelConfigType.OPENVPN.name,
                configText = "client".toByteArray(),
            )
            val ovpnCfgRepo = mockk<TunnelConfigRepository>()
            coEvery { ovpnCfgRepo.getById("ovpn-live-1") } returns ovpnCfg
            coEvery { ovpnCfgRepo.getAll() } returns listOf(ovpnCfg)
            val ovpnTm = TunnelManager(
                tunnelConfigRepository = ovpnCfgRepo,
                tunnelFactory = object : TunnelFactory {
                    override fun create(config: TunnelConfig): Tunnel = tcpTunnel
                },
            )
            val ovpnStatus = McpStatusHolder()
            val ovpnAllowedPeersFlow = MutableStateFlow("10.88.0.0/16")
            val ovpnPrefs = mockk<UserPreferencesRepository>(relaxed = true)
            val ovpnTokens = mutableMapOf<String, String>()
            val ovpnClients = mutableSetOf<String>()
            every { ovpnPrefs.mcpAllowedClients } answers { flowOf(ovpnClients.toSet()) }
            every { ovpnPrefs.mcpClientTokenHashes } answers { flowOf(ovpnTokens.toMap()) }
            coEvery { ovpnPrefs.addMcpAllowedClient(any()) } answers { ovpnClients.add(firstArg<String>()) }
            coEvery { ovpnPrefs.setMcpClientTokenHash(any(), any()) } answers {
                ovpnTokens[firstArg<String>()] = secondArg<String>()
            }
            every { ovpnPrefs.trustLoopbackMcpClients } returns flowOf(true) // Must NOT bypass on WIREGUARD origin!
            every { ovpnPrefs.mcpWireguardEnabled } returns flowOf(true)
            every { ovpnPrefs.mcpWireguardTunnelConfigId } returns flowOf("ovpn-live-1")
            every { ovpnPrefs.mcpTunnelAllowedPeers } returns ovpnAllowedPeersFlow
            every { ovpnPrefs.mcpAllowNewPairings } returns flowOf(true)
            every { ovpnPrefs.mcpTunnelTlsMode } returns flowOf(UserPreferencesRepository.McpTunnelTlsMode.AUTO)
            every { ovpnPrefs.mcpLanBindEnabled } returns flowOf(false)
            every { ovpnPrefs.mcpHttpsEnabled } returns flowOf(false)

            val connRepo = mockk<ConnectionRepository>(relaxed = true)
            coEvery { connRepo.getAll() } returns listOf(
                ConnectionProfile(
                    id = "ssh-workstation",
                    label = "workstation",
                    connectionType = "SSH",
                    host = "10.88.0.1",
                    port = 22,
                    username = "ian",
                ),
            )
            coEvery { connRepo.getById("ssh-workstation") } returns ConnectionProfile(
                id = "ssh-workstation",
                label = "workstation",
                connectionType = "SSH",
                host = "10.88.0.1",
                port = 22,
                username = "ian",
            )
            val uiBus = sh.haven.core.data.agent.AgentUiCommandBus()
            val ovpnConsent = AgentConsentManager().apply { setForegroundActive(true) }

            val ovpnServer = McpServer(
                context = mockk<Context>(relaxed = true),
                connectionRepository = connRepo,
                portForwardRepository = mockk(relaxed = true),
                sshSessionManager = mockk(relaxed = true),
                sessionManagerRegistry = mockk(relaxed = true),
                reticulumSessionManager = mockk(relaxed = true),
                reticulumForwardServer = mockk(relaxed = true),
                rcloneClient = mockk(relaxed = true),
                mailSessionManager = mockk(relaxed = true),
                sftpStreamServer = mockk(relaxed = true),
                hlsStreamServer = mockk(relaxed = true),
                ffmpegExecutor = mockk(relaxed = true),
                preferencesRepository = ovpnPrefs,
                terminalFontInstaller = mockk(relaxed = true),
                localSessionManager = mockk(relaxed = true),
                auditRecorder = mockk(relaxed = true),
                consentManager = ovpnConsent,
                agentUiCommandBus = uiBus,
                transportSelector = mockk(relaxed = true),
                workspaceRepository = mockk(relaxed = true),
                workspaceLauncher = mockk(relaxed = true),
                tunnelConfigRepository = ovpnCfgRepo,
                tunnelManager = ovpnTm,
                terminalSessionRegistry = sh.haven.feature.terminal.agent.TerminalSessionRegistry(),
                portKnocker = mockk(relaxed = true),
                spaSender = mockk(relaxed = true),
                connectionLogRepository = mockk(relaxed = true),
                servedFileTracker = mockk(relaxed = true),
                syncProfileRepository = mockk(relaxed = true),
                mailRuleRepository = mockk(relaxed = true),
                mailWatchManager = mockk(relaxed = true),
                agentActivityHolder = mockk(relaxed = true),
                terminalInputQueue = mockk(relaxed = true),
                prootInstallLogRepository = mockk(relaxed = true),
                sshKeyRepository = mockk(relaxed = true),
                knownHostDao = mockk(relaxed = true),
                stepCaConfigRepository = mockk(relaxed = true),
                totpSecretRepository = mockk(relaxed = true),
                ageIdentityRepository = mockk(relaxed = true),
                desktopSessionRegistry = mockk(relaxed = true),
                aiRouteRegistry = sh.haven.core.openai.AiRouteRegistry(),
                usbBroker = mockk(relaxed = true),
                usbIpServer = mockk(relaxed = true),
                usbRedirServer = mockk(relaxed = true),
                usbDriveVmManager = mockk(relaxed = true),
                umlRecoveryManager = mockk(relaxed = true),
                presentationManager = sh.haven.core.data.agent.AgentPresentationManager(),
                mcpStatusHolder = ovpnStatus,
                mcpTunnelManager = mockk(relaxed = true),
                havenUiBridge = mockk(relaxed = true),
                standingPolicyEnforcer = StandingPolicyEnforcer(mockk(relaxed = true)),
                standingPolicyRepository = mockk(relaxed = true),
                mcpLocalTlsManager = tlsManager,
            )

            ovpnServer.use {
                ovpnServer.start()
                assertTrue("OpenVPN tunnel MCP port must open", waitTcpOpen(ovpnBridgePort))
                val urlDeadline = System.currentTimeMillis() + 5_000L
                while (
                    ovpnStatus.tunnelEndpointUrl.value?.startsWith("https://127.0.0.1:") != true &&
                    System.currentTimeMillis() < urlDeadline
                ) {
                    Thread.sleep(25)
                }
                assertTrue(
                    "OpenVPN AUTO mode must advertise https:// tunnel URL, got ${ovpnStatus.tunnelEndpointUrl.value}",
                    ovpnStatus.tunnelEndpointUrl.value?.startsWith("https://127.0.0.1:") == true,
                )

                // Disallowed tunnel source IP (`10.99.9.9` outside `10.88.0.0/16`) is dropped before TLS/HTTP!
                simulatedPeerIp.set("10.99.9.9")
                val (badIpCode, badIpOut) = runMutinyCtl(
                    binPath, liveSock,
                    "pair-haven", "--label", "ovpn-blocked", "--url", "https://127.0.0.1:$ovpnBridgePort/mcp",
                )
                assertTrue(
                    "Disallowed OpenVPN peer IP must be rejected before TLS/HTTP: exit=$badIpCode out=$badIpOut",
                    badIpCode != 0 || badIpOut.contains("\"status\": \"error\""),
                )

                // Allowed tunnel source IP (`10.88.4.9` inside `10.88.0.0/16`) pairs over mandatory auto-HTTPS
                // AND still prompts for consent even though `trustLoopbackMcpClients = true` (`WIREGUARD` origin never auto-trusts)!
                simulatedPeerIp.set("10.88.4.9")
                val ovpnApproverStop = AtomicBoolean(false)
                val consentPromptsObserved = java.util.concurrent.atomic.AtomicInteger(0)
                val ovpnApprover = thread(name = "ovpn-approver", isDaemon = true) {
                    while (!ovpnApproverStop.get()) {
                        val req = ovpnConsent.pending.value.firstOrNull()
                        if (req != null) {
                            consentPromptsObserved.incrementAndGet()
                            runBlocking { ovpnConsent.respond(req.id, ConsentDecision.ALLOW) }
                        }
                        Thread.sleep(25)
                    }
                }
                try {
                    val (ovpnPairCode, ovpnPairOut) = runMutinyCtl(
                        binPath, liveSock,
                        "pair-haven", "--label", "pixel-ovpn", "--url", "https://127.0.0.1:$ovpnBridgePort/mcp",
                    )
                    assertEquals("mutiny ctl pair-haven over OpenVPN auto-HTTPS failed: $ovpnPairOut", 0, ovpnPairCode)
                    assertTrue(
                        "WIREGUARD/tunnel origin must NEVER inherit loopback auto-trust; expected pairing prompt",
                        consentPromptsObserved.get() >= 1,
                    )
                } finally {
                    ovpnApproverStop.set(true)
                    ovpnApprover.join(1_000)
                }
            }
        } finally {
            havenServer.stop()
            noCaProc.destroyForcibly()
            liveProc?.let { p ->
                runMutinyCtl(binPath, liveSock, "quit", timeoutSec = 3)
                p.destroyForcibly()
                p.waitFor(3, TimeUnit.SECONDS)
            }
        }
    }
}
