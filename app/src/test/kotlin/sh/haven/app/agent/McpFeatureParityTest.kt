package sh.haven.app.agent

import android.app.ActivityManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.net.ConnectivityManager
import android.os.PowerManager
import android.view.Display
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.haven.core.data.agent.AgentConsentManager
import sh.haven.core.data.agent.AgentUiCommand
import sh.haven.core.data.agent.AgentUiCommandBus
import sh.haven.core.data.db.entities.TunnelConfig
import sh.haven.core.data.font.TerminalFontInstaller
import sh.haven.core.data.preferences.UserPreferencesRepository
import sh.haven.core.data.repository.ConnectionRepository
import sh.haven.core.data.repository.PortForwardRepository
import sh.haven.core.data.repository.TunnelConfigRepository
import sh.haven.core.ffmpeg.FfmpegExecutor
import sh.haven.core.ffmpeg.HlsStreamServer
import sh.haven.core.local.LocalSessionManager
import sh.haven.core.local.ProotManager
import sh.haven.core.mcp.McpError
import sh.haven.core.rclone.RcloneClient
import sh.haven.core.ssh.SessionManagerRegistry
import sh.haven.core.ssh.SshSessionManager
import sh.haven.core.tunnel.StunnelClientAuthMode
import sh.haven.core.tunnel.StunnelConfigBlob
import sh.haven.core.tunnel.TunnelManager
import sh.haven.feature.sftp.SftpStreamServer
import sh.haven.feature.terminal.agent.TerminalSessionRegistry
import java.util.Base64

/**
 * Unit tests verifying MCP parity for recent Haven features:
 * - #954 stunnel mTLS client certs in `create_tunnel` / `list_tunnels`
 * - #966 `proxy_bypass_rules` in `get_preference` / `set_preference`
 * - #961 / #790 `play_file(inApp=true)`, `open_convert_dialog_with_args(useGuestFfmpeg)`,
 *   and `convert_file(useGuestFfmpeg)`
 * - #984 read-only `suppressedEgressHosts` in `get_pending_consent`
 * - #790 read-only `externalDisplays` in `get_device_state`
 */
class McpFeatureParityTest {

    private fun newTools(
        context: Context = mockk(relaxed = true),
        preferencesRepository: UserPreferencesRepository = mockk(relaxed = true),
        tunnelConfigRepository: TunnelConfigRepository = mockk(relaxed = true),
        agentUiCommandBus: AgentUiCommandBus = AgentUiCommandBus(),
        localSessionManager: LocalSessionManager = mockk(relaxed = true),
        ffmpegExecutor: FfmpegExecutor = mockk(relaxed = true),
        agentConsentManager: AgentConsentManager = AgentConsentManager(),
    ): McpTools {
        val connRepo = mockk<ConnectionRepository>(relaxed = true).also {
            coEvery { it.isMcpEnabled(any()) } returns true
        }
        return McpTools(
        context = context,
        connectionRepository = connRepo,
        portForwardRepository = mockk<PortForwardRepository>(relaxed = true),
        sshSessionManager = mockk<SshSessionManager>(relaxed = true),
        sessionManagerRegistry = mockk<SessionManagerRegistry>(relaxed = true),
        rcloneClient = mockk<RcloneClient>(relaxed = true),
        mailSessionManager = mockk(relaxed = true),
        sftpStreamServer = mockk<SftpStreamServer>(relaxed = true),
        hlsStreamServer = mockk<HlsStreamServer>(relaxed = true),
        ffmpegExecutor = ffmpegExecutor,
        preferencesRepository = preferencesRepository,
        terminalFontInstaller = mockk<TerminalFontInstaller>(relaxed = true),
        localSessionManager = localSessionManager,
        agentUiCommandBus = agentUiCommandBus,
        transportSelector = mockk(relaxed = true),
        workspaceRepository = mockk(relaxed = true),
        workspaceLauncher = mockk(relaxed = true),
        tunnelConfigRepository = tunnelConfigRepository,
        tunnelManager = mockk<TunnelManager>(relaxed = true),
        terminalSessionRegistry = TerminalSessionRegistry(),
        portKnocker = mockk(relaxed = true),
        spaSender = mockk(relaxed = true),
        connectionLogRepository = mockk(relaxed = true),
        servedFileTracker = sh.haven.core.data.agent.ServedFileTracker(),
        syncProfileRepository = mockk(relaxed = true),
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
        usbDriveVmManager = mockk(relaxed = true),
        umlRecoveryManager = mockk(relaxed = true),
        presentationManager = sh.haven.core.data.agent.AgentPresentationManager(),
        havenUiBridge = mockk(relaxed = true),
        standingPolicyRepository = mockk(relaxed = true),
        mcpTunnelManager = mockk(relaxed = true),
        mcpStatusHolder = mockk(relaxed = true),
        reticulumSessionManager = mockk(relaxed = true),
        reticulumForwardServer = mockk(relaxed = true),
        mailRuleRepository = mockk(relaxed = true),
        mailWatchManager = mockk(relaxed = true),
        agentActivityHolder = mockk(relaxed = true),
        agentConsentManager = agentConsentManager,
    )
    }

