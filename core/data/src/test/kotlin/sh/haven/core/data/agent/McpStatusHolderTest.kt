package sh.haven.core.data.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Covers the live MCP activity tracking surfaced in the foreground
 * notification (#239): in-flight counting, call totals, and last-error
 * formatting.
 */
class McpStatusHolderTest {

    @Test
    fun `running flag toggles`() {
        val h = McpStatusHolder()
        assertFalse(h.activity.value.running)
        h.setRunning(true)
        assertTrue(h.activity.value.running)
        h.setRunning(false)
        assertFalse(h.activity.value.running)
    }

    @Test
    fun `concurrent calls increment and decrement inFlight`() {
        val h = McpStatusHolder()
        h.callStarted("a")
        h.callStarted("b")
        assertEquals(2, h.activity.value.inFlight)
        assertEquals(2, h.activity.value.callCount)
        assertEquals("b", h.activity.value.lastTool)
        h.callFinished("a")
        assertEquals(1, h.activity.value.inFlight)
        h.callFinished("b")
        assertEquals(0, h.activity.value.inFlight)
    }

    @Test
    fun `inFlight never goes below zero`() {
        val h = McpStatusHolder()
        h.callFinished("stray")
        assertEquals(0, h.activity.value.inFlight)
    }

    @Test
    fun `error is recorded as tool colon message and cleared by the next clean call`() {
        val h = McpStatusHolder()
        h.callStarted("run_in_proot")
        h.callFinished("run_in_proot", "boom")
        assertEquals("run_in_proot: boom", h.activity.value.lastError)
        // A subsequent successful call clears it — otherwise the always-on
        // FGS notification pins "MCP idle · last error: …" forever after one
        // malformed call, reading as a stuck error state (user-reported).
        h.callStarted("list_distros")
        h.callFinished("list_distros")
        assertNull(h.activity.value.lastError)
    }

    @Test
    fun `long error messages are truncated`() {
        val h = McpStatusHolder()
        h.callFinished("t", "x".repeat(500))
        // "t: " + 140 chars
        assertEquals(3 + 140, h.activity.value.lastError!!.length)
    }

    @Test
    fun `open activity log request latches until consumed`() {
        val h = McpStatusHolder()
        assertFalse(h.openActivityLog.value)
        h.requestOpenActivityLog()
        assertTrue(h.openActivityLog.value)
        // Latched: still set until the NavHost consumes it (a cold-start
        // notification tap arrives before any collector exists).
        assertTrue(h.openActivityLog.value)
        h.consumeOpenActivityLog()
        assertFalse(h.openActivityLog.value)
    }

    @Test
    fun `fresh holder has no activity`() {
        val a = McpStatusHolder().activity.value
        assertNull(a.lastTool)
        assertNull(a.lastError)
        assertEquals(0, a.callCount)
    }

    @Test
    fun `resolveActiveMcpEndpoint prefers forwarded HTTPS over SSH when both HTTPS and SSH forward are active (#926)`() {
        val resolved = resolveActiveMcpEndpoint(
            nearCarrier = NearCarrierStatus(
                active = true,
                profileId = "p1",
                profileLabel = "prod-box",
                remotePort = 8731,
                remoteHttpsPort = 8751,
            ),
            tunnelUrl = null,
            lanUrl = null,
            httpsUrl = "https://127.0.0.1:8751/mcp",
            localUrl = "http://127.0.0.1:8731/mcp",
        )
        assertEquals("https://127.0.0.1:8751/mcp", resolved.url)
        assertEquals(McpClientTransport.SSH_FORWARD, resolved.transport)
        assertEquals("prod-box", resolved.sshProfileLabel)
        assertFalse(resolved.isDeviceLocal)
        assertTrue(buildMcpClientConfigJson(resolved.url).contains("\"url\": \"https://127.0.0.1:8751/mcp\""))
    }

    @Test
    fun `resolveActiveMcpEndpoint falls back to active HTTP SSH forward when HTTPS forward is not bound (#926)`() {
        val resolved = resolveActiveMcpEndpoint(
            nearCarrier = NearCarrierStatus(
                active = true,
                profileId = "p1",
                profileLabel = "prod-box",
                remotePort = 8731,
                remoteHttpsPort = null,
            ),
            tunnelUrl = null,
            lanUrl = null,
            httpsUrl = "https://127.0.0.1:8751/mcp",
            localUrl = "http://127.0.0.1:8730/mcp",
        )
        assertEquals("http://127.0.0.1:8731/mcp", resolved.url)
        assertEquals(McpClientTransport.SSH_FORWARD, resolved.transport)
        assertEquals("prod-box", resolved.sshProfileLabel)
        assertFalse(resolved.isDeviceLocal)
        assertTrue(buildMcpClientConfigJson(resolved.url).contains("\"url\": \"http://127.0.0.1:8731/mcp\""))
    }

    @Test
    fun `resolveActiveMcpEndpoint marks loopback endpoints device-local and honors bound ports (#926)`() {
        // Configured SSH profile is disconnected: falls through to device-local HTTPS when enabled.
        val httpsLocal = resolveActiveMcpEndpoint(
            nearCarrier = NearCarrierStatus(active = false, profileId = "p1", profileLabel = "prod-box", remotePort = 8731),
            tunnelUrl = null,
            lanUrl = null,
            httpsUrl = "https://127.0.0.1:8751/mcp",
            localUrl = "http://127.0.0.1:8732/mcp",
        )
        assertEquals("https://127.0.0.1:8751/mcp", httpsLocal.url)
        assertEquals(McpClientTransport.DEVICE_LOCAL_HTTPS, httpsLocal.transport)
        assertTrue(httpsLocal.isDeviceLocal)

        // Plain HTTP loopback uses actual bound port (8732) rather than hardcoded 8730.
        val httpLocal = resolveActiveMcpEndpoint(
            nearCarrier = NearCarrierStatus(active = false),
            tunnelUrl = null,
            lanUrl = null,
            httpsUrl = null,
            localUrl = "http://127.0.0.1:8732/mcp",
        )
        assertEquals("http://127.0.0.1:8732/mcp", httpLocal.url)
        assertEquals(McpClientTransport.DEVICE_LOCAL_HTTP, httpLocal.transport)
        assertTrue(httpLocal.isDeviceLocal)
    }
}
