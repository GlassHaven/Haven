package sh.haven.core.tunnel

import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.Closeable
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket

/**
 * Empirical regression suite for #937 (`SSL_accept: tls_choose_sigalg ... error:0A000076: no suitable signature algorithm`).
 *
 * Android's platform Conscrypt/BoringSSL `SSLSocket` only advertises RSA (`rsaEncryption`) and
 * ECDSA P-256 / P-384 in `ClientHello.signature_algorithms`, omitting `Ed25519`, `Ed448`,
 * `ECDSA P-521` (`secp521r1`), and restricted `RSASSA-PSS` server keys. This test restricts the
 * primary `SSLSocket` to Android BoringSSL's exact 9 signature schemes against a real OpenSSL 3
 * `s_server` (`stunnel`'s TLS engine) for all 4 key types, proving:
 *  1. `Fetch & pin cert` (`probeServer(verifyTrust = false)`) succeeds via automatic `BCJSSE` fallback.
 *  2. `Test TLS` (`probeServer(verifyTrust = true)`) succeeds for both `PINNED_CERT` (hex & `pin-sha256:`)
 *     and `CUSTOM_CA` (self-signed leaf PEM + custom SNI).
 *  3. Live `StunnelTunnel` (`RAW_TCP`) transfers traffic and latches onto `BCJSSE` after the first
 *     BoringSSL `ClientHello` rejection so subsequent streams do not pay a double-connect penalty.
 *  4. Mismatched certificate pins on an `Ed25519` server still fail closed.
 */
class StunnelBcJsseFallbackTest {

    companion object {
        /** Exact `kDefaultVerifyAlgorithms` advertised by Android Conscrypt / BoringSSL. */
        private val BORINGSSL_CLIENT_SIG_SCHEMES = arrayOf(
            "ecdsa_secp256r1_sha256",
            "rsa_pss_rsae_sha256",
            "rsa_pkcs1_sha256",
            "ecdsa_secp384r1_sha384",
            "rsa_pss_rsae_sha384",
            "rsa_pkcs1_sha384",
            "rsa_pss_rsae_sha512",
            "rsa_pkcs1_sha512",
            "rsa_pkcs1_sha1",
        )

        private lateinit var tempDir: File
        private var hasOpenSsl: Boolean = false

        @JvmStatic
        @BeforeClass
        fun setUp() {
            tempDir = Files.createTempDirectory("haven-stunnel-bcjsse-test").toFile()
            hasOpenSsl = runCatching {
                val p = ProcessBuilder("openssl", "version").start()
                p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0
            }.getOrDefault(false)
        }

        @JvmStatic
        @AfterClass
        fun tearDown() {
            if (::tempDir.isInitialized) {
                tempDir.deleteRecursively()
            }
        }

        /** Restrict a JVM `SSLSocket` to Android BoringSSL's `ClientHello` signature schemes via Java 19+ reflection. */
        private fun restrictToBoringSslSigAlgs(ssl: SSLSocket, counter: AtomicInteger? = null) {
            counter?.incrementAndGet()
            val params = ssl.sslParameters
            val setter = SSLParameters::class.java.getMethod("setSignatureSchemes", Array<String>::class.java)
            setter.invoke(params, BORINGSSL_CLIENT_SIG_SCHEMES)
            ssl.sslParameters = params
        }
    }

    private data class OpenSslServer(
        val port: Int,
        val certPem: String,
        val process: Process,
    ) : Closeable {
        override fun close() {
            process.destroy()
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                process.destroyForcibly()
            }
        }
    }

    private fun startOpenSslServer(label: String, keyGenArgs: List<String>, cn: String = "stunnel-ed.example.test"): OpenSslServer {
        assumeTrue("openssl binary required", hasOpenSsl)
        val keyFile = File(tempDir, "$label.key")
        val certFile = File(tempDir, "$label.crt")
        val genCmd = mutableListOf("openssl", "req", "-x509")
        genCmd.addAll(keyGenArgs)
        genCmd.addAll(
            listOf(
                "-keyout", keyFile.absolutePath,
                "-out", certFile.absolutePath,
                "-days", "2",
                "-nodes",
                "-subj", "/CN=$cn",
                "-addext", "subjectAltName=DNS:$cn",
            ),
        )
        val gen = ProcessBuilder(genCmd).redirectErrorStream(true).start()
        val genOut = gen.inputStream.bufferedReader().readText()
        check(gen.waitFor(10, TimeUnit.SECONDS) && gen.exitValue() == 0) {
            "openssl req failed for $label: $genOut"
        }

        val port = ServerSocket(0).use { it.localPort }
        val srv = ProcessBuilder(
            "openssl", "s_server",
            "-accept", "127.0.0.1:$port",
            "-cert", certFile.absolutePath,
            "-key", keyFile.absolutePath,
            "-www",
        ).redirectErrorStream(true).start()

        // Wait until TCP accept socket is listening.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        var ready = false
        while (System.nanoTime() < deadline) {
            if (!srv.isAlive) {
                val out = srv.inputStream.bufferedReader().readText()
                error("openssl s_server exited early for $label: $out")
            }
            val connected = runCatching {
                Socket().use { s ->
                    s.connect(InetSocketAddress("127.0.0.1", port), 150)
                    true
                }
            }.getOrDefault(false)
            if (connected) {
                ready = true
                break
            }
            Thread.sleep(30)
        }
        check(ready) { "openssl s_server did not bind 127.0.0.1:$port in time for $label" }
        return OpenSslServer(
            port = port,
            certPem = certFile.readText(Charsets.UTF_8),
            process = srv,
        )
    }

    @Test
    fun `probeServer and StunnelTunnel fallback to BCJSSE for Ed25519 server certificate`() {
        startOpenSslServer("ed25519", listOf("-newkey", "ed25519")).use { srv ->
            // 1. Fetch & pin cert (verifyTrust = false)
            val fetched = StunnelTunnel.probeServer(
                config = StunnelConfigBlob(
                    host = "127.0.0.1",
                    port = srv.port,
                    sni = "stunnel-ed.example.test",
                    upstreamMode = StunnelUpstreamMode.RAW_TCP,
                    trustMode = StunnelTrustMode.PINNED_CERT,
                ),
                verifyTrust = false,
                checkResumption = true,
                primarySocketCustomizer = { restrictToBoringSslSigAlgs(it) },
            )
            assertTrue("Expected TLSv1.3 or TLSv1.2, got ${fetched.protocol}", fetched.protocol.startsWith("TLSv1."))
            assertEquals(64, fetched.leafSha256.length)
            assertTrue(fetched.spkiPin.startsWith("pin-sha256:"))

            // 2. Test TLS with PINNED_CERT (SPKI pin)
            val pinnedCheck = StunnelTunnel.probeServer(
                config = StunnelConfigBlob(
                    host = "127.0.0.1",
                    port = srv.port,
                    sni = "stunnel-ed.example.test",
                    upstreamMode = StunnelUpstreamMode.RAW_TCP,
                    trustMode = StunnelTrustMode.PINNED_CERT,
                    pinnedSha256 = fetched.spkiPin,
                ),
                verifyTrust = true,
                checkResumption = true,
                primarySocketCustomizer = { restrictToBoringSslSigAlgs(it) },
            )
            assertEquals(fetched.leafSha256, pinnedCheck.leafSha256)

            // 3. Test TLS with CUSTOM_CA + separate internal SNI vs certificate verifyHost (checkHost)
            val customCaCheck = StunnelTunnel.probeServer(
                config = StunnelConfigBlob(
                    host = "127.0.0.1",
                    port = srv.port,
                    sni = "socks-internal.route",
                    verifyHost = "stunnel-ed.example.test",
                    upstreamMode = StunnelUpstreamMode.RAW_TCP,
                    trustMode = StunnelTrustMode.CUSTOM_CA,
                    caPem = srv.certPem,
                    verifyHostname = true,
                ),
                verifyTrust = true,
                checkResumption = false,
                primarySocketCustomizer = { restrictToBoringSslSigAlgs(it) },
            )
            assertEquals("socks-internal.route", customCaCheck.sniSent)
            assertEquals(fetched.leafSha256, customCaCheck.leafSha256)

            // Without verifyHost, sni = "socks-internal.route" does not match cert SAN "stunnel-ed.example.test"
            var sniMismatchRejected = false
            try {
                StunnelTunnel.probeServer(
                    config = StunnelConfigBlob(
                        host = "127.0.0.1",
                        port = srv.port,
                        sni = "socks-internal.route",
                        upstreamMode = StunnelUpstreamMode.RAW_TCP,
                        trustMode = StunnelTrustMode.CUSTOM_CA,
                        caPem = srv.certPem,
                        verifyHostname = true,
                    ),
                    verifyTrust = true,
                    checkResumption = false,
                    primarySocketCustomizer = { restrictToBoringSslSigAlgs(it) },
                )
            } catch (_: SSLHandshakeException) {
                sniMismatchRejected = true
            }
            assertTrue("Expected SAN mismatch when sni differs from cert SAN and verifyHost is blank", sniMismatchRejected)

            // 4. Live StunnelTunnel data transfer + single-fallback latching
            val primaryAttempts = AtomicInteger(0)
            val tunnel = StunnelTunnel(
                config = StunnelConfigBlob(
                    host = "127.0.0.1",
                    port = srv.port,
                    sni = "stunnel-ed.example.test",
                    upstreamMode = StunnelUpstreamMode.RAW_TCP,
                    trustMode = StunnelTrustMode.PINNED_CERT,
                    pinnedSha256 = fetched.leafSha256,
                ),
                primarySocketCustomizer = { restrictToBoringSslSigAlgs(it, primaryAttempts) },
            )
            try {
                for (round in 1..2) {
                    val conn = tunnel.dial("127.0.0.1", srv.port, 5_000)
                    try {
                        conn.outputStream.write("GET / HTTP/1.0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                        conn.outputStream.flush()
                        val body = conn.inputStream.bufferedReader(Charsets.ISO_8859_1).readText()
                        assertTrue("Expected s_server -www HTTP response on round $round", body.contains("s_server"))
                    } finally {
                        conn.close()
                    }
                }
            } finally {
                tunnel.close()
            }
            // Primary socket should be tried at most once before StunnelTunnel latches onto BCJSSE
            // (0 when probeServer already cached BCJSSE for this endpoint).
            assertTrue("Expected <= 1 primary attempt, got ${primaryAttempts.get()}", primaryAttempts.get() <= 1)

            // 5. Wrong pin on Ed25519 server MUST still fail closed!
            val badPin = "0".repeat(64)
            var rejected = false
            try {
                StunnelTunnel.probeServer(
                    config = StunnelConfigBlob(
                        host = "127.0.0.1",
                        port = srv.port,
                        sni = "stunnel-ed.example.test",
                        upstreamMode = StunnelUpstreamMode.RAW_TCP,
                        trustMode = StunnelTrustMode.PINNED_CERT,
                        pinnedSha256 = badPin,
                    ),
                    verifyTrust = true,
                    checkResumption = false,
                    primarySocketCustomizer = { restrictToBoringSslSigAlgs(it) },
                )
            } catch (e: SSLHandshakeException) {
                assertTrue(
                    "Expected human-readable pin mismatch message, got: ${e.message}",
                    e.message?.contains("does not match configured pin") == true,
                )
                rejected = true
            }
            assertTrue("Expected wrong SHA-256 pin on Ed25519 server to throw SSLHandshakeException", rejected)
        }
    }

    @Test
    fun `probeServer fallbacks to BCJSSE for Ed448, P-521, and RSASSA-PSS server certificates`() {
        val cases = listOf(
            "ed448" to listOf("-newkey", "ed448"),
            "secp521r1" to listOf("-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-521"),
            "rsa-pss" to listOf("-newkey", "rsa-pss"),
        )
        for ((label, args) in cases) {
            startOpenSslServer(label, args).use { srv ->
                val fetched = StunnelTunnel.probeServer(
                    config = StunnelConfigBlob(
                        host = "127.0.0.1",
                        port = srv.port,
                        sni = "stunnel-ed.example.test",
                        upstreamMode = StunnelUpstreamMode.RAW_TCP,
                        trustMode = StunnelTrustMode.PINNED_CERT,
                    ),
                    verifyTrust = false,
                    checkResumption = false,
                    primarySocketCustomizer = { restrictToBoringSslSigAlgs(it) },
                )
                val verified = StunnelTunnel.probeServer(
                    config = StunnelConfigBlob(
                        host = "127.0.0.1",
                        port = srv.port,
                        sni = "stunnel-ed.example.test",
                        upstreamMode = StunnelUpstreamMode.RAW_TCP,
                        trustMode = StunnelTrustMode.CUSTOM_CA,
                        caPem = srv.certPem,
                        verifyHostname = true,
                        pinnedSha256 = fetched.leafSha256,
                    ),
                    verifyTrust = true,
                    checkResumption = false,
                    primarySocketCustomizer = { restrictToBoringSslSigAlgs(it) },
                )
                assertEquals("Pin mismatch for $label", fetched.leafSha256, verified.leafSha256)
            }
        }
    }

    @Test
    fun `BCJSSE preference is cached across StunnelTunnel instances and preselected for Ed25519 CUSTOM_CA`() {
        // 1. Fresh Ed25519 server configured via CUSTOM_CA: cert inspection already knows Ed25519
        //    is unsupported by Android BoringSSL, so primary socket must be attempted 0 times.
        startOpenSslServer("ed25519-custom-ca", listOf("-newkey", "ed25519")).use { srv ->
            val primaryAttempts = AtomicInteger(0)
            val customCaConfig = StunnelConfigBlob(
                host = "127.0.0.1",
                port = srv.port,
                sni = "stunnel-ed.example.test",
                upstreamMode = StunnelUpstreamMode.RAW_TCP,
                trustMode = StunnelTrustMode.CUSTOM_CA,
                caPem = srv.certPem,
                verifyHostname = true,
            )
            val probe = StunnelTunnel.probeServer(
                config = customCaConfig,
                verifyTrust = true,
                checkResumption = false,
                primarySocketCustomizer = { restrictToBoringSslSigAlgs(it, primaryAttempts) },
            )
            assertEquals(64, probe.leafSha256.length)
            assertEquals(
                "Ed25519 CUSTOM_CA probeServer should go straight to BCJSSE with 0 primary attempts",
                0,
                primaryAttempts.get(),
            )

            val tunnel = StunnelTunnel(
                config = customCaConfig,
                primarySocketCustomizer = { restrictToBoringSslSigAlgs(it, primaryAttempts) },
            )
            try {
                val conn = tunnel.dial("127.0.0.1", srv.port, 5_000)
                try {
                    conn.outputStream.write("GET / HTTP/1.0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                    conn.outputStream.flush()
                    assertTrue(conn.inputStream.bufferedReader(Charsets.ISO_8859_1).readText().contains("s_server"))
                } finally {
                    conn.close()
                }
            } finally {
                tunnel.close()
            }
            assertEquals(
                "Ed25519 CUSTOM_CA StunnelTunnel should go straight to BCJSSE with 0 primary attempts",
                0,
                primaryAttempts.get(),
            )
        }

        // 2. Fresh Ed25519 server configured via PINNED_CERT (no PEM cert upfront):
        //    First StunnelTunnel instance tries primary once and caches BCJSSE for the endpoint;
        //    concurrent streams and recreated StunnelTunnel instances must NOT retry primary.
        startOpenSslServer("ed25519-pinned-cache", listOf("-newkey", "ed25519")).use { srv ->
            val certSha256 = StunnelTunnel.sha256Hex(
                StunnelTunnel.parsePemCertificates(srv.certPem).single().encoded,
            )
            val pinnedConfig = StunnelConfigBlob(
                host = "127.0.0.1",
                port = srv.port,
                sni = "stunnel-ed.example.test",
                upstreamMode = StunnelUpstreamMode.RAW_TCP,
                trustMode = StunnelTrustMode.PINNED_CERT,
                pinnedSha256 = certSha256,
            )
            val primaryAttempts = AtomicInteger(0)

            // Instance 1: 4 concurrent initial dials should serialize the cold probe so primary is hit only once.
            val tunnel1 = StunnelTunnel(
                config = pinnedConfig,
                primarySocketCustomizer = { restrictToBoringSslSigAlgs(it, primaryAttempts) },
            )
            try {
                val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
                try {
                    val futures = (1..4).map {
                        pool.submit<Boolean> {
                            val conn = tunnel1.dial("127.0.0.1", srv.port, 5_000)
                            try {
                                conn.outputStream.write("GET / HTTP/1.0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                                conn.outputStream.flush()
                                conn.inputStream.bufferedReader(Charsets.ISO_8859_1).readText().contains("s_server")
                            } finally {
                                conn.close()
                            }
                        }
                    }
                    futures.forEach { assertTrue(it.get(10, TimeUnit.SECONDS)) }
                } finally {
                    pool.shutdownNow()
                }
            } finally {
                tunnel1.close()
            }
            assertEquals("Concurrent cold dials must hit primary at most once", 1, primaryAttempts.get())

            // Instance 2 (simulating tunnel release and later re-acquire): must remember BCJSSE (still 1 total!).
            val tunnel2 = StunnelTunnel(
                config = pinnedConfig,
                primarySocketCustomizer = { restrictToBoringSslSigAlgs(it, primaryAttempts) },
            )
            try {
                val conn = tunnel2.dial("127.0.0.1", srv.port, 5_000)
                try {
                    conn.outputStream.write("GET / HTTP/1.0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                    conn.outputStream.flush()
                    assertTrue(conn.inputStream.bufferedReader(Charsets.ISO_8859_1).readText().contains("s_server"))
                } finally {
                    conn.close()
                }
            } finally {
                tunnel2.close()
            }
            assertEquals(
                "Recreated StunnelTunnel instance must reuse cached BCJSSE preference without hitting BoringSSL again",
                1,
                primaryAttempts.get(),
            )
        }
    }
}