    @Test
    fun `create_tunnel stunnel supports KEYCHAIN and PKCS12 mTLS without leaking secrets in list_tunnels`() = runTest {
        val saved = mutableListOf<TunnelConfig>()
        val repo = mockk<TunnelConfigRepository>()
        coEvery { repo.save(any()) } answers {
            saved += firstArg<TunnelConfig>()
        }
        coEvery { repo.getAll() } answers { saved.toList() }

        val tools = newTools(tunnelConfigRepository = repo)

        // KEYCHAIN mTLS
        tools.call(
            "create_tunnel",
            JSONObject()
                .put("label", "corp-mtls-kc")
                .put("type", "STUNNEL")
                .put("stunnelServer", "tls.corp.example:443")
                .put("stunnelClientAuthMode", "KEYCHAIN")
                .put("stunnelClientKeyChainAlias", "corp-client-ecdsa"),
        )
        // PKCS12 mTLS
        val p12B64 = Base64.getEncoder().encodeToString(byteArrayOf(0x30, 0x03, 0x02, 0x01, 0x03))
        tools.call(
            "create_tunnel",
            JSONObject()
                .put("label", "corp-mtls-p12")
                .put("type", "STUNNEL")
                .put("stunnelServer", "tls2.corp.example:8443")
                .put("stunnelClientAuthMode", "PKCS12")
                .put("stunnelClientP12Base64", p12B64)
                .put("stunnelClientP12Password", "super-secret-pass"),
        )

        assertEquals(2, saved.size)
        val kcBlob = StunnelConfigBlob.parse(saved[0].configText)!!
        assertEquals(StunnelClientAuthMode.KEYCHAIN, kcBlob.clientAuthMode)
        assertEquals("corp-client-ecdsa", kcBlob.clientKeyChainAlias)

        val p12Blob = StunnelConfigBlob.parse(saved[1].configText)!!
        assertEquals(StunnelClientAuthMode.PKCS12, p12Blob.clientAuthMode)
        assertEquals(p12B64, p12Blob.clientP12Base64)
        assertEquals("super-secret-pass", p12Blob.clientP12Password)

        // list_tunnels exposes non-secret mode & alias, never p12 bytes or password
        val listed = tools.call("list_tunnels", JSONObject())
        val rawText = listed.toString()
        assertFalse("p12 secret password must not leak", rawText.contains("super-secret-pass"))
        assertFalse("p12 base64 bytes must not leak", rawText.contains(p12B64))
        val tunnels = listed.getJSONArray("tunnels")
        assertEquals("KEYCHAIN", tunnels.getJSONObject(0).getString("clientAuthMode"))
        assertEquals("corp-client-ecdsa", tunnels.getJSONObject(0).getString("clientKeyChainAlias"))
        assertEquals("PKCS12", tunnels.getJSONObject(1).getString("clientAuthMode"))
        assertFalse(tunnels.getJSONObject(1).has("clientKeyChainAlias"))
    }

