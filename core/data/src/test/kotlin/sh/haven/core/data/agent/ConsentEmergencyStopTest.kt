package sh.haven.core.data.agent

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Emergency stop from the consent sheet ("Disable MCP" button, #984):
 * [AgentConsentManager.denyAllPending] must resolve every queued prompt —
 * tool consent, egress, pairing — as DENY, empty the sheet queue, and
 * suppress new prompts for the armed window so requests racing MCP
 * endpoint teardown cannot re-show the sheet. Everything fails closed:
 * no ALLOW may leak from the stop path, and the manager must stay usable
 * after the window expires.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ConsentEmergencyStopTest {

    private fun target(host: String = "example.invalid") = EgressTarget(
        requestId = "req-1", sandboxId = "sb-1", host = host, port = 443,
        scheme = "https", reason = "test egress",
    )

    @Test
    fun `denyAllPending resolves a queued egress request as DENY`() = runTest(UnconfinedTestDispatcher()) {
        val mgr = AgentConsentManager()
        mgr.setForegroundActive(true)
        val call = async { mgr.requestEgressConsent(target(), "claude-egress-proxy") }
        assertEquals(1, mgr.pending.value.size)
        mgr.denyAllPending()
        assertEquals(EgressDecision.DENY, call.await())
        assertTrue(mgr.pending.value.isEmpty())
    }

    @Test
    fun `denyAllPending resolves a queued tool-consent request as DENY`() = runTest(UnconfinedTestDispatcher()) {
        val mgr = AgentConsentManager()
        mgr.setForegroundActive(true)
        val call = async {
            mgr.requestConsent(
                toolName = "dangerous_tool",
                clientHint = "agent",
                summary = "test action",
                level = ConsentLevel.EVERY_CALL,
            )
        }
        assertEquals(1, mgr.pending.value.size)
        mgr.denyAllPending()
        assertEquals(ConsentDecision.DENY, call.await())
        assertTrue(mgr.pending.value.isEmpty())
    }

    @Test
    fun `denyAllPending resolves an in-flight pairing as DENY`() = runTest(UnconfinedTestDispatcher()) {
        val mgr = AgentConsentManager()
        mgr.setForegroundActive(true)
        val call = async { mgr.requestClientPairing("rogue-client", "1.0") }
        assertEquals(1, mgr.pending.value.size)
        mgr.denyAllPending()
        assertEquals(ConsentDecision.DENY, call.await())
        assertTrue(mgr.pending.value.isEmpty())
    }

    @Test
    fun `denyAllPending on an empty queue is a no-op`() = runTest(UnconfinedTestDispatcher()) {
        val mgr = AgentConsentManager()
        mgr.setForegroundActive(true)
        mgr.denyAllPending()
        assertTrue(mgr.pending.value.isEmpty())
    }

    @Test
    fun `suppression denies a new egress request without queueing a prompt`() = runTest(UnconfinedTestDispatcher()) {
        val mgr = AgentConsentManager(emergencySuppressMs = 60_000)
        mgr.setForegroundActive(true)
        mgr.denyAllPending()
        val call = async { mgr.requestEgressConsent(target(), "flooder") }
        // The eager dispatcher has already run the body: suppression must
        // resolve synchronously WITHOUT ever queueing a prompt. Asserting
        // only the final DENY would also pass via the 60s-timeout path, so
        // the immediate assertions are the actual gate.
        assertTrue("suppressed egress must not queue a prompt", mgr.pending.value.isEmpty())
        assertTrue("suppressed egress must resolve immediately", call.isCompleted)
        assertEquals(EgressDecision.DENY, call.await())
    }

    @Test
    fun `suppression denies a new tool-consent request without queueing a prompt`() = runTest(UnconfinedTestDispatcher()) {
        val mgr = AgentConsentManager(emergencySuppressMs = 60_000)
        mgr.setForegroundActive(true)
        mgr.denyAllPending()
        val call = async {
            mgr.requestConsent(
                toolName = "dangerous_tool",
                clientHint = "flooder",
                summary = "test action",
                level = ConsentLevel.EVERY_CALL,
            )
        }
        assertTrue("suppressed consent must not queue a prompt", mgr.pending.value.isEmpty())
        assertTrue("suppressed consent must resolve immediately", call.isCompleted)
        assertEquals(ConsentDecision.DENY, call.await())
    }

    @Test
    fun `suppression denies a new pairing without queueing a prompt`() = runTest(UnconfinedTestDispatcher()) {
        val mgr = AgentConsentManager(emergencySuppressMs = 60_000)
        mgr.setForegroundActive(true)
        mgr.denyAllPending()
        val call = async { mgr.requestClientPairing("flooder", "1.0") }
        assertTrue("suppressed pairing must not queue a prompt", mgr.pending.value.isEmpty())
        assertTrue("suppressed pairing must resolve immediately", call.isCompleted)
        assertEquals(ConsentDecision.DENY, call.await())
    }

    @Test
    fun `zero suppression window expires immediately and the manager stays usable`() = runTest(UnconfinedTestDispatcher()) {
        val mgr = AgentConsentManager(emergencySuppressMs = 0)
        mgr.setForegroundActive(true)
        mgr.denyAllPending()
        // Window 0 means no suppression: a fresh request prompts again.
        val call = async { mgr.requestEgressConsent(target(), "again") }
        assertEquals(1, mgr.pending.value.size)
        mgr.respondEgress(mgr.pending.value.single().id, EgressDecision.DENY)
        assertEquals(EgressDecision.DENY, call.await())
        assertTrue(mgr.pending.value.isEmpty())
    }
}