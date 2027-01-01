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
        portForwardRepository: sh.haven.core.data.repository.PortForwardRepository = mockk(relaxed = true),
        tunnelConfigRepository: sh.haven.core.data.repository.TunnelConfigRepository = mockk(relaxed = true),
        stunnelProfileSessionManager: sh.haven.core.tunnel.StunnelProfileSessionManager? = null,
    ): ConnectionsToolProvider = ConnectionsToolProvider(
        context = mockk(relaxed = true),
        connectionRepository = repo,
        portForwardRepository = portForwardRepository,
        sshSessionManager = sshSessionManager,
        sessionManagerRegistry = mockk(relaxed = true),
        reticulumSessionManager = mockk(relaxed = true),
        reticulumForwardServer = mockk(relaxed = true),
        agentUiCommandBus = bus,
        tunnelConfigRepository = tunnelConfigRepository,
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
        stunnelProfileSessionManager = stunnelProfileSessionManager,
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

    @Test
    fun `when no UI collector is subscribed headless SSH connect also activates saved port forwards (#1015)`() = runBlocking {
        val bus = AgentUiCommandBus()
        val repo = mockk<ConnectionRepository>(relaxed = true) {
            coEvery { getById("ssh-1") } returns sshProfile
        }
        val pfRule = sh.haven.core.data.db.entities.PortForwardRule(
            id = "pf-avnc",
            profileId = "ssh-1",
            type = sh.haven.core.data.db.entities.PortForwardRule.Type.LOCAL,
            bindAddress = "127.0.0.1",
            bindPort = 5901,
            targetHost = "127.0.0.1",
            targetPort = 5900,
            enabled = true,
        )
        val pfRepo = mockk<sh.haven.core.data.repository.PortForwardRepository>(relaxed = true) {
            coEvery { getEnabledForProfile("ssh-1") } returns listOf(pfRule)
        }
        val mockClient = mockk<SshClient>(relaxed = true) {
            coEvery {
                connect(any(), any(), any(), any(), any(), any(), any(), any(), any())
            } returns KnownHostEntry("10.0.0.12", 22, "ssh-ed25519", "SHA256:trusted")
        }
        val sshMgr = mockk<SshSessionManager>(relaxed = true) {
            every { getSessionsForProfile("ssh-1") } returns emptyList()
            every { registerSession("ssh-1", "Prod Box", mockClient) } returns "headless-sess-pf"
            coEvery { openShellAndAwaitReady("headless-sess-pf", any(), any()) } returns
                ShellOutcome.Ready("headless-sess-pf")
        }
        val exec = HeadlessSshExec(
            connectionRepository = repo,
            sshSessionManager = sshMgr,
            sshKeyRepository = mockk(relaxed = true) { coEvery { getAllDecrypted() } returns emptyList() },
            sshIdentityRepository = mockk { coEvery { applyTo(any()) } answers { firstArg() } },
            hostKeyVerifier = mockk {
                coEvery { trustedHostCaKeys() } returns emptyList()
                coEvery { verify(any()) } returns HostKeyResult.Trusted
            },
            hostRediscovery = mockk(relaxed = true) { coEvery { rediscover(any()) } returns null },
            portForwardRepository = pfRepo,
        ).apply { clientFactory = { mockClient } }

        val provider = buildProvider(
            repo = repo,
            bus = bus,
            sshSessionManager = sshMgr,
            headlessSshExec = exec,
            portForwardRepository = pfRepo,
        )
        provider.tools().getValue("connect_profile").handle(
            JSONObject().put("profileId", "ssh-1"),
        )

        coVerify(exactly = 1) {
            sshMgr.applyPortForwards(
                "headless-sess-pf",
                match { list -> list.size == 1 && list[0].bindPort == 5901 && list[0].targetPort == 5900 },
            )
        }
    }

    @Test
    fun `when no UI collector is subscribed TLS stunnel profile connects headlessly (#1015)`() = runBlocking {
        val bus = AgentUiCommandBus()
        val tlsProfile = sshProfile.copy(
            id = "tls-nzb",
            label = "nzb360",
            connectionType = "TLS",
            tunnelConfigId = "tun-stunnel-1",
            sshPassword = null,
        )
        val repo = mockk<ConnectionRepository>(relaxed = true) {
            coEvery { getById("tls-nzb") } returns tlsProfile
        }
        val rule = sh.haven.core.data.db.entities.PortForwardRule(
            id = "pf-tls-1",
            profileId = "tls-nzb",
            type = sh.haven.core.data.db.entities.PortForwardRule.Type.LOCAL,
            bindAddress = "127.0.0.1",
            bindPort = 8080,
            targetHost = "127.0.0.1",
            targetPort = 8080,
            enabled = true,
        )
        val pfRepo = mockk<sh.haven.core.data.repository.PortForwardRepository>(relaxed = true) {
            every { observeForProfile("tls-nzb") } returns kotlinx.coroutines.flow.flowOf(listOf(rule))
        }
        val stunnelMgr = mockk<sh.haven.core.tunnel.StunnelProfileSessionManager>(relaxed = true) {
            every { getSessionForProfile("tls-nzb") } returns null
            coEvery { connect("tls-nzb", "nzb360", "tun-stunnel-1", listOf(rule)) } returns
                sh.haven.core.tunnel.StunnelProfileSessionManager.SessionState(
                    sessionId = "tls:tls-nzb",
                    profileId = "tls-nzb",
                    label = "nzb360",
                    status = sh.haven.core.tunnel.StunnelProfileSessionManager.SessionState.Status.CONNECTED,
                    activeForwards = listOf(
                        SshSessionManager.PortForwardInfo(
                            type = SshSessionManager.PortForwardType.LOCAL,
                            bindAddress = "127.0.0.1",
                            bindPort = 8080,
                            targetHost = "127.0.0.1",
                            targetPort = 8080,
                            ruleId = "pf-tls-1",
                        ),
                    ),
                )
        }
        val provider = buildProvider(
            repo = repo,
            bus = bus,
            portForwardRepository = pfRepo,
            stunnelProfileSessionManager = stunnelMgr,
        )

        val result = provider.tools().getValue("connect_profile").handle(
            JSONObject().put("profileId", "tls-nzb"),
        ).structured!!

        assertEquals("tls:tls-nzb", result.getString("sessionId"))
        assertTrue(result.getBoolean("connected"))
        assertTrue(result.getBoolean("headless"))
        assertFalse(result.getBoolean("reused"))
        assertEquals(1, result.getInt("activeForwards"))
        coVerify(exactly = 1) { stunnelMgr.connect("tls-nzb", "nzb360", "tun-stunnel-1", listOf(rule)) }
        coVerify(exactly = 1) { repo.markConnected("tls-nzb") }
    }

    @Test
    fun `when no UI collector is subscribed tunnelOnly SSH profile connects headlessly without opening a shell (#1015)`() = runBlocking {
        val bus = AgentUiCommandBus()
        val tunnelOnlyProfile = sshProfile.copy(
            id = "ssh-avnc",
            label = "PcProJuiceKeyForwardAVNC",
            tunnelOnly = true,
        )
        val repo = mockk<ConnectionRepository>(relaxed = true) {
            coEvery { getById("ssh-avnc") } returns tunnelOnlyProfile
        }
        val pfRule = sh.haven.core.data.db.entities.PortForwardRule(
            id = "pf-avnc",
            profileId = "ssh-avnc",
            type = sh.haven.core.data.db.entities.PortForwardRule.Type.LOCAL,
            bindAddress = "127.0.0.1",
            bindPort = 5901,
            targetHost = "127.0.0.1",
            targetPort = 5900,
            enabled = true,
        )
        val pfRepo = mockk<sh.haven.core.data.repository.PortForwardRepository>(relaxed = true) {
            coEvery { getEnabledForProfile("ssh-avnc") } returns listOf(pfRule)
        }
        val mockClient = mockk<SshClient>(relaxed = true) {
            coEvery {
                connect(any(), any(), any(), any(), any(), any(), any(), any(), any())
            } returns KnownHostEntry("10.0.0.12", 22, "ssh-ed25519", "SHA256:trusted")
        }
        val sshMgr = mockk<SshSessionManager>(relaxed = true) {
            every { getSessionsForProfile("ssh-avnc") } returns emptyList()
            every { registerSession("ssh-avnc", "PcProJuiceKeyForwardAVNC", mockClient) } returns "headless-tunnel-only"
        }
        val exec = HeadlessSshExec(
            connectionRepository = repo,
            sshSessionManager = sshMgr,
            sshKeyRepository = mockk(relaxed = true) { coEvery { getAllDecrypted() } returns emptyList() },
            sshIdentityRepository = mockk { coEvery { applyTo(any()) } answers { firstArg() } },
            hostKeyVerifier = mockk {
                coEvery { trustedHostCaKeys() } returns emptyList()
                coEvery { verify(any()) } returns HostKeyResult.Trusted
            },
            hostRediscovery = mockk(relaxed = true) { coEvery { rediscover(any()) } returns null },
            portForwardRepository = pfRepo,
        ).apply { clientFactory = { mockClient } }

        val provider = buildProvider(
            repo = repo,
            bus = bus,
            sshSessionManager = sshMgr,
            headlessSshExec = exec,
            portForwardRepository = pfRepo,
        )
        val result = provider.tools().getValue("connect_profile").handle(
            JSONObject().put("profileId", "ssh-avnc"),
        ).structured!!

        assertEquals("headless-tunnel-only", result.getString("sessionId"))
        assertTrue(result.getBoolean("connected"))
        assertTrue(result.getBoolean("headless"))
        assertTrue(result.getBoolean("tunnelOnly"))
        assertEquals(1, result.getInt("activeForwards"))
        coVerify(exactly = 0) { sshMgr.openShellAndAwaitReady(any(), any(), any()) }
        coVerify(exactly = 1) { sshMgr.applyPortForwards("headless-tunnel-only", any()) }
        verify { sshMgr.updateStatus("headless-tunnel-only", SshSessionManager.SessionState.Status.CONNECTED) }
    }
}
