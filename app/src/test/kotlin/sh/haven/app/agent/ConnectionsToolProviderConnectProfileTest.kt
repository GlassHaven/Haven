package sh.haven.app.agent

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import sh.haven.core.data.agent.AgentUiCommand
import sh.haven.core.data.agent.AgentUiCommandBus
import sh.haven.core.data.db.entities.ConnectionProfile
import sh.haven.core.data.repository.ConnectionRepository
import sh.haven.core.data.repository.SshIdentityRepository
import sh.haven.core.data.repository.SshKeyRepository
import sh.haven.core.mcp.McpError
import sh.haven.core.ssh.HostKeyResult
import sh.haven.core.ssh.HostKeyVerifier
import sh.haven.core.ssh.KnownHostEntry
import sh.haven.core.ssh.ShellOutcome
import sh.haven.core.ssh.SshClient
import sh.haven.core.ssh.SshSessionManager

/**
 * Regression suite for #1015: when Haven's UI task is gone (e.g. "Hide from
 * recent apps" finished `MainActivity`, leaving `AgentUiCommandBus` with zero
 * subscribers), `connect_profile` must NEVER drop the command into the
 * uncollected buffer and return `{ dispatched: true }`. Stored-credential SSH
 * profiles connect headlessly in process scope; profiles requiring UI fail fast
 * with `no_ui_consumer`.
 */
class ConnectionsToolProviderConnectProfileTest {

    private val sshProfile = ConnectionProfile(
        id = "ssh-1",
        label = "Prod Box",
        host = "10.0.0.12",
        port = 22,
        username = "ian",
        connectionType = "SSH",
        sshPassword = "stored-secret",
    )

    private fun buildProvider(
        repo: ConnectionRepository,
        bus: AgentUiCommandBus,
        sshSessionManager: SshSessionManager = mockk(relaxed = true) {
            every { getSessionsForProfile(any()) } returns emptyList()
        },
        headlessSshExec: HeadlessSshExec? = null,
    ): ConnectionsToolProvider = ConnectionsToolProvider(
        context = mockk(relaxed = true),
        connectionRepository = repo,
        portForwardRepository = mockk(relaxed = true),
        sshSessionManager = sshSessionManager,
        sessionManagerRegistry = mockk(relaxed = true),
        reticulumSessionManager = mockk(relaxed = true),
        reticulumForwardServer = mockk(relaxed = true),
        agentUiCommandBus = bus,
        tunnelConfigRepository = mockk(relaxed = true),
        tunnelManager = mockk(relaxed = true),
        terminalSessionRegistry = mockk(relaxed = true),
        portKnocker = mockk(relaxed = true),
        spaSender = mockk(relaxed = true),
        connectionLogRepository = mockk(relaxed = true),
        sshKeyRepository = mockk(relaxed = true),
        desktopSessionRegistry = mockk(relaxed = true),
        aiRouteRegistry = mockk(relaxed = true),
        headlessSshExec = headlessSshExec,
        pendingAuthPromptHolder = mockk(relaxed = true),
        sessionSelectionHolder = mockk(relaxed = true),
    )

    @Test
    fun `when UI collector is active connect_profile dispatches over AgentUiCommandBus`() =
        runTest(UnconfinedTestDispatcher()) {
            val bus = AgentUiCommandBus()
            val received = mutableListOf<AgentUiCommand>()
            val collectorJob = launch { bus.commands.collect { received.add(it) } }

            val repo = mockk<ConnectionRepository>(relaxed = true) {
                coEvery { getById("ssh-1") } returns sshProfile
            }
            val provider = buildProvider(repo = repo, bus = bus)
            val result = provider.tools().getValue("connect_profile").handle(
                JSONObject().put("profileId", "ssh-1").put("sessionName", "work"),
            ).structured!!

            assertTrue(result.getBoolean("dispatched"))
            assertFalse(result.optBoolean("headless", false))
            assertEquals(listOf(AgentUiCommand.ConnectProfile("ssh-1", "work")), received)
            collectorJob.cancel()
        }

