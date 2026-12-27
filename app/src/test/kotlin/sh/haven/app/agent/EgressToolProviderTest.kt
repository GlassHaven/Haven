package sh.haven.app.agent

import android.content.Context
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.haven.core.data.agent.AgentConsentManager
import sh.haven.core.data.agent.EgressDecision
import sh.haven.core.mcp.McpError
import sh.haven.core.security.EgressGrantSigner

/**
 * Handler-glue tests for the controlled-egress tool: the decision→result
 * mapping, the HMAC signature over the canonical message (verified with the
 * same secret the proxy would hold), fail-closed timeout, and arg validation.
 * The secret source is injected so this runs on the JVM without Keystore.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EgressToolProviderTest {

    private val secret = "unit-test-secret".toByteArray()

    private fun provider(mgr: AgentConsentManager): EgressToolProvider =
        EgressToolProvider(mgr, mockk<Context>(relaxed = true), { "claude-egress-proxy" }, { secret })

    private fun args(
        requestId: String = "req-1",
        host: String = "registry.example",
        port: Int = 443,
    ) = JSONObject().apply {
        put("request_id", requestId)
        put("sandbox_id", "sb-1")
        put("host", host)
        put("port", port)
        put("scheme", "https")
        put("reason", "Bash egress to $host")
    }

    private fun verifySignature(result: JSONObject) {
        val expiry = if (result.isNull("expiry_ms")) null else result.getLong("expiry_ms")
        val canonical = EgressGrantSigner.canonicalMessage(
            result.getString("request_id"),
            result.getString("sandbox_id"),
            result.getString("host"),
            result.getInt("port"),
            result.getString("decision"),
            expiry,
            result.getString("grant_id"),
            result.getString("nonce"),
        )
        val sig = EgressGrantSigner.decodeSignature(result.getString("signature"))
        assertTrue("signature must verify with the provisioned secret", EgressGrantSigner.verify(secret, canonical, sig!!))
    }

    @Test
    fun `allow once returns a signed once grant with a short expiry`() = runTest(UnconfinedTestDispatcher()) {
        val mgr = AgentConsentManager()
        mgr.setForegroundActive(true)
        val handler = provider(mgr).tools()["request_egress_grant"]!!
        val call = async { handler.handle(args()) }
        mgr.respondEgress(mgr.pending.value.single().id, EgressDecision.ONCE)
        val result = (call.await() as ToolResult.Structured).structured
        assertEquals("once", result.getString("decision"))
        assertEquals("registry.example", result.getString("host"))
        assertEquals(443, result.getInt("port"))
        assertFalse(result.isNull("expiry_ms"))
        assertEquals(32, result.getString("nonce").length)
        verifySignature(result)
    }

    @Test
    fun `allow session returns a signed session grant with a long expiry`() = runTest(UnconfinedTestDispatcher()) {
        val mgr = AgentConsentManager()
        mgr.setForegroundActive(true)
        val handler = provider(mgr).tools()["request_egress_grant"]!!
        val call = async { handler.handle(args()) }
        mgr.respondEgress(mgr.pending.value.single().id, EgressDecision.SESSION)
        val result = (call.await() as ToolResult.Structured).structured
        assertEquals("session", result.getString("decision"))
        val expiry = result.getLong("expiry_ms")
        assertTrue("session expiry should be hours out", expiry - System.currentTimeMillis() > 60_000)
        verifySignature(result)
    }

    @Test
    fun `deny returns a signed deny with null expiry`() = runTest(UnconfinedTestDispatcher()) {
        val mgr = AgentConsentManager()
        mgr.setForegroundActive(true)
        val handler = provider(mgr).tools()["request_egress_grant"]!!
        val call = async { handler.handle(args()) }
        mgr.respondEgress(mgr.pending.value.single().id, EgressDecision.DENY)
        val result = (call.await() as ToolResult.Structured).structured
        assertEquals("deny", result.getString("decision"))
        assertTrue("deny carries a null expiry", result.isNull("expiry_ms"))
        verifySignature(result)
    }

    @Test
    fun `no answer fails closed to a signed deny`() = runTest(UnconfinedTestDispatcher()) {
        val mgr = AgentConsentManager()
        mgr.setForegroundActive(true)
        val handler = provider(mgr).tools()["request_egress_grant"]!!
        val call = async { handler.handle(args()) }
        assertEquals(1, mgr.pending.value.size)
        advanceTimeBy(60_001)
        val result = (call.await() as ToolResult.Structured).structured
        assertEquals("deny", result.getString("decision"))
        verifySignature(result)
    }

    @Test
    fun `persistent client bypass still prompts for egress`() = runTest(UnconfinedTestDispatcher()) {
        val mgr = AgentConsentManager()
        mgr.setForegroundActive(true)
        mgr.setPersistentBypassClients(setOf("claude-egress-proxy"))
        val handler = provider(mgr).tools()["request_egress_grant"]!!
        val call = async { handler.handle(args()) }
        assertEquals("egress must prompt despite a persistent bypass", 1, mgr.pending.value.size)
        assertFalse(call.isCompleted)
        mgr.respondEgress(mgr.pending.value.single().id, EgressDecision.DENY)
        assertEquals("deny", (call.await() as ToolResult.Structured).structured.getString("decision"))
    }

    @Test
    fun `signing secret reveal prompts despite persistent bypass`() = runTest(UnconfinedTestDispatcher()) {
        val mgr = AgentConsentManager()
        mgr.setForegroundActive(true)
        mgr.setPersistentBypassClients(setOf("claude-egress-proxy"))
        val handler = provider(mgr).tools()["get_egress_signing_secret"]!!
        val call = async { handler.handle(JSONObject()) }
        assertEquals("secret reveal must prompt even with a persistent bypass", 1, mgr.pending.value.size)
        assertFalse(call.isCompleted)
        mgr.respondEgress(mgr.pending.value.single().id, EgressDecision.ONCE)
        val result = (call.await() as ToolResult.Structured).structured
        assertEquals(EgressGrantSigner.ALGORITHM, result.getString("algorithm"))
        assertTrue(result.getString("secret_base64").isNotBlank())
    }

    @Test
    fun `signing secret reveal denial returns an error not the key`() = runTest(UnconfinedTestDispatcher()) {
        supervisorScope {
            val mgr = AgentConsentManager()
            mgr.setForegroundActive(true)
            val handler = provider(mgr).tools()["get_egress_signing_secret"]!!
            val call = async { handler.handle(JSONObject()) }
            assertEquals(1, mgr.pending.value.size)
            runCatching {
                mgr.respondEgress(mgr.pending.value.single().id, EgressDecision.DENY)
            }
            val err = runCatching { call.await() }.exceptionOrNull()
            assertTrue("handler must fail with McpError, not return the secret", err is McpError)
            assertEquals(-32001, (err as McpError).code)
        }
    }

    @Test
    fun `signing secret tool is non bypassable`() {
        val mgr = AgentConsentManager()
        val handler = provider(mgr).tools()["get_egress_signing_secret"]!!
        assertTrue(handler.nonBypassable)
        assertEquals(sh.haven.core.data.agent.ConsentLevel.EVERY_CALL, handler.consentLevel)
    }

    @Test
    fun `missing host is invalid params`() = runTest {
        val mgr = AgentConsentManager()
        val handler = provider(mgr).tools()["request_egress_grant"]!!
        val bad = args().apply { remove("host") }
        val err = runCatching { handler.handle(bad) }.exceptionOrNull()
        assertTrue(err is McpError)
        assertEquals(-32602, (err as McpError).code)
    }

    @Test
    fun `tool is registered non-bypassable at EVERY_CALL`() {
        val mgr = AgentConsentManager()
        val handler = provider(mgr).tools()["request_egress_grant"]!!
        assertTrue(handler.nonBypassable)
        assertEquals(sh.haven.core.data.agent.ConsentLevel.EVERY_CALL, handler.consentLevel)
    }

    @Test
    fun `web_fetch is registered non-bypassable and blocked from standing policies`() {
        val mgr = AgentConsentManager()
        val handler = provider(mgr).tools()["web_fetch"]!!
        assertTrue(handler.nonBypassable)
        assertEquals(sh.haven.core.data.agent.ConsentLevel.EVERY_CALL, handler.consentLevel)
        assertTrue("web_fetch" in StandingPolicyEnforcer.NEVER_COVERABLE_TOOLS)
    }

    @Test
    fun `web_fetch blocks localhost and private IP SSRF targets without prompting`() = runTest {
        val mgr = AgentConsentManager()
        mgr.setForegroundActive(true)
        val handler = provider(mgr).tools()["web_fetch"]!!

        for (badUrl in listOf(
            "http://127.0.0.1:8730/mcp",
            "http://localhost:8730/mcp",
            "http://169.254.2.2:8730/mcp",
            "http://192.168.1.1/admin",
            "http://[::1]:8730/mcp",
        )) {
            val err = runCatching {
                handler.handle(JSONObject().put("url", badUrl))
            }.exceptionOrNull()
            assertTrue("Expected McpError for $badUrl, got $err", err is McpError)
            assertEquals(-32003, (err as McpError).code)
        }
        assertEquals("SSRF targets must never raise a user consent prompt", 0, mgr.pending.value.size)
    }

    @Test
    fun `web_fetch denial returns -32001 without network traffic`() = runTest(UnconfinedTestDispatcher()) {
        val mgr = AgentConsentManager()
        mgr.setForegroundActive(true)
        val handler = provider(mgr).tools()["web_fetch"]!!
        val call = async {
            runCatching {
                handler.handle(JSONObject().put("url", "https://example.com/docs"))
            }.exceptionOrNull()
        }
        assertEquals(1, mgr.pending.value.size)
        mgr.respondEgress(mgr.pending.value.single().id, EgressDecision.DENY)
        val err = call.await()
        assertTrue(err is McpError)
        assertEquals(-32001, (err as McpError).code)
    }

    @Test
    fun `web_fetch htmlToReadableText strips scripts styles and decodes entities`() {
        val html = """
            <html>
              <head><style>body { color: red; }</style><script>alert("xss")</script></head>
              <body>
                <h1>Haven &amp; Glimmer</h1>
                <p>Kernel-isolated <b>UML</b> &lt;sandbox&gt;.</p>
              </body>
            </html>
        """.trimIndent()
        val text = EgressToolProvider.htmlToReadableText(html)
        assertFalse(text.contains("alert"))
        assertFalse(text.contains("color: red"))
        assertTrue(text.contains("Haven & Glimmer"))
        assertTrue(text.contains("Kernel-isolated UML <sandbox>."))
    }

    @Test
    fun `web_fetch re-authorizes every redirect hop and blocks redirect to loopback`() = runTest {
        val mgr = AgentConsentManager()
        val authorizedHosts = mutableListOf<String>()
        // Spin up a tiny ephemeral loopback HTTP server returning 302 -> http://127.0.0.1:8730/mcp
        val server = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val serverThread = Thread {
            runCatching {
                server.accept().use { sock ->
                    val reader = sock.getInputStream().bufferedReader()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val resp = "HTTP/1.1 302 Found\r\n" +
                        "Location: http://127.0.0.1:8730/mcp\r\n" +
                        "Content-Length: 0\r\n" +
                        "Connection: close\r\n\r\n"
                    sock.getOutputStream().write(resp.toByteArray(Charsets.ISO_8859_1))
                    sock.getOutputStream().flush()
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val p = EgressToolProvider(
                consentManager = mgr,
                context = mockk<Context>(relaxed = true),
                clientHintProvider = { "haven-chat" },
                secretProvider = { secret },
                customAuthorizer = { host, _, _, _ ->
                    authorizedHosts += host
                    // Allow initial hop "public.example" -> test server, but run real SSRF check on redirect hop!
                    if (host == "public.example") {
                        listOf(java.net.InetAddress.getByName("127.0.0.1"))
                    } else {
                        sh.haven.core.local.egress.SsrfGuard.resolveAndValidatePublicAddresses(host)
                    }
                },
            )
            val handler = p.tools()["web_fetch"]!!
            val err = runCatching {
                handler.handle(JSONObject().put("url", "http://public.example:${server.localPort}/start"))
            }.exceptionOrNull()
            assertTrue("Expected McpError on redirect to 127.0.0.1, got $err", err is McpError)
            assertEquals(-32003, (err as McpError).code)
            assertEquals(listOf("public.example", "127.0.0.1"), authorizedHosts)
        } finally {
            runCatching { server.close() }
            serverThread.join(1000)
        }
    }
}
