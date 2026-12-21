package sh.haven.core.data.agent

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Non-bypassable controlled-egress consent (Phase 2 of the internet-egress
 * gate). The critical property: a paired-client bypass, a session bypass, or
 * a windowed allow must NEVER short-circuit an egress grant — otherwise the
 * sandboxed agent could self-approve open internet.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EgressConsentTest {

    private fun target(host: String = "registry.example", port: Int = 443) = EgressTarget(
        requestId = "req-1", sandboxId = "sb-1", host = host, port = port,
        scheme = "https", reason = "Bash egress to $host",
    )

    @Test
    fun `allow once resolves ONCE`() = runTest(UnconfinedTestDispatcher()) {
        val mgr = AgentConsentManager()
        mgr.setForegroundActive(true)
        val call = async { mgr.requestEgressConsent(target(), "claude-egress-proxy") }
        val req = mgr.pending.value.single()
        assertEquals(AgentConsentManager.EGRESS_TOOL_NAME, req.toolName)
        assertEquals("registry.example", req.egress?.host)
        mgr.respondEgress(req.id, EgressDecision.ONCE)
        assertEquals(EgressDecision.ONCE, call.await())
        assertTrue(mgr.pending.value.isEmpty())
    }

    @Test
    fun `allow session resolves SESSION`() = runTest(UnconfinedTestDispatcher()) {
        val mgr = AgentConsentManager()
        mgr.setForegroundActive(true)
        val call = async { mgr.requestEgressConsent(target(), "claude-egress-proxy") }
        mgr.respondEgress(mgr.pending.value.single().id, EgressDecision.SESSION)
        assertEquals(EgressDecision.SESSION, call.await())
    }

    @Test
    fun `deny resolves DENY`() = runTest(UnconfinedTestDispatcher()) {
        val mgr = AgentConsentManager()
        mgr.setForegroundActive(true)
        val call = async { mgr.requestEgressConsent(target(), "claude-egress-proxy") }
        mgr.respondEgress(mgr.pending.value.single().id, EgressDecision.DENY)
        assertEquals(EgressDecision.DENY, call.await())
    }

    @Test
    fun `persistent client bypass does NOT short-circuit egress`() = runTest(UnconfinedTestDispatcher()) {
        val mgr = AgentConsentManager()
        mgr.setForegroundActive(true)
        mgr.setPersistentBypassClients(setOf("claude-egress-proxy"))
        val call = async { mgr.requestEgressConsent(target(), "claude-egress-proxy", timeoutMs = 1_000) }
        // Despite the persistent bypass, a prompt is queued (not auto-allowed).
        assertEquals("egress must still prompt under a persistent bypass", 1, mgr.pending.value.size)
        assertFalse(call.isCompleted)
        advanceTimeBy(1_001)
        assertEquals("unanswered egress fails closed", EgressDecision.DENY, call.await())
    }

    @Test
    fun `windowed allow does NOT short-circuit egress`() = runTest(UnconfinedTestDispatcher()) {
        val mgr = AgentConsentManager()
        mgr.setForegroundActive(true)
        // Arm a windowed allow for the same client+tool the egress request uses.
        mgr.armRetryWindow("claude-egress-proxy", AgentConsentManager.EGRESS_TOOL_NAME)
        val call = async { mgr.requestEgressConsent(target(), "claude-egress-proxy", timeoutMs = 1_000) }
        assertEquals("egress must still prompt under a windowed allow", 1, mgr.pending.value.size)
        advanceTimeBy(1_001)
        assertEquals(EgressDecision.DENY, call.await())
    }

    @Test
    fun `backgrounded egress holds then denies on timeout`() = runTest(UnconfinedTestDispatcher()) {
        val mgr = AgentConsentManager()
        // foreground=false: the request holds (observable), never auto-allows.
        val call = async { mgr.requestEgressConsent(target(), "claude-egress-proxy", timeoutMs = 1_000) }
        assertEquals("held egress request must be observable", 1, mgr.pending.value.size)
        assertFalse(call.isCompleted)
        advanceTimeBy(1_001)
        assertEquals(EgressDecision.DENY, call.await())
        assertTrue(mgr.pending.value.isEmpty())
    }

    @Test
    fun `ordinary respond cannot resolve an egress request`() = runTest(UnconfinedTestDispatcher()) {
        val mgr = AgentConsentManager()
        mgr.setForegroundActive(true)
        val call = async { mgr.requestEgressConsent(target(), "claude-egress-proxy", timeoutMs = 1_000) }
        val id = mgr.pending.value.single().id
        // The binary respond path must not complete the three-way egress deferred.
        mgr.respond(id, ConsentDecision.ALLOW)
        assertFalse("ordinary ALLOW must not resolve egress", call.isCompleted)
        mgr.respondEgress(id, EgressDecision.ONCE)
        assertEquals(EgressDecision.ONCE, call.await())
    }

    @Test
    fun `concurrent egress requests for same sandbox and host coalesce and DENY resolves both`() = runTest(UnconfinedTestDispatcher()) {
        val mgr = AgentConsentManager()
        mgr.setForegroundActive(true)
        val first = async { mgr.requestEgressConsent(target(host = "Example.Invalid", port = 80), "claude-egress-proxy") }
        val second = async {
            mgr.requestEgressConsent(
                target(host = "example.invalid", port = 80).copy(requestId = "req-2"),
                "claude-egress-proxy",
            )
        }
        assertEquals("duplicate retry must not queue a second sheet", 1, mgr.pending.value.size)
        mgr.respondEgress(mgr.pending.value.single().id, EgressDecision.DENY)
        assertEquals(EgressDecision.DENY, first.await())
        assertEquals(EgressDecision.DENY, second.await())
        assertTrue(mgr.pending.value.isEmpty())
    }

    @Test
    fun `coalesced egress duplicate gets SESSION on SESSION`() = runTest(UnconfinedTestDispatcher()) {
        val mgr = AgentConsentManager()
        mgr.setForegroundActive(true)
        val first = async { mgr.requestEgressConsent(target(), "claude-egress-proxy") }
        val second = async {
            mgr.requestEgressConsent(target().copy(requestId = "req-2"), "claude-egress-proxy")
        }
        assertEquals(1, mgr.pending.value.size)
        mgr.respondEgress(mgr.pending.value.single().id, EgressDecision.SESSION)
        assertEquals(EgressDecision.SESSION, first.await())
        assertEquals(EgressDecision.SESSION, second.await())
    }

    @Test
    fun `coalesced egress duplicate gets DENY on ONCE so one tap mints one grant`() = runTest(UnconfinedTestDispatcher()) {
        val mgr = AgentConsentManager()
        mgr.setForegroundActive(true)
        val first = async { mgr.requestEgressConsent(target(), "claude-egress-proxy") }
        val second = async {
            mgr.requestEgressConsent(target().copy(requestId = "req-2"), "claude-egress-proxy")
        }
        assertEquals(1, mgr.pending.value.size)
        mgr.respondEgress(mgr.pending.value.single().id, EgressDecision.ONCE)
        assertEquals(EgressDecision.ONCE, first.await())
        assertEquals("ONCE must not fan out to coalesced retries", EgressDecision.DENY, second.await())
    }

    @Test
    fun `different sandboxes targeting same host do NOT coalesce`() = runTest(UnconfinedTestDispatcher()) {
        val mgr = AgentConsentManager()
        mgr.setForegroundActive(true)
        val first = async { mgr.requestEgressConsent(target(), "claude-egress-proxy") }
        val second = async {
            mgr.requestEgressConsent(target().copy(requestId = "req-2", sandboxId = "sb-2"), "claude-egress-proxy")
        }
        assertEquals("distinct sandboxes must get separate sheets", 2, mgr.pending.value.size)
        val firstId = mgr.pending.value[0].id
        val secondId = mgr.pending.value[1].id
        mgr.respondEgress(firstId, EgressDecision.SESSION)
        mgr.respondEgress(secondId, EgressDecision.DENY)
        assertEquals(EgressDecision.SESSION, first.await())
        assertEquals(EgressDecision.DENY, second.await())
    }

    @Test
    fun `explicit egress DENY arms cooldown, expires, and clearMemoised resets it`() = runTest(UnconfinedTestDispatcher()) {
        var now = 1_000L
        val mgr = AgentConsentManager(
            emergencySuppressMs = 0L,
            egressDenyCooldownMs = 60_000L,
            clockMs = { now },
        )
        mgr.setForegroundActive(true)
        val first = async { mgr.requestEgressConsent(target(host = "192.168.0.146", port = 80), "claude-egress-proxy") }
        mgr.respondEgress(mgr.pending.value.single().id, EgressDecision.DENY)
        assertEquals(EgressDecision.DENY, first.await())

        // Retry within cooldown (case-variant host) auto-denies without a sheet.
        val blocked = async {
            mgr.requestEgressConsent(
                target(host = "192.168.0.146", port = 80).copy(requestId = "req-2", sandboxId = "sb-2"),
                "claude-egress-proxy",
            )
        }
        assertTrue(mgr.pending.value.isEmpty())
        assertTrue(blocked.isCompleted)
        assertEquals(EgressDecision.DENY, blocked.await())

        // Once clock advances past cooldown, a new request prompts again.
        now += 60_001L
        val afterExpiry = async { mgr.requestEgressConsent(target(host = "192.168.0.146", port = 80), "claude-egress-proxy") }
        assertEquals(1, mgr.pending.value.size)
        mgr.respondEgress(mgr.pending.value.single().id, EgressDecision.DENY)
        assertEquals(EgressDecision.DENY, afterExpiry.await())

        // clearMemoised clears the cooldown immediately.
        mgr.clearMemoised()
        val afterClear = async { mgr.requestEgressConsent(target(host = "192.168.0.146", port = 80), "claude-egress-proxy") }
        assertEquals(1, mgr.pending.value.size)
        mgr.respondEgress(mgr.pending.value.single().id, EgressDecision.ONCE)
        assertEquals(EgressDecision.ONCE, afterClear.await())
    }

    @Test
    fun `egress timeout does NOT arm deny cooldown`() = runTest(UnconfinedTestDispatcher()) {
        var now = 1_000L
        val mgr = AgentConsentManager(
            emergencySuppressMs = 0L,
            egressDenyCooldownMs = 60_000L,
            clockMs = { now },
        )
        mgr.setForegroundActive(true)
        val first = async { mgr.requestEgressConsent(target(), "claude-egress-proxy", timeoutMs = 500) }
        advanceTimeBy(501)
        assertEquals(EgressDecision.DENY, first.await())

        val retry = async { mgr.requestEgressConsent(target().copy(requestId = "req-2"), "claude-egress-proxy") }
        assertEquals("timeout must not suppress the next prompt", 1, mgr.pending.value.size)
        mgr.respondEgress(mgr.pending.value.single().id, EgressDecision.ONCE)
        assertEquals(EgressDecision.ONCE, retry.await())
    }

    @Test
    fun `secret reveal is exempt from egress deny cooldown and coalescing`() = runTest(UnconfinedTestDispatcher()) {
        val now = 1_000L
        val mgr = AgentConsentManager(
            emergencySuppressMs = 0L,
            egressDenyCooldownMs = 60_000L,
            clockMs = { now },
        )
        mgr.setForegroundActive(true)
        val reveal1 = EgressTarget(
            requestId = "reveal-signing-secret-1",
            sandboxId = "provision-host",
            host = "signing-key.local",
            port = 1,
            scheme = "https",
            reason = "reveal",
        )
        val reveal2 = reveal1.copy(requestId = "reveal-signing-secret-2")
        val first = async { mgr.requestEgressConsent(reveal1, "host") }
        mgr.respondEgress(mgr.pending.value.single().id, EgressDecision.DENY)
        assertEquals(EgressDecision.DENY, first.await())

        val second = async { mgr.requestEgressConsent(reveal2, "host") }
        assertEquals("secret reveal must still prompt after DENY", 1, mgr.pending.value.size)
        val third = async { mgr.requestEgressConsent(reveal1.copy(requestId = "reveal-signing-secret-3"), "host") }
        assertEquals("secret reveals must not coalesce", 2, mgr.pending.value.size)
        val secondId = mgr.pending.value[0].id
        val thirdId = mgr.pending.value[1].id
        mgr.respondEgress(secondId, EgressDecision.DENY)
        mgr.respondEgress(thirdId, EgressDecision.DENY)
        assertEquals(EgressDecision.DENY, second.await())
        assertEquals(EgressDecision.DENY, third.await())
    }

    @Test
    fun `denyAllPending resolves coalesced egress waiter as DENY without arming host cooldown`() = runTest(UnconfinedTestDispatcher()) {
        val now = 1_000L
        val mgr = AgentConsentManager(
            emergencySuppressMs = 0L,
            egressDenyCooldownMs = 60_000L,
            clockMs = { now },
        )
        mgr.setForegroundActive(true)
        val first = async { mgr.requestEgressConsent(target(), "flooder") }
        val second = async { mgr.requestEgressConsent(target().copy(requestId = "req-2"), "flooder") }
        assertEquals(1, mgr.pending.value.size)
        mgr.denyAllPending()
        assertEquals(EgressDecision.DENY, first.await())
        assertEquals(EgressDecision.DENY, second.await())
        assertTrue(mgr.pending.value.isEmpty())

        val retry = async { mgr.requestEgressConsent(target().copy(requestId = "req-3"), "flooder") }
        assertEquals("emergency stop must not arm host deny cooldown", 1, mgr.pending.value.size)
        mgr.respondEgress(mgr.pending.value.single().id, EgressDecision.ONCE)
        assertEquals(EgressDecision.ONCE, retry.await())
    }

    @Test
    fun `flood detector mutes host once, counts suppressed retries, expires, and unmutes`() = runTest(UnconfinedTestDispatcher()) {
        var now = 1_000L
        val mgr = AgentConsentManager(
            emergencySuppressMs = 0L,
            egressDenyCooldownMs = 0L,
            clockMs = { now },
            maxEgressPromptsPerWindow = 2,
            egressPromptWindowMs = 60_000L,
            egressMuteDurationMs = 10 * 60_000L,
        )
        mgr.setForegroundActive(true)
        val muteEvents = mutableListOf<EgressHostMuteEvent>()
        val collector = launch { mgr.egressHostMuted.collect { muteEvents.add(it) } }

        // First two prompts in the window are shown normally.
        val r1 = async { mgr.requestEgressConsent(target("Flood.Example", 80).copy(requestId = "r1"), "proxy") }
        mgr.respondEgress(mgr.pending.value.single().id, EgressDecision.ONCE)
        assertEquals(EgressDecision.ONCE, r1.await())

        now += 1_000L
        val r2 = async { mgr.requestEgressConsent(target("flood.example", 80).copy(requestId = "r2"), "proxy") }
        mgr.respondEgress(mgr.pending.value.single().id, EgressDecision.ONCE)
        assertEquals(EgressDecision.ONCE, r2.await())

        // Third request crosses the threshold: auto-denied, emits exactly one mute event, increments counter.
        now += 1_000L
        val r3 = async { mgr.requestEgressConsent(target("flood.example", 80).copy(requestId = "r3"), "proxy") }
        assertTrue(mgr.pending.value.isEmpty())
        assertTrue(r3.isCompleted)
        assertEquals(EgressDecision.DENY, r3.await())
        assertEquals(1, muteEvents.size)
        assertEquals("flood.example:80", muteEvents[0].hostKey)
        assertEquals(1, mgr.egressSuppressedCounts.value["flood.example:80"])

        // Fourth retry while muted increments counter without emitting another mute event.
        now += 1_000L
        val r4 = async { mgr.requestEgressConsent(target("flood.example", 80).copy(requestId = "r4"), "proxy") }
        assertEquals(EgressDecision.DENY, r4.await())
        assertEquals(1, muteEvents.size)
        assertEquals(2, mgr.egressSuppressedCounts.value["flood.example:80"])

        // Unmute clears mute and suppressed counter immediately.
        mgr.unmuteEgressHost("FLOOD.EXAMPLE:80")
        assertTrue(mgr.egressSuppressedCounts.value.isEmpty())
        val r5 = async { mgr.requestEgressConsent(target("flood.example", 80).copy(requestId = "r5"), "proxy") }
        assertEquals(1, mgr.pending.value.size)
        mgr.respondEgress(mgr.pending.value.single().id, EgressDecision.ONCE)
        assertEquals(EgressDecision.ONCE, r5.await())

        // Trigger mute again and verify natural expiry after egressMuteDurationMs.
        now += 1_000L
        val r6 = async { mgr.requestEgressConsent(target("flood.example", 80).copy(requestId = "r6"), "proxy") }
        mgr.respondEgress(mgr.pending.value.single().id, EgressDecision.ONCE)
        assertEquals(EgressDecision.ONCE, r6.await())

        now += 1_000L
        assertEquals(EgressDecision.DENY, mgr.requestEgressConsent(target("flood.example", 80).copy(requestId = "r7"), "proxy"))
        assertEquals(2, muteEvents.size)

        now += 10 * 60_000L + 1L
        val r8 = async { mgr.requestEgressConsent(target("flood.example", 80).copy(requestId = "r8"), "proxy") }
        assertEquals(1, mgr.pending.value.size)
        mgr.respondEgress(mgr.pending.value.single().id, EgressDecision.DENY)
        assertEquals(EgressDecision.DENY, r8.await())

        collector.cancel()
    }

    @Test
    fun `cooldown-suppressed retries increment suppressed count and clearMemoised resets mute state`() = runTest(UnconfinedTestDispatcher()) {
        val mgr = AgentConsentManager(
            emergencySuppressMs = 0L,
            egressDenyCooldownMs = 60_000L,
            clockMs = { 1_000L },
            maxEgressPromptsPerWindow = 10,
        )
        mgr.setForegroundActive(true)
        val r1 = async { mgr.requestEgressConsent(target("api.example", 443).copy(requestId = "r1"), "proxy") }
        mgr.respondEgress(mgr.pending.value.single().id, EgressDecision.DENY)
        assertEquals(EgressDecision.DENY, r1.await())

        assertEquals(EgressDecision.DENY, mgr.requestEgressConsent(target("api.example", 443).copy(requestId = "r2"), "proxy"))
        assertEquals(EgressDecision.DENY, mgr.requestEgressConsent(target("api.example", 443).copy(requestId = "r3"), "proxy"))
        assertEquals(2, mgr.egressSuppressedCounts.value["api.example:443"])

        mgr.clearMemoised()
        assertTrue(mgr.egressSuppressedCounts.value.isEmpty())
        val r4 = async { mgr.requestEgressConsent(target("api.example", 443).copy(requestId = "r4"), "proxy") }
        assertEquals(1, mgr.pending.value.size)
        mgr.respondEgress(mgr.pending.value.single().id, EgressDecision.ONCE)
        assertEquals(EgressDecision.ONCE, r4.await())
    }

    @Test
    fun `secret reveal is exempt from egress flood muting`() = runTest(UnconfinedTestDispatcher()) {
        val mgr = AgentConsentManager(
            emergencySuppressMs = 0L,
            egressDenyCooldownMs = 0L,
            clockMs = { 1_000L },
            maxEgressPromptsPerWindow = 1,
            egressPromptWindowMs = 60_000L,
        )
        mgr.setForegroundActive(true)
        val base = EgressTarget(
            requestId = "reveal-signing-secret-1",
            sandboxId = "provision-host",
            host = "signing-key.local",
            port = 1,
            scheme = "https",
            reason = "reveal",
        )
        repeat(2) { i ->
            val call = async { mgr.requestEgressConsent(base.copy(requestId = "reveal-signing-secret-${i + 1}"), "host") }
            assertEquals(1, mgr.pending.value.size)
            mgr.respondEgress(mgr.pending.value.single().id, EgressDecision.DENY)
            assertEquals(EgressDecision.DENY, call.await())
        }
        assertTrue(mgr.egressSuppressedCounts.value.isEmpty())
    }
}
