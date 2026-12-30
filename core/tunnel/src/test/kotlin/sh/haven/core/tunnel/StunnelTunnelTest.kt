package sh.haven.core.tunnel

import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import javax.net.ssl.ExtendedSSLSession
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

class StunnelTunnelTest {

    companion object {
        private lateinit var tempDir: File
        private lateinit var rootCaPem: String
        private lateinit var rootCaKeyStore: KeyStore
        private lateinit var caSignedKeyStore: KeyStore
        private lateinit var clientP12Base64: String
        private lateinit var clientKeyStore: KeyStore
        private lateinit var selfSignedLeafPem: String
        private lateinit var selfSignedLeafKeyStore: KeyStore
        private lateinit var rogueKeyStore: KeyStore
        private const val KS_PASS = "changeit"
        private const val CLIENT_P12_PASS = "client-pass-954"

        @JvmStatic
        @BeforeClass
        fun generateCertificates() {
            tempDir = Files.createTempDirectory("haven-stunnel-test").toFile()
            val keytool = File(System.getProperty("java.home"), "bin/keytool").absolutePath

            val caP12 = File(tempDir, "ca.p12")
            val caPemFile = File(tempDir, "ca.pem")
            runCmd(
                keytool, "-genkeypair",
                "-alias", "ca",
                "-keystore", caP12.absolutePath,
                "-storetype", "PKCS12",
                "-storepass", KS_PASS,
                "-keyalg", "EC",
                "-groupname", "secp256r1",
                "-dname", "CN=Haven Test Root CA, O=Haven",
                "-ext", "bc:c=ca:true",
                "-ext", "ku:c=keyCertSign,cRLSign",
                "-validity", "3",
            )
            runCmd(
                keytool, "-exportcert", "-rfc",
                "-alias", "ca",
                "-keystore", caP12.absolutePath,
                "-storepass", KS_PASS,
                "-file", caPemFile.absolutePath,
            )
            rootCaPem = caPemFile.readText(Charsets.UTF_8)
            rootCaKeyStore = loadPkcs12(caP12)

            // ECDSA P-384 client certificate signed by the test Root CA (#954)
            val clientP12 = File(tempDir, "client.p12")
            val clientCsr = File(tempDir, "client.csr")
            val clientPem = File(tempDir, "client.pem")
            runCmd(
                keytool, "-genkeypair",
                "-alias", "client",
                "-keystore", clientP12.absolutePath,
                "-storetype", "PKCS12",
                "-storepass", CLIENT_P12_PASS,
                "-keyalg", "EC",
                "-groupname", "secp384r1",
                "-dname", "CN=haven-mtls-client, O=Haven",
                "-validity", "3",
            )
            runCmd(
                keytool, "-certreq",
                "-alias", "client",
                "-keystore", clientP12.absolutePath,
                "-storepass", CLIENT_P12_PASS,
                "-file", clientCsr.absolutePath,
            )
            runCmd(
                keytool, "-gencert",
                "-alias", "ca",
                "-keystore", caP12.absolutePath,
                "-storepass", KS_PASS,
                "-infile", clientCsr.absolutePath,
                "-outfile", clientPem.absolutePath,
                "-rfc",
                "-ext", "eku=clientAuth",
                "-validity", "3",
            )
            runCmd(
                keytool, "-importcert", "-noprompt",
                "-alias", "ca",
                "-keystore", clientP12.absolutePath,
                "-storepass", CLIENT_P12_PASS,
                "-file", caPemFile.absolutePath,
            )
            runCmd(
                keytool, "-importcert", "-noprompt",
                "-alias", "client",
                "-keystore", clientP12.absolutePath,
                "-storepass", CLIENT_P12_PASS,
                "-file", clientPem.absolutePath,
            )
            clientP12Base64 = Base64.getEncoder().encodeToString(clientP12.readBytes())
            clientKeyStore = KeyStore.getInstance("PKCS12").apply {
                clientP12.inputStream().use { load(it, CLIENT_P12_PASS.toCharArray()) }
            }

            // CA-signed server cert with SANs: dns:cdn.example.test, dns:*.wild.test
            val serverP12 = File(tempDir, "server.p12")
            val csrFile = File(tempDir, "server.csr")
            val serverPemFile = File(tempDir, "server.pem")
            runCmd(
                keytool, "-genkeypair",
                "-alias", "server",
                "-keystore", serverP12.absolutePath,
                "-storetype", "PKCS12",
                "-storepass", KS_PASS,
                "-keyalg", "EC",
                "-groupname", "secp256r1",
                "-dname", "CN=cdn.example.test, O=Haven",
                "-validity", "3",
            )
            runCmd(
                keytool, "-certreq",
                "-alias", "server",
                "-keystore", serverP12.absolutePath,
                "-storepass", KS_PASS,
                "-file", csrFile.absolutePath,
            )
            runCmd(
                keytool, "-gencert",
                "-alias", "ca",
                "-keystore", caP12.absolutePath,
                "-storepass", KS_PASS,
                "-infile", csrFile.absolutePath,
                "-outfile", serverPemFile.absolutePath,
                "-rfc",
                "-ext", "SAN=dns:cdn.example.test,dns:*.wild.test",
                "-ext", "eku=serverAuth",
                "-validity", "3",
            )
            runCmd(
                keytool, "-importcert", "-noprompt",
                "-alias", "ca",
                "-keystore", serverP12.absolutePath,
                "-storepass", KS_PASS,
                "-file", caPemFile.absolutePath,
            )
            runCmd(
                keytool, "-importcert", "-noprompt",
                "-alias", "server",
                "-keystore", serverP12.absolutePath,
                "-storepass", KS_PASS,
                "-file", serverPemFile.absolutePath,
            )
            caSignedKeyStore = loadPkcs12(serverP12)

            // Self-signed non-CA leaf cert (no BasicConstraints CA:TRUE, CN=stunnel-box.local)
            val leafP12 = File(tempDir, "selfleaf.p12")
            val leafPemFile = File(tempDir, "selfleaf.pem")
            runCmd(
                keytool, "-genkeypair",
                "-alias", "leaf",
                "-keystore", leafP12.absolutePath,
                "-storetype", "PKCS12",
                "-storepass", KS_PASS,
                "-keyalg", "EC",
                "-groupname", "secp256r1",
                "-dname", "CN=stunnel-box.local, O=SelfSigned",
                "-ext", "bc=ca:false",
                "-validity", "3",
            )
            runCmd(
                keytool, "-exportcert", "-rfc",
                "-alias", "leaf",
                "-keystore", leafP12.absolutePath,
                "-storepass", KS_PASS,
                "-file", leafPemFile.absolutePath,
            )
            selfSignedLeafPem = leafPemFile.readText(Charsets.UTF_8)
            selfSignedLeafKeyStore = loadPkcs12(leafP12)

            // Unrelated rogue self-signed server cert
            val rogueP12 = File(tempDir, "rogue.p12")
            runCmd(
                keytool, "-genkeypair",
                "-alias", "rogue",
                "-keystore", rogueP12.absolutePath,
                "-storetype", "PKCS12",
                "-storepass", KS_PASS,
                "-keyalg", "EC",
                "-groupname", "secp256r1",
                "-dname", "CN=cdn.example.test, O=Rogue",
                "-validity", "3",
            )
            rogueKeyStore = loadPkcs12(rogueP12)
        }

        @JvmStatic
        @AfterClass
        fun cleanup() {
            runCatching { tempDir.deleteRecursively() }
        }

        private fun loadPkcs12(file: File): KeyStore =
            KeyStore.getInstance("PKCS12").apply {
                file.inputStream().use { load(it, KS_PASS.toCharArray()) }
            }

        private fun runCmd(vararg cmd: String) {
            val proc = ProcessBuilder(*cmd).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText()
            val code = proc.waitFor()
            check(code == 0) { "Command failed ($code): ${cmd.joinToString(" ")}\n$out" }
        }
    }

    /**
     * In-process TLS server acting as server-side `stunnel` (`protocol = socks`,
     * HTTP proxy backend, or raw TCP backend). Records SNI names and TLS session IDs.
     */
    private class FakeStunnelServer(
        keyStore: KeyStore,
        private val protocols: Array<String>? = null,
        clientTrustCaKeyStore: KeyStore? = null,
        requireClientAuth: Boolean = false,
        private val handler: (SSLSocket) -> Unit,
    ) : Closeable {
        val observedSnis = CopyOnWriteArrayList<String>()
        val observedSessionIds = CopyOnWriteArrayList<String>()
        val sessionCreationTimes = CopyOnWriteArrayList<Long>()
        val observedClientSubjects = CopyOnWriteArrayList<String>()

        private val sslContext: SSLContext = SSLContext.getInstance("TLS").apply {
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(keyStore, KS_PASS.toCharArray())
            }
            val trustManagers = clientTrustCaKeyStore?.let { caKs ->
                javax.net.ssl.TrustManagerFactory.getInstance(
                    javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm(),
                ).apply { init(caKs) }.trustManagers
            }
            init(kmf.keyManagers, trustManagers, SecureRandom())
            serverSessionContext?.let {
                it.sessionCacheSize = 64
                it.sessionTimeout = 3600
            }
        }
        private val serverSocket: SSLServerSocket =
            (sslContext.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
                if (protocols != null) {
                    enabledProtocols = protocols
                }
                if (requireClientAuth) {
                    needClientAuth = true
                }
            }
        private val pool = Executors.newCachedThreadPool { r ->
            Thread(r, "fake-stunnel-srv").apply { isDaemon = true }
        }

