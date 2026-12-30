package sh.haven.core.tunnel

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test
import sh.haven.core.data.db.entities.PortForwardRule
import sh.haven.core.data.db.entities.TunnelConfig
import sh.haven.core.data.db.entities.TunnelConfigType
import sh.haven.core.data.repository.PortForwardRepository
import sh.haven.core.data.repository.TunnelConfigRepository
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import java.nio.file.Files
import java.security.KeyStore
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

class StunnelProfileSessionManagerTest {

    companion object {
        private lateinit var tempDir: File
        private lateinit var serverPem: String
        private lateinit var serverKeyStore: KeyStore
        private lateinit var rogueKeyStore: KeyStore
        private const val KS_PASS = "changeit"

        @JvmStatic
        @BeforeClass
        fun generateCerts() {
            tempDir = Files.createTempDirectory("haven-tls-profile-test").toFile()
            val keytool = File(System.getProperty("java.home"), "bin/keytool").absolutePath

            val p12 = File(tempDir, "leaf.p12")
            val pem = File(tempDir, "leaf.pem")
            execKeytool(
                keytool, "-genkeypair",
                "-alias", "leaf",
                "-keystore", p12.absolutePath,
                "-storetype", "PKCS12",
                "-storepass", KS_PASS,
                "-keyalg", "EC",
                "-groupname", "secp256r1",
                "-dname", "CN=stunnel.example.test, O=Haven",
                "-ext", "san=dns:stunnel.example.test,ip:127.0.0.1",
                "-validity", "2",
            )
            execKeytool(
                keytool, "-exportcert", "-rfc",
                "-alias", "leaf",
                "-keystore", p12.absolutePath,
                "-storepass", KS_PASS,
                "-file", pem.absolutePath,
            )
            serverPem = pem.readText(Charsets.UTF_8)
            serverKeyStore = KeyStore.getInstance("PKCS12").apply {
                p12.inputStream().use { load(it, KS_PASS.toCharArray()) }
            }

            val rogueP12 = File(tempDir, "rogue.p12")
            execKeytool(
                keytool, "-genkeypair",
                "-alias", "rogue",
                "-keystore", rogueP12.absolutePath,
                "-storetype", "PKCS12",
                "-storepass", KS_PASS,
                "-keyalg", "EC",
                "-groupname", "secp256r1",
                "-dname", "CN=rogue.example.test, O=Rogue",
                "-validity", "2",
            )
            rogueKeyStore = KeyStore.getInstance("PKCS12").apply {
                rogueP12.inputStream().use { load(it, KS_PASS.toCharArray()) }
            }
        }

        @JvmStatic
        @AfterClass
        fun cleanup() {
            if (::tempDir.isInitialized) tempDir.deleteRecursively()
        }

        private fun execKeytool(vararg args: String) {
            val proc = ProcessBuilder(*args).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText()
            check(proc.waitFor() == 0) { "keytool failed: $out" }
        }
    }

    private class TlsSocks5TestServer(keyStore: KeyStore) : Closeable {
        private val pool = Executors.newCachedThreadPool { r ->
            Thread(r, "tls-socks5-test").apply { isDaemon = true }
        }
        private val serverSocket: SSLServerSocket
        val acceptedTlsConnections = AtomicInteger(0)

        val port: Int get() = serverSocket.localPort

        init {
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(keyStore, KS_PASS.toCharArray())
            }
            val ctx = SSLContext.getInstance("TLS").apply {
                init(kmf.keyManagers, null, SecureRandom())
            }
            serverSocket = (ctx.serverSocketFactory.createServerSocket(
                0,
                32,
                InetAddress.getByName("127.0.0.1"),
            ) as SSLServerSocket)
            pool.execute {
                while (!serverSocket.isClosed) {
                    val s = try {
                        serverSocket.accept() as SSLSocket
                    } catch (_: Throwable) {
                        break
                    }
                    acceptedTlsConnections.incrementAndGet()
                    pool.execute {
                        try {
                            s.startHandshake()
                            handleSocks5OrProbe(s)
                        } catch (_: Throwable) {
                        } finally {
                            runCatching { s.close() }
                        }
                    }
                }
            }
        }

