package sh.haven.feature.connections

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentActiveWindowTest {

    @Test
    fun `remainingAgentWindowMs handles null, active, boundary, and expired timestamps`() {
        val now = 100_000L
        assertEquals(-1L, remainingAgentWindowMs(null, now))
        assertEquals(-1L, remainingAgentWindowMs(now + 1L, now))
        assertEquals(AGENT_ACTIVE_WINDOW_MS + 1L, remainingAgentWindowMs(now, now))
        assertEquals(1L, remainingAgentWindowMs(now - AGENT_ACTIVE_WINDOW_MS, now))
        assertEquals(-1L, remainingAgentWindowMs(now - AGENT_ACTIVE_WINDOW_MS - 1L, now))
    }

    @Test
    fun `activeAgentProfileIdsAndNextDelay returns active ids and soonest expiry delay`() {
        val now = 200_000L
        val profiles = mapOf(
            "expired" to (now - AGENT_ACTIVE_WINDOW_MS - 500L),
            "older-active" to (now - 20_000L),
            "newer-active" to (now - 5_000L),
            "future" to (now + 100L),
        )

        val (active, nextDelay) = activeAgentProfileIdsAndNextDelay(profiles, now)
        assertEquals(setOf("older-active", "newer-active"), active)
        // older-active expires in 10_000ms -> +1ms puts it outside [0..30_000].
        assertEquals(10_001L, nextDelay)
    }

    @Test
    fun `activeAgentProfileIdsAndNextDelay returns empty and null delay when none active`() {
        val now = 300_000L
        val profiles = mapOf(
            "stale" to (now - AGENT_ACTIVE_WINDOW_MS - 1L),
        )
        val (active, nextDelay) = activeAgentProfileIdsAndNextDelay(profiles, now)
        assertTrue(active.isEmpty())
        assertNull(nextDelay)
    }
}
