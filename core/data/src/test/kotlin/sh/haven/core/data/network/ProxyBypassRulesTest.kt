package sh.haven.core.data.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProxyBypassRulesTest {

    @Test
    fun `matches exact IPv4, IPv4 with port, and IPv4 CIDR`() {
        val rules = ProxyBypassRules.parse(
            """
            # RethinkDNS loopback forward target (#958 / #966)
            127.0.0.1:5354
            10.0.0.0/8
            192.168.1.0/24:8080
            """.trimIndent(),
        )

        assertTrue(rules.isBypassed("127.0.0.1", 5354))
        assertFalse(rules.isBypassed("127.0.0.1", 80))
        assertFalse(rules.isBypassed("127.0.0.1", -1))

        assertTrue(rules.isBypassed("10.1.2.3", 22))
        assertTrue(rules.isBypassed("10.255.255.254", 443))
        assertFalse(rules.isBypassed("11.0.0.1", 22))

        assertTrue(rules.isBypassed("192.168.1.42", 8080))
        assertFalse(rules.isBypassed("192.168.1.42", 443))
        assertFalse(rules.isBypassed("192.168.2.42", 8080))
    }

    @Test
    fun `matches IPv6 literals, bracketed IPv6 with port, and IPv6 CIDR`() {
        val rules = ProxyBypassRules.parse(
            """
            [::1]:5354
            fe80::/10
            fc00::/7
            """.trimIndent(),
        )

        assertTrue(rules.isBypassed("::1", 5354))
        assertTrue(rules.isBypassed("[::1]", 5354))
        assertFalse(rules.isBypassed("::1", 443))

        assertTrue(rules.isBypassed("fe80::1", 22))
        assertTrue(rules.isBypassed("fd12:3456::1", 5900))
        assertFalse(rules.isBypassed("2001:db8::1", 443))
    }

    @Test
    fun `matches exact hostnames and wildcard or suffix domains case-insensitively`() {
        val rules = ProxyBypassRules.parse(
            """
            localhost
            *.local
            .corp.lan:443
            """.trimIndent(),
        )

        assertTrue(rules.isBypassed("LOCALHOST", 22))
        assertTrue(rules.isBypassed("localhost.", 22))
        assertTrue(rules.isBypassed("printer.local", 80))
        assertTrue(rules.isBypassed("sub.printer.local", 80))
        assertFalse(rules.isBypassed("local", 80))
        assertFalse(rules.isBypassed("notlocal", 80))

        assertTrue(rules.isBypassed("git.corp.lan", 443))
        assertFalse(rules.isBypassed("git.corp.lan", 80))
        assertFalse(rules.isBypassed("notcorp.lan", 443))
    }

    @Test
    fun `ignores malformed entries and blank lines safely`() {
        val rules = ProxyBypassRules.parse(
            """
            # comment only
            10.0.0.1/99
            bad:port
            *bad*.com
            127.0.0.1
            """.trimIndent(),
        )
        assertFalse(rules.isEmpty)
        assertTrue(rules.isBypassed("127.0.0.1", 53))
        assertFalse(rules.isBypassed("example.com", 443))
    }
}
