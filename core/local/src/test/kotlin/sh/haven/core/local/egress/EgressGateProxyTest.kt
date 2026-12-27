package sh.haven.core.local.egress

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.haven.core.data.agent.AgentConsentManager
import sh.haven.core.data.agent.EgressDecision
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

class EgressGateProxyTest {

    private val fakePublicAddr: InetAddress =
        InetAddress.getByAddress("api.example.org", byteArrayOf(93, 184.toByte(), 215.toByte(), 14))

    @Test
    fun `denied consent never triggers DNS resolution (prevents DNS exfiltration)`() = runBlocking {
        val mgr = AgentConsentManager()
        mgr.setForegroundActive(true)
        val dnsCalls = AtomicInteger(0)
        val gate = EgressGateProxy(
            consentManager = mgr,
            dnsResolver = {
                dnsCalls.incrementAndGet()
                listOf(fakePublicAddr)
            },
            clockMs = System::currentTimeMillis,
        )

        val deferred = async {
            runCatching {
                gate.authorizeAndResolve(
                    sandboxId = "uml-sandbox:1",
                    clientHint = "haven-chat",
                    rawHost = "secret-hex.attacker.example",
                    port = 443,
                    scheme = "https",
                    reason = "test",
                )
            }.exceptionOrNull()
        }

        while (mgr.pending.value.isEmpty()) delay(10)
        mgr.respondEgress(mgr.pending.value.single().id, EgressDecision.DENY)

        val err = deferred.await()
        assertTrue("Expected EgressDeniedException, got $err", err is EgressDeniedException)
        assertEquals("DNS must NOT be queried when user denies egress", 0, dnsCalls.get())
    }

    @Test
    fun `private IP and localhost targets fail pre-consent without raising a user prompt`() = runBlocking {
        val mgr = AgentConsentManager()
        mgr.setForegroundActive(true)
        val dnsCalls = AtomicInteger(0)
        val gate = EgressGateProxy(
            consentManager = mgr,
            dnsResolver = {
                dnsCalls.incrementAndGet()
                listOf(fakePublicAddr)
            },
            clockMs = System::currentTimeMillis,
        )

        for (blockedHost in listOf("127.0.0.1", "169.254.2.2", "localhost", "192.168.1.50")) {
            val err = runCatching {
                gate.authorizeAndResolve(
                    sandboxId = "proot-sandbox:1",
                    clientHint = "haven-chat",
                    rawHost = blockedHost,
                    port = 8730,
                    scheme = "http",
                    reason = "probe",
                )
            }.exceptionOrNull()
            assertTrue("Expected SsrfBlockedException for $blockedHost, got $err", err is SsrfBlockedException)
        }
        assertEquals(0, mgr.pending.value.size)
        assertEquals(0, dnsCalls.get())
    }

    @Test
    fun `SESSION grant memoises per sandboxId while ONCE prompts again and emergency stop invalidates`() = runBlocking {
        val mgr = AgentConsentManager()
        mgr.setForegroundActive(true)
        val gate = EgressGateProxy(
            consentManager = mgr,
            dnsResolver = { listOf(fakePublicAddr) },
            clockMs = System::currentTimeMillis,
        )

        // 1. ONCE prompts on first call AND again on second call.
        val first = async {
            gate.authorizeAndResolve("sb-once", "haven-chat", "api.example.org", 443, "https", "r1")
        }
        while (mgr.pending.value.isEmpty()) delay(10)
        mgr.respondEgress(mgr.pending.value.single().id, EgressDecision.ONCE)
        assertEquals(listOf(fakePublicAddr), first.await())

        val second = async {
            gate.authorizeAndResolve("sb-once", "haven-chat", "api.example.org", 443, "https", "r2")
        }
        while (mgr.pending.value.isEmpty()) delay(10)
        mgr.respondEgress(mgr.pending.value.single().id, EgressDecision.SESSION)
        assertEquals(listOf(fakePublicAddr), second.await())

        // 2. Third call on same (sandboxId, host, port) succeeds immediately without prompting!
        val third = gate.authorizeAndResolve("sb-once", "haven-chat", "api.example.org", 443, "https", "r3")
        assertEquals(listOf(fakePublicAddr), third)
        assertEquals(0, mgr.pending.value.size)

        // 3. Different sandboxId is NOT covered by sb-once's session grant.
        val otherSb = async {
            runCatching {
                gate.authorizeAndResolve("sb-other", "haven-chat", "api.example.org", 443, "https", "r4")
            }.exceptionOrNull()
        }
        while (mgr.pending.value.isEmpty()) delay(10)
        mgr.denyAllPending() // activates emergency stop suppression!
        assertTrue(otherSb.await() is EgressDeniedException)

        // 4. While emergency suppression is active, even sb-once's memoised SESSION grant fails closed!
        val suppressedErr = runCatching {
            gate.authorizeAndResolve("sb-once", "haven-chat", "api.example.org", 443, "https", "r5")
        }.exceptionOrNull()
        assertTrue(suppressedErr is EgressDeniedException)
    }

    @Test
    fun `loopback HTTP proxy blocks SSRF CONNECT with 403 and tears down listener on close`() = runBlocking {
        val mgr = AgentConsentManager()
        mgr.setForegroundActive(true)
        val gate = EgressGateProxy(mgr)

        val handle = gate.openSandboxProxy("proot-sandbox:test", "haven-chat")
        val proxyPort = handle.port
        try {
            Socket("127.0.0.1", proxyPort).use { sock ->
                sock.getOutputStream().write(
                    "CONNECT 127.0.0.1:8730 HTTP/1.1\r\nHost: 127.0.0.1:8730\r\n\r\n"
                        .toByteArray(StandardCharsets.ISO_8859_1),
                )
                sock.getOutputStream().flush()
                val statusLine = BufferedReader(InputStreamReader(sock.getInputStream())).readLine()
                assertTrue("Expected 403 Forbidden, got: $statusLine", statusLine.contains("403"))
            }
        } finally {
            handle.close()
        }

        // Listener socket must be closed after handle.close().
        val postClose = runCatching {
            ServerSocket(proxyPort, 1, InetAddress.getByName("127.0.0.1")).close()
        }
        // Either rebinding succeeds or connect fails with ECONNREFUSED.
        if (postClose.isFailure) {
            val connectAfterClose = runCatching { Socket("127.0.0.1", proxyPort).close() }
            assertTrue("Expected closed proxy port to refuse connections", connectAfterClose.isFailure)
        }
    }
}
