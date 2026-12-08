package sh.haven.core.tunnel

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test
import sh.haven.core.data.db.entities.PortForwardRule
import sh.haven.core.data.db.entities.TunnelConfig
import sh.haven.core.data.db.entities.TunnelConfigType
import sh.haven.core.data.repository.TunnelConfigRepository
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import java.nio.file.Files
import java.security.KeyStore
import java.security.SecureRandom
import java.util.concurrent.Executors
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
            val manager = StunnelProfileSessionManager(tunnelManager)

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
    fun `connect fails immediately and releases tunnel when TLS certificate verification fails`() = runBlocking {
        TlsSocks5TestServer(rogueKeyStore).use { rogueServer ->
            val blob = StunnelConfigBlob(
                host = "127.0.0.1",
                port = rogueServer.port,
                sni = "stunnel.example.test",
                upstreamMode = StunnelUpstreamMode.SOCKS5,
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
            val repo = mockk<TunnelConfigRepository>()
            coEvery { repo.getById("t-stunnel-rogue") } returns tunnelRow
            val factory = object : TunnelFactory {
                override fun create(config: TunnelConfig): Tunnel =
                    StunnelTunnel(requireNotNull(StunnelConfigBlob.parse(config.configText)))
            }
            val tunnelManager = TunnelManager(repo, factory)
            val manager = StunnelProfileSessionManager(tunnelManager)

            try {
                manager.connect("p-tls-rogue", "Untrusted Gateway", "t-stunnel-rogue", emptyList())
                fail("Expected SSLHandshakeException against untrusted server certificate")
            } catch (_: SSLHandshakeException) {
                // expected
            }

            val errState = requireNotNull(manager.getSessionForProfile("p-tls-rogue"))
            assertEquals(StunnelProfileSessionManager.SessionState.Status.ERROR, errState.status)
            assertTrue(tunnelManager.live.value.isEmpty())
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
