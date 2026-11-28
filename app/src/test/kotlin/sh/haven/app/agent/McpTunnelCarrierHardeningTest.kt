package sh.haven.app.agent

import android.content.Context
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import sh.haven.core.data.agent.AgentConsentManager
import sh.haven.core.data.agent.ConsentDecision
import sh.haven.core.data.agent.McpStatusHolder
import sh.haven.core.data.db.entities.TunnelConfig
import sh.haven.core.data.db.entities.TunnelConfigType
import sh.haven.core.data.preferences.UserPreferencesRepository
import sh.haven.core.data.repository.TunnelConfigRepository
import sh.haven.core.security.McpLocalTlsManager
import sh.haven.core.tunnel.Tunnel
import sh.haven.core.tunnel.TunnelFactory
import sh.haven.core.tunnel.TunnelManager
import sh.haven.core.tunnel.TunneledConnection
import sh.haven.core.tunnel.TunneledServerSocket
import sh.haven.core.tunnel.TunneledSocket
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.SocketTimeoutException
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import kotlin.concurrent.thread

class McpTunnelCarrierHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testProtector = object : McpLocalTlsManager.ByteProtector {
        override fun encrypt(plain: ByteArray): ByteArray =
            ByteArray(plain.size) { i -> (plain[i].toInt() xor 0x5A).toByte() }

