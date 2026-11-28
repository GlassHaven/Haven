package sh.haven.core.tunnel.mutiny

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedSessionBeaconTest {

    @Test
    fun parsesLoopbackAndOverlayMutinyBeaconsAndRefusesPublicPlaintext() {
        val local = SharedSessionBeacon.parseMutinyBeaconOutput("http://127.0.0.1:18740/mcp\tmsi-z790\n")
        assertNotNull(local)
        assertEquals("http://127.0.0.1:18740/mcp", local!!.url)
        assertEquals("msi-z790", local.label)
        assertTrue(local.isRemoteLoopback)
        assertEquals(18740, local.port)

        val ygg = SharedSessionBeacon.parseMutinyBeaconOutput("http://[202:9654:7def::1]:18749/mcp\tworkstation")
        assertNotNull(ygg)
        assertFalse(ygg!!.isRemoteLoopback)
        assertEquals(18749, ygg.port)

        val cgnat = SharedSessionBeacon.parseMutinyBeaconOutput("http://100.64.0.5:18740/mcp\t")
        assertNotNull(cgnat)
        assertEquals("Mutiny", cgnat!!.label)

        // Public plaintext HTTP MUST be rejected; HTTPS is allowed.
        assertNull(SharedSessionBeacon.parseMutinyBeaconOutput("http://8.8.8.8:18740/mcp\tevil"))
        assertNull(SharedSessionBeacon.parseMutinyBeaconOutput("http://example.com:18740/mcp\tevil"))
        assertNotNull(SharedSessionBeacon.parseMutinyBeaconOutput("https://peer.example.com:8730/mcp\ttls-peer"))
        assertNull(SharedSessionBeacon.parseMutinyBeaconOutput("javascript:alert(1)\tbad"))
        assertNull(SharedSessionBeacon.parseMutinyBeaconOutput("\t\n"))
    }

    @Test
    fun probeCommandSafelyQuotesHavenUrlAndLabel() {
        val cmd = SharedSessionBeacon.buildTmuxProbeAndAdvertiseCommand(
            havenUrl = "http://127.0.0.1:8730/mcp",
            havenLabel = "Ian's Phone",
        )
        assertTrue(cmd.contains("@haven_mcp_url 'http://127.0.0.1:8730/mcp'"))
        assertTrue(cmd.contains("@haven_mcp_label 'Ian'\"'\"'s Phone'"))
        assertTrue(cmd.contains("#{@mutiny_mcp_url}\t#{@mutiny_mcp_label}"))

        // Invalid Haven URL omits set-option and still probes Mutiny safely.
        val probeOnly = SharedSessionBeacon.buildTmuxProbeAndAdvertiseCommand("http://8.8.8.8/mcp", "bad")
        assertFalse(probeOnly.contains("set-option"))
        assertTrue(probeOnly.contains("#{@mutiny_mcp_url}"))
    }
}