        val port: Int = serverSocket.localPort

        init {
            pool.execute {
                while (!serverSocket.isClosed) {
                    val sock = try {
                        serverSocket.accept() as SSLSocket
                    } catch (_: Throwable) {
                        break
                    }
                    pool.execute {
                        sock.use { s ->
                            runCatching {
                                s.soTimeout = 10_000
                                s.startHandshake()
                                val ext = s.session as? ExtendedSSLSession
                                val sni = ext?.requestedServerNames
                                    ?.filterIsInstance<SNIHostName>()
                                    ?.firstOrNull()
                                    ?.asciiName
                                    .orEmpty()
                                observedSnis.add(sni)
                                observedSessionIds.add(
                                    s.session.id.joinToString("") { "%02x".format(it) },
                                )
                                sessionCreationTimes.add(s.session.creationTime)
                                runCatching {
                                    val peerCert = s.session.peerCertificates.firstOrNull()
                                        as? java.security.cert.X509Certificate
                                    peerCert?.subjectX500Principal?.name?.let { observedClientSubjects.add(it) }
                                }
                                handler(s)
                            }
                        }
                    }
                }
            }
        }

        override fun close() {
            runCatching { serverSocket.close() }
            pool.shutdownNow()
        }
    }

    @Test
    fun `custom SNI and custom CA tunnel serves SOCKS5 HTTP CONNECT HTTP GET and dial on one local port`() {
        val requestedTargets = Collections.synchronizedList(mutableListOf<String>())
        FakeStunnelServer(caSignedKeyStore) { ssl ->
            handleFakeSocks5Backend(ssl, requestedTargets)
        }.use { server ->
            val cfg = StunnelConfigBlob(
                host = "127.0.0.1",
                port = server.port,
                sni = "cdn.example.test",
                upstreamMode = StunnelUpstreamMode.SOCKS5,
                trustMode = StunnelTrustMode.CUSTOM_CA,
                caPem = rootCaPem,
                verifyHostname = true,
            )
            val tunnel = StunnelTunnel(cfg)
            try {
                val localProxy = tunnel.socksAddress()
                assertNotNull(localProxy)

                // 1. Direct Tunnel.dial()
                tunnel.dial("ssh.internal", 22, 5_000).useConn { conn ->
                    conn.outputStream.write("hello-dial\n".toByteArray())
                    conn.outputStream.flush()
                    assertEquals("ECHO:ssh.internal:22:hello-dial", readLineAscii(conn.inputStream))
                }

                // 2. Local SOCKS5 client -> localProxy
                Socket("127.0.0.1", localProxy!!.port).use { client ->
                    val ins = DataInputStream(client.getInputStream())
                    val out = DataOutputStream(client.getOutputStream())
                    out.write(byteArrayOf(0x05, 0x01, 0x00))
                    out.flush()
                    val greet = ByteArray(2)
                    ins.readFully(greet)
                    assertEquals(0x05, greet[0].toInt())
                    assertEquals(0x00, greet[1].toInt())

                    val hostBytes = "socks-app.internal".toByteArray(Charsets.US_ASCII)
                    out.write(byteArrayOf(0x05, 0x01, 0x00, 0x03, hostBytes.size.toByte()))
                    out.write(hostBytes)
                    out.writeShort(9000)
                    out.flush()
                    val rep = ByteArray(10)
                    ins.readFully(rep)
                    assertEquals(0x00, rep[1].toInt())

                    out.write("hello-socks5\n".toByteArray())
                    out.flush()
                    assertEquals("ECHO:socks-app.internal:9000:hello-socks5", readLineAscii(ins))
                }

                // 3. Local HTTP CONNECT proxy client -> same localProxy port!
                Socket("127.0.0.1", localProxy.port).use { client ->
                    val ins = client.getInputStream()
                    val out = client.getOutputStream()
                    out.write(
                        "CONNECT https-app.internal:443 HTTP/1.1\r\nHost: https-app.internal:443\r\n\r\n"
                            .toByteArray(Charsets.ISO_8859_1),
                    )
                    out.flush()
                    val status = readLineAscii(ins)
                    assertTrue("Expected 200 Connection Established, got $status", status.contains("200"))
                    while (readLineAscii(ins).isNotEmpty()) {
                        // drain headers
                    }
                    out.write("hello-http-connect\n".toByteArray())
                    out.flush()
                    assertEquals("ECHO:https-app.internal:443:hello-http-connect", readLineAscii(ins))
                }

                // 4. Local plain HTTP GET proxy client -> same localProxy port!
                Socket("127.0.0.1", localProxy.port).use { client ->
                    val ins = client.getInputStream()
                    val out = client.getOutputStream()
                    out.write(
                        "GET http://web.internal:8080/status?ok=1 HTTP/1.1\r\nHost: web.internal:8080\r\nProxy-Connection: keep-alive\r\n\r\n"
                            .toByteArray(Charsets.ISO_8859_1),
                    )
                    out.flush()
                    assertEquals("ECHO:web.internal:8080:GET /status?ok=1 HTTP/1.1", readLineAscii(ins))
                }

                assertEquals(
                    listOf(
                        "ssh.internal:22",
                        "socks-app.internal:9000",
                        "https-app.internal:443",
                        "web.internal:8080",
                    ),
                    requestedTargets,
                )
                assertTrue(
                    "Expected every TLS handshake to carry custom SNI 'cdn.example.test', got ${server.observedSnis}",
                    server.observedSnis.all { it == "cdn.example.test" } && server.observedSnis.size == 4,
                )
            } finally {
                tunnel.close()
            }
        }
    }

    @Test
    fun `TLS 1_2 and TLS 1_3 connections resume cached TLS sessions across dials`() {
        // Verify TLS 1.2 session ID resumption explicitly
        FakeStunnelServer(caSignedKeyStore, protocols = arrayOf("TLSv1.2")) { ssl ->
            handleFakeSocks5Backend(ssl, mutableListOf())
        }.use { tls12Server ->
            val cfg = StunnelConfigBlob(
                host = "127.0.0.1",
                port = tls12Server.port,
                sni = "app.wild.test", // also exercises wildcard SAN *.wild.test
                upstreamMode = StunnelUpstreamMode.SOCKS5,
                trustMode = StunnelTrustMode.CUSTOM_CA,
                caPem = rootCaPem,
            )
            val tunnel = StunnelTunnel(cfg)
            try {
                repeat(3) { idx ->
                    tunnel.dial("target.internal", 80 + idx, 5_000).useConn { conn ->
                        conn.outputStream.write("ping-$idx\n".toByteArray())
                        conn.outputStream.flush()
                        assertEquals("ECHO:target.internal:${80 + idx}:ping-$idx", readLineAscii(conn.inputStream))
                    }
                }
                assertEquals(3, tls12Server.observedSessionIds.size)
                val firstId = tls12Server.observedSessionIds[0]
                assertTrue("Expected non-empty TLS 1.2 session ID", firstId.isNotEmpty())
                assertEquals("Second dial should resume TLS 1.2 session", firstId, tls12Server.observedSessionIds[1])
                assertEquals("Third dial should resume TLS 1.2 session", firstId, tls12Server.observedSessionIds[2])
            } finally {
                tunnel.close()
            }
        }

        // Verify TLS 1.3 probeServer reports TLSv1.3 and session resumption
        FakeStunnelServer(caSignedKeyStore, protocols = arrayOf("TLSv1.3")) { ssl ->
            // Write 1 byte so post-handshake NewSessionTicket flushes before close
            runCatching {
                ssl.outputStream.write(0)
                ssl.outputStream.flush()
            }
        }.use { tls13Server ->
            val cfg = StunnelConfigBlob(
                host = "127.0.0.1",
                port = tls13Server.port,
                sni = "cdn.example.test",
                trustMode = StunnelTrustMode.CUSTOM_CA,
                caPem = rootCaPem,
            )
            val probe = StunnelTunnel.probeServer(cfg, verifyTrust = true, checkResumption = true)
            assertEquals("TLSv1.3", probe.protocol)
            assertEquals("cdn.example.test", probe.sniSent)
            assertTrue("Expected TLS 1.3 session resumption on probe", probe.sessionResumed)
        }
    }

    @Test
    fun `self-signed non-CA leaf certificate works in CUSTOM_CA and PINNED_CERT modes and rejects wrong host or pin`() {
        FakeStunnelServer(selfSignedLeafKeyStore) { ssl ->
            val line = readLineAscii(ssl.inputStream)
            ssl.outputStream.write("RAW:$line\n".toByteArray())
            ssl.outputStream.flush()
        }.use { server ->
            // 1. Discover fingerprint via probeServer(verifyTrust = false)
            val unverifiedProbe = StunnelTunnel.probeServer(
                StunnelConfigBlob(host = "127.0.0.1", port = server.port, sni = "wrong.name.local"),
                verifyTrust = false,
                checkResumption = false,
            )
            assertEquals(64, unverifiedProbe.leafSha256.length)
            assertTrue(unverifiedProbe.spkiPin.startsWith("pin-sha256:"))

            // 2. Self-signed leaf in CUSTOM_CA with matching CN succeeds
            val leafCustomCaMatch = StunnelTunnel(
                StunnelConfigBlob(
                    host = "127.0.0.1",
                    port = server.port,
                    sni = "stunnel-box.local",
                    upstreamMode = StunnelUpstreamMode.RAW_TCP,
                    trustMode = StunnelTrustMode.CUSTOM_CA,
                    caPem = selfSignedLeafPem,
                    verifyHostname = true,
                ),
            )
            try {
                leafCustomCaMatch.dial("ignored", 22, 5_000).useConn { conn ->
                    conn.outputStream.write("ssh-banner\n".toByteArray())
                    conn.outputStream.flush()
                    assertEquals("RAW:ssh-banner", readLineAscii(conn.inputStream))
                }
            } finally {
                leafCustomCaMatch.close()
            }

            // 3. Self-signed leaf in CUSTOM_CA with wrong SNI fails when verifyHostname=true,
            //    and succeeds when verifyHostname=false
            val leafMismatchStrict = StunnelTunnel(
                StunnelConfigBlob(
                    host = "127.0.0.1",
                    port = server.port,
                    sni = "other-sni.example.com",
                    upstreamMode = StunnelUpstreamMode.RAW_TCP,
                    trustMode = StunnelTrustMode.CUSTOM_CA,
                    caPem = selfSignedLeafPem,
                    verifyHostname = true,
                ),
            )
            try {
                var threw = false
                try {
                    leafMismatchStrict.dial("ignored", 22, 5_000).close()
                } catch (_: SSLHandshakeException) {
                    threw = true
                }
                assertTrue("Expected SSLHandshakeException on hostname mismatch", threw)
            } finally {
                leafMismatchStrict.close()
            }

            val leafMismatchRelaxed = StunnelTunnel(
                StunnelConfigBlob(
                    host = "127.0.0.1",
                    port = server.port,
                    sni = "other-sni.example.com",
                    upstreamMode = StunnelUpstreamMode.RAW_TCP,
                    trustMode = StunnelTrustMode.CUSTOM_CA,
                    caPem = selfSignedLeafPem,
                    verifyHostname = false,
                ),
            )
            try {
                leafMismatchRelaxed.dial("ignored", 22, 5_000).useConn { conn ->
                    conn.outputStream.write("relaxed-ok\n".toByteArray())
                    conn.outputStream.flush()
                    assertEquals("RAW:relaxed-ok", readLineAscii(conn.inputStream))
                }
            } finally {
                leafMismatchRelaxed.close()
            }

            // 4. PINNED_CERT succeeds with both 64-hex cert SHA-256 and pin-sha256 SPKI pin
            for (pin in listOf(unverifiedProbe.leafSha256, unverifiedProbe.spkiPin)) {
                val pinnedTunnel = StunnelTunnel(
                    StunnelConfigBlob(
                        host = "127.0.0.1",
                        port = server.port,
                        sni = "stealth-front.example.net",
                        upstreamMode = StunnelUpstreamMode.RAW_TCP,
                        trustMode = StunnelTrustMode.PINNED_CERT,
                        pinnedSha256 = pin,
                    ),
                )
                try {
                    pinnedTunnel.dial("ignored", 22, 5_000).useConn { conn ->
                        conn.outputStream.write("pinned\n".toByteArray())
                        conn.outputStream.flush()
                        assertEquals("RAW:pinned", readLineAscii(conn.inputStream))
                    }
                } finally {
                    pinnedTunnel.close()
                }
            }

            // 5. Rogue server presenting a different certificate is rejected by pin
            FakeStunnelServer(rogueKeyStore) { }.use { rogueServer ->
                val rogueTunnel = StunnelTunnel(
                    StunnelConfigBlob(
                        host = "127.0.0.1",
                        port = rogueServer.port,
                        sni = "cdn.example.test",
                        upstreamMode = StunnelUpstreamMode.RAW_TCP,
                        trustMode = StunnelTrustMode.PINNED_CERT,
                        pinnedSha256 = unverifiedProbe.leafSha256,
                    ),
                )
                try {
                    var rejected = false
                    try {
                        rogueTunnel.dial("ignored", 22, 5_000).close()
                    } catch (_: SSLHandshakeException) {
                        rejected = true
                    }
                    assertTrue("Expected rogue certificate to fail pin verification", rejected)
                } finally {
                    rogueTunnel.close()
                }
            }
        }
    }

    @Test
    fun `HTTP_PROXY upstream mode bridges both local HTTP CONNECT and local SOCKS5 clients with Basic auth`() {
        val expectedAuth = "Basic " + Base64.getEncoder().encodeToString("bob:hunter2".toByteArray())
        val seenAuthHeaders = Collections.synchronizedList(mutableListOf<String>())

        FakeStunnelServer(caSignedKeyStore) { ssl ->
            val ins = ssl.inputStream
            val out = ssl.outputStream
            val reqLine = readLineAscii(ins)
            var auth = ""
            while (true) {
                val h = readLineAscii(ins)
                if (h.isEmpty()) break
                if (h.startsWith("Proxy-Authorization:", ignoreCase = true)) {
                    auth = h.substringAfter(':').trim()
                }
            }
            seenAuthHeaders.add(auth)
            if (auth != expectedAuth) {
                out.write("HTTP/1.1 407 Proxy Authentication Required\r\n\r\n".toByteArray())
                out.flush()
                return@FakeStunnelServer
            }
            val target = reqLine.split(' ')[1]
            out.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
            out.flush()
            val payload = readLineAscii(ins)
            out.write("HTTP-UPSTREAM:$target:$payload\n".toByteArray())
            out.flush()
        }.use { server ->
            val tunnel = StunnelTunnel(
                StunnelConfigBlob(
                    host = "127.0.0.1",
                    port = server.port,
                    sni = "cdn.example.test",
                    upstreamMode = StunnelUpstreamMode.HTTP_PROXY,
                    trustMode = StunnelTrustMode.CUSTOM_CA,
                    caPem = rootCaPem,
                    proxyUsername = "bob",
                    proxyPassword = "hunter2",
                ),
            )
            try {
                val proxyAddr = tunnel.socksAddress()!!

                // Local SOCKS5 client -> translated to authenticated HTTP CONNECT over TLS!
                Socket("127.0.0.1", proxyAddr.port).use { client ->
                    val ins = DataInputStream(client.getInputStream())
                    val out = DataOutputStream(client.getOutputStream())
                    out.write(byteArrayOf(0x05, 0x01, 0x00))
                    out.flush()
                    ins.readFully(ByteArray(2))
                    val hostBytes = "api.internal".toByteArray()
                    out.write(byteArrayOf(0x05, 0x01, 0x00, 0x03, hostBytes.size.toByte()))
                    out.write(hostBytes)
                    out.writeShort(8443)
                    out.flush()
                    val rep = ByteArray(10)
                    ins.readFully(rep)
                    assertEquals(0x00, rep[1].toInt())
                    out.write("via-socks\n".toByteArray())
                    out.flush()
                    assertEquals("HTTP-UPSTREAM:api.internal:8443:via-socks", readLineAscii(ins))
                }

                // Local unauthenticated HTTP CONNECT client -> Proxy-Authorization injected over TLS!
                Socket("127.0.0.1", proxyAddr.port).use { client ->
                    val ins = client.getInputStream()
                    val out = client.getOutputStream()
                    out.write("CONNECT web.internal:443 HTTP/1.1\r\nHost: web.internal:443\r\n\r\n".toByteArray())
                    out.flush()
                    assertTrue(readLineAscii(ins).contains("200"))
                    while (readLineAscii(ins).isNotEmpty()) {
                        // drain
                    }
                    out.write("via-http\n".toByteArray())
                    out.flush()
                    assertEquals("HTTP-UPSTREAM:web.internal:443:via-http", readLineAscii(ins))
                }

                assertFalse(seenAuthHeaders.isEmpty())
                assertTrue(seenAuthHeaders.all { it == expectedAuth })
            } finally {
                tunnel.close()
            }
        }
    }

    @Test
    fun `mTLS server rejects missing client cert and accepts PKCS12 and KeyChain ECDSA P-384 certs over RAW_TCP`() {
        FakeStunnelServer(
            keyStore = caSignedKeyStore,
            clientTrustCaKeyStore = rootCaKeyStore,
            requireClientAuth = true,
        ) { ssl ->
            val line = readLineAscii(ssl.inputStream)
            ssl.outputStream.write("MTLS-OK:$line\n".toByteArray(Charsets.UTF_8))
            ssl.outputStream.flush()
        }.use { srv ->
            // 1. Without a client cert, probing an mTLS server fails.
            val noCertConfig = StunnelConfigBlob(
                host = "127.0.0.1",
                port = srv.port,
                sni = "cdn.example.test",
                upstreamMode = StunnelUpstreamMode.RAW_TCP,
                trustMode = StunnelTrustMode.CUSTOM_CA,
                caPem = rootCaPem,
            )
            var rejected = false
            try {
                StunnelTunnel.probeServer(noCertConfig, verifyTrust = true, checkResumption = false)
            } catch (_: Throwable) {
                rejected = true
            }
            assertTrue("Expected mTLS server to reject client without certificate", rejected)

            // 2. PKCS12 client certificate succeeds for probe + RAW_TCP local loopback listener.
            val subject = StunnelTunnel.validatePkcs12(clientP12Base64, CLIENT_P12_PASS)
            assertTrue("Expected leaf subject CN=haven-mtls-client, got $subject", subject.contains("CN=haven-mtls-client"))

            var badPassFailed = false
            try {
                StunnelTunnel.validatePkcs12(clientP12Base64, "wrong-password")
            } catch (_: java.io.IOException) {
                badPassFailed = true
            }
            assertTrue("Expected wrong PKCS#12 password to fail", badPassFailed)

            val p12Config = noCertConfig.copy(
                clientAuthMode = StunnelClientAuthMode.PKCS12,
                clientP12Base64 = clientP12Base64,
                clientP12Password = CLIENT_P12_PASS,
            )
            val probeP12 = StunnelTunnel.probeServer(p12Config, verifyTrust = true, checkResumption = false)
            assertTrue("Expected clientCertRequested=true", probeP12.clientCertRequested)
            assertTrue("Expected clientCertSent=true", probeP12.clientCertSent)

            val tunnelP12 = StunnelTunnel(p12Config)
            try {
                tunnelP12.dial("unused", 5900, 5_000).useConn { conn ->
                    conn.outputStream.write("vnc-hello\n".toByteArray(Charsets.UTF_8))
                    conn.outputStream.flush()
                    assertEquals("MTLS-OK:vnc-hello", readLineAscii(conn.inputStream))
                }
            } finally {
                tunnelP12.close()
            }

            // 3. Android KeyChain mode via StunnelKeyChainResolver succeeds end-to-end.
            val privateKey = clientKeyStore.getKey("client", CLIENT_P12_PASS.toCharArray()) as java.security.PrivateKey
            val chain = clientKeyStore.getCertificateChain("client")
                .filterIsInstance<java.security.cert.X509Certificate>()
                .toTypedArray()
            val resolver = StunnelKeyChainResolver { alias ->
                assertEquals("s25-ecdsa-p384", alias)
                privateKey to chain
            }
            val keyChainConfig = noCertConfig.copy(
                clientAuthMode = StunnelClientAuthMode.KEYCHAIN,
                clientKeyChainAlias = "s25-ecdsa-p384",
            )
            val probeKc = StunnelTunnel.probeServer(
                config = keyChainConfig,
                verifyTrust = true,
                checkResumption = false,
                keyChainResolver = resolver,
            )
            assertTrue(probeKc.clientCertRequested)
            assertTrue(probeKc.clientCertSent)

            val tunnelKc = StunnelTunnel(keyChainConfig, keyChainResolver = resolver)
            try {
                tunnelKc.dial("unused", 5900, 5_000).useConn { conn ->
                    conn.outputStream.write("keychain-ok\n".toByteArray(Charsets.UTF_8))
                    conn.outputStream.flush()
                    assertEquals("MTLS-OK:keychain-ok", readLineAscii(conn.inputStream))
                }
            } finally {
                tunnelKc.close()
            }

            assertTrue(
                "Expected server to observe CN=haven-mtls-client",
                srv.observedClientSubjects.any { it.contains("CN=haven-mtls-client") },
            )
        }
    }

    @Test
    fun `RAW_TCP local listener and TunnelPortForwardManager wait for client data before opening TLS tunnel`() = kotlinx.coroutines.runBlocking {
        // Simulate server-side stunnel fronting a local service that closes idle connections after 200 ms.
        FakeStunnelServer(selfSignedLeafKeyStore) { ssl ->
            ssl.soTimeout = 200
            val line = readLineAscii(ssl.inputStream)
            if (line.isEmpty()) return@FakeStunnelServer
            ssl.outputStream.write("BACKEND:$line\n".toByteArray(Charsets.UTF_8))
            ssl.outputStream.flush()
        }.use { server ->
            val cfg = StunnelConfigBlob(
                host = "127.0.0.1",
                port = server.port,
                sni = "stunnel-box.local",
                localPort = 0,
                upstreamMode = StunnelUpstreamMode.RAW_TCP,
                trustMode = StunnelTrustMode.CUSTOM_CA,
                caPem = selfSignedLeafPem,
                verifyHostname = true,
            )
            // Force raw listener bind via a free port: bind ephemeral port via TunnelPortForwardManager first,
            // and also test StunnelTunnel's own RAW_TCP localPort > 0 listener.
            val freePort = java.net.ServerSocket(0).use { it.localPort }
            val rawTunnel = StunnelTunnel(cfg.copy(localPort = freePort))
            try {
                assertEquals(0, server.observedSnis.size)
                val listenAddr = requireNotNull(rawTunnel.localListenAddress())
                Socket("127.0.0.1", listenAddr.port).use { idleClient ->
                    idleClient.soTimeout = 3_000
                    // Hold socket open longer than the server backend's 200 ms idle timeout before sending data.
                    Thread.sleep(350)
                    assertEquals(
                        "RAW_TCP listener must not open TLS tunnel before client writes data",
                        0,
                        server.observedSnis.size,
                    )
                    idleClient.getOutputStream().write("delayed-raw\n".toByteArray(Charsets.UTF_8))
                    idleClient.getOutputStream().flush()
                    assertEquals("BACKEND:delayed-raw", readLineAscii(idleClient.getInputStream()))
                    assertEquals(1, server.observedSnis.size)
                }
            } finally {
                rawTunnel.close()
            }

            // Now verify standalone TunnelPortForwardManager TCP forward over StunnelTunnel.
            val repo = io.mockk.mockk<sh.haven.core.data.repository.TunnelConfigRepository>()
            io.mockk.coEvery { repo.getById("st-fwd-1") } returns sh.haven.core.data.db.entities.TunnelConfig(
                id = "st-fwd-1",
                label = "Stunnel Raw",
                type = sh.haven.core.data.db.entities.TunnelConfigType.STUNNEL.name,
                configText = cfg.encode(),
            )
            val tm = TunnelManager(
                tunnelConfigRepository = repo,
                tunnelFactory = object : TunnelFactory {
                    override fun create(config: sh.haven.core.data.db.entities.TunnelConfig): Tunnel =
                        StunnelTunnel(requireNotNull(StunnelConfigBlob.parse(config.configText)))
                },
            )
            val fwdMgr = TunnelPortForwardManager(tunnelManager = tm)
            val rule = fwdMgr.addRule(
                tunnelConfigId = "st-fwd-1",
                protocol = TunnelForwardProtocol.TCP,
                localPort = 0,
                remoteHost = "127.0.0.1",
                remotePort = server.port,
            )
            try {
                val snisBefore = server.observedSnis.size
                val boundPort = requireNotNull(fwdMgr.boundPorts.value[rule.id])
                Socket("127.0.0.1", boundPort).use { idleClient ->
                    idleClient.soTimeout = 3_000
                    Thread.sleep(350)
                    assertEquals(
                        "TunnelPortForwardManager must wait for client data on StunnelTunnel forwards",
                        snisBefore,
                        server.observedSnis.size,
                    )
                    idleClient.getOutputStream().write("delayed-fwd\n".toByteArray(Charsets.UTF_8))
                    idleClient.getOutputStream().flush()
                    assertEquals("BACKEND:delayed-fwd", readLineAscii(idleClient.getInputStream()))
                    assertEquals(snisBefore + 1, server.observedSnis.size)
                }
            } finally {
                fwdMgr.removeRule(rule.id)
            }
        }
    }

    private fun handleFakeSocks5Backend(ssl: SSLSocket, targetsOut: MutableList<String>) {
        val ins = DataInputStream(ssl.inputStream)
        val out = DataOutputStream(ssl.outputStream)
        val ver = ins.readUnsignedByte()
        assertEquals(0x05, ver)
        val nmethods = ins.readUnsignedByte()
        ins.readFully(ByteArray(nmethods))
        out.write(byteArrayOf(0x05, 0x00))
        out.flush()

        val reqVer = ins.readUnsignedByte()
        val cmd = ins.readUnsignedByte()
        ins.readUnsignedByte()
        val atyp = ins.readUnsignedByte()
        assertEquals(0x05, reqVer)
        assertEquals(0x01, cmd)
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
            else -> error("unexpected atyp $atyp")
        }
        val port = ins.readUnsignedShort()
        targetsOut.add("$host:$port")
        out.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
        out.flush()

        val firstLine = readLineAscii(ins)
        out.write("ECHO:$host:$port:$firstLine\n".toByteArray(Charsets.UTF_8))
        out.flush()
    }

    private inline fun <R> TunneledConnection.useConn(block: (TunneledConnection) -> R): R =
        try {
            block(this)
        } finally {
            close()
        }

    private fun readLineAscii(ins: InputStream): String {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = ins.read()
            if (b < 0 || b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
        }
        return buf.toString("UTF-8")
    }
}