        private fun handleSocks5OrProbe(ssl: SSLSocket) {
            val ins = DataInputStream(ssl.inputStream)
            val out = DataOutputStream(ssl.outputStream)
            val ver = try {
                ins.read()
            } catch (_: Throwable) {
                return
            }
            if (ver < 0) return // handshake verification probe closed cleanly
            check(ver == 0x05) { "Expected SOCKS5, got $ver" }
            val nmethods = ins.readUnsignedByte()
            ins.readFully(ByteArray(nmethods))
            out.write(byteArrayOf(0x05, 0x00))
            out.flush()

            val reqVer = ins.readUnsignedByte()
            val cmd = ins.readUnsignedByte()
            ins.readUnsignedByte()
            val atyp = ins.readUnsignedByte()
            check(reqVer == 0x05 && cmd == 0x01)
            val host = when (atyp) {
                0x01 -> {
                    val b = ByteArray(4)
                    ins.readFully(b)
                    InetAddress.getByAddress(b).hostAddress
                }
                0x03 -> {
                    val len = ins.readUnsignedByte()
                    val b = ByteArray(len)
                    ins.readFully(b)
                    String(b, Charsets.UTF_8)
                }
                else -> error("Unsupported ATYP $atyp")
            }
            val targetPort = ins.readUnsignedShort()
            out.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0))
            out.flush()

            val line = readLineAscii(ins)
            out.write("ECHO:$host:$targetPort:$line\n".toByteArray())
            out.flush()
        }

        override fun close() {
            runCatching { serverSocket.close() }
            pool.shutdownNow()
        }
    }

    @Test
    fun `connect runs TLS handshake and serves multiple LOCAL and DYNAMIC port forwards simultaneously`() = runBlocking {
        TlsSocks5TestServer(serverKeyStore).use { server ->
            val blob = StunnelConfigBlob(
                host = "127.0.0.1",
                port = server.port,
                sni = "stunnel.example.test",
                upstreamMode = StunnelUpstreamMode.SOCKS5,
                trustMode = StunnelTrustMode.CUSTOM_CA,
                caPem = serverPem,
            )
            val tunnelRow = TunnelConfig(
                id = "t-stunnel-1",
                label = "TLS Gateway",
                type = TunnelConfigType.STUNNEL.name,
                configText = blob.encode(),
                ownerProfileId = "p-tls-1",
            )
            val repo = mockk<TunnelConfigRepository>()
            coEvery { repo.getById("t-stunnel-1") } returns tunnelRow
            val factory = object : TunnelFactory {
                override fun create(config: TunnelConfig): Tunnel =
                    StunnelTunnel(requireNotNull(StunnelConfigBlob.parse(config.configText)))
            }
            val tunnelManager = TunnelManager(repo, factory)
            val manager = StunnelProfileSessionManager(tunnelManager, repo, emptyForwards())

            val ruleDb = PortForwardRule(
                id = "r-local-db",
                profileId = "p-tls-1",
                type = PortForwardRule.Type.LOCAL,
                bindAddress = "127.0.0.1",
                bindPort = 0,
                targetHost = "db.internal",
                targetPort = 5432,
            )
            val ruleWeb = PortForwardRule(
                id = "r-local-web",
                profileId = "p-tls-1",
                type = PortForwardRule.Type.LOCAL,
                bindAddress = "127.0.0.1",
                bindPort = 0,
                targetHost = "web.internal",
                targetPort = 8080,
            )
            val ruleDyn = PortForwardRule(
                id = "r-dyn-socks",
                profileId = "p-tls-1",
                type = PortForwardRule.Type.DYNAMIC,
                bindAddress = "127.0.0.1",
                bindPort = 0,
            )

            try {
                val state = manager.connect(
                    profileId = "p-tls-1",
                    label = "TLS Gateway",
                    tunnelConfigId = "t-stunnel-1",
                    rules = listOf(ruleDb, ruleWeb, ruleDyn),
                )
                assertEquals(StunnelProfileSessionManager.SessionState.Status.CONNECTED, state.status)
                assertEquals(3, state.activeForwards.size)

                val dbBoundPort = state.activeForwards.first { it.ruleId == "r-local-db" }.actualBoundPort
                val webBoundPort = state.activeForwards.first { it.ruleId == "r-local-web" }.actualBoundPort
                val dynBoundPort = state.activeForwards.first { it.ruleId == "r-dyn-socks" }.actualBoundPort

                // 1. First -L port forward -> db.internal:5432 over TLS+SOCKS5
                Socket("127.0.0.1", dbBoundPort).use { client ->
                    client.getOutputStream().write("select-1\n".toByteArray())
                    client.getOutputStream().flush()
                    assertEquals("ECHO:db.internal:5432:select-1", readLineAscii(client.getInputStream()))
                }

                // 2. Second -L port forward -> web.internal:8080 over TLS+SOCKS5
                Socket("127.0.0.1", webBoundPort).use { client ->
                    client.getOutputStream().write("get-index\n".toByteArray())
                    client.getOutputStream().flush()
                    assertEquals("ECHO:web.internal:8080:get-index", readLineAscii(client.getInputStream()))
                }

                // 3. -D dynamic proxy forward -> HTTP CONNECT translated to SOCKS5 over TLS!
                Socket("127.0.0.1", dynBoundPort).use { client ->
                    val out = client.getOutputStream()
                    val ins = client.getInputStream()
                    out.write("CONNECT cache.internal:6379 HTTP/1.1\r\nHost: cache.internal:6379\r\n\r\n".toByteArray())
                    out.flush()
                    assertTrue(readLineAscii(ins).contains("200"))
                    while (readLineAscii(ins).isNotEmpty()) {
                        // drain headers
                    }
                    out.write("ping-redis\n".toByteArray())
                    out.flush()
                    assertEquals("ECHO:cache.internal:6379:ping-redis", readLineAscii(ins))
                }

                // 4. Hot-add a 4th rule while CONNECTED and remove ruleWeb live.
                val ruleMetrics = PortForwardRule(
                    id = "r-local-metrics",
                    profileId = "p-tls-1",
                    type = PortForwardRule.Type.LOCAL,
                    bindAddress = "127.0.0.1",
                    bindPort = 0,
                    targetHost = "metrics.internal",
                    targetPort = 9090,
                )
                manager.upsertRule("p-tls-1", ruleMetrics)
                manager.removeRule("p-tls-1", "r-local-web")

                val updated = requireNotNull(manager.getSessionForProfile("p-tls-1"))
                assertEquals(
                    setOf("r-local-db", "r-dyn-socks", "r-local-metrics"),
                    updated.activeForwards.map { it.ruleId }.toSet(),
                )
                val metricsPort = updated.activeForwards.first { it.ruleId == "r-local-metrics" }.actualBoundPort
                Socket("127.0.0.1", metricsPort).use { client ->
                    client.getOutputStream().write("scrape\n".toByteArray())
                    client.getOutputStream().flush()
                    assertEquals("ECHO:metrics.internal:9090:scrape", readLineAscii(client.getInputStream()))
                }
            } finally {
                manager.disconnectAll()
            }
        }
    }

    @Test
    fun `connect and carried sessions wait for forwarded-port connections and data before opening upstream TLS`() = runBlocking {
        TlsSocks5TestServer(serverKeyStore).use { server ->
            val blob = StunnelConfigBlob(
                host = "127.0.0.1",
                port = server.port,
                sni = "stunnel.example.test",
                upstreamMode = StunnelUpstreamMode.SOCKS5,
                trustMode = StunnelTrustMode.CUSTOM_CA,
                caPem = serverPem,
            )
            val tunnelRow = TunnelConfig(
                id = "t-stunnel-lazy",
                label = "Lazy TLS Gateway",
                type = TunnelConfigType.STUNNEL.name,
                configText = blob.encode(),
                ownerProfileId = "p-tls-lazy",
            )
            val repo = mockk<TunnelConfigRepository> {
                coEvery { getById("t-stunnel-lazy") } returns tunnelRow
            }
            val ruleLocal = dbRule("p-tls-lazy")
            val ruleDyn = PortForwardRule(
                id = "r-dyn-socks",
                profileId = "p-tls-lazy",
                type = PortForwardRule.Type.DYNAMIC,
                bindAddress = "127.0.0.1",
                bindPort = 0,
            )
            val forwards = mockk<PortForwardRepository> {
                every { observeForProfile("p-tls-lazy") } returns flowOf(listOf(ruleLocal, ruleDyn))
            }
            val tunnelManager = TunnelManager(repo, stunnelFactory())
            val manager = StunnelProfileSessionManager(tunnelManager, repo, forwards)

            try {
                // 1. Direct connect: must bind local ports without dialing server-side stunnel.
                val state = manager.connect(
                    profileId = "p-tls-lazy",
                    label = "Lazy TLS Gateway",
                    tunnelConfigId = "t-stunnel-lazy",
                    rules = listOf(ruleLocal, ruleDyn),
                )
                assertEquals(StunnelProfileSessionManager.SessionState.Status.CONNECTED, state.status)
                assertEquals(0, server.acceptedTlsConnections.get())

                val localPort = state.activeForwards.first { it.ruleId == ruleLocal.id }.actualBoundPort
                val dynPort = state.activeForwards.first { it.ruleId == ruleDyn.id }.actualBoundPort

                // 2. Empty TCP connect+close probe (e.g. proxy liveness check) on -L and -D: still 0 TLS connections.
                Socket("127.0.0.1", localPort).close()
                Socket("127.0.0.1", dynPort).close()

                // 3. Idle preconnect socket held open on -L with no data yet: still 0 TLS connections.
                Socket("127.0.0.1", localPort).use { idleLocal ->
                    Thread.sleep(150)
                    assertEquals(0, server.acceptedTlsConnections.get())

                    // 4. SOCKS5 client on -D sending only greeting (no CONNECT target yet): still 0 TLS connections.
                    Socket("127.0.0.1", dynPort).use { socksClient ->
                        val sOut = DataOutputStream(socksClient.getOutputStream())
                        val sIn = DataInputStream(socksClient.getInputStream())
                        sOut.write(byteArrayOf(0x05, 0x01, 0x00))
                        sOut.flush()
                        val greetReply = ByteArray(2)
                        sIn.readFully(greetReply)
                        assertEquals(0x05, greetReply[0].toInt())
                        assertEquals(0x00, greetReply[1].toInt())
                        assertEquals(0, server.acceptedTlsConnections.get())
                    }

                    // 5. Now write data to the preconnected -L socket: upstream TLS dials and forwards immediately.
                    idleLocal.getOutputStream().write("select-lazy\n".toByteArray())
                    idleLocal.getOutputStream().flush()
                    assertEquals("ECHO:db.internal:5432:select-lazy", readLineAscii(idleLocal.getInputStream()))
                    assertEquals(1, server.acceptedTlsConnections.get())
                }

                manager.removeAllSessionsForProfile("p-tls-lazy")
                awaitNoSession(manager, "p-tls-lazy")
                withTimeout(5_000) { tunnelManager.live.first { "t-stunnel-lazy" !in it } }

                // 6. Carried session brought live by another profile: still 0 new upstream TLS probe connections.
                val countBeforeCarry = server.acceptedTlsConnections.get()
                tunnelManager.acquire("t-stunnel-lazy", "p-routed-1")
                awaitSession(manager, "p-tls-lazy", StunnelProfileSessionManager.SessionState.Status.CONNECTED)
                assertEquals(countBeforeCarry, server.acceptedTlsConnections.get())
                tunnelManager.release("p-routed-1")
            } finally {
                manager.disconnectAll()
            }
        }
    }

    @Test
    fun `rogue server certificate is rejected when forwarded data triggers handshake and invalid local config fails connect immediately`() = runBlocking {
        val serverReceivedPayload = AtomicInteger(0)
        TlsSocks5TestServer(rogueKeyStore).use { rogueServer ->
            val blob = StunnelConfigBlob(
                host = "127.0.0.1",
                port = rogueServer.port,
                sni = "stunnel.example.test",
                upstreamMode = StunnelUpstreamMode.RAW_TCP,
                trustMode = StunnelTrustMode.CUSTOM_CA,
                caPem = serverPem,
            )
            val tunnelRow = TunnelConfig(
                id = "t-stunnel-rogue",
                label = "Untrusted Gateway",
                type = TunnelConfigType.STUNNEL.name,
                configText = blob.encode(),
                ownerProfileId = "p-tls-rogue",
            )
            val badPemRow = TunnelConfig(
                id = "t-stunnel-bad-pem",
                label = "Malformed CA",
                type = TunnelConfigType.STUNNEL.name,
                configText = blob.copy(caPem = "not-a-valid-pem").encode(),
                ownerProfileId = "p-tls-bad-pem",
            )
            val repo = mockk<TunnelConfigRepository>()
            coEvery { repo.getById("t-stunnel-rogue") } returns tunnelRow
            coEvery { repo.getById("t-stunnel-bad-pem") } returns badPemRow
            val factory = object : TunnelFactory {
                override fun create(config: TunnelConfig): Tunnel =
                    StunnelTunnel(requireNotNull(StunnelConfigBlob.parse(config.configText)))
            }
            val tunnelManager = TunnelManager(repo, factory)
            val manager = StunnelProfileSessionManager(tunnelManager, repo, emptyForwards())

            try {
                // Malformed local CA PEM still fails connect() immediately and releases the tunnel.
                try {
                    manager.connect("p-tls-bad-pem", "Malformed CA", "t-stunnel-bad-pem", emptyList())
                    fail("Expected IOException for malformed custom CA PEM")
                } catch (_: IOException) {
                    // expected
                }
                val errState = requireNotNull(manager.getSessionForProfile("p-tls-bad-pem"))
                assertEquals(StunnelProfileSessionManager.SessionState.Status.ERROR, errState.status)
                assertTrue(tunnelManager.live.value.isEmpty())

                // Connecting against rogueServer binds the local forward with 0 upstream TLS handshakes;
                // once a client writes data, TLS verification rejects rogueServer and drops the stream.
                val state = manager.connect(
                    profileId = "p-tls-rogue",
                    label = "Untrusted Gateway",
                    tunnelConfigId = "t-stunnel-rogue",
                    rules = listOf(dbRule("p-tls-rogue")),
                )
                assertEquals(0, rogueServer.acceptedTlsConnections.get())
                val boundPort = state.activeForwards.single().actualBoundPort
                Socket("127.0.0.1", boundPort).use { client ->
                    client.soTimeout = 3_000
                    client.getOutputStream().write(byteArrayOf(0x05, 0x01, 0x00))
                    client.getOutputStream().flush()
                    // Rogue handshake fails closed -> local client sees EOF (-1) or reset, never a SOCKS reply.
                    val readResult = runCatching { client.getInputStream().read() }.getOrDefault(-1)
                    assertEquals(-1, readResult)
                }
                assertEquals(0, serverReceivedPayload.get())
            } finally {
                manager.disconnectAll()
            }
        }
    }

    @Test
    fun `a dependent bringing the TLS tunnel live connects the owning TLS profile and binds its port forwards`() = runBlocking {
        TlsSocks5TestServer(serverKeyStore).use { server ->
            val (tunnelManager, manager) = carriedRig(server.port, "t-stunnel-1", "p-tls-1", dbRule("p-tls-1"))

            try {
                // Another profile routes through the TLS connection (#937): it acquires the
                // tunnel under its own id, and nothing calls [StunnelProfileSessionManager.connect].
                val dependent = requireNotNull(tunnelManager.acquire("t-stunnel-1", "p-ssh-1"))
                dependent.dial("db.internal", 5432, 5_000).close()

                val state = awaitSession(manager, "p-tls-1", StunnelProfileSessionManager.SessionState.Status.CONNECTED)
                assertEquals("TLS Gateway", state.label)
                assertEquals(listOf("r-local-db"), state.activeForwards.map { it.ruleId })
                // Carried, not leased: the dependent is still the tunnel's only holder.
                assertEquals(1, tunnelManager.dependentCount("t-stunnel-1"))

                val dbPort = state.activeForwards.single().actualBoundPort
                Socket("127.0.0.1", dbPort).use { client ->
                    client.getOutputStream().write("select-1\n".toByteArray())
                    client.getOutputStream().flush()
                    assertEquals("ECHO:db.internal:5432:select-1", readLineAscii(client.getInputStream()))
                }

                // The dependent disconnects: the tunnel goes down and the TLS connection follows it.
                tunnelManager.release("p-ssh-1")
                awaitNoSession(manager, "p-tls-1")
                assertTrue(tunnelManager.live.value.isEmpty())
                assertPortClosed(dbPort)
            } finally {
                manager.disconnectAll()
            }
        }
    }

    @Test
    fun `a user disconnect keeps a carried TLS profile idle until its tunnel is next brought up`() = runBlocking {
        TlsSocks5TestServer(serverKeyStore).use { server ->
            val repo = mockk<TunnelConfigRepository> {
                coEvery { getById("t-stunnel-1") } returns stunnelRow("t-stunnel-1", "p-tls-1", server.port)
                coEvery { getById("t-stunnel-2") } returns stunnelRow("t-stunnel-2", "p-tls-2", server.port)
            }
            val forwards = mockk<PortForwardRepository> {
                every { observeForProfile(any()) } returns flowOf(emptyList())
            }
            val tunnelManager = TunnelManager(repo, stunnelFactory())
            val manager = StunnelProfileSessionManager(tunnelManager, repo, forwards)

            try {
                tunnelManager.acquire("t-stunnel-1", "p-ssh-1")
                awaitSession(manager, "p-tls-1", StunnelProfileSessionManager.SessionState.Status.CONNECTED)

                // Disconnect from the TLS row while the dependent still holds the tunnel.
                manager.removeAllSessionsForProfile("p-tls-1")
                assertEquals(null, manager.getSessionForProfile("p-tls-1"))

                // A later live change (another tunnel coming up) must not bring it back.
                tunnelManager.acquire("t-stunnel-2", "p-ssh-2")
                awaitSession(manager, "p-tls-2", StunnelProfileSessionManager.SessionState.Status.CONNECTED)
                assertEquals(null, manager.getSessionForProfile("p-tls-1"))

                // The tunnel going down clears the dismissal: the next cold start carries it again.
                tunnelManager.release("p-ssh-1")
                assertTrue("t-stunnel-1" !in tunnelManager.live.value.keys)
                tunnelManager.acquire("t-stunnel-1", "p-ssh-3")
                assertEquals(
                    StunnelProfileSessionManager.SessionState.Status.CONNECTED,
                    awaitSession(manager, "p-tls-1", StunnelProfileSessionManager.SessionState.Status.CONNECTED).status,
                )
            } finally {
                manager.disconnectAll()
            }
        }
    }

    @Test
    fun `tapping a carried TLS profile takes it over as a leased session that outlives the dependent`() = runBlocking {
        TlsSocks5TestServer(serverKeyStore).use { server ->
            val (tunnelManager, manager) = carriedRig(server.port, "t-stunnel-1", "p-tls-1", dbRule("p-tls-1"))

            try {
                tunnelManager.acquire("t-stunnel-1", "p-ssh-1")
                awaitSession(manager, "p-tls-1", StunnelProfileSessionManager.SessionState.Status.CONNECTED)

                val state = manager.connect(
                    profileId = "p-tls-1",
                    label = "TLS Gateway",
                    tunnelConfigId = "t-stunnel-1",
                    rules = listOf(dbRule("p-tls-1")),
                )
                assertEquals(StunnelProfileSessionManager.SessionState.Status.CONNECTED, state.status)
                assertEquals(2, tunnelManager.dependentCount("t-stunnel-1"))

                // The dependent leaves: a user-opened session keeps the tunnel and its forward.
                tunnelManager.release("p-ssh-1")
                assertEquals(1, tunnelManager.dependentCount("t-stunnel-1"))
                assertEquals(StunnelProfileSessionManager.SessionState.Status.CONNECTED, manager.getSessionForProfile("p-tls-1")?.status)
                assertEquals(listOf("r-local-db"), manager.getSessionForProfile("p-tls-1")?.activeForwards?.map { it.ruleId })
            } finally {
                manager.disconnectAll()
            }
        }
    }

    private fun emptyForwards() = mockk<PortForwardRepository> {
        every { observeForProfile(any()) } returns flowOf(emptyList())
    }

    private fun dbRule(profileId: String) = PortForwardRule(
        id = "r-local-db",
        profileId = profileId,
        type = PortForwardRule.Type.LOCAL,
        bindAddress = "127.0.0.1",
        bindPort = 0,
        targetHost = "db.internal",
        targetPort = 5432,
    )

    private fun stunnelRow(id: String, ownerProfileId: String, serverPort: Int) = TunnelConfig(
        id = id,
        label = "TLS Gateway",
        type = TunnelConfigType.STUNNEL.name,
        configText = StunnelConfigBlob(
            host = "127.0.0.1",
            port = serverPort,
            sni = "stunnel.example.test",
            upstreamMode = StunnelUpstreamMode.SOCKS5,
            trustMode = StunnelTrustMode.CUSTOM_CA,
            caPem = serverPem,
        ).encode(),
        ownerProfileId = ownerProfileId,
    )

    private fun stunnelFactory() = object : TunnelFactory {
        override fun create(config: TunnelConfig): Tunnel =
            StunnelTunnel(requireNotNull(StunnelConfigBlob.parse(config.configText)))
    }

    private fun carriedRig(
        serverPort: Int,
        tunnelConfigId: String,
        ownerProfileId: String,
        rule: PortForwardRule,
    ): Pair<TunnelManager, StunnelProfileSessionManager> {
        val repo = mockk<TunnelConfigRepository> {
            coEvery { getById(tunnelConfigId) } returns stunnelRow(tunnelConfigId, ownerProfileId, serverPort)
        }
        val forwards = mockk<PortForwardRepository> {
            every { observeForProfile(ownerProfileId) } returns flowOf(listOf(rule))
        }
        val tunnelManager = TunnelManager(repo, stunnelFactory())
        val manager = StunnelProfileSessionManager(tunnelManager, repo, forwards)
        return tunnelManager to manager
    }

    private suspend fun awaitSession(
        manager: StunnelProfileSessionManager,
        profileId: String,
        status: StunnelProfileSessionManager.SessionState.Status,
    ): StunnelProfileSessionManager.SessionState =
        withTimeout(5_000) {
            manager.sessions.first { it[profileId]?.status == status }[profileId]
        } ?: error("no $status session for $profileId")

    private suspend fun awaitNoSession(manager: StunnelProfileSessionManager, profileId: String) {
        withTimeout(5_000) { manager.sessions.first { it[profileId] == null } }
    }

    private fun assertPortClosed(port: Int) {
        // ServerSocket.close() does not unbind the port while a thread is
        // blocked in accept(): the in-flight syscall holds the socket's last
        // reference, and the kernel releases the port only when that thread is
        // rescheduled and the syscall returns. Measured on a loaded runner:
        // 0.3-3.3 ms of continued accepts after close() returned (9/50 trials
        // under full CPU load, 0/50 idle). Poll until refused instead of
        // asserting instantly; a regression that never closes still fails.
        val deadline = System.currentTimeMillis() + 5_000
        while (true) {
            try {
                Socket("127.0.0.1", port).use { }
                // Still accepting: the blocked accept() has not returned yet.
            } catch (_: IOException) {
                return // refused: nothing is listening
            }
            if (System.currentTimeMillis() >= deadline) {
                fail("Expected port $port to be closed within 5s")
            }
            Thread.sleep(25)
        }
    }
}

private fun readLineAscii(ins: InputStream): String {
    val buf = ByteArrayOutputStream()
    while (true) {
        val b = ins.read()
        if (b < 0 || b == '\n'.code) break
        if (b != '\r'.code) buf.write(b)
    }
    return buf.toString(Charsets.UTF_8.name())
}
