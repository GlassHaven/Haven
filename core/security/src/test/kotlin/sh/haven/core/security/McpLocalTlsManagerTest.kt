package sh.haven.core.security

import org.bouncycastle.asn1.ASN1Sequence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.security.KeyStore
import java.security.cert.CertPathValidator
import java.security.cert.CertificateFactory
import java.security.cert.PKIXParameters
import java.security.cert.TrustAnchor
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import kotlin.concurrent.thread

class McpLocalTlsManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val xorProtector = object : McpLocalTlsManager.ByteProtector {
        override fun encrypt(plain: ByteArray): ByteArray =
            ByteArray(plain.size) { i -> (plain[i].toInt() xor 0x5A).toByte() }

        override fun decrypt(cipher: ByteArray): ByteArray =
            ByteArray(cipher.size) { i -> (cipher[i].toInt() xor 0x5A).toByte() }
    }

    @Test
    fun `generated CA and leaf pass PKIX validation, SAN host check, and RFC 5758 AlgorithmIdentifier check`() {
        var now = 1_790_000_000_000L
        val manager = McpLocalTlsManager(tempFolder.newFolder("tls"), xorProtector) { now }

        val caPem = manager.exportLocalCaPem()
        val caPemStr = caPem.toString(Charsets.US_ASCII)
        assertTrue(caPemStr.startsWith("-----BEGIN CERTIFICATE-----\n"))
        assertTrue(caPemStr.endsWith("-----END CERTIFICATE-----\n"))

        val cf = CertificateFactory.getInstance("X.509")
        val caCert = cf.generateCertificate(ByteArrayInputStream(caPem)) as X509Certificate
        assertTrue("Root CA must have CA:TRUE", caCert.basicConstraints >= 0)
        assertTrue("Root CA must allow keyCertSign", caCert.keyUsage[5])

        // RFC 5758 §3.2: AlgorithmIdentifier for ecdsa-with-SHA256 MUST have size 1 (OID only, no NULL).
        val caSeq = ASN1Sequence.getInstance(caCert.encoded)
        val outerSigAlg = ASN1Sequence.getInstance(caSeq.getObjectAt(1))
        assertEquals(1, outerSigAlg.size())

        // Perform a real loopback TLS handshake verifying endpoint identification against 127.0.0.1.
        val ssf = manager.buildServerSocketFactory()
        val serverSocket = ssf.createServerSocket(0, 4, InetAddress.getByName("127.0.0.1")) as SSLServerSocket

        val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("haven-local-ca", caCert)
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(trustStore)
        }
        val clientContext = SSLContext.getInstance("TLS").apply {
            init(null, tmf.trustManagers, null)
        }

        var serverError: Throwable? = null
        val acceptor = thread {
            try {
                serverSocket.use { ss ->
                    (ss.accept() as SSLSocket).use { client ->
                        val line = client.inputStream.bufferedReader().readLine()
                        assertEquals("PING", line)
                        client.outputStream.write("PONG\n".toByteArray())
                        client.outputStream.flush()
                    }
                }
            } catch (t: Throwable) {
                serverError = t
            }
        }

        var peerChain: List<X509Certificate> = emptyList()
        (clientContext.socketFactory.createSocket("127.0.0.1", serverSocket.localPort) as SSLSocket).use { sock ->
            sock.sslParameters = SSLParameters().apply {
                endpointIdentificationAlgorithm = "HTTPS"
            }
            sock.startHandshake()
            peerChain = sock.session.peerCertificates.map { it as X509Certificate }
            sock.outputStream.write("PING\n".toByteArray())
            sock.outputStream.flush()
            assertEquals("PONG", sock.inputStream.bufferedReader().readLine())
        }
        acceptor.join(5_000)
        serverError?.let { throw it }

        val leaf = peerChain.first()
        assertEquals(-1, leaf.basicConstraints)
        val validityDays = (leaf.notAfter.time - leaf.notBefore.time) / (24L * 60L * 60L * 1000L)
        assertTrue("Leaf validity ($validityDays days) must stay <= 398 days", validityDays in 360..370)

        // Explicit PKIX CertPathValidator check anchored solely on the exported CA cert.
        val certPath = cf.generateCertPath(listOf(leaf))
        val params = PKIXParameters(setOf(TrustAnchor(caCert, null))).apply {
            isRevocationEnabled = false
            date = java.util.Date(now)
        }
        CertPathValidator.getInstance("PKIX").validate(certPath, params)
    }

    @Test
    fun `leaf certificate renews automatically before expiry while preserving Root CA`() {
        var now = 1_790_000_000_000L
        val dir = tempFolder.newFolder("tls-renew")
        val manager = McpLocalTlsManager(dir, xorProtector) { now }

        val firstSummary = manager.currentSummary()
        assertEquals(McpLocalTlsManager.Mode.LOCAL_CA, firstSummary.mode)

        // Advance 350 days (within the 30-day renewal window before 364-day leaf expiry).
        now += 350L * 24L * 60L * 60L * 1000L
        val renewedSummary = manager.currentSummary()

        assertEquals(
            "Root CA fingerprint must remain unchanged so user does not reinstall CA",
            firstSummary.caSha256Fingerprint,
            renewedSummary.caSha256Fingerprint,
        )
        assertNotEquals(
            "Expiring leaf must be replaced automatically",
            firstSummary.leafSha256Fingerprint,
            renewedSummary.leafSha256Fingerprint,
        )
        assertTrue(renewedSummary.leafNotAfterMillis > firstSummary.leafNotAfterMillis)
    }

    @Test
    fun `reloading persisted local leaf after ensureLeafCoversIp preserves leaf-first chain and IPv6 SAN`() {
        val now = 1_790_000_000_000L
        val dir = tempFolder.newFolder("tls-reload-v6")
        val mgr1 = McpLocalTlsManager(dir, xorProtector) { now }
        mgr1.ensureLeafCoversIp("201:8dd8:c2b4:e887:a40b:e66e:779b:8e4b")
        val summary1 = mgr1.currentSummary()

        // Cold reload from disk into a fresh manager instance (simulating app restart / wrapServerSocket).
        val mgr2 = McpLocalTlsManager(dir, xorProtector) { now }
        val summary2 = mgr2.currentSummary()
        assertEquals(summary1.caSha256Fingerprint, summary2.caSha256Fingerprint)
        assertEquals(summary1.leafSha256Fingerprint, summary2.leafSha256Fingerprint)

        // Verify TLS handshake works from the reloaded manager AND presents [leaf, ca] with IPv6 SAN!
        val cf = CertificateFactory.getInstance("X.509")
        val caCert = cf.generateCertificate(ByteArrayInputStream(mgr2.exportLocalCaPem())) as X509Certificate
        val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("haven-ca", caCert)
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trustStore) }
        val clientCtx = SSLContext.getInstance("TLS").apply { init(null, tmf.trustManagers, null) }

        val serverSocket = mgr2.buildServerSocketFactory()
            .createServerSocket(0, 4, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        val acceptor = thread {
            serverSocket.use { ss ->
                (ss.accept() as SSLSocket).use { c ->
                    c.startHandshake()
                }
            }
        }
        var chain: List<X509Certificate> = emptyList()
        (clientCtx.socketFactory.createSocket("127.0.0.1", serverSocket.localPort) as SSLSocket).use { sock ->
            sock.startHandshake()
            chain = sock.session.peerCertificates.map { it as X509Certificate }
        }
        acceptor.join(5_000)
        assertEquals(2, chain.size)
        assertEquals("chain[0] must be end-entity leaf, not CA", -1, chain[0].basicConstraints)
        assertTrue("chain[0] must have digitalSignature KeyUsage", chain[0].keyUsage[0])
        assertTrue("chain[1] must be root CA", chain[1].basicConstraints >= 0)
        val ipSans = chain[0].subjectAlternativeNames
            .filter { (it[0] as? Int) == 7 }
            .mapNotNull { it[1]?.toString() }
        assertTrue("Expected Yggdrasil IPv6 SAN in $ipSans", ipSans.any { it.startsWith("201:8dd8:") })
    }

    @Test
    fun `custom PKCS12 import overrides local CA and clearCustomPkcs12 restores it`() {
        val now = 1_790_000_000_000L
        // Mint a separate key+chain using a second manager directory and pack it as a standard user PKCS#12.
        val externalDir = tempFolder.newFolder("external")
        val externalMgr = McpLocalTlsManager(externalDir, xorProtector) { now }
        externalMgr.buildServerSocketFactory()
        val externalRaw = String(xorProtector.decrypt(java.io.File(externalDir, "local_leaf.p12.enc").readBytes()), Charsets.US_ASCII)
            .lines().filter { it.isNotEmpty() }
        val dec = java.util.Base64.getDecoder()
        val key = java.security.KeyFactory.getInstance(externalRaw[1])
            .generatePrivate(java.security.spec.PKCS8EncodedKeySpec(dec.decode(externalRaw[2])))
        val cf = CertificateFactory.getInstance("X.509")
        val chain = externalRaw.drop(3).map { cf.generateCertificate(ByteArrayInputStream(dec.decode(it))) }.toTypedArray()
        val userP12 = ByteArrayOutputStream().also { out ->
            KeyStore.getInstance("PKCS12").apply {
                load(null, null)
                setKeyEntry("my-server", key, "secret-pass".toCharArray(), chain)
                store(out, "secret-pass".toCharArray())
            }
        }.toByteArray()

        val targetDir = tempFolder.newFolder("target")
        val targetMgr = McpLocalTlsManager(targetDir, xorProtector) { now }
        val localSummary = targetMgr.currentSummary()
        assertFalse(targetMgr.hasCustomPkcs12())

        val imported = targetMgr.importCustomPkcs12(userP12, "secret-pass".toCharArray())
        assertTrue(targetMgr.hasCustomPkcs12())
        assertEquals(McpLocalTlsManager.Mode.CUSTOM_PKCS12, imported.mode)
        assertNotEquals(localSummary.leafSha256Fingerprint, imported.leafSha256Fingerprint)

        // Verify custom bundle survives cold reload from disk too!
        val reloadedTarget = McpLocalTlsManager(targetDir, xorProtector) { now }
        assertEquals(imported.leafSha256Fingerprint, reloadedTarget.currentSummary().leafSha256Fingerprint)

        val restored = targetMgr.clearCustomPkcs12()
        assertFalse(targetMgr.hasCustomPkcs12())
        assertEquals(McpLocalTlsManager.Mode.LOCAL_CA, restored.mode)
        assertEquals(localSummary.caSha256Fingerprint, restored.caSha256Fingerprint)
    }

    @Test
    fun `corrupt custom bundle fails closed and leaf never outlives CA`() {
        var now = 1_790_000_000_000L
        val dir = tempFolder.newFolder("tls-hardening")
        val mgr = McpLocalTlsManager(dir, xorProtector) { now }
        // Advance to 2 days before the 10-year CA expiry -> newly minted leaf must clamp to CA notAfter!
        val caNotAfter = mgr.exportLocalCaPem().let { pem ->
            (CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(pem)) as X509Certificate).notAfter.time
        }
        now = caNotAfter - 2L * 24L * 60L * 60L * 1000L
        java.io.File(dir, "local_leaf.p12.enc").delete()
        val summary = mgr.currentSummary()
        assertTrue(
            "Leaf notAfter (${summary.leafNotAfterMillis}) must not exceed CA notAfter ($caNotAfter)",
            summary.leafNotAfterMillis <= caNotAfter,
        )

        // Verify buildServerSocketFactory enforces TLS 1.2/1.3 floor.
        val ss = mgr.buildServerSocketFactory().createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        ss.use {
            assertTrue(it.enabledProtocols.all { p -> p == "TLSv1.2" || p == "TLSv1.3" })
        }

        // Write corrupt custom bundle -> must throw IOException rather than silently falling back to local CA!
        java.io.File(dir, "custom_server.p12.enc").writeBytes(byteArrayOf(1, 2, 3, 4))
        org.junit.Assert.assertThrows(java.io.IOException::class.java) {
            mgr.buildServerSocketFactory()
        }
    }
}