    @Test
    fun `create_tunnel stunnel rejects invalid mTLS arguments`() = runTest {
        val tools = newTools()
        try {
            tools.call(
                "create_tunnel",
                JSONObject()
                    .put("label", "bad-kc")
                    .put("type", "STUNNEL")
                    .put("stunnelServer", "tls.corp.example:443")
                    .put("stunnelClientAuthMode", "KEYCHAIN"),
            )
            error("Expected failure when stunnelClientKeyChainAlias is missing")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("stunnelClientKeyChainAlias"))
        }

        try {
            tools.call(
                "create_tunnel",
                JSONObject()
                    .put("label", "bad-p12")
                    .put("type", "STUNNEL")
                    .put("stunnelServer", "tls.corp.example:443")
                    .put("stunnelClientAuthMode", "PKCS12")
                    .put("stunnelClientP12Base64", "!!!not-base64!!!"),
            )
            error("Expected failure on invalid base64")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("base64"))
        }
    }

    @Test
    fun `get_preference and set_preference support proxy_bypass_rules`() = runTest {
        val rulesFlow = MutableStateFlow("10.0.0.0/8\n*.local")
        val prefs = mockk<UserPreferencesRepository>(relaxed = true)
        every { prefs.proxyBypassRules } returns rulesFlow
        val captured = slot<String>()
        coEvery { prefs.setProxyBypassRules(capture(captured)) } answers {
            rulesFlow.value = captured.captured
        }

        val tools = newTools(preferencesRepository = prefs)
        val initial = tools.call("get_preference", JSONObject().put("key", "proxy_bypass_rules"))
        assertEquals("10.0.0.0/8\n*.local", initial.getString("value"))

        tools.call(
            "set_preference",
            JSONObject()
                .put("key", "proxy_bypass_rules")
                .put("value", "127.0.0.1:5354\n192.168.0.0/16"),
        )
        coVerify { prefs.setProxyBypassRules("127.0.0.1:5354\n192.168.0.0/16") }
        val updated = tools.call("get_preference", JSONObject().put("key", "proxy_bypass_rules"))
        assertEquals("127.0.0.1:5354\n192.168.0.0/16", updated.getString("value"))
    }

    @Test
    fun `play_file with inApp=true latches PlayVideoInApp on AgentUiCommandBus`() = runTest {
        val bus = AgentUiCommandBus()
        val tools = newTools(agentUiCommandBus = bus)

        val out = tools.call(
            "play_file",
            JSONObject()
                .put("url", "http://127.0.0.1:41234/tok/movie.mkv")
                .put("inApp", true)
                .put("fileName", "movie.mkv"),
        )
        assertTrue(out.getBoolean("inApp"))
        assertEquals("http://127.0.0.1:41234/tok/movie.mkv", out.getString("url"))
        assertEquals("movie.mkv", out.getString("fileName"))

        val pending = bus.takePendingSftpCommand() as? AgentUiCommand.PlayVideoInApp
        assertNotNull(pending)
        assertEquals("http://127.0.0.1:41234/tok/movie.mkv", pending!!.url)
        assertEquals("movie.mkv", pending.fileName)
    }

    @Test
    fun `open_convert_dialog_with_args threads useGuestFfmpeg and convert_file rejects missing guest ffmpeg`() = runTest {
        val bus = AgentUiCommandBus()
        val pm = mockk<ProotManager>(relaxed = true)
        every { pm.isRootfsInstalled } returns false
        val lsm = mockk<LocalSessionManager>(relaxed = true)
        every { lsm.prootManager } returns pm

        val tools = newTools(agentUiCommandBus = bus, localSessionManager = lsm)

        val staged = tools.call(
            "open_convert_dialog_with_args",
            JSONObject()
                .put("profileId", "local")
                .put("sourcePath", "/sdcard/Download/clip.mp4")
                .put("container", "mkv")
                .put("useGuestFfmpeg", true),
        )
        assertTrue(staged.getBoolean("useGuestFfmpeg"))
        val cmd = bus.takePendingSftpCommand() as? AgentUiCommand.OpenConvertDialog
        assertNotNull(cmd)
        assertEquals(true, cmd!!.useGuestFfmpeg)

        try {
            tools.call(
                "convert_file",
                JSONObject()
                    .put("sourceUrl", "http://127.0.0.1:8080/tok/clip.mp4")
                    .put("container", "mp4")
                    .put("useGuestFfmpeg", true),
            )
            error("Expected McpError when guest ffmpeg is not installed")
        } catch (e: McpError) {
            assertEquals(-32603, e.code)
            assertTrue(e.message!!.contains("Guest Linux ffmpeg"))
        }
    }

    @Test
    fun `get_pending_consent includes read-only suppressedEgressHosts when non-empty`() = runTest {
        val consent = AgentConsentManager()
        val suppressedField = AgentConsentManager::class.java.getDeclaredField("_egressSuppressedCounts")
        suppressedField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val flow = suppressedField.get(consent) as MutableStateFlow<Map<String, Int>>
        flow.value = mapOf("noisy.example" to 4)

        val tools = newTools(agentConsentManager = consent)
        val out = tools.call("get_pending_consent", JSONObject())
        assertFalse(out.getBoolean("pending"))
        assertEquals(4, out.getJSONObject("suppressedEgressHosts").getInt("noisy.example"))
    }

    @Test
    fun `get_device_state reports attached external presentation displays`() = runTest {
        val display = mockk<Display>(relaxed = true)
        every { display.displayId } returns 2
        every { display.name } returns "HDMI-1"
        every { display.mode } returns null

        val dm = mockk<DisplayManager>()
        every { dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION) } returns arrayOf(display)

        val ctx = mockk<Context>(relaxed = true)
        every { ctx.packageName } returns "sh.haven.app"
        every { ctx.registerReceiver(null, any()) } returns null
        every { ctx.getSystemService(Context.DISPLAY_SERVICE) } returns dm
        every { ctx.getSystemService(Context.ACTIVITY_SERVICE) } returns mockk<ActivityManager>(relaxed = true)
        every { ctx.getSystemService(Context.CONNECTIVITY_SERVICE) } returns mockk<ConnectivityManager>(relaxed = true)
        every { ctx.getSystemService(Context.POWER_SERVICE) } returns mockk<PowerManager>(relaxed = true)

        val provider = SensesToolProvider(context = ctx, shizukuGrant = { null })
        val ext = provider.externalDisplaysState()
        assertTrue(ext.getBoolean("connected"))
        assertEquals(1, ext.getInt("count"))
        assertEquals(2, ext.getJSONArray("displays").getJSONObject(0).getInt("displayId"))
        assertEquals("HDMI-1", ext.getJSONArray("displays").getJSONObject(0).getString("name"))
    }

    @Test
    fun `list_oci_containers and manage_oci_container expose OCI container lifecycle and logs`() = runTest {
        val spec = sh.haven.core.local.OciContainerSpec(
            id = "c-nginx-1",
            name = "nginx-web",
            distroId = "oci-nginx-alpine",
            imageRef = "docker.io/library/nginx:alpine",
            command = "nginx -g 'daemon off;'",
            workdir = "/usr/share/nginx/html",
            composeProject = "demo",
            composeService = "web",
            ports = listOf(sh.haven.core.local.proot.ComposePortMapping("127.0.0.1", 2080, 80)),
        )
        val runningStatus = sh.haven.core.local.OciContainerStatus(
            spec = spec,
            state = sh.haven.core.local.OciContainerState.RUNNING,
        )
        val stoppedStatus = runningStatus.copy(state = sh.haven.core.local.OciContainerState.STOPPED)
        val stateFlow = MutableStateFlow(mapOf(spec.id to runningStatus))

        val ociMgr = mockk<sh.haven.core.local.OciContainerManager>(relaxed = true)
        every { ociMgr.containers } returns stateFlow
        every { ociMgr.resolveContainer("c-nginx-1") } answers { stateFlow.value["c-nginx-1"] }
        every { ociMgr.resolveContainer("nginx-web") } answers { stateFlow.value["c-nginx-1"] }
        every { ociMgr.readLogs("c-nginx-1", any()) } returns listOf("127.0.0.1 - GET / 200")
        every { ociMgr.listContainerProcesses("c-nginx-1", any(), any()) } returns listOf(
            sh.haven.core.local.OciContainerProcess(pid = 4200, ppid = 1, state = "S", command = "nginx: worker"),
        )
        every {
            ociMgr.createContainerFromDistro(
                "oci-nginx-alpine",
                "nginx-web",
                "nginx -g 'daemon off;'",
                listOf(sh.haven.core.local.proot.ComposePortMapping(published = 2080, target = 80)),
                true,
            )
        } returns runningStatus
        every { ociMgr.stopContainer("c-nginx-1", forceKill = false) } answers {
            stateFlow.value = mapOf(spec.id to stoppedStatus)
        }
        every { ociMgr.startContainer("c-nginx-1") } answers {
            stateFlow.value = mapOf(spec.id to runningStatus)
            runningStatus
        }
        every { ociMgr.removeContainer("c-nginx-1", force = true) } answers {
            stateFlow.value = emptyMap()
            true
        }

        val pm = mockk<ProotManager>(relaxed = true)
        every { pm.activeDistroId } returns "oci-nginx-alpine"
        every { pm.ociContainerManager } returns ociMgr
        val lsm = mockk<LocalSessionManager>(relaxed = true)
        every { lsm.prootManager } returns pm

        val tools = newTools(localSessionManager = lsm)

        val listed = tools.call(
            "list_oci_containers",
            JSONObject()
                .put("composeProject", "demo")
                .put("includeLogs", true)
                .put("tailLines", 20)
                .put("includeProcesses", true),
        )
        assertEquals(1, listed.getInt("count"))
        val first = listed.getJSONArray("containers").getJSONObject(0)
        assertEquals("nginx-web", first.getString("name"))
        assertEquals("RUNNING", first.getString("state"))
        assertEquals("127.0.0.1 - GET / 200", first.getJSONArray("logs").getString(0))
        assertEquals(4200, first.getJSONArray("processes").getJSONObject(0).getInt("pid"))

        val created = tools.call(
            "manage_oci_container",
            JSONObject()
                .put("action", "run")
                .put("name", "nginx-web")
                .put("command", "nginx -g 'daemon off;'")
                .put("ports", "2080:80"),
        )
        assertEquals("run", created.getString("action"))
        assertEquals("RUNNING", created.getJSONObject("container").getString("state"))

        val stopped = tools.call(
            "manage_oci_container",
            JSONObject().put("action", "stop").put("id", "nginx-web"),
        )
        assertEquals("STOPPED", stopped.getJSONObject("container").getString("state"))

        val restarted = tools.call(
            "manage_oci_container",
            JSONObject().put("action", "restart").put("id", "c-nginx-1"),
        )
        assertEquals("RUNNING", restarted.getJSONObject("container").getString("state"))

        val removed = tools.call(
            "manage_oci_container",
            JSONObject().put("action", "remove").put("id", "c-nginx-1"),
        )
        assertTrue(removed.getBoolean("removed"))
    }
}
