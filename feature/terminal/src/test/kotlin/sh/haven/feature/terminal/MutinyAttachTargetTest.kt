package sh.haven.feature.terminal

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.haven.core.data.agent.PairedMutinyPeer
import sh.haven.core.data.db.entities.ConnectionProfile
import sh.haven.core.data.repository.ConnectionRepository
import sh.haven.core.ssh.SessionManager
import sh.haven.core.tunnel.mutiny.MutinyMuxSession

class MutinyAttachTargetTest {
    private fun peer(defaultProfile: String?) = PairedMutinyPeer(
        id = "peer-1",
        label = "Studio",
        url = "http://127.0.0.1:8730/mcp",
        bearerToken = "test-token",
        defaultSshProfileId = defaultProfile,
    )

    private fun mux(host: String?, kind: String) = MutinyMuxSession(
        id = "mux-1",
        name = "work",
        muxKind = kind,
        host = host,
        subtitle = host.orEmpty(),
        attached = false,
        busy = false,
        attention = false,
        exited = false,
    )

    private fun profile(id: String, label: String, host: String, port: Int = 22) = ConnectionProfile(
        id = id,
        label = label,
        host = host,
        port = port,
        username = "test-user",
        connectionType = "SSH",
    )

    @Test
    fun localSessionUsesDefaultProfileAndTmux() = runBlocking {
        val repo = mockk<ConnectionRepository>()
        coEvery { repo.getAll() } returns emptyList()

        val target = resolveMutinyAttachTarget(repo, peer("default-a"), mux(null, "tmux"), "fallback-b")

        assertEquals("default-a", target?.profileId)
        assertEquals(SessionManager.TMUX, target?.sessionManager)
    }

    @Test
    fun namedHostOverridesDefaultAndPreservesZellij() = runBlocking {
        val repo = mockk<ConnectionRepository>()
        coEvery { repo.getAll() } returns listOf(
            profile("default-a", "Default", "host-a"),
            profile("host-b", "Production", "host-b"),
        )

        val target = resolveMutinyAttachTarget(repo, peer("default-a"), mux("host-b", "zellij"), null)

        assertEquals("host-b", target?.profileId)
        assertEquals(SessionManager.ZELLIJ, target?.sessionManager)
    }

    @Test
    fun hostLabelAndHostPortAlsoMatch() = runBlocking {
        val repo = mockk<ConnectionRepository>()
        coEvery { repo.getAll() } returns listOf(
            profile("host-a", "Default", "host-a"),
            profile("host-b", "Production", "host-b", 2222),
        )

        val byLabel = resolveMutinyAttachTarget(repo, peer("default-a"), mux("Production", "tmux"), null)
        val byHostPort = resolveMutinyAttachTarget(repo, peer("default-a"), mux("host-b:2222", "tmux"), null)

        assertEquals("host-b", byLabel?.profileId)
        assertEquals("host-b", byHostPort?.profileId)
    }

    @Test
    fun unknownHostIsRefusedInsteadOfUsingDefaultProfile() = runBlocking {
        val repo = mockk<ConnectionRepository>()
        coEvery { repo.getAll() } returns listOf(profile("default-a", "Default", "host-a"))

        val target = resolveMutinyAttachTarget(repo, peer("default-a"), mux("missing-host", "tmux"), null)

        assertNull(target)
    }

    @Test
    fun stalePaneRequestTokensAreRejected() {
        val gate = MutinyPaneRequestGate()
        val first = gate.next()
        val second = gate.next()

        assertFalse(gate.isCurrent(first))
        assertTrue(gate.isCurrent(second))

        gate.next()
        assertFalse(gate.isCurrent(second))
    }
}
