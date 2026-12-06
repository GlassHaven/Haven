package sh.haven.app.agent

import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.haven.core.ssh.SshClient
import sh.haven.core.ssh.SshSessionManager

/**
 * Coverage for [decideNearCarrier] — the pure decision logic behind
 * [McpNearCarrier], which fixes a real "MCP won't reconnect without a
 * force-stop" bug by riding the user's interactive session instead of a
 * separately-authenticated headless one. The one correctness detail these
 * pin: only an interactive (non-headless), CONNECTED session for the
 * configured profile qualifies — a headless session for the same profileId
 * (e.g. McpTunnelManager's own adb/guest-service tunnel) must never be
 * mistaken for it.
 */
class McpNearCarrierTest {

    private fun session(
        sessionId: String = "s1",
        profileId: String = "p1",
        status: SshSessionManager.SessionState.Status = SshSessionManager.SessionState.Status.CONNECTED,
        headless: Boolean = false,
        label: String = "dev machine",
    ) = SshSessionManager.SessionState(
        sessionId = sessionId,
        profileId = profileId,
        label = label,
        status = status,
        client = mockk<SshClient>(relaxed = true),
        headless = headless,
    )

    @Test
    fun `active near carrier requires an actual reverse forward not just an apply true`() {
        val noForward = session()
        assertFalse(nearForwardIsActive(true, noForward, "mcp-reverse-tunnel"))

        val withForward = noForward.copy(
            activeForwards = listOf(
                SshSessionManager.PortForwardInfo(
                    ruleId = "mcp-reverse-tunnel",
                    type = SshSessionManager.PortForwardType.REMOTE,
                    bindAddress = "127.0.0.1",
                    bindPort = 8730,
                    targetHost = "127.0.0.1",
                    targetPort = 8740,
                    critical = true,
                    selfHealOnBindFailure = true,
                ),
            ),
        )
        assertTrue(nearForwardIsActive(true, withForward, "mcp-reverse-tunnel"))
        assertFalse(nearForwardIsActive(false, withForward, "mcp-reverse-tunnel"))
    }

    @Test
    fun `no profile configured means nothing to do`() {
        val decision = decideNearCarrier(profileId = null, sessions = emptyMap(), currentAppliedSessionId = null)
        assertEquals(NearCarrierDecision.NoProfileConfigured, decision)
    }

    @Test
    fun `blank profile id is treated the same as unset`() {
        val decision = decideNearCarrier(profileId = "  ", sessions = emptyMap(), currentAppliedSessionId = null)
        assertEquals(NearCarrierDecision.NoProfileConfigured, decision)
    }

    @Test
    fun `a connected interactive session for the profile should be applied to`() {
        val s = session()
        val decision = decideNearCarrier("p1", mapOf(s.sessionId to s), currentAppliedSessionId = null)
        assertTrue(decision is NearCarrierDecision.ShouldApplyTo)
        assertEquals(s, (decision as NearCarrierDecision.ShouldApplyTo).session)
    }

    @Test
    fun `a headless session for the same profile is ignored — not mistaken for the interactive one`() {
        val headless = session(sessionId = "s-headless", headless = true)
        val decision = decideNearCarrier("p1", mapOf(headless.sessionId to headless), currentAppliedSessionId = null)
        assertEquals(NearCarrierDecision.NoInteractiveSession("p1"), decision)
    }

    @Test
    fun `an interactive session that is still connecting does not qualify yet`() {
        val connecting = session(status = SshSessionManager.SessionState.Status.CONNECTING)
        val decision = decideNearCarrier("p1", mapOf(connecting.sessionId to connecting), currentAppliedSessionId = null)
        assertEquals(NearCarrierDecision.NoInteractiveSession("p1"), decision)
    }

    @Test
    fun `a session for a different profile is not picked`() {
        val other = session(profileId = "some-other-profile")
        val decision = decideNearCarrier("p1", mapOf(other.sessionId to other), currentAppliedSessionId = null)
        assertEquals(NearCarrierDecision.NoInteractiveSession("p1"), decision)
    }

    @Test
    fun `already riding the exact same session is a no-op, not a re-apply`() {
        val s = session()
        val decision = decideNearCarrier("p1", mapOf(s.sessionId to s), currentAppliedSessionId = s.sessionId)
        assertTrue(decision is NearCarrierDecision.AlreadyRiding)
        assertEquals(s, (decision as NearCarrierDecision.AlreadyRiding).session)
    }

    @Test
    fun `a reconnect that landed on a NEW session id should re-apply`() {
        val s = session(sessionId = "s-new")
        val decision = decideNearCarrier("p1", mapOf(s.sessionId to s), currentAppliedSessionId = "s-old")
        assertTrue(decision is NearCarrierDecision.ShouldApplyTo)
    }

    @Test
    fun `disconnecting clears NoInteractiveSession even if a stale applied id lingers`() {
        val decision = decideNearCarrier("p1", emptyMap(), currentAppliedSessionId = "s-old")
        assertEquals(NearCarrierDecision.NoInteractiveSession("p1"), decision)
        assertNull((decision as? NearCarrierDecision.ShouldApplyTo)?.session)
    }

