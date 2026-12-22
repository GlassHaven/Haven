package sh.haven.core.tunnel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class StunnelConfigBlobTest {

    @Test
    fun `round-trip encode and parse preserves all fields`() {
        val pinHex = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90"
        val original = StunnelConfigBlob(
            host = "203.0.113.42",
            port = 8443,
            sni = "socks-internal",
            verifyHost = "gateway.example.com",
            upstreamMode = StunnelUpstreamMode.HTTP_PROXY,
            localPort = 1080,
            trustMode = StunnelTrustMode.CUSTOM_CA,
            caPem = "-----BEGIN CERTIFICATE-----\nMIIB...\n-----END CERTIFICATE-----",
            pinnedSha256 = pinHex,
            verifyHostname = false,
            proxyUsername = "alice",
            proxyPassword = "secret pass",
            underlayTunnelId = "wg-1",
            underlayNetwork = "WIFI",
        )
        val parsed = StunnelConfigBlob.parse(original.encode())
        assertEquals(original, parsed)
    }

    @Test
    fun `parseEndpoint handles host port ipv6 and schemes and rejects plain http`() {
        assertEquals("proxy.example.com" to 443, StunnelConfigBlob.parseEndpoint("proxy.example.com"))
        assertEquals("proxy.example.com" to 8443, StunnelConfigBlob.parseEndpoint("proxy.example.com:8443"))
        assertEquals("2001:db8::1" to 443, StunnelConfigBlob.parseEndpoint("[2001:db8::1]"))
        assertEquals("2001:db8::1" to 9443, StunnelConfigBlob.parseEndpoint("[2001:db8::1]:9443"))
        assertEquals("2001:db8::1" to 443, StunnelConfigBlob.parseEndpoint("2001:db8::1"))
        assertEquals("stunnel.example.org" to 20102, StunnelConfigBlob.parseEndpoint("stunnel://stunnel.example.org:20102/"))
        assertEquals("198.51.100.7" to 443, StunnelConfigBlob.parseEndpoint("tls://198.51.100.7"))

        assertNull(StunnelConfigBlob.parseEndpoint("http://proxy.example.com:8080"))
        assertNull(StunnelConfigBlob.parseEndpoint("proxy.example.com:99999"))
        assertNull(StunnelConfigBlob.parseEndpoint(""))
    }

    @Test
    fun `normalizePin accepts hex colon-hex openssl output and pin-sha256 spki`() {
        val expectedHex = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val colonUpper = expectedHex.chunked(2).joinToString(":") { it.uppercase() }

        assertEquals(expectedHex, StunnelConfigBlob.normalizePin(expectedHex))
        assertEquals(expectedHex, StunnelConfigBlob.normalizePin("sha256:$colonUpper"))
        assertEquals(expectedHex, StunnelConfigBlob.normalizePin("SHA256 Fingerprint=$colonUpper"))

        val raw32 = ByteArray(32) { it.toByte() }
        val b64 = Base64.getEncoder().encodeToString(raw32)
        assertEquals("pin-sha256:$b64", StunnelConfigBlob.normalizePin("PIN-SHA256:$b64"))

        assertNull(StunnelConfigBlob.normalizePin("012345"))
        assertNull(StunnelConfigBlob.normalizePin("pin-sha256:Zm9v")) // < 32 bytes
    }

    @Test
    fun `effectiveSniHost omits bare ip literals unless custom sni is set`() {
        val ipNoSni = StunnelConfigBlob(host = "203.0.113.10", port = 443)
        assertEquals("", ipNoSni.effectiveSniHost())
        assertEquals("203.0.113.10", ipNoSni.effectiveVerifyHost())

        val ipv6NoSni = StunnelConfigBlob(host = "2001:db8::5", port = 443)
        assertEquals("", ipv6NoSni.effectiveSniHost())
        assertEquals("2001:db8::5", ipv6NoSni.effectiveVerifyHost())

        val ipWithCustomSni = StunnelConfigBlob(host = "203.0.113.10", port = 443, sni = "front.example.com")
        assertEquals("front.example.com", ipWithCustomSni.effectiveSniHost())
        assertEquals("front.example.com", ipWithCustomSni.effectiveVerifyHost())

        val internalSniWithSeparateCertHost = StunnelConfigBlob(
            host = "203.0.113.10",
            port = 443,
            sni = "socks-internal",
            verifyHost = "cert.example.com",
        )
        assertEquals("socks-internal", internalSniWithSeparateCertHost.effectiveSniHost())
        assertEquals("cert.example.com", internalSniWithSeparateCertHost.effectiveVerifyHost())

        val dnsNoSni = StunnelConfigBlob(host = "tunnel.example.com", port = 443)
        assertEquals("tunnel.example.com", dnsNoSni.effectiveSniHost())
        assertEquals("tunnel.example.com", dnsNoSni.effectiveVerifyHost())

        assertTrue(StunnelConfigBlob.isIpLiteral("127.0.0.1"))
        assertTrue(StunnelConfigBlob.isIpLiteral("[::1]"))
        assertFalse(StunnelConfigBlob.isIpLiteral("127.0.0.999"))
        assertFalse(StunnelConfigBlob.isIpLiteral("stunnel.example.com"))
        assertNotNull(StunnelConfigBlob.parse(dnsNoSni.encode()))
    }

    @Test
    fun `round-trip encode and parse preserves client auth keychain and pkcs12 fields`() {
        val none = StunnelConfigBlob(host = "proxy.example.com", port = 443)
        val noneJson = String(none.encode(), Charsets.UTF_8)
        assertFalse(noneJson.contains("clientAuthMode"))
        assertEquals(StunnelClientAuthMode.NONE, StunnelConfigBlob.parse(none.encode())!!.clientAuthMode)

        val keychain = StunnelConfigBlob(
            host = "mtls.example.com",
            port = 443,
            upstreamMode = StunnelUpstreamMode.RAW_TCP,
            localPort = 5900,
            clientAuthMode = StunnelClientAuthMode.KEYCHAIN,
            clientKeyChainAlias = "galaxy-s25-client",
        )
        assertEquals(keychain, StunnelConfigBlob.parse(keychain.encode()))

        val pkcs12 = StunnelConfigBlob(
            host = "mtls.example.com",
            port = 443,
            clientAuthMode = StunnelClientAuthMode.PKCS12,
            clientP12Base64 = "MIIKAA==",
            clientP12Password = "p12-secret!",
        )
        assertEquals(pkcs12, StunnelConfigBlob.parse(pkcs12.encode()))
    }
}