        override fun decrypt(cipher: ByteArray): ByteArray =
            ByteArray(cipher.size) { i -> (cipher[i].toInt() xor 0x5A).toByte() }
    }

    @Test
    fun mcpIpAllowlistMatchesIpv4Ipv6YggdrasilAndFailsClosedWhenRemoteNull() {
        val list = McpIpAllowlist.parse("100.64.0.0/10, 10.99.0.5, 200::/7")
        assertTrue(list.allows("100.101.4.9"))
        assertFalse(list.allows("100.128.0.1"))
        assertTrue(list.allows("10.99.0.5"))
        assertFalse(list.allows("10.99.0.6"))
        assertTrue(list.allows("::ffff:10.99.0.5"))
        assertTrue(list.allows("201:db8::42"))
        assertFalse(list.allows("2001:db8::42"))
        assertFalse("Non-empty allowlist must fail closed on null remoteAddress", list.allows(null))

        val empty = McpIpAllowlist.parse("   ")
        assertTrue("Empty allowlist permits peers on the bound tunnel", empty.allows("100.64.0.9"))
        assertTrue(empty.allows(null))
    }

    @Test
    fun nonWireguardYggdrasilTunnelBindsBracketedHttpUrlAndEnforcesAllowlist() {
        val yggTunnel = InMemoryPipeTunnel(localAddr = "201:abcd::7")
        val cfg = TunnelConfig(
            id = "ygg-1",
            label = "Mesh",
            type = TunnelConfigType.YGGDRASIL.name,
            configText = "{}".toByteArray(),
        )
        val cfgRepo = mockk<TunnelConfigRepository>()
        coEvery { cfgRepo.getById("ygg-1") } returns cfg
        coEvery { cfgRepo.getAll() } returns listOf(cfg)

        val tm = TunnelManager(
            tunnelConfigRepository = cfgRepo,
            tunnelFactory = object : TunnelFactory {
                override fun create(config: TunnelConfig): Tunnel = yggTunnel
            },
        )
        val statusHolder = McpStatusHolder()
        val tlsManager = McpLocalTlsManager(tempFolder.newFolder("tls-ygg"), testProtector)
        val server = buildTestMcpServer(
            tlsManager = tlsManager,
            statusHolder = statusHolder,
            tunnelConfigRepo = cfgRepo,
            tunnelManager = tm,
            tunnelEnabled = true,
            carrierConfigId = "ygg-1",
            allowedPeers = "200::/7",
        )

        server.use {
            server.start()
            val url = awaitCondition(3_000) { server.wireguardEndpointUrl.value }
            assertEquals("http://[201:abcd::7]:${server.port}/mcp", url)
            assertEquals(url, statusHolder.tunnelEndpointUrl.value)

            // 1. Disallowed peer IP (outside 200::/7) is dropped before reading HTTP!
            val droppedResp = yggTunnel.dialClientAs("2001:db8::99").use { client ->
                runCatching {
                    client.outputStream.write(
                        "POST /mcp HTTP/1.1\r\nHost: [201:abcd::7]:${server.port}\r\nContent-Type: application/json\r\nContent-Length: 42\r\nConnection: close\r\n\r\n{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"
                            .toByteArray(),
                    )
                    client.outputStream.flush()
                }
                client.inputStream.readBytes().toString(Charsets.UTF_8)
            }
            assertEquals("Disallowed source IP must get 0 HTTP bytes", "", droppedResp)

            // 2. Allowed Yggdrasil peer IP (201:abcd::88) succeeds!
            val allowedResp = yggTunnel.dialClientAs("201:abcd::88").use { client ->
                val body = """{"jsonrpc":"2.0","id":1,"method":"ping","params":{}}"""
                val req = "POST /mcp HTTP/1.1\r\nHost: [201:abcd::7]:${server.port}\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                client.outputStream.write(req.toByteArray())
                client.outputStream.flush()
                client.inputStream.readBytes().toString(Charsets.UTF_8)
            }
            assertTrue("Expected HTTP 200 over Yggdrasil tunnel, got: $allowedResp", allowedResp.startsWith("HTTP/1.1 200"))
        }
    }

    @Test
    fun concentratorTunnelAutoUpgradesToTlsWithIpSanVerification() {
        val ovpnTunnel = InMemoryPipeTunnel(localAddr = "10.8.0.6")
        val cfg = TunnelConfig(
            id = "ovpn-1",
            label = "Corp OpenVPN",
            type = TunnelConfigType.OPENVPN.name,
            configText = "client".toByteArray(),
        )
        val cfgRepo = mockk<TunnelConfigRepository>()
        coEvery { cfgRepo.getById("ovpn-1") } returns cfg
        coEvery { cfgRepo.getAll() } returns listOf(cfg)

        val tm = TunnelManager(
            tunnelConfigRepository = cfgRepo,
            tunnelFactory = object : TunnelFactory {
                override fun create(config: TunnelConfig): Tunnel = ovpnTunnel
            },
        )
        val statusHolder = McpStatusHolder()
        val tlsManager = McpLocalTlsManager(tempFolder.newFolder("tls-ovpn"), testProtector)
        val server = buildTestMcpServer(
            tlsManager = tlsManager,
            statusHolder = statusHolder,
            tunnelConfigRepo = cfgRepo,
            tunnelManager = tm,
            tunnelEnabled = true,
            carrierConfigId = "ovpn-1",
            tlsMode = UserPreferencesRepository.McpTunnelTlsMode.AUTO,
        )

        server.use {
            server.start()
            val url = awaitCondition(3_000) { server.wireguardEndpointUrl.value }
            assertEquals("https://10.8.0.6:${server.port}/mcp", url)

            // Verify leaf cert includes IP SAN 10.8.0.6 and handshake succeeds against exported Root CA!
            val caPem = tlsManager.exportLocalCaPem()
            val caCert = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(caPem)) as X509Certificate
            val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setCertificateEntry("haven-ca", caCert)
            }
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(trustStore)
            }
            val clientSsl = SSLContext.getInstance("TLS").apply {
                init(null, tmf.trustManagers, null)
            }

            ovpnTunnel.dialClientAs("10.8.0.1").use { rawClient ->
                val baseSocket = TunneledSocket(rawClient, "10.8.0.6", server.port)
                val sslClient = (clientSsl.socketFactory.createSocket(baseSocket, "10.8.0.6", server.port, true) as SSLSocket).apply {
                    val params = sslParameters
                    params.endpointIdentificationAlgorithm = "HTTPS"
                    sslParameters = params
                    startHandshake()
                }
                val body = """{"jsonrpc":"2.0","id":7,"method":"ping","params":{}}"""
                val req = "POST /mcp HTTP/1.1\r\nHost: 10.8.0.6:${server.port}\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                sslClient.outputStream.write(req.toByteArray())
                sslClient.outputStream.flush()
                val resp = sslClient.inputStream.readBytes().toString(Charsets.UTF_8)
                assertTrue("Expected TLS-verified HTTP 200 over OpenVPN tunnel, got: $resp", resp.startsWith("HTTP/1.1 200"))
            }
        }
    }

    @Test
    fun singleSlotPairingGateReturns429AndPairingLockReturns401WhileAllowingBearer() {
        val consentManager = AgentConsentManager().apply { setForegroundActive(true) }
        val tlsManager = McpLocalTlsManager(tempFolder.newFolder("tls-pair"), testProtector)
        val statusHolder = McpStatusHolder()
        val cfgRepo = mockk<TunnelConfigRepository>(relaxed = true)
        val tm = TunnelManager(cfgRepo, object : TunnelFactory {
            override fun create(config: TunnelConfig): Tunnel = error("unused")
        })
        val server = buildTestMcpServer(
            tlsManager = tlsManager,
            statusHolder = statusHolder,
            tunnelConfigRepo = cfgRepo,
            tunnelManager = tm,
            consentManager = consentManager,
            trustLoopback = false,
        )

        val init1 = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","clientInfo":{"name":"mutiny-1","version":"1.0.0"}}}"""
        val init2 = """{"jsonrpc":"2.0","id":2,"method":"initialize","params":{"protocolVersion":"2025-06-18","clientInfo":{"name":"mutiny-2","version":"1.0.0"}}}"""

        // Start first unauthenticated initialize in background thread -> blocks waiting on pairing sheet.
        var outcome1: McpServer.JsonRpcOutcome? = null
        val t1Done = CountDownLatch(1)
        thread {
            outcome1 = server.handleJsonRpc(init1, null, McpOrigin.WIREGUARD, null)
            t1Done.countDown()
        }

        // Wait until consentManager has the pending pairing request
        val pendingReq = awaitCondition(2_000) { consentManager.pending.value.firstOrNull() }
        assertNotNull(pendingReq)

        // Concurrent unauthenticated initialize MUST immediately fail 429 Too Many Requests!
        val busyOutcome = server.handleJsonRpc(init2, null, McpOrigin.WIREGUARD, null)
        assertEquals(429, busyOutcome.httpStatus)

        // Approve first pairing -> mints bearer token
        kotlinx.coroutines.runBlocking {
            consentManager.respond(pendingReq!!.id, ConsentDecision.ALLOW)
        }
        assertTrue(t1Done.await(2, TimeUnit.SECONDS))
        val approved = checkNotNull(outcome1)
        assertEquals(200, approved.httpStatus)
        val token = JSONObject(approved.body)
            .getJSONObject("result")
            .getJSONObject("_meta")
            .getString("sh.haven/pairingToken")
        assertTrue(token.isNotBlank())

        // Now lock new pairings -> unauthenticated initialize returns 401 without prompting!
        server.setAllowNewPairings(false)
        val lockedOutcome = server.handleJsonRpc(init2, null, McpOrigin.WIREGUARD, null)
        assertEquals(401, lockedOutcome.httpStatus)
        assertTrue("No prompt may queue while pairings are locked", consentManager.pending.value.isEmpty())

        // Already-paired client with Bearer token still succeeds!
        val authedOutcome = server.handleJsonRpc(init1, null, McpOrigin.WIREGUARD, token)
        assertEquals(200, authedOutcome.httpStatus)
    }

    @Test
    fun tunnelConnectionEnforcesMaxConcurrentCap503AndReadDeadlineAgainstSlowloris() {
        val wgTunnel = InMemoryPipeTunnel(localAddr = "10.77.0.1", enforceDeadlines = true)
        val cfg = TunnelConfig(
            id = "wg-1",
            label = "WG",
            type = TunnelConfigType.WIREGUARD.name,
            configText = "".toByteArray(),
        )
        val cfgRepo = mockk<TunnelConfigRepository>()
        coEvery { cfgRepo.getById("wg-1") } returns cfg
        coEvery { cfgRepo.getAll() } returns listOf(cfg)
        val tm = TunnelManager(cfgRepo, object : TunnelFactory {
            override fun create(config: TunnelConfig): Tunnel = wgTunnel
        })
        val server = buildTestMcpServer(
            tlsManager = McpLocalTlsManager(tempFolder.newFolder("tls-cap"), testProtector),
            statusHolder = McpStatusHolder(),
            tunnelConfigRepo = cfgRepo,
            tunnelManager = tm,
            tunnelEnabled = true,
            carrierConfigId = "wg-1",
        )
        server.tunnelHeaderReadTimeoutMs = 150

        server.use {
            server.start()
            awaitCondition(3_000) { server.wireguardEndpointUrl.value }

            // 1. Slowloris: open a tunnel stream, send partial header, and stall -> server closes within ~150ms!
            val t0 = System.nanoTime()
            wgTunnel.dialClientAs("10.77.0.2").use { stalled ->
                stalled.outputStream.write("POST /mcp HTTP/1.1\r\nHost: 10.77.0.1\r\n".toByteArray())
                stalled.outputStream.flush()
                val eof = stalled.inputStream.read()
                assertEquals(-1, eof)
            }
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000
            assertTrue("Expected stalled tunnel stream to abort quickly, took ${elapsedMs}ms", elapsedMs < 2_000)

            // 2. Connection cap: hold 64 tunnel streams open, verify 65th receives HTTP 503!
            server.tunnelHeaderReadTimeoutMs = 5_000
            val held = (1..64).map {
                wgTunnel.dialClientAs("10.77.0.2").also { c ->
                    c.outputStream.write("POST /mcp ".toByteArray())
                    c.outputStream.flush()
                }
            }
            try {
                // Give accept loop a moment to register all 64 active connections
                Thread.sleep(150)
                val overflowResp = wgTunnel.dialClientAs("10.77.0.2").use { extra ->
                    extra.inputStream.readBytes().toString(Charsets.UTF_8)
                }
                assertTrue("65th concurrent tunnel stream must get 503, got: $overflowResp", overflowResp.startsWith("HTTP/1.1 503"))
            } finally {
                held.forEach { runCatching { it.close() } }
            }
        }
    }

    private fun buildTestMcpServer(
        tlsManager: McpLocalTlsManager,
        statusHolder: McpStatusHolder,
        tunnelConfigRepo: TunnelConfigRepository,
        tunnelManager: TunnelManager,
        consentManager: AgentConsentManager = AgentConsentManager(),
        trustLoopback: Boolean = false,
        tunnelEnabled: Boolean = false,
        carrierConfigId: String? = null,
        allowedPeers: String = "",
        allowNewPairings: Boolean = true,
        tlsMode: UserPreferencesRepository.McpTunnelTlsMode = UserPreferencesRepository.McpTunnelTlsMode.AUTO,
    ): McpServer {
        val prefs = mockk<UserPreferencesRepository>(relaxed = true)
        every { prefs.mcpAllowedClients } returns flowOf(emptySet())
        every { prefs.mcpClientTokenHashes } returns flowOf(emptyMap())
        every { prefs.trustLoopbackMcpClients } returns flowOf(trustLoopback)
        every { prefs.mcpWireguardEnabled } returns flowOf(tunnelEnabled)
        every { prefs.mcpWireguardTunnelConfigId } returns flowOf(carrierConfigId)
        every { prefs.mcpTunnelAllowedPeers } returns flowOf(allowedPeers)
        every { prefs.mcpAllowNewPairings } returns flowOf(allowNewPairings)
        every { prefs.mcpTunnelTlsMode } returns flowOf(tlsMode)
        every { prefs.mcpLanBindEnabled } returns flowOf(false)
        every { prefs.mcpHttpsEnabled } returns flowOf(false)

        return McpServer(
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
            tunnelConfigRepository = tunnelConfigRepo,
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
            presentationManager = sh.haven.core.data.agent.AgentPresentationManager(),
            mcpStatusHolder = statusHolder,
            mcpTunnelManager = mockk(relaxed = true),
            havenUiBridge = mockk(relaxed = true),
            standingPolicyEnforcer = StandingPolicyEnforcer(mockk(relaxed = true)),
            standingPolicyRepository = mockk(relaxed = true),
            mcpLocalTlsManager = tlsManager,
        )
    }

    private fun <T> awaitCondition(timeoutMs: Long, probe: () -> T?): T? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            probe()?.let { return it }
            Thread.sleep(20)
        }
        return probe()
    }

    private class InMemoryPipeTunnel(
        private val localAddr: String,
        private val enforceDeadlines: Boolean = false,
    ) : Tunnel {
        private val acceptQueue = LinkedBlockingQueue<Any>()
        private val closed = AtomicBoolean(false)
        private val closedSentinel = Any()

        override fun dial(host: String, port: Int, timeoutMs: Int): TunneledConnection =
            dialClientAs("10.0.0.99")

        fun dialClientAs(peerIp: String): ClientHandle {
            val clientToServerOut = PipedOutputStream()
            val clientToServerIn = PipedInputStream(clientToServerOut, 65536)
            val serverToClientOut = PipedOutputStream()
            val serverToClientIn = PipedInputStream(serverToClientOut, 65536)

            val serverTimeoutMs = AtomicInteger(0)
            val serverClosed = AtomicBoolean(false)
            val clientClosed = AtomicBoolean(false)

            val serverConn = object : TunneledConnection {
                override val remoteAddress: String = peerIp
                override fun setSoTimeoutMs(timeoutMs: Int) {
                    serverTimeoutMs.set(timeoutMs)
                }
                override val inputStream: InputStream = object : InputStream() {
                    override fun read(): Int {
                        val b = ByteArray(1)
                        val n = read(b, 0, 1)
                        return if (n == -1) -1 else b[0].toInt() and 0xFF
                    }
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        val to = serverTimeoutMs.get()
                        if (enforceDeadlines && to > 0) {
                            val deadline = System.currentTimeMillis() + to
                            while (clientToServerIn.available() == 0 && !serverClosed.get() && !clientClosed.get() && !closed.get()) {
                                if (System.currentTimeMillis() >= deadline) {
                                    throw SocketTimeoutException("i/o timeout")
                                }
                                Thread.sleep(10)
                            }
                        }
                        if (serverClosed.get() || closed.get()) return -1
                        return try {
                            clientToServerIn.read(b, off, len)
                        } catch (_: IOException) {
                            -1
                        }
                    }
                }
                override val outputStream: OutputStream = serverToClientOut
                override fun close() {
                    if (serverClosed.compareAndSet(false, true)) {
                        runCatching { serverToClientOut.close() }
                        runCatching { clientToServerIn.close() }
                    }
                }
            }
            acceptQueue.put(serverConn)
            return ClientHandle(serverToClientIn, clientToServerOut, peerIp, clientClosed)
        }

        override fun listenTcp(port: Int): TunneledServerSocket = object : TunneledServerSocket {
            override fun accept(): TunneledConnection {
                val item = acceptQueue.take()
                if (item === closedSentinel || closed.get()) {
                    throw IOException("Listener closed")
                }
                return item as TunneledConnection
            }
            override fun close() {
                closed.set(true)
                acceptQueue.offer(closedSentinel)
            }
        }

        override fun localAddress(): String = localAddr

        override fun close() {
            closed.set(true)
            acceptQueue.offer(closedSentinel)
        }

        class ClientHandle(
            override val inputStream: InputStream,
            override val outputStream: OutputStream,
            override val remoteAddress: String,
            private val clientClosed: AtomicBoolean,
        ) : TunneledConnection, AutoCloseable {
            override fun close() {
                clientClosed.set(true)
                runCatching { outputStream.close() }
                runCatching { inputStream.close() }
            }
        }
    }
}