    @Test
    fun `keeps riding currentAppliedSessionId when an earlier session in map order also becomes CONNECTED`() {
        val s1 = session(sessionId = "s1", profileId = "p1")
        val s2 = session(sessionId = "s2", profileId = "p1")
        // Map iteration order has s1 first, but s2 is already carrying MCP.
        // When s1 finishes reconnecting and becomes CONNECTED alongside s2,
        // decideNearCarrier must stay on s2 instead of hopping back to s1
        // and triggering a self-heal kill loop between the two sessions.
        val sessions = linkedMapOf(s1.sessionId to s1, s2.sessionId to s2)
        val decision = decideNearCarrier("p1", sessions, currentAppliedSessionId = s2.sessionId)
        assertEquals(NearCarrierDecision.AlreadyRiding(s2), decision)
    }

    @Test
    fun `McpNearCarrier forwards optional HTTPS listener alongside HTTP and hot-toggles cleanly (#926)`() {
        val sessionsFlow = kotlinx.coroutines.flow.MutableStateFlow<Map<String, SshSessionManager.SessionState>>(emptyMap())
        val profileIdFlow = kotlinx.coroutines.flow.MutableStateFlow<String?>("p1")
        val sshSessionManager = mockk<SshSessionManager>(relaxed = true)
        val connectionRepository = mockk<sh.haven.core.data.repository.ConnectionRepository>(relaxed = true)
        val prefs = mockk<sh.haven.core.data.preferences.UserPreferencesRepository>(relaxed = true)
        val statusHolder = sh.haven.core.data.agent.McpStatusHolder()

        io.mockk.every { sshSessionManager.sessions } returns sessionsFlow
        io.mockk.every { sshSessionManager.getSession(any()) } answers { sessionsFlow.value[firstArg()] }
        io.mockk.every { prefs.mcpTunnelEndpointProfileId } returns profileIdFlow
        io.mockk.every { sshSessionManager.applyPortForwards(any(), any()) } answers {
            val sid = firstArg<String>()
            val rules = secondArg<List<SshSessionManager.PortForwardInfo>>()
            sessionsFlow.value[sid]?.let { existing ->
                val deduped = existing.activeForwards.filterNot { prev -> rules.any { it.ruleId == prev.ruleId } }
                sessionsFlow.value = sessionsFlow.value + (sid to existing.copy(activeForwards = deduped + rules))
            }
            true
        }
        io.mockk.every { sshSessionManager.forgetPortForward(any(), any()) } answers {
            val sid = firstArg<String>()
            val ruleId = secondArg<String>()
            sessionsFlow.value[sid]?.let { existing ->
                sessionsFlow.value = sessionsFlow.value + (
                    sid to existing.copy(activeForwards = existing.activeForwards.filterNot { it.ruleId == ruleId })
                )
            }
        }

        val s1 = session(sessionId = "s1", profileId = "p1", label = "workstation")
        sessionsFlow.value = mapOf("s1" to s1)

        val carrier = McpNearCarrier(sshSessionManager, connectionRepository, prefs, statusHolder)
        try {
            // 1. Start with HTTP (8731 -> 8741) + HTTPS (8751 -> 8761) enabled
            carrier.start(mcpPort = 8731, tunneledPort = 8741, httpsPort = 8751, tunneledHttpsPort = 8761)
            val deadline1 = System.currentTimeMillis() + 3_000
            while (statusHolder.nearCarrier.value.remoteHttpsPort != 8751 && System.currentTimeMillis() < deadline1) {
                Thread.sleep(20)
            }
            val activeBoth = statusHolder.nearCarrier.value
            assertTrue(activeBoth.active)
            assertEquals(8731, activeBoth.remotePort)
            assertEquals(8751, activeBoth.remoteHttpsPort)
            val forwards1 = sessionsFlow.value.getValue("s1").activeForwards
            assertEquals(8741, forwards1.first { it.ruleId == "mcp-reverse-tunnel" }.targetPort)
            assertEquals(8761, forwards1.first { it.ruleId == "mcp-https-reverse-tunnel" }.targetPort)

            // 2. Hot-disable HTTPS: removes HTTPS forward while keeping HTTP forward riding
            carrier.updateHttpsPorts(0, 0)
            val deadline2 = System.currentTimeMillis() + 3_000
            while (statusHolder.nearCarrier.value.remoteHttpsPort != null && System.currentTimeMillis() < deadline2) {
                Thread.sleep(20)
            }
            val activeHttpOnly = statusHolder.nearCarrier.value
            assertTrue(activeHttpOnly.active)
            assertEquals(8731, activeHttpOnly.remotePort)
            assertNull(activeHttpOnly.remoteHttpsPort)
            assertFalse(sessionsFlow.value.getValue("s1").activeForwards.any { it.ruleId == "mcp-https-reverse-tunnel" })
            assertTrue(sessionsFlow.value.getValue("s1").activeForwards.any { it.ruleId == "mcp-reverse-tunnel" })

            // 3. Hot-enable HTTPS on a new port (8752 -> 8762): adds HTTPS forward onto live session
            carrier.updateHttpsPorts(8752, 8762)
            val deadline3 = System.currentTimeMillis() + 3_000
            while (statusHolder.nearCarrier.value.remoteHttpsPort != 8752 && System.currentTimeMillis() < deadline3) {
                Thread.sleep(20)
            }
            assertEquals(8752, statusHolder.nearCarrier.value.remoteHttpsPort)
            assertEquals(8762, sessionsFlow.value.getValue("s1").activeForwards.first { it.ruleId == "mcp-https-reverse-tunnel" }.targetPort)
        } finally {
            carrier.stop()
        }
    }
}
