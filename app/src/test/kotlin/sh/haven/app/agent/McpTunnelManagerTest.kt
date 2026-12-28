package sh.haven.app.agent

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import sh.haven.core.data.db.entities.ConnectionProfile
import sh.haven.core.data.preferences.UserPreferencesRepository
import sh.haven.core.data.repository.ConnectionLogRepository
import sh.haven.core.data.repository.ConnectionRepository
import sh.haven.core.data.repository.SshIdentityRepository
import sh.haven.core.data.repository.SshKeyRepository
import sh.haven.core.local.GuestServiceManager
import sh.haven.core.security.SshKeyGenerator
import sh.haven.core.ssh.ConnectionConfig
import sh.haven.core.ssh.HostKeyResult
import sh.haven.core.ssh.HostKeyVerifier
import sh.haven.core.ssh.KnownHostEntry
import sh.haven.core.ssh.SessionManager
import sh.haven.core.ssh.SshClient
import sh.haven.core.ssh.SshConnection
import sh.haven.core.ssh.SshEngine
import sh.haven.core.ssh.SshSessionManager
import sh.haven.core.ssh.sshEngine

class McpTunnelManagerTest {

    private val endpointProfile = ConnectionProfile(
        id = "p-mcp",
        label = "endpoint",
        host = "10.0.0.2",
        username = "u",
        sshPassword = "pw",
        sshOptions = "ServerAliveInterval 15",
    )

    private fun newManager(
        profile: ConnectionProfile = endpointProfile,
        requirePqKex: Boolean = true,
        refuseRsa: Boolean = true,
        sshSessionManager: SshSessionManager = mockk(relaxed = true) {
            every { registerSession(any(), any(), any(), headless = true) } returns "sid-mcp"
            every { applyPortForwards("sid-mcp", any()) } returns true
        },
        client: SshConnection? = null,
    ): McpTunnelManager {
        val connectionRepository = mockk<ConnectionRepository> {
            coEvery { getById(profile.id) } returns profile
        }
        val sshIdentityRepository = mockk<SshIdentityRepository> {
            coEvery { applyTo(any()) } answers { firstArg() }
        }
        val sshKeyRepository = mockk<SshKeyRepository>(relaxed = true) {
            coEvery { getAllDecrypted() } returns emptyList()
        }
        val preferencesRepository = mockk<UserPreferencesRepository>(relaxed = true) {
            every { mcpTunnelEndpointProfileId } returns flowOf(profile.id)
            every { mcpAdbExposedPort } returns flowOf(5555)
            every { sshRequirePqKex } returns flowOf(requirePqKex)
            every { sshRefuseRsa } returns flowOf(refuseRsa)
        }
        val hostKeyVerifier = mockk<HostKeyVerifier> {
            coEvery { trustedHostCaKeys() } returns emptyList()
            coEvery { verify(any()) } returns HostKeyResult.Trusted
        }
        val connectionLogRepository = mockk<ConnectionLogRepository>(relaxed = true)
        val guestServiceManager = mockk<GuestServiceManager>(relaxed = true) {
            every { runningPorts() } returns emptyList()
        }
        return McpTunnelManager(
            connectionRepository = connectionRepository,
            sshIdentityRepository = sshIdentityRepository,
            sshKeyRepository = sshKeyRepository,
            sshSessionManager = sshSessionManager,
            preferencesRepository = preferencesRepository,
            hostKeyVerifier = hostKeyVerifier,
            connectionLogRepository = connectionLogRepository,
            guestServiceManager = guestServiceManager,
        ).also { mgr ->
            if (client != null) {
                mgr.clientFactory = { client }
            }
        }
    }

    @Test
    fun `establish merges global RequirePqKex and RefuseRsa into connect and stored reconnect config`() = runBlocking {
        val connectCfgSlot = slot<ConnectionConfig>()
        val storedCfgSlot = slot<ConnectionConfig>()
        val client = mockk<SshConnection>(relaxed = true) {
            coEvery {
                connect(capture(connectCfgSlot), any(), any(), any(), any(), any(), any(), any(), any())
            } returns mockk<KnownHostEntry>()
        }
        val sessions = mockk<SshSessionManager>(relaxed = true) {
            every { registerSession(any(), any(), any(), headless = true) } returns "sid-mcp"
            every { applyPortForwards("sid-mcp", any()) } returns true
            every {
                storeConnectionConfig(
                    "sid-mcp",
                    capture(storedCfgSlot),
                    SessionManager.NONE,
                    any(),
                    any(),
                    any(),
                    any(),
                    any(),
                )
            } returns Unit
        }
        val manager = newManager(
            sshSessionManager = sessions,
            client = client,
        )

        val outcome = manager.establish(8730)

        assertEquals(McpTunnelManager.Outcome.ESTABLISHED, outcome)
        assertEquals("yes", connectCfgSlot.captured.sshOptions["HavenRequirePqKex"])
        assertEquals("yes", connectCfgSlot.captured.sshOptions["HavenRefuseRsa"])
        assertEquals("15", connectCfgSlot.captured.sshOptions["ServerAliveInterval"])

        assertEquals("yes", storedCfgSlot.captured.sshOptions["HavenRequirePqKex"])
        assertEquals("yes", storedCfgSlot.captured.sshOptions["HavenRefuseRsa"])
    }

    @Test
    fun `establish preserves explicit per-profile HavenRequirePqKex no override`() = runBlocking {
        val connectCfgSlot = slot<ConnectionConfig>()
        val client = mockk<SshConnection>(relaxed = true) {
            coEvery {
                connect(capture(connectCfgSlot), any(), any(), any(), any(), any(), any(), any(), any())
            } returns mockk<KnownHostEntry>()
        }
        val manager = newManager(
            profile = endpointProfile.copy(sshOptions = "HavenRequirePqKex no"),
            client = client,
        )

        val outcome = manager.establish(8730)

        assertEquals(McpTunnelManager.Outcome.ESTABLISHED, outcome)
        assertEquals("no", connectCfgSlot.captured.sshOptions["HavenRequirePqKex"])
        assertEquals("yes", connectCfgSlot.captured.sshOptions["HavenRefuseRsa"])
    }

    @Test
    fun `default clientFactory selects sshlib engine for ssh-mldsa44-ed25519 key`() {
        val mldsa = SshKeyGenerator.generate(SshKeyGenerator.KeyType.MLDSA44_ED25519, "pq-tunnel")
        val config = ConnectionConfig(
            host = "10.0.0.2",
            port = 22,
            username = "u",
            authMethod = ConnectionConfig.AuthMethod.PrivateKey(keyBytes = mldsa.privateKeyBytes),
        )
        assertEquals(SshEngine.SSHLIB, config.sshEngine)

        val manager = newManager()
        val created = manager.clientFactory(config)
        assertFalse(
            "Expected sshlib connection for ssh-mldsa44-ed25519 endpoint key, got JSch SshClient",
            created is SshClient,
        )
    }
}
