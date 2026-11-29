package sh.haven.feature.terminal

import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.haven.core.ssh.SshSessionManager

class MutinySharedForwardTest {
    private fun offer() = TerminalViewModel.SharedMutinyOffer(
        sessionId = "s1",
        label = "Studio",
        url = "http://127.0.0.1:8730/mcp",
        sessionName = "shared",
        tunnelConfigId = null,
        sshProfileId = "profile-1",
        isRemoteLoopback = true,
        port = 8730,
    )

    @Test
    fun failedForwardMustAbortPairing() {
        val sm = mockk<SshSessionManager>()
        every { sm.applyPortForwards("s1", any()) } returns false
        every { sm.getSession("s1") } returns null

        assertThrows(IllegalStateException::class.java) {
            establishSharedMutinyForward(sm, offer())
        }
    }

    @Test
    fun skippedForwardMustAbortPairing() {
        val sm = mockk<SshSessionManager>()
        every { sm.applyPortForwards("s1", any()) } returns true
        every { sm.getSession("s1") } returns mockk {
            every { activeForwards } returns emptyList()
        }

        assertThrows(IllegalStateException::class.java) {
            establishSharedMutinyForward(sm, offer())
        }
    }

    @Test
    fun successfulForwardUsesActualPortAndCriticalRule() {
        val sm = mockk<SshSessionManager>()
        val rule = slot<List<SshSessionManager.PortForwardInfo>>()
        every { sm.applyPortForwards("s1", capture(rule)) } returns true
        every { sm.getSession("s1") } returns mockk {
            every { activeForwards } answers { listOf(rule.captured.single().copy(actualBoundPort = 35171)) }
        }

        val url = establishSharedMutinyForward(sm, offer())

        assertEquals("http://127.0.0.1:35171/mcp", url)
        assertTrue("shared forward must fail closed on bind errors", rule.captured.single().critical)
    }
}
