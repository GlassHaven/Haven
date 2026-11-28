package sh.haven.app.agent

import android.content.Context
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import sh.haven.core.data.agent.AgentConsentManager
import sh.haven.core.data.agent.ConsentDecision
import sh.haven.core.data.agent.McpStatusHolder
import sh.haven.core.data.agent.PairedMutinyPeerRepository
import sh.haven.core.data.preferences.UserPreferencesRepository
import sh.haven.core.mcp.McpError
import sh.haven.core.security.McpLocalTlsManager
import sh.haven.core.tunnel.TunnelManager
import sh.haven.core.tunnel.mutiny.MutinyPeerClient
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Defensive boundary regression suite for the 3rd-party `kimi-k3.1-pro:cloud`
 * Haven 6.0.0 pre-release security audit findings.
 */
class McpV6SecurityAuditTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val xorProtector = object : McpLocalTlsManager.ByteProtector {
        override fun encrypt(plain: ByteArray): ByteArray =
            ByteArray(plain.size) { i -> (plain[i].toInt() xor 0x5A).toByte() }

        override fun decrypt(cipher: ByteArray): ByteArray =
            ByteArray(cipher.size) { i -> (cipher[i].toInt() xor 0x5A).toByte() }
    }

    private fun buildFixture(
        trustLoopback: Boolean = false,
        initialAllowed: Set<String> = emptySet(),
        initialHashes: Map<String, String> = emptyMap(),
    ): Triple<McpServer, AgentConsentManager, Pair<MutableStateFlow<Set<String>>, MutableStateFlow<Map<String, String>>>> {
        val allowedFlow = MutableStateFlow(initialAllowed)
        val hashesFlow = MutableStateFlow(initialHashes)
        val consent = AgentConsentManager().apply { setForegroundActive(true) }
        val prefs = mockk<UserPreferencesRepository>(relaxed = true)
        every { prefs.mcpAllowedClients } returns allowedFlow
        every { prefs.mcpClientTokenHashes } returns hashesFlow
        coEvery { prefs.addMcpAllowedClient(any()) } answers {
            allowedFlow.value = allowedFlow.value + firstArg<String>()
        }
        coEvery { prefs.setMcpClientTokenHash(any(), any()) } answers {
            hashesFlow.value = hashesFlow.value + (firstArg<String>() to secondArg<String>())
        }
        every { prefs.trustLoopbackMcpClients } returns flowOf(trustLoopback)
        every { prefs.mcpWireguardEnabled } returns flowOf(false)
        every { prefs.mcpLanBindEnabled } returns flowOf(false)
        every { prefs.mcpHttpsEnabled } returns flowOf(false)
        every { prefs.mcpAllowNewPairings } returns flowOf(true)
        every { prefs.mcpTunnelAllowedPeers } returns flowOf("")
        every { prefs.mcpTunnelTlsMode } returns flowOf(UserPreferencesRepository.McpTunnelTlsMode.AUTO)

        val server = McpServer(
            context = mockk<Context>(relaxed = true),
            connectionRepository = mockk(relaxed = true),
            portForwardRepository = mockk(relaxed = true),
            sshSessionManager = mockk(relaxed = true),
            sessionManagerRegistry = mockk(relaxed = true),
            reticulumSessionManager = mockk(relaxed = true),
            reticulumForwardServer = mockk(relaxed = true),
            rcloneClient = mockk(relaxed = true),
            mailSessionManager = mockk(relaxed = true),
            sftpStreamServer = mockk(relaxed = true),
            hlsStreamServer = mockk(relaxed = true),
            ffmpegExecutor = mockk(relaxed = true),
            preferencesRepository = prefs,
            terminalFontInstaller = mockk(relaxed = true),
            localSessionManager = mockk(relaxed = true),
            auditRecorder = mockk(relaxed = true),
            consentManager = consent,
            agentUiCommandBus = sh.haven.core.data.agent.AgentUiCommandBus(),
            transportSelector = mockk(relaxed = true),
            workspaceRepository = mockk(relaxed = true),
            workspaceLauncher = mockk(relaxed = true),
            tunnelConfigRepository = mockk(relaxed = true),
            tunnelManager = mockk(relaxed = true),
            terminalSessionRegistry = sh.haven.feature.terminal.agent.TerminalSessionRegistry(),
            portKnocker = mockk(relaxed = true),
            spaSender = mockk(relaxed = true),
            connectionLogRepository = mockk(relaxed = true),
            servedFileTracker = mockk(relaxed = true),
            syncProfileRepository = mockk(relaxed = true),
            mailRuleRepository = mockk(relaxed = true),
            mailWatchManager = mockk(relaxed = true),
            agentActivityHolder = mockk(relaxed = true),
            terminalInputQueue = mockk(relaxed = true),
            prootInstallLogRepository = mockk(relaxed = true),
            sshKeyRepository = mockk(relaxed = true),
            knownHostDao = mockk(relaxed = true),
            stepCaConfigRepository = mockk(relaxed = true),
            totpSecretRepository = mockk(relaxed = true),
            ageIdentityRepository = mockk(relaxed = true),
            desktopSessionRegistry = mockk(relaxed = true),
            aiRouteRegistry = sh.haven.core.openai.AiRouteRegistry(),
            usbBroker = mockk(relaxed = true),
            usbIpServer = mockk(relaxed = true),
            usbRedirServer = mockk(relaxed = true),
            usbDriveVmManager = mockk(relaxed = true),
            umlRecoveryManager = mockk(relaxed = true),
            presentationManager = sh.haven.core.data.agent.AgentPresentationManager(),
            mcpStatusHolder = McpStatusHolder(),
            mcpTunnelManager = mockk(relaxed = true),
            havenUiBridge = mockk(relaxed = true),
            standingPolicyEnforcer = StandingPolicyEnforcer(mockk(relaxed = true)),
            standingPolicyRepository = mockk(relaxed = true),
            mcpLocalTlsManager = McpLocalTlsManager(tempFolder.newFolder("tls-${System.nanoTime()}"), xorProtector),
        )
        server.setTrustLoopbackEnabled(trustLoopback)
        return Triple(server, consent, allowedFlow to hashesFlow)
    }

    private fun initBody(name: String) =
        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","clientInfo":{"name":${JSONObject.quote(name)},"version":"1.0"}}}"""

    private fun listBody() = """{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}"""

    private fun pairRemote(server: McpServer, consent: AgentConsentManager, name: String): McpServer.JsonRpcOutcome {
        var out: McpServer.JsonRpcOutcome? = null
        val done = CountDownLatch(1)
        thread {
            out = server.handleJsonRpc(initBody(name), null, McpOrigin.WIREGUARD, null)
            done.countDown()
        }
        val deadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < deadline) {
            val req = consent.pending.value.firstOrNull()
            if (req != null) {
                runBlocking { consent.respond(req.id, ConsentDecision.ALLOW) }
                break
            }
            Thread.sleep(15)
        }
        assertTrue("Pairing did not complete in time", done.await(3, TimeUnit.SECONDS))
        return checkNotNull(out)
    }

    @Test
    fun loopbackTrustedSessionCannotBeReplayedOnRemoteOriginsOrAfterDisablingLoopbackTrust() {
        val (server, consent, _) = buildFixture(trustLoopback = true)
        // Pair a legitimate remote client named "workstation" first so it is in allowedClients.
        val paired = pairRemote(server, consent, "workstation")
        assertEquals(200, paired.httpStatus)

        // Co-resident app initializes on DEVICE origin with the same name and NO token.
        val localInit = server.handleJsonRpc(initBody("workstation"), null, McpOrigin.DEVICE, null)
        assertEquals(200, localInit.httpStatus)
        val localSid = localInit.responseSessionId
        assertNotNull(localSid)

        // Replaying that loopback-only session on TUNNELED, LAN, or WIREGUARD MUST fail with 404!
        for (remoteOrigin in listOf(McpOrigin.TUNNELED, McpOrigin.LAN, McpOrigin.WIREGUARD)) {
            val replay = server.handleJsonRpc(listBody(), localSid, remoteOrigin, null)
            assertEquals("Loopback session must not authenticate $remoteOrigin", 404, replay.httpStatus)
        }

        // Turning off loopback auto-trust invalidates the loopback-only session on DEVICE too!
        server.setTrustLoopbackEnabled(false)
        val afterDisable = server.handleJsonRpc(listBody(), localSid, McpOrigin.DEVICE, null)
        assertEquals("Loopback session must not outlive trustLoopback=false", 404, afterDisable.httpStatus)
    }

    @Test
    fun expiredAndRotatedRemoteSessionsAreRejected() {
        val (server, consent, _) = buildFixture(trustLoopback = false)
        var now = 1_800_000_000_000L
        server.clockMillis = { now }

        val firstPair = pairRemote(server, consent, "workstation")
        val sid1 = checkNotNull(firstPair.responseSessionId)
        assertEquals(200, server.handleJsonRpc(listBody(), sid1, McpOrigin.WIREGUARD, null).httpStatus)

        // Re-pairing the same client name mints a new token and MUST invalidate sid1!
        val secondPair = pairRemote(server, consent, "workstation")
        val sid2 = checkNotNull(secondPair.responseSessionId)
        assertEquals(
            "Old session must be invalidated after same-name re-pairing",
            404,
            server.handleJsonRpc(listBody(), sid1, McpOrigin.WIREGUARD, null).httpStatus,
        )
        assertEquals(200, server.handleJsonRpc(listBody(), sid2, McpOrigin.WIREGUARD, null).httpStatus)

        // Advancing clock past SESSION_TTL_MS must reject sid2 on lookup without another initialize!
        now += SESSION_TTL_MS + 1L
        assertEquals(
            "Expired session must return 404 on lookup",
            404,
            server.handleJsonRpc(listBody(), sid2, McpOrigin.WIREGUARD, null).httpStatus,
        )
    }

    @Test
    fun oversizedAndControlCharClientNamesAreRejectedAndSessionMapIsBounded() {
        val (server, _, _) = buildFixture(trustLoopback = true)
        val tooLong = server.handleJsonRpc(initBody("x".repeat(129)), null, McpOrigin.DEVICE, null)
        assertTrue("Expected -32602 for 129-char clientName: ${tooLong.body}", "-32602" in tooLong.body)

        val ctrlChar = server.handleJsonRpc(initBody("bad\nclient"), null, McpOrigin.DEVICE, null)
        assertTrue("Expected -32602 for control char clientName: ${ctrlChar.body}", "-32602" in ctrlChar.body)

        repeat(400) { i ->
            server.handleJsonRpc(initBody("client-$i"), null, McpOrigin.DEVICE, null)
        }
        val sessionsField = McpServer::class.java.getDeclaredField("sessions").apply { isAccessible = true }
        val map = sessionsField.get(server) as Map<*, *>
        assertTrue("Session map size (${map.size}) must stay bounded <= 256", map.size <= 256)
    }

    @Test
    fun mixedValidAndInvalidAllowlistFailsClosedAndZoneIdIsRfc6874Encoded() {
        val mixed = McpIpAllowlist.parse("10.0.0.0/8, 2001:db8::/999")
        assertFalse("Mixed valid/invalid allowlist must fail closed", mixed.allows("10.1.2.3"))

        assertEquals(
            "http://[fe80::1%25wg0]:8730/mcp",
            formatMcpEndpointUrl("http", "fe80::1%wg0", 8730),
        )
    }

    @Test
    fun mutinyPeerToolProviderRejectsUnsafeMuxNamesKindsModesAndHosts() {
        val repo = mockk<PairedMutinyPeerRepository>(relaxed = true)
        val client = MutinyPeerClient(repo, mockk<TunnelManager>(relaxed = true))
        val provider = MutinyPeerToolProvider(repo, client, mockk(relaxed = true))
        val handoff = checkNotNull(provider.tools()["handoff_session_to_mutiny"])

        val badCases = listOf(
            JSONObject().put("sessionName", "--force"),
            JSONObject().put("sessionName", "x';id;#"),
            JSONObject().put("sessionName", "safe").put("kind", "bash"),
            JSONObject().put("sessionName", "safe").put("mode", "exec"),
            JSONObject().put("sessionName", "safe").put("host", "-oProxyCommand=id"),
        )
        for (args in badCases) {
            try {
                runBlocking { handoff.handle(args) }
                fail("Expected McpError(-32602) for $args")
            } catch (e: McpError) {
                assertEquals(-32602, e.code)
            }
        }
    }
}
