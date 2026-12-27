package sh.haven.core.local.egress

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetAddress

class SsrfGuardTest {

    private fun expectBlockedPreConsent(host: String) {
        try {
            SsrfGuard.validateHostPreConsent(host)
            fail("Expected SsrfBlockedException for '$host'")
        } catch (_: SsrfBlockedException) {
            // expected
        }
    }

    @Test
    fun `blocks loopback, private LAN, link-local, CGNAT, and reserved IPv4 literals pre-consent`() {
        val blocked = listOf(
            "127.0.0.1",
            "127.255.255.254",
            "0.0.0.0",
            "10.0.0.1",
            "172.16.0.1",
            "172.31.255.255",
            "192.168.1.1",
            "169.254.2.2",      // UML passt gateway / link-local
            "169.254.169.254",  // cloud metadata
            "100.64.0.1",       // CGNAT / Tailscale / WireGuard mesh
            "100.127.255.254",
            "192.0.2.1",
            "198.18.0.1",
            "198.51.100.1",
            "203.0.113.1",
            "224.0.0.1",
            "255.255.255.255",
        )
        for (ip in blocked) {
            expectBlockedPreConsent(ip)
        }
    }

    @Test
    fun `blocks non-canonical IPv4 numeric encodings and local domain suffixes`() {
        val blocked = listOf(
            "localhost",
            "LOCALHOST.",
            "api.localhost",
            "router.local",
            "nas.lan",
            "db.internal",
            "box.home.arpa",
            "metadata.google.internal",
            "2130706433",     // decimal 127.0.0.1
            "0x7f000001",     // hex 127.0.0.1
            "0177.0.0.1",     // octal 127.0.0.1
            "127.1",          // short dotted IPv4
            "evil.com@127.0.0.1",
        )
        for (h in blocked) {
            expectBlockedPreConsent(h)
        }
    }

    @Test
    fun `blocks IPv6 loopback, ULA, link-local, v4-mapped, NAT64, 6to4, and Teredo tunnels`() {
        val blocked = listOf(
            "::1",
            "[::1]",
            "::",
            "fe80::1",
            "[fe80::1%wlan0]",
            "fc00::1",
            "fd12:3456:789a::1",
            "ff02::1",
            "::ffff:127.0.0.1",
            "[::ffff:192.168.1.1]",
            "::ffff:100.64.0.5",
            "64:ff9b::127.0.0.1",
            "2002:7f00:0001::1", // 6to4 embedding 127.0.0.1
            // Teredo 2001:0000::/32 with bitwise-inverted 127.0.0.1 (80ff:fffe)
            "2001:0000:4136:e378:8000:63bf:80ff:fffe",
            "2001:db8::1",
        )
        for (ip6 in blocked) {
            expectBlockedPreConsent(ip6)
        }
    }

    @Test
    fun `allows public hostnames and public IPv4 or IPv6 literals`() {
        assertEquals("api.github.com", SsrfGuard.validateHostPreConsent("API.GitHub.com."))
        assertEquals("1.1.1.1", SsrfGuard.validateHostPreConsent("1.1.1.1"))
        assertEquals("8.8.8.8", SsrfGuard.validateHostPreConsent("8.8.8.8"))
        assertEquals("172.32.0.1", SsrfGuard.validateHostPreConsent("172.32.0.1"))
        assertEquals("100.128.0.1", SsrfGuard.validateHostPreConsent("100.128.0.1"))
        assertEquals("2606:4700:4700::1111", SsrfGuard.validateHostPreConsent("[2606:4700:4700::1111]"))
    }

    @Test
    fun `post-consent DNS resolution rejects mixed public and private rebinding records`() {
        val publicAddr = InetAddress.getByAddress("rebind.example", byteArrayOf(93, 184.toByte(), 215.toByte(), 14))
        val loopbackAddr = InetAddress.getByAddress("rebind.example", byteArrayOf(127, 0, 0, 1))

        val err = runCatching {
            SsrfGuard.resolveAndValidatePublicAddresses("rebind.example") {
                listOf(publicAddr, loopbackAddr)
            }
        }.exceptionOrNull()
        assertNotNull(err)
        assertTrue(err is SsrfBlockedException)
        assertTrue(err!!.message!!.contains("127.0.0.1"))
    }

    @Test
    fun `post-consent DNS resolution returns pinned public addresses`() {
        val addr = InetAddress.getByAddress("example.com", byteArrayOf(93, 184.toByte(), 215.toByte(), 14))
        val pinned = SsrfGuard.resolveAndValidatePublicAddresses("example.com") { listOf(addr) }
        assertEquals(1, pinned.size)
        assertEquals("93.184.215.14", pinned.single().hostAddress)
    }
}