    @Test
    fun `when no UI collector is subscribed stored-credential SSH profile connects headlessly`() = runBlocking {
        val bus = AgentUiCommandBus() // 0 subscribers ("Hide from recent apps" dismissed MainActivity)
        val repo = mockk<ConnectionRepository>(relaxed = true) {
            coEvery { getById("ssh-1") } returns sshProfile
        }
        val mockClient = mockk<SshClient>(relaxed = true) {
            coEvery {
                connect(any(), any(), any(), any(), any(), any(), any(), any(), any())
            } returns KnownHostEntry("10.0.0.12", 22, "ssh-ed25519", "SHA256:trusted")
        }
        val sshMgr = mockk<SshSessionManager>(relaxed = true) {
            every { getSessionsForProfile("ssh-1") } returns emptyList()
            every { registerSession("ssh-1", "Prod Box", mockClient) } returns "headless-sess-1"
            coEvery { openShellAndAwaitReady("headless-sess-1", any(), any()) } returns
                ShellOutcome.Ready("headless-sess-1")
        }
        val hostKeyVerifier = mockk<HostKeyVerifier> {
            coEvery { trustedHostCaKeys() } returns emptyList()
            coEvery { verify(any()) } returns HostKeyResult.Trusted
        }
        val exec = HeadlessSshExec(
            connectionRepository = repo,
            sshSessionManager = sshMgr,
            sshKeyRepository = mockk(relaxed = true) { coEvery { getAllDecrypted() } returns emptyList() },
            sshIdentityRepository = mockk { coEvery { applyTo(any()) } answers { firstArg() } },
            hostKeyVerifier = hostKeyVerifier,
            hostRediscovery = mockk(relaxed = true) { coEvery { rediscover(any()) } returns null },
        ).apply { clientFactory = { mockClient } }

        val provider = buildProvider(repo = repo, bus = bus, sshSessionManager = sshMgr, headlessSshExec = exec)
        val result = provider.tools().getValue("connect_profile").handle(
            JSONObject().put("profileId", "ssh-1"),
        ).structured!!

        assertEquals("headless-sess-1", result.getString("sessionId"))
        assertTrue(result.getBoolean("connected"))
        assertTrue(result.getBoolean("headless"))
        assertFalse(result.getBoolean("reused"))
        verify { sshMgr.updateStatus("headless-sess-1", SshSessionManager.SessionState.Status.CONNECTED) }
        coVerify { sshMgr.openShellAndAwaitReady("headless-sess-1", any(), any()) }
        coVerify { repo.markConnected("ssh-1") }
    }

    @Test
    fun `when no UI collector is subscribed UI-dependent or prompt-needing profiles fail fast with no_ui_consumer`() =
        runBlocking {
            val bus = AgentUiCommandBus() // 0 subscribers
            val rdpProfile = sshProfile.copy(
                id = "rdp-1",
                label = "Win Workstation",
                host = "10.0.0.50",
                connectionType = "RDP",
            )
            val promptSshProfile = sshProfile.copy(
                id = "ssh-no-pw",
                label = "Interactive Box",
                sshPassword = "",
            )
            val repo = mockk<ConnectionRepository>(relaxed = true) {
                coEvery { getById("rdp-1") } returns rdpProfile
                coEvery { getById("ssh-no-pw") } returns promptSshProfile
            }
            val exec = HeadlessSshExec(
                connectionRepository = repo,
                sshSessionManager = mockk(relaxed = true) {
                    every { getSessionsForProfile(any()) } returns emptyList()
                },
                sshKeyRepository = mockk(relaxed = true) { coEvery { getAllDecrypted() } returns emptyList() },
                sshIdentityRepository = mockk { coEvery { applyTo(any()) } answers { firstArg() } },
                hostKeyVerifier = mockk(relaxed = true),
                hostRediscovery = mockk(relaxed = true),
            )
            val provider = buildProvider(repo = repo, bus = bus, headlessSshExec = exec)
            val connectTool = provider.tools().getValue("connect_profile")

            for (pid in listOf("rdp-1", "ssh-no-pw")) {
                try {
                    connectTool.handle(JSONObject().put("profileId", pid))
                    fail("Expected McpError(no_ui_consumer) for $pid when UI has no subscribers")
                } catch (e: McpError) {
                    assertTrue(
                        "Expected 'no_ui_consumer' in '${e.message}'",
                        e.message.orEmpty().contains("no_ui_consumer"),
                    )
                }
            }
        }
}
