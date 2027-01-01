package sh.haven.feature.connections

import android.content.Context
import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertSame
import sh.haven.core.data.db.entities.ConnectionProfile
import sh.haven.core.data.db.entities.SshKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import sh.haven.core.data.preferences.UserPreferencesRepository
import sh.haven.core.data.repository.ConnectionRepository
import sh.haven.core.spa.SpaSender
import sh.haven.core.spa.SpaResult
import sh.haven.core.data.repository.ConnectionLogRepository
import sh.haven.core.data.db.entities.ConnectionLog
import org.junit.Assert.assertNotNull
import sh.haven.core.data.repository.PortForwardRepository
import sh.haven.core.data.repository.DecryptedKeys
import sh.haven.core.data.repository.KeyMaterial
import sh.haven.core.data.repository.KeyUnlockDeclinedException
import sh.haven.core.data.repository.SshKeyRepository
import sh.haven.core.ssh.ConnectionConfig
import sh.haven.core.et.EtSessionManager
import sh.haven.core.fido.FidoAuthenticator
import sh.haven.core.local.DesktopManager
import sh.haven.core.local.LocalSessionManager
import sh.haven.core.local.ProotManager
import sh.haven.core.mail.MailSessionManager
import sh.haven.core.mosh.MoshSessionManager
import sh.haven.core.reticulum.ReticulumTransport
import sh.haven.core.reticulum.ReticulumSessionManager
import sh.haven.core.smb.SmbSessionManager
import sh.haven.core.ssh.HostKeyVerifier
import sh.haven.core.ssh.SessionManagerRegistry
import sh.haven.core.ssh.SshSessionManager
import sh.haven.core.ssh.Transport
import sh.haven.core.ssh.TransportSessionManager

/**
 * A registry entry that only knows how to disconnect — enough for the
 * disconnect/delete paths under test, and the same shape as the real bindings
 * for transports with no live session list.
 */
private fun disconnectable(t: Transport, onDisconnect: (String) -> Unit) =
    object : TransportSessionManager {
        override val transport = t
        override fun removeAllSessionsForProfile(profileId: String) = onDisconnect(profileId)
    }

/**
 * Tests that disconnect() and deleteConnection() clean up ALL session manager types.
 * Regression tests for the bug where local and SMB sessions survived disconnect/delete.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionsViewModelSessionTest {

    private val testDispatcher = StandardTestDispatcher()

    private lateinit var appContext: Context
    private val connectionLogRepository: ConnectionLogRepository = mockk(relaxed = true)
    private val spaSender: SpaSender = mockk(relaxed = true)
    private lateinit var repository: ConnectionRepository
    private lateinit var portForwardRepository: PortForwardRepository
    private lateinit var sshSessionManager: SshSessionManager
    private lateinit var reticulumSessionManager: ReticulumSessionManager
    private lateinit var moshSessionManager: MoshSessionManager
    private lateinit var etSessionManager: EtSessionManager
    private lateinit var smbSessionManager: SmbSessionManager
    private lateinit var localSessionManager: LocalSessionManager
    private lateinit var mailSessionManager: MailSessionManager
    private lateinit var rcloneSessionManager: sh.haven.core.rclone.RcloneSessionManager
    private lateinit var rcloneClient: sh.haven.core.rclone.RcloneClient
    private lateinit var openAiSessionManager: sh.haven.core.openai.OpenAiSessionManager
    private val openAiSessions = MutableStateFlow<Map<String, sh.haven.core.openai.OpenAiSessionManager.SessionState>>(emptyMap())
    private lateinit var prootManager: ProotManager
    private lateinit var desktopManager: DesktopManager
    private lateinit var sessionManagerRegistry: SessionManagerRegistry
    private lateinit var sshKeyRepository: SshKeyRepository
    private lateinit var preferencesRepository: UserPreferencesRepository
    // Field (not just a constructor argument): the pinned-chip-key test
    // scripts ensureFresh on it — a relaxed default would return a relaxed
    // SshKey and break the row the test means to resolve.
    private lateinit var certRenewalGate: sh.haven.core.stepca.CertRenewalGate
    private lateinit var desktopSessionRegistry: sh.haven.core.data.desktop.DesktopSessionRegistry
    private lateinit var biometricGate: sh.haven.core.data.keystore.BiometricGate
    private lateinit var stunnelProfileSessionManager: sh.haven.core.tunnel.StunnelProfileSessionManager
    private val tunnelResolver: sh.haven.core.tunnel.TunnelResolver = mockk(relaxed = true)
    private lateinit var viewModel: ConnectionsViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)

        appContext = mockk(relaxed = true)
        desktopSessionRegistry = sh.haven.core.data.desktop.DesktopSessionRegistry()
        biometricGate = mockk(relaxed = true)
        stunnelProfileSessionManager = mockk(relaxed = true) {
            every { sessions } returns MutableStateFlow(emptyMap())
        }
        repository = mockk(relaxed = true) {
            every { observeAll() } returns flowOf(emptyList())
        }
        portForwardRepository = mockk(relaxed = true)
        sshSessionManager = mockk(relaxed = true) {
            every { sessions } returns MutableStateFlow(emptyMap())
            every { hasActiveSessions } returns false
        }
        reticulumSessionManager = mockk(relaxed = true) {
            every { sessions } returns MutableStateFlow(emptyMap())
            every { activeSessions } returns emptyList()
        }
        moshSessionManager = mockk(relaxed = true) {
            every { sessions } returns MutableStateFlow(emptyMap())
            every { activeSessions } returns emptyList()
        }
        etSessionManager = mockk(relaxed = true) {
            every { sessions } returns MutableStateFlow(emptyMap())
            every { activeSessions } returns emptyList()
        }
        smbSessionManager = mockk(relaxed = true) {
            every { sessions } returns MutableStateFlow(emptyMap())
        }
        prootManager = mockk(relaxed = true)
        desktopManager = mockk(relaxed = true) {
            every { desktops } returns MutableStateFlow(emptyMap())
        }
        localSessionManager = mockk(relaxed = true) {
            every { sessions } returns MutableStateFlow(emptyMap())
            every { activeSessions } returns emptyList()
            every { prootManager } returns this@ConnectionsViewModelSessionTest.prootManager
            every { desktopManager } returns this@ConnectionsViewModelSessionTest.desktopManager
        }
        mailSessionManager = mockk(relaxed = true) {
            every { sessions } returns MutableStateFlow(emptyMap())
        }
        rcloneSessionManager = mockk(relaxed = true) {
            every { sessions } returns MutableStateFlow(emptyMap())
        }
        openAiSessionManager = mockk(relaxed = true) {
            every { sessions } returns openAiSessions
            every { activeSessions } returns emptyList()
        }
        // Since #510 the registry takes contributed transports rather than
        // naming each manager, so the bindings that :app provides in
        // TransportSessionManagerModule are stood up here as thin fakes that
        // delegate to the same mocks — which is what keeps the disconnect
        // assertions below testing real behaviour.
        sessionManagerRegistry = SessionManagerRegistry(
            transports = setOf(
                disconnectable(Transport.SSH) { sshSessionManager.removeAllSessionsForProfile(it) },
                disconnectable(Transport.RETICULUM) { reticulumSessionManager.removeAllSessionsForProfile(it) },
                disconnectable(Transport.MOSH) { moshSessionManager.removeAllSessionsForProfile(it) },
                disconnectable(Transport.ET) { etSessionManager.removeAllSessionsForProfile(it) },
                disconnectable(Transport.SMB) { smbSessionManager.removeAllSessionsForProfile(it) },
                disconnectable(Transport.LOCAL) { localSessionManager.removeAllSessionsForProfile(it) },
                disconnectable(Transport.RDP) { desktopSessionRegistry.close(it) },
                disconnectable(Transport.MAIL) { mailSessionManager.removeAllSessionsForProfile(it) },
                disconnectable(Transport.RCLONE) { rcloneSessionManager.removeAllSessionsForProfile(it) },
                // OPENAI was missing from this set, so disconnect left the chat
                // session CONNECTED forever (the same #363 shape as rclone).
                disconnectable(Transport.OPENAI) { openAiSessionManager.removeAllSessionsForProfile(it) },
                // The three serial transports were anonymous mocks here before
                // and nothing asserts them; they stay no-ops.
                disconnectable(Transport.BTSERIAL) {},
                disconnectable(Transport.BLESERIAL) {},
                disconnectable(Transport.USBSERIAL) {},
            ),
            keepAlives = emptySet(),
        )

        sshKeyRepository = mockk(relaxed = true) {
            every { observeAll() } returns flowOf(emptyList())
        }

        certRenewalGate = mockk(relaxed = true) {
            every { renewing } returns kotlinx.coroutines.flow.MutableStateFlow(null)
            // Default pass-through: none of these tests renews anything, and a
            // relaxed ensureFresh would return a proxy row that derails the
            // hardwareAlias branch (same trap as pinnedSoftwareKey).
            coEvery { ensureFresh(any(), any(), any()) } answers { firstArg<SshKey>() }
        }

        preferencesRepository = mockk(relaxed = true) {
            every { sessionManager } returns flowOf(mockk(relaxed = true) {
                every { label } returns "None"
            })
            // connectSsh reads both of these with .first(); a relaxed Flow
            // mock never emits, so the connect would hang instead of failing.
            every { verboseLoggingEnabled } returns flowOf(false)
            every { sessionCommandOverride } returns flowOf(null)
        }

        rcloneClient = mockk(relaxed = true)
        viewModel = buildViewModel()
    }

    private fun buildViewModel(): ConnectionsViewModel = ConnectionsViewModel(
            appContext = appContext,
            repository = repository,
            portForwardRepository = portForwardRepository,
            sshSessionManager = sshSessionManager,
            // Relaxed: looksLikeBackgroundRestriction() returns false, so the
            // #495 attribution path stays quiet and these tests keep asserting
            // ordinary session behaviour.
            backgroundDisconnectDetector = mockk(relaxed = true),
            sshSessionAttacher = mockk(relaxed = true),
            reticulumSessionManager = reticulumSessionManager,
            moshSessionManager = moshSessionManager,
            etSessionManager = etSessionManager,
            btSerialSessionManager = mockk(relaxed = true) {
                // init's link-drop observer collects this StateFlow; a bare relaxed
                // mock returns a relaxed `collect` (declared Nothing) → KotlinNothingValueException.
                every { sessions } returns kotlinx.coroutines.flow.MutableStateFlow(emptyMap())
            },
            bleSerialSessionManager = mockk(relaxed = true) {
                every { sessions } returns kotlinx.coroutines.flow.MutableStateFlow(emptyMap())
            },
            usbSerialSessionManager = mockk(relaxed = true) {
                every { sessions } returns kotlinx.coroutines.flow.MutableStateFlow(emptyMap())
            },
            telnetSessionManager = mockk(relaxed = true) {
                every { sessions } returns kotlinx.coroutines.flow.MutableStateFlow(emptyMap())
            },
            usbBroker = mockk(relaxed = true),
            reticulumTransport = mockk(relaxed = true) {
                every { discoveredDestinations } returns kotlinx.coroutines.flow.MutableStateFlow(emptyList())
            },
            reticulumForwardServer = mockk(relaxed = true),
            smbSessionManager = smbSessionManager,
            rcloneSessionManager = rcloneSessionManager,
            rcloneClient = rcloneClient,
            fidoAuthenticator = mockk(relaxed = true),
            keystoreSshKeySigner = mockk(relaxed = true),
            localSessionManager = localSessionManager,
            umlGuestManager = mockk(relaxed = true) {
                every { sessions } returns kotlinx.coroutines.flow.MutableStateFlow(emptyMap())
            },
            mailSessionManager = mailSessionManager,
            sessionManagerRegistry = sessionManagerRegistry,
            sshKeyRepository = sshKeyRepository,
            totpSecretRepository = mockk(relaxed = true) {
                every { observeAll() } returns flowOf(emptyList())
            },
            preferencesRepository = preferencesRepository,
            connectionGroupDao = mockk(relaxed = true) {
                every { observeAll() } returns flowOf(emptyList())
            },
            sshIdentityRepository = mockk(relaxed = true) {
                every { observeAll() } returns flowOf(emptyList())
                // No identity assigned in these tests: applyTo is a pass-through
                // so the connect path sees the profile's inline credentials.
                coEvery { applyTo(any()) } answers { firstArg() }
            },
            hostKeyVerifier = mockk(relaxed = true),
            connectionLogRepository = connectionLogRepository,
            tunnelResolver = tunnelResolver,
            portKnocker = mockk(relaxed = true),
            spaSender = spaSender,
            tunnelConfigRepository = mockk(relaxed = true) {
                every { observeAll() } returns flowOf(emptyList())
            },
            certRenewalGate = certRenewalGate,
            desktopSessionRegistry = desktopSessionRegistry,
            agentUiCommandBus = mockk(relaxed = true) {
                every { commands } returns kotlinx.coroutines.flow.MutableSharedFlow()
            },
            agentActivityHolder = mockk(relaxed = true) {
                every { activeProfiles } returns MutableStateFlow(emptyMap())
            },
            userMessageBus = sh.haven.core.data.message.UserMessageBus(),
            hostRediscovery = mockk(relaxed = true) {
                coEvery { rediscover(any()) } returns null
            },
            usbipForwarder = mockk(relaxed = true),
            biometricGate = biometricGate,
            pendingAuthPromptHolder = mockk(relaxed = true),
            sessionSelectionHolder = mockk(relaxed = true),
            openAiSessionManager = openAiSessionManager,
            aiRouteRegistry = sh.haven.core.openai.AiRouteRegistry(),
            connectionPreflight = mockk(relaxed = true) {
                coEvery { beforeConnect(any()) } answers {
                    sh.haven.core.data.repository.ConnectionPreflight.Result.Proceed(firstArg())
                }
            },
            stunnelProfileSessionManager = stunnelProfileSessionManager,
        )

    @After
    fun tearDown() {
        // Cancel viewModelScope and drain any in-flight withContext(Dispatchers.IO)
        // continuations before unsetting Dispatchers.Main; otherwise an IO worker
        // finishing after resetMain() calls TestMainDispatcher.isDispatchNeeded()
        // and fails the next test with UncaughtExceptionsBeforeTest.
        val scopeJob = viewModel.viewModelScope.coroutineContext[kotlinx.coroutines.Job]
        scopeJob?.cancel()
        val deadlineNs = System.nanoTime() + 1_000_000_000L
        while (scopeJob?.children?.any { !it.isCompleted } == true && System.nanoTime() < deadlineNs) {
            testDispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(5)
        }
        testDispatcher.scheduler.advanceUntilIdle()
        Dispatchers.resetMain()
    }

    @Test
    fun `disconnect cleans up all session manager types`() {
        viewModel.disconnect("profile1")

        verify { sshSessionManager.removeAllSessionsForProfile("profile1") }
        verify { reticulumSessionManager.removeAllSessionsForProfile("profile1") }
        verify { moshSessionManager.removeAllSessionsForProfile("profile1") }
        verify { etSessionManager.removeAllSessionsForProfile("profile1") }
        verify { smbSessionManager.removeAllSessionsForProfile("profile1") }
        verify { localSessionManager.removeAllSessionsForProfile("profile1") }
        // #363: rclone was missing from the registry, so disconnect left
        // the storage card CONNECTED forever.
        verify { rcloneSessionManager.removeAllSessionsForProfile("profile1") }
    }

    @Test
    fun `disconnect stops VNC server`() {
        viewModel.disconnect("profile1")

        verify { desktopManager.stopAll() }
    }

    @Test
    fun `disconnect invokes desktopSessionRegistry closeHandle for direct desktop sessions`() {
        var closed = false
        desktopSessionRegistry.registerCloseHandle("vnc-direct") { closed = true }

        viewModel.disconnect("vnc-direct")

        org.junit.Assert.assertTrue("Direct VNC/RDP/SPICE closeHandle must be invoked on disconnect", closed)
    }

    @Test
    fun `deleteConnection cleans up all session manager types`() = runTest {
        viewModel.deleteConnection("profile1")
        testDispatcher.scheduler.advanceUntilIdle()

        verify { sshSessionManager.removeAllSessionsForProfile("profile1") }
        verify { reticulumSessionManager.removeAllSessionsForProfile("profile1") }
        verify { moshSessionManager.removeAllSessionsForProfile("profile1") }
        verify { etSessionManager.removeAllSessionsForProfile("profile1") }
        verify { smbSessionManager.removeAllSessionsForProfile("profile1") }
        verify { localSessionManager.removeAllSessionsForProfile("profile1") }
        verify { rcloneSessionManager.removeAllSessionsForProfile("profile1") }
        verify { openAiSessionManager.removeAllSessionsForProfile("profile1") }
    }

    // A connected OPENAI/chat profile must surface CONNECTED in profileStatuses,
    // otherwise the connections-list row shows no status dot and tapping it falls
    // through to the SSH password prompt instead of opening the chat.
    @Test
    fun `connected openai session surfaces CONNECTED profile status`() = runTest {
        openAiSessions.value = mapOf(
            "s1" to sh.haven.core.openai.OpenAiSessionManager.SessionState(
                sessionId = "s1",
                profileId = "openai1",
                label = "local model",
                status = sh.haven.core.openai.OpenAiSessionManager.SessionState.Status.CONNECTED,
            ),
        )
        backgroundScope.launch { viewModel.profileStatuses.collect { } }
        testDispatcher.scheduler.advanceUntilIdle()

        org.junit.Assert.assertEquals(
            sh.haven.feature.connections.ProfileStatus.CONNECTED,
            viewModel.profileStatuses.value["openai1"],
        )
    }

    @Test
    fun `deleteConnection stops VNC server and deletes from repository`() = runTest {
        viewModel.deleteConnection("profile1")
        testDispatcher.scheduler.advanceUntilIdle()

        verify { desktopManager.stopAll() }
        coVerify { repository.delete("profile1") }
    }

    @Test
    fun `deleteConnection removes unshared rclone remote from rclone conf`() = runTest {
        val rcloneProfile = ConnectionProfile(
            id = "rc1",
            label = "My Drive",
            host = "",
            username = "",
            connectionType = "RCLONE",
            rcloneRemoteName = "gdrive",
            rcloneProvider = "drive",
        )
        coEvery { repository.getById("rc1") } returns rcloneProfile
        coEvery { repository.getAll() } returns emptyList()
        every { rcloneClient.listRemotes() } returns listOf("gdrive", "other")

        viewModel.deleteConnection("rc1")
        testDispatcher.scheduler.advanceUntilIdle()

        coVerify { repository.delete("rc1") }
        verify(timeout = 2_000) { rcloneClient.initialize() }
        verify(timeout = 2_000) { rcloneClient.deleteRemote("gdrive") }
    }

    @Test
    fun `deleteConnection preserves rclone remote when shared by another profile`() = runTest {
        val rc1 = ConnectionProfile(
            id = "rc1",
            label = "Drive 1",
            host = "",
            username = "",
            connectionType = "RCLONE",
            rcloneRemoteName = "gdrive",
            rcloneProvider = "drive",
        )
        val rc2 = rc1.copy(id = "rc2", label = "Drive 2")
        coEvery { repository.getById("rc1") } returns rc1
        coEvery { repository.getAll() } returns listOf(rc2)
        every { rcloneClient.listRemotes() } returns listOf("gdrive")

        viewModel.deleteConnection("rc1")
        testDispatcher.scheduler.advanceUntilIdle()

        coVerify { repository.delete("rc1") }
        verify(exactly = 0) { rcloneClient.deleteRemote("gdrive") }
    }

    private fun jumpProfile(authMethods: String) = ConnectionProfile(
        id = "jump", label = "jump", host = "h", username = "u",
        connectionType = "SSH", authMethods = authMethods,
    )

    // #690: a jump profile that routes through a tunnel must have that tunnel
    // applied to the JUMP LEG's dial. The direct path resolves
    // tunnelResolver.havenProxy for its connect; the jump leg used to dial
    // with no proxy, so a tailnet-only jump server failed even though a
    // direct connect to the same profile worked.
    @Test
    fun `a tunnel-routed jump profile dials the jump leg through its tunnel`() = runTest {
        val jumpTunnel = mockk<sh.haven.core.ssh.HavenProxy>()
        val jp = jumpProfile("PASSWORD").copy(sshPassword = "pw", tunnelConfigId = "ts1")
        every { sshSessionManager.getSessionsForProfile("jump") } returns emptyList()
        coEvery { repository.getById("jump") } returns jp
        every { sshSessionManager.registerSession("jump", any(), any(), any()) } returns "jump-sess"
        coEvery { tunnelResolver.havenProxy(jp) } returns jumpTunnel
        val jumpClient = mockk<sh.haven.core.ssh.SshConnection>(relaxed = true)
        coEvery { jumpClient.connect(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns null
        viewModel.jumpClientFactory = { jumpClient }

        val (sessionId, reused) = viewModel.connectJumpHost("jump", password = "")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("jump-sess", sessionId)
        assertFalse("expected a newly opened jump session, not a reuse", reused)
        // The gate: the dial must carry the jump profile's tunnel proxy.
        // Reverting the fix (no proxy= argument) fails this with proxy=null.
        coVerify(exactly = 1) {
            jumpClient.connect(any(), any(), proxy = jumpTunnel, any(), any(), any(), any(), any(), any())
        }
        // And the reconnect path re-resolves it, same contract as the direct path.
        verify { sshSessionManager.setReconnectProxyProvider("jump-sess", any()) }
    }

    @Test
    fun `a jump profile with SPA configured sends its SPA packet before dialing`() = runTest {
        val jp = jumpProfile("PASSWORD").copy(
            host = "router.example",
            sshPassword = "pw",
            spaKey = "0123456789abcdef",
            spaAccessSpec = "tcp/22",
            spaPort = 62201,
        )
        every { sshSessionManager.getSessionsForProfile("jump") } returns emptyList()
        coEvery { repository.getById("jump") } returns jp
        every { sshSessionManager.registerSession("jump", any(), any(), any()) } returns "jump-sess"
        coEvery { spaSender.send(any(), any()) } returns
            SpaResult(packetLen = 152, totalDurationMs = 50, error = null)
        val jumpClient = mockk<sh.haven.core.ssh.SshConnection>(relaxed = true)
        coEvery {
            jumpClient.connect(any(), any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            val preConnect = arg<(suspend () -> Unit)?>(6)
            preConnect?.invoke()
            null
        }
        viewModel.jumpClientFactory = { jumpClient }

        val (sessionId, reused) = viewModel.connectJumpHost("jump", password = "")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("jump-sess", sessionId)
        assertFalse("expected a newly opened jump session, not a reuse", reused)
        coVerify(exactly = 1) {
            spaSender.send(
                "router.example",
                match { it.accessSpec == "tcp/22" && it.spaPort == 62201 },
            )
        }
    }

    private fun skKey() = SshKey(
        label = "yk", keyType = "sk-ssh-ed25519@openssh.com",
        privateKeyBytes = ByteArray(0), publicKeyOpenSsh = "", fingerprintSha256 = "",
    )

    /** Storage convention: empty bytes + non-null hardwareAlias (public-key auth wiring). */
    private fun chipKey(id: String = "chip-1") = SshKey(
        id = id, label = "chip key", keyType = "ecdsa-sha2-nistp256",
        privateKeyBytes = ByteArray(0),
        publicKeyOpenSsh = "ecdsa-sha2-nistp256 AAAACHip comment",
        fingerprintSha256 = "SHA256:chip",
        hardwareAlias = "haven-hw-$id",
        enabledForAuth = true,
    )

    // #286: a FIDO ("Any hardware key") jump host has no saved password and no
    // legacy keyId — connectJumpHost authenticates it via the FIDO authenticator,
    // so the pre-check must NOT shadow that with a password prompt.
    @Test
    fun `FIDO jump host with an sk-key enrolled needs no password prompt`() = runTest {
        every { sshSessionManager.getSessionsForProfile("jump") } returns emptyList()
        coEvery { repository.getById("jump") } returns jumpProfile("ANY_HARDWARE_KEY")
        coEvery { sshKeyRepository.getAllDecryptedDetailed() } returns
            DecryptedKeys(keys = listOf(skKey()), declined = emptyList())

        assertNull(viewModel.jumpHostNeedsPasswordPrompt("jump"))
    }

    // Don't over-suppress: "Any hardware key" with no sk-key enrolled has no
    // usable credential, so the prompt IS the fallback path.
    @Test
    fun `Any-hardware-key jump host with no sk-key prompts for password`() = runTest {
        every { sshSessionManager.getSessionsForProfile("jump") } returns emptyList()
        val jp = jumpProfile("ANY_HARDWARE_KEY")
        coEvery { repository.getById("jump") } returns jp
        coEvery { sshKeyRepository.getAllDecryptedDetailed() } returns
            DecryptedKeys(keys = emptyList(), declined = emptyList())

        assertSame(jp, viewModel.jumpHostNeedsPasswordPrompt("jump"))
    }

    // Password-only jump host with nothing saved → prompt (existing behaviour).
    @Test
    fun `password-only jump host with no saved password prompts`() = runTest {
        every { sshSessionManager.getSessionsForProfile("jump") } returns emptyList()
        val jp = jumpProfile("PASSWORD")
        coEvery { repository.getById("jump") } returns jp
        coEvery { sshKeyRepository.getAllDecryptedDetailed() } returns
            DecryptedKeys(keys = emptyList(), declined = emptyList())

        assertSame(jp, viewModel.jumpHostNeedsPasswordPrompt("jump"))
    }

    // #531: an offer-enabled sk-key is auto-offered like any software key now,
    // so it suppresses the prompt even without an explicit "Any hardware key"
    // spec — same contract as the unencrypted-software-key clause.
    @Test
    fun `enrolled sk-key suppresses jump password prompt without a spec`() = runTest {
        every { sshSessionManager.getSessionsForProfile("jump") } returns emptyList()
        coEvery { repository.getById("jump") } returns jumpProfile("")
        coEvery { sshKeyRepository.getAllDecryptedDetailed() } returns
            DecryptedKeys(keys = listOf(skKey()), declined = emptyList())

        assertNull(viewModel.jumpHostNeedsPasswordPrompt("jump"))
    }

    // The Keys-screen "Offer for connections" toggle must keep its meaning for
    // sk-keys: toggled off, the key is not auto-offered, so the prompt stays.
    @Test
    fun `offer-disabled sk-key does not suppress the jump password prompt`() = runTest {
        every { sshSessionManager.getSessionsForProfile("jump") } returns emptyList()
        val jp = jumpProfile("")
        coEvery { repository.getById("jump") } returns jp
        coEvery { sshKeyRepository.getAllDecryptedDetailed() } returns
            DecryptedKeys(
                keys = listOf(skKey().copy(enabledForAuth = false)),
                declined = emptyList(),
            )

        assertSame(jp, viewModel.jumpHostNeedsPasswordPrompt("jump"))
    }

    // #531 sibling: an offer-enabled security-chip key joins the auto-offer
    // pool via KeystoreSshIdentity (its ceremony is per signature), so it
    // suppresses the password pre-prompt exactly like an sk-key.
    @Test
    fun `enrolled chip key suppresses jump password prompt without a spec`() = runTest {
        every { sshSessionManager.getSessionsForProfile("jump") } returns emptyList()
        coEvery { repository.getById("jump") } returns jumpProfile("")
        coEvery { sshKeyRepository.getAllDecryptedDetailed() } returns
            DecryptedKeys(keys = emptyList(), declined = emptyList(), hardware = listOf(chipKey()))

        assertNull(viewModel.jumpHostNeedsPasswordPrompt("jump"))
    }

    // …and the offer toggle keeps its meaning for chip keys too: disabled, the
    // key never reaches the pool, so the prompt stays the fallback path.
    @Test
    fun `offer-disabled chip key does not suppress the jump password prompt`() = runTest {
        every { sshSessionManager.getSessionsForProfile("jump") } returns emptyList()
        val jp = jumpProfile("")
        coEvery { repository.getById("jump") } returns jp
        coEvery { sshKeyRepository.getAllDecryptedDetailed() } returns DecryptedKeys(
            keys = emptyList(),
            declined = emptyList(),
            hardware = listOf(chipKey().copy(enabledForAuth = false)),
        )

        assertSame(jp, viewModel.jumpHostNeedsPasswordPrompt("jump"))
    }

    // #531: with no password, the auto-offer bundle must contain BOTH the
    // software-key pool and the FIDO pool — an offer-enabled sk-key alone
    // used to fall through to (empty) password auth and never be offered.
    @Test
    fun `resolveAuthMethod offers software and sk-keys together`() = runTest {
        // Auth paths read getAllDecryptedDetailed, not getAllDecrypted, so a
        // declined unlock can stop the connect instead of being dropped (#559).
        coEvery { sshKeyRepository.getAllDecryptedDetailed() } returns DecryptedKeys(
            keys = listOf(
                SshKey(
                    label = "laptop", keyType = "ssh-ed25519",
                    privateKeyBytes = ByteArray(64), publicKeyOpenSsh = "", fingerprintSha256 = "",
                ),
                skKey(),
            ),
            declined = emptyList(),
        )
        val profile = ConnectionProfile(
            id = "p", label = "p", host = "h", username = "u", connectionType = "SSH",
        )

        val auth = viewModel.resolveAuthMethod(profile, password = "")

        val multi = auth as ConnectionConfig.AuthMethod.Multi
        val software = multi.methods.filterIsInstance<ConnectionConfig.AuthMethod.PrivateKeys>().single()
        org.junit.Assert.assertEquals(listOf("laptop"), software.keys.map { it.label })
        val fido = multi.methods.filterIsInstance<ConnectionConfig.AuthMethod.FidoKey>().single()
        org.junit.Assert.assertEquals("yk", fido.keyLabel)
        org.junit.Assert.assertTrue(fido.anyOf)
    }

    // A FIDO-only keystore must still resolve to the FIDO pool, not password.
    @Test
    fun `resolveAuthMethod offers a lone sk-key`() = runTest {
        coEvery { sshKeyRepository.getAllDecryptedDetailed() } returns
            DecryptedKeys(keys = listOf(skKey()), declined = emptyList())
        val profile = ConnectionProfile(
            id = "p", label = "p", host = "h", username = "u", connectionType = "SSH",
        )

        val auth = viewModel.resolveAuthMethod(profile, password = "")

        val fido = auth as ConnectionConfig.AuthMethod.FidoKey
        org.junit.Assert.assertEquals("yk", fido.keyLabel)
    }

    // Security-chip keys join the "any saved key" pool as individual
    // HardwareKey methods, offered AFTER the software bundle so a working
    // software key never triggers the biometric ceremony.
    @Test
    fun `any-key pool offers software keys first then chip keys`() = runTest {
        coEvery { sshKeyRepository.getAllDecryptedDetailed() } returns DecryptedKeys(
            keys = listOf(
                SshKey(
                    label = "laptop", keyType = "ssh-ed25519",
                    privateKeyBytes = ByteArray(64), publicKeyOpenSsh = "", fingerprintSha256 = "",
                ),
            ),
            declined = emptyList(),
            hardware = listOf(chipKey()),
        )
        val profile = ConnectionProfile(
            id = "p", label = "p", host = "h", username = "u", connectionType = "SSH",
        )

        val auth = viewModel.resolveAuthMethod(profile, password = "")

        val multi = auth as ConnectionConfig.AuthMethod.Multi
        org.junit.Assert.assertEquals(2, multi.methods.size)
        assertTrue(multi.methods[0] is ConnectionConfig.AuthMethod.PrivateKeys)
        val chip = multi.methods[1] as ConnectionConfig.AuthMethod.HardwareKey
        org.junit.Assert.assertEquals("haven-hw-chip-1", chip.alias)
        org.junit.Assert.assertEquals("ecdsa-sha2-nistp256 AAAACHip comment", chip.publicKeyOpenSsh)
        org.junit.Assert.assertEquals("chip key", chip.keyLabel)
        org.junit.Assert.assertEquals("SHA256:chip", chip.fingerprintSha256)
    }

    // A chip key alone must resolve to itself, not fall through to password.
    @Test
    fun `any-key pool offers a lone chip key`() = runTest {
        coEvery { sshKeyRepository.getAllDecryptedDetailed() } returns
            DecryptedKeys(keys = emptyList(), declined = emptyList(), hardware = listOf(chipKey()))
        val profile = ConnectionProfile(
            id = "p", label = "p", host = "h", username = "u", connectionType = "SSH",
        )

        val auth = viewModel.resolveAuthMethod(profile, password = "")

        val chip = auth as ConnectionConfig.AuthMethod.HardwareKey
        org.junit.Assert.assertEquals("haven-hw-chip-1", chip.alias)
    }

    // A chip key disabled for auth stays out of the auto-offer pool.
    @Test
    fun `chip key disabled for auth is not offered`() = runTest {
        coEvery { sshKeyRepository.getAllDecryptedDetailed() } returns DecryptedKeys(
            keys = emptyList(),
            declined = emptyList(),
            hardware = listOf(chipKey().copy(enabledForAuth = false)),
        )
        val profile = ConnectionProfile(
            id = "p", label = "p", host = "h", username = "u", connectionType = "SSH",
        )

        val auth = viewModel.resolveAuthMethod(profile, password = "")

        org.junit.Assert.assertTrue(auth is ConnectionConfig.AuthMethod.Password)
    }

    // A profile pinned to a chip key resolves to the HardwareKey method
    // — no fetchKeyMaterial round-trip, cert bytes carried along.
    @Test
    fun `a pinned chip key resolves to the hardware auth method`() = runTest {
        coEvery { sshKeyRepository.getById("k-chip") } returns chipKey("k-chip")
            .copy(certificateBytes = byteArrayOf(1, 2, 3))
        coEvery { sshKeyRepository.getCertificateBytes("k-chip") } returns byteArrayOf(1, 2, 3)

        val auth = viewModel.resolveAuthMethod(keyProfile("k-chip"), password = "")

        val chip = auth as ConnectionConfig.AuthMethod.HardwareKey
        org.junit.Assert.assertEquals("haven-hw-k-chip", chip.alias)
        org.junit.Assert.assertArrayEquals(byteArrayOf(1, 2, 3), chip.certBytes)
        // The biometric gate belongs to the signing ceremony, not the resolve:
        // no keystore fetch may have run for the row.
        io.mockk.coVerify(exactly = 0) { sshKeyRepository.fetchKeyMaterial("k-chip") }
    }

    @Test
    fun `computeAgentIdentities carries certBytes for software keys`() = runTest {
        val certA = byteArrayOf(10, 20, 30)
        val certB = byteArrayOf(40, 50, 60)
        coEvery { sshKeyRepository.getAllDecryptedDetailed() } returns DecryptedKeys(
            keys = listOf(
                SshKey(
                    id = "k-plain",
                    label = "step-plain",
                    keyType = "ssh-ed25519",
                    privateKeyBytes = ByteArray(64),
                    publicKeyOpenSsh = "",
                    fingerprintSha256 = "",
                    isEncrypted = false,
                    certificateBytes = certA,
                ),
                SshKey(
                    id = "k-enc",
                    label = "step-enc",
                    keyType = "ssh-ed25519",
                    privateKeyBytes = "-----BEGIN OPENSSH PRIVATE KEY-----\n".toByteArray(),
                    publicKeyOpenSsh = "",
                    fingerprintSha256 = "",
                    isEncrypted = true,
                    certificateBytes = certB,
                ),
            ),
            declined = emptyList(),
            hardware = emptyList(),
        )
        coEvery { sshKeyRepository.getStoredPassphrase("k-enc") } returns "pw"

        val profile = ConnectionProfile(
            id = "p-agent", label = "p", host = "h", username = "u",
            connectionType = "SSH", forwardAgent = true,
        )
        val result = viewModel.computeAgentIdentities(profile)

        assertEquals(2, result.keys.size)
        org.junit.Assert.assertArrayEquals(certA, result.keys[0].certBytes)
        org.junit.Assert.assertArrayEquals(certB, result.keys[1].certBytes)
    }

    // #559 semantics for chip keys: every refused / invalidated chip ceremony
    // must classify as a key refusal so all connect paths report and stop —
    // anything else (a leaked checked exception, a plain IO error) slides the
    // connect to the next credential, the exact bug #559 fixed.
    @Test
    fun `isKeyRefusal classifies the chip ceremony exceptions`() {
        assertTrue(
            viewModel.isKeyRefusal(
                sh.haven.core.ssh.HardwareKeySignDeclinedException("prompt denied"),
            ),
        )
        assertTrue(
            viewModel.isKeyRefusal(
                sh.haven.core.ssh.HardwareKeyInvalidatedException("re-enrolled"),
            ),
        )
        assertTrue(viewModel.isKeyRefusal(KeyUnlockDeclinedException("denied")))
        assertFalse(viewModel.isKeyRefusal(java.io.IOException("socket reset")))
        assertFalse(viewModel.isKeyRefusal(IllegalStateException("wiring")))
    }

    // --- #557: a pre-connect gate that fails must not be invisible ---------
    //
    // SPA/knock failures are deliberately non-fatal, so the connect proceeds
    // and dies later as an ordinary read timeout against a port nothing
    // opened. Before this, the only trace was a VERBOSE log line — a reporter
    // chasing exactly this saw a connection log holding the hostname and a
    // socket exception, with nothing about the packet that never left.

    private fun spaProfile() = ConnectionProfile(
        id = "spa-profile", label = "spa", host = "example.invalid", username = "u",
        connectionType = "SSH",
        spaKey = "0123456789abcdef",
        spaAccessSpec = "tcp/22",
        spaPort = 62201,
    )

    @Test
    fun `a failed SPA packet is written to the ordinary connection log`() = runTest {
        coEvery { spaSender.send(any(), any()) } returns
            SpaResult(packetLen = 0, totalDurationMs = 5021, error = java.io.IOException("network unreachable"))

        val hook = viewModel.buildKnockHook(spaProfile(), verboseLogger = null)
        assertNotNull(hook)
        hook!!.invoke()

        coVerify {
            connectionLogRepository.logEvent(
                profileId = "spa-profile",
                status = ConnectionLog.Status.FAILED,
                details = match { it != null && it.startsWith("[spa]") && it.contains("failed") },
            )
        }
    }

    // The other half of the property: success stays quiet. A FAILED row per
    // successful connect would be worse than the silence it replaced.
    @Test
    fun `a successful SPA packet writes no connection-log row`() = runTest {
        coEvery { spaSender.send(any(), any()) } returns
            SpaResult(packetLen = 152, totalDurationMs = 1043, error = null)

        viewModel.buildKnockHook(spaProfile(), verboseLogger = null)!!.invoke()

        coVerify(exactly = 0) {
            connectionLogRepository.logEvent(any(), ConnectionLog.Status.FAILED, any(), any(), any())
        }
    }

    // --- #559: a declined key unlock must stop the connect ---------------
    //
    // The report: with a biometric requirement set, pressing back on the
    // prompt still connected. resolveAuthMethod is the last thing that runs
    // before a socket is opened, so "throws here" is the same property as
    // "no connection was attempted", and it is the one these three pin.

    private fun keyProfile(keyId: String?) = ConnectionProfile(
        id = "bio-profile", label = "bio", host = "example.invalid", username = "u",
        connectionType = "SSH",
        keyId = keyId,
    )

    /**
     * A pinned SOFTWARE key row for the #559 decline tests. A relaxed
     * `getById` hands back a proxy SshKey whose `hardwareAlias` does not
     * read as null, so the chip-key branch (dd8ea23d) derails these tests
     * before the declined unlock can fire — the row must be real.
     */
    private fun pinnedSoftwareKey(id: String) = SshKey(
        id = id, label = "work laptop", keyType = "ssh-ed25519",
        privateKeyBytes = byteArrayOf(1), publicKeyOpenSsh = "ssh-ed25519 A",
        fingerprintSha256 = "SHA256:bio",
    )

    @Test
    fun `declining the prompt for a profile's pinned key aborts instead of falling through`() = runTest {
        coEvery { sshKeyRepository.getById("k-bio") } returns pinnedSoftwareKey("k-bio")
        coEvery { sshKeyRepository.fetchKeyMaterial("k-bio") } returns
            KeyMaterial.Declined("Authentication was declined for key \"work laptop\".")

        val thrown = try {
            viewModel.resolveAuthMethod(keyProfile("k-bio"), password = "hunter2")
            null
        } catch (e: KeyUnlockDeclinedException) {
            e
        }

        // Before the fix this returned AuthMethod.Password("hunter2") — the
        // declined key was dropped and the connect went ahead with whatever
        // else the profile had.
        assertNotNull("expected the connect to be refused", thrown)
        assertTrue(thrown!!.reason, thrown.reason.contains("work laptop"))
    }

    @Test
    fun `declining any key in the try-every-key path aborts too`() = runTest {
        // No pinned key and no password, so resolveAuthMethod walks the whole
        // keyring. A decline there used to drop just that key and carry on
        // with the next one, which turned "no" into "use something else".
        coEvery { sshKeyRepository.getAllDecryptedDetailed() } returns DecryptedKeys(
            keys = listOf(
                SshKey(
                    id = "k-plain", label = "other", keyType = "ssh-ed25519",
                    privateKeyBytes = byteArrayOf(1), publicKeyOpenSsh = "ssh-ed25519 A",
                    fingerprintSha256 = "SHA256:other",
                ),
            ),
            declined = listOf(KeyMaterial.Declined("Authentication was declined for key \"work laptop\".")),
        )

        val thrown = try {
            viewModel.resolveAuthMethod(keyProfile(null), password = "")
            null
        } catch (e: KeyUnlockDeclinedException) {
            e
        }

        assertNotNull("expected the connect to be refused", thrown)
    }

    @Test
    fun `a keyring with nothing declined still resolves normally`() = runTest {
        // The other half: this must not turn every connect into a refusal.
        coEvery { sshKeyRepository.getAllDecryptedDetailed() } returns
            DecryptedKeys(keys = emptyList(), declined = emptyList())

        val method = viewModel.resolveAuthMethod(keyProfile(null), password = "hunter2")

        assertTrue(method.toString(), method is ConnectionConfig.AuthMethod.Password)
    }

    @Test
    fun `a declined key unlock reports the decline and does NOT offer the password fallback`() = runTest {
        coEvery { sshKeyRepository.getById("k-bio") } returns pinnedSoftwareKey("k-bio")
        coEvery { sshKeyRepository.fetchKeyMaterial("k-bio") } returns
            KeyMaterial.Declined("Authentication was declined for key \"work laptop\".")

        // remoteCommand set so the connect skips session-manager discovery and
        // goes straight at auth resolution, which is what this test is about.
        val profile = keyProfile("k-bio").copy(remoteCommand = "true")
        viewModel.connectSsh(profile, password = "", keyOnly = true)

        // Auth resolution runs inside withContext(Dispatchers.IO), which the
        // test scheduler does not own, so advanceUntilIdle alone returns before
        // the failure lands. Pump both until the error appears or we give up.
        val deadline = System.currentTimeMillis() + 10_000
        while (viewModel.error.value == null && System.currentTimeMillis() < deadline) {
            testDispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(20)
        }

        // The message says the user declined...
        assertTrue(
            "error was: ${viewModel.error.value}",
            viewModel.error.value.orEmpty().contains("declined"),
        )
        // ...and Haven does not answer a refusal by suggesting another way in.
        // The word "authentication" in the message makes the ordinary auth
        // classifier want to raise the password prompt here, which is why the
        // declined branch has to be tested rather than assumed.
        assertNull(viewModel.passwordFallback.value)
    }

    // The same property for the sibling connect paths. connectSsh got the
    // declined branch first; Mosh, Eternal Terminal and the jump-host
    // failure handler each have their own copy of the "authentication"
    // classifier, and each of these fails with the password prompt raised
    // if its declined branch is removed.

    /** Pump until the connect's failure lands or the deadline passes. */
    private fun awaitError() {
        val deadline = System.currentTimeMillis() + 10_000
        while (viewModel.error.value == null && System.currentTimeMillis() < deadline) {
            testDispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(20)
        }
    }

    @Test
    fun `a declined key unlock on the Mosh path does NOT offer the password fallback`() = runTest {
        coEvery { sshKeyRepository.getById("k-bio") } returns pinnedSoftwareKey("k-bio")
        coEvery { sshKeyRepository.fetchKeyMaterial("k-bio") } returns
            KeyMaterial.Declined("Authentication was declined for key \"work laptop\".")

        viewModel.connectMosh(
            keyProfile("k-bio").copy(useMosh = true),
            password = "",
            keyOnly = true,
        )
        awaitError()

        assertTrue(
            "error was: ${viewModel.error.value}",
            viewModel.error.value.orEmpty().contains("declined"),
        )
        assertNull(viewModel.passwordFallback.value)
    }

    @Test
    fun `a declined key unlock on the Eternal Terminal path does NOT offer the password fallback`() = runTest {
        coEvery { sshKeyRepository.getById("k-bio") } returns pinnedSoftwareKey("k-bio")
        coEvery { sshKeyRepository.fetchKeyMaterial("k-bio") } returns
            KeyMaterial.Declined("Authentication was declined for key \"work laptop\".")

        viewModel.connectEternalTerminal(
            keyProfile("k-bio").copy(useEternalTerminal = true),
            password = "",
            keyOnly = true,
        )
        awaitError()

        assertTrue(
            "error was: ${viewModel.error.value}",
            viewModel.error.value.orEmpty().contains("declined"),
        )
        assertNull(viewModel.passwordFallback.value)
    }

    @Test
    fun `a declined key unlock on a jump host does NOT re-open the password prompt`() = runTest {
        // The prompt path needs the jump profile to resolve; stub it so the
        // classifier below the declined branch WOULD raise the prompt if it
        // were reached — otherwise this test could pass by lookup failure.
        coEvery { repository.getById("jump") } returns jumpProfile("")

        viewModel.handleTunnelJumpFailure(
            KeyUnlockDeclinedException("Authentication was declined for key \"work laptop\"."),
            dependentProfile = keyProfile(null).copy(id = "vnc-dep", connectionType = "VNC"),
            sshProfileId = "jump",
        )

        assertTrue(
            "error was: ${viewModel.error.value}",
            viewModel.error.value.orEmpty().contains("declined"),
        )
        assertNull(viewModel.passwordFallback.value)
        assertNull(viewModel.pendingTunnelDependent.value)
    }

    /**
     * #582: the remembered-password save runs AFTER the server has authenticated
     * and the session channel is open. When it threw, the exception unwound
     * connectSsh, which reported a failed connection and disconnected a session
     * the server had already recorded as `session opened` — the user saw a
     * failure and got no terminal, and the server was left holding an orphan.
     *
     * Remembering a password is a convenience and must not be able to cancel a
     * login that already worked.
     */
    @Test
    fun `a failing credential save does not escape and cancel the session`() = runTest {
        val profile = keyProfile(null)
        coEvery { repository.save(any()) } throws
            IllegalStateException("Keystore cannot load the key with ID: haven_credential_master")

        // Must not throw. Before the fix this propagated out of connectSsh.
        viewModel.persistRememberedPassword(
            profile = profile,
            password = "hunter2",
            rememberPassword = true,
            multiUserProfile = false,
        )

        // And the user is told, rather than the failure passing silently.
        assertNotNull("the failure must surface", viewModel.error.value)
    }

    /**
     * #729: when the JUMP leg of a terminal-SSH connect fails auth, the
     * password dialog used to be raised against the TARGET profile, so the
     * typed password (and the Remember tick) landed on the wrong profile —
     * the jump kept asking on every connect while the target's saved
     * credential was a password the jump never asked for.
     *
     * The fix routes the terminal path through the same replay the VNC/RDP/
     * SMB tunnel paths use (#121a): the dialog is labelled for the jump, the
     * remember tick saves there, and the target's already-typed password is
     * queued so the replay re-drives it without asking again.
     */
    private fun terminalTarget() = ConnectionProfile(
        id = "target", label = "target", host = "example.invalid", username = "u",
        connectionType = "SSH", authMethods = "PASSWORD", jumpProfileId = "jump",
    )

    private fun failingJumpClient() = mockk<sh.haven.core.ssh.SshConnection>(relaxed = true).also {
        coEvery {
            it.connect(any(), any(), any(), any(), any(), any(), any(), any(), any())
        } throws com.jcraft.jsch.JSchException("Auth fail for methods 'password'")
    }

    /** Pump until the password fallback is (or stops being) raised. */
    private fun awaitPasswordFallback(settled: Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while ((viewModel.passwordFallback.value != null) != settled &&
            System.currentTimeMillis() < deadline
        ) {
            testDispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(20)
        }
        testDispatcher.scheduler.advanceUntilIdle()
    }

    @Test
    fun `terminal connect failing on the jump leg prompts for the JUMP profile`() = runTest {
        every { sshSessionManager.getSessionsForProfile("jump") } returns emptyList()
        val jump = jumpProfile("PASSWORD").copy(sshPassword = null)
        coEvery { repository.getById("jump") } returns jump
        coEvery { repository.getById("target") } returns terminalTarget()
        coEvery { sshKeyRepository.getAllDecryptedDetailed() } returns
            DecryptedKeys(keys = emptyList(), declined = emptyList())
        every { sshSessionManager.registerSession("target", any(), any()) } returns "t-sess"
        viewModel.jumpClientFactory = { failingJumpClient() }

        val target = terminalTarget()
        viewModel.connectSsh(target, password = "targetpw", keyOnly = false)
        awaitPasswordFallback(settled = true)

        // Before the fix: passwordFallback held the TARGET (the exception
        // landed in connectSsh's generic catch), so the dialog was labelled
        // for the target and its remember tick saved there.
        assertSame("the dialog must be labelled for the jump profile", jump, viewModel.passwordFallback.value)
        assertSame("the replay must re-drive the terminal connect", target, viewModel.pendingTunnelDependent.value)
        // ... and it queues what the user already typed for the target, so the
        // replay does not make the target prompt a second time.
        assertEquals("targetpw", viewModel.pendingDependentPassword.value)
        assertNull(viewModel.pendingDependentRememberPassword.value)
        // No dead-end: with a recoverable credential path the raw JSch message
        // turns into a prompt instead of an error.
        assertNull(viewModel.error.value)
    }

    @Test
    fun `remembering on the jump dialog saves the JUMP profile and keeps the queued target password on a repeat failure`() = runTest {
        every { sshSessionManager.getSessionsForProfile("jump") } returns emptyList()
        val jump = jumpProfile("PASSWORD").copy(sshPassword = null)
        coEvery { repository.getById("jump") } returns jump
        coEvery { repository.getById("target") } returns terminalTarget()
        coEvery { sshKeyRepository.getAllDecryptedDetailed() } returns
            DecryptedKeys(keys = emptyList(), declined = emptyList())
        every { sshSessionManager.registerSession("target", any(), any()) } returns "t-sess"
        val target = terminalTarget()
        viewModel.jumpClientFactory = { failingJumpClient() }
        viewModel.connectSsh(target, password = "targetpw", keyOnly = false)
        awaitPasswordFallback(settled = true)
        assertNotNull(viewModel.passwordFallback.value)

        viewModel.answerPasswordFallback(password = "jumppw", username = null, rememberPassword = true)
        // The replay leg re-dials the jump, which fails the wrong password
        // again in this test — but the save must have gone to the JUMP, and
        // the re-raised prompt must still be carrying the target's password.
        awaitPasswordFallback(settled = true)

        coVerify {
            repository.save(match<ConnectionProfile> { it.id == "jump" && it.sshPassword == "jumppw" })
        }
        assertSame(jump, viewModel.passwordFallback.value)
        assertSame(target, viewModel.pendingTunnelDependent.value)
        assertEquals("targetpw", viewModel.pendingDependentPassword.value)
    }

    @Test
    fun `a network failure on the jump leg still reports an error instead of prompting`() = runTest {
        every { sshSessionManager.getSessionsForProfile("jump") } returns emptyList()
        val jump = jumpProfile("PASSWORD").copy(sshPassword = null)
        coEvery { repository.getById("jump") } returns jump
        coEvery { repository.getById("target") } returns terminalTarget()
        coEvery { sshKeyRepository.getAllDecryptedDetailed() } returns
            DecryptedKeys(keys = emptyList(), declined = emptyList())
        every { sshSessionManager.registerSession("target", any(), any()) } returns "t-sess"
        val jumpClient = mockk<sh.haven.core.ssh.SshConnection>(relaxed = true)
        coEvery {
            jumpClient.connect(any(), any(), any(), any(), any(), any(), any(), any(), any())
        } throws com.jcraft.jsch.JSchException("failed to connect to /10.0.0.1 (port 2222) after 1000ms: ConnectException (No route to host)")

        viewModel.jumpClientFactory = { jumpClient }
        viewModel.connectSsh(terminalTarget(), password = "targetpw", keyOnly = false)
        awaitError()

        // The peer is unreachable — a password prompt cannot help. The half
        // of #729's fix at risk if inverted: routing this class through the
        // dialog would ask the user "who is connected?" questions for a box
        // that is off.
        assertNull(viewModel.passwordFallback.value)
        assertNull(viewModel.pendingTunnelDependent.value)
        assertTrue(
            "error was: ${viewModel.error.value}",
            viewModel.error.value.orEmpty().contains("jump", ignoreCase = true),
        )
        coVerify { sshSessionManager.removeSession("t-sess") }
    }

    /**
     * #757: an AUTH failure on the jump leg used to `return@launch` straight
     * out of the jump-failure handler without unregistering the dependent
     * session, which had already been registered CONNECTING. The replay
     * re-drives connect() from scratch (a fresh registration), so the first
     * one leaked — and the ongoing notification counts CONNECTING as active
     * (SshSessionManager.activeSessions), while registerSession's reaper only
     * takes DISCONNECTED/ERROR. The reporter saw the active-connection count
     * climb per failed attempt, with the label shown for a connection that
     * never came up.
     */
    @Test
    fun `an auth failure on the jump leg unregisters the dependent session (#757)`() = runTest {
        every { sshSessionManager.getSessionsForProfile("jump") } returns emptyList()
        val jump = jumpProfile("PASSWORD").copy(sshPassword = null)
        coEvery { repository.getById("jump") } returns jump
        coEvery { repository.getById("target") } returns terminalTarget()
        coEvery { sshKeyRepository.getAllDecryptedDetailed() } returns
            DecryptedKeys(keys = emptyList(), declined = emptyList())
        every { sshSessionManager.registerSession("target", any(), any()) } returns "t-sess"
        viewModel.jumpClientFactory = { failingJumpClient() }

        viewModel.connectSsh(terminalTarget(), password = "targetpw", keyOnly = false)
        awaitPasswordFallback(settled = true)

        // The prompt is up for the jump (the #729 routing holds) AND the
        // half-registered dependent is gone — the gate that fired must
        // actually remove it, not just intend to.
        assertNotNull(viewModel.passwordFallback.value)
        coVerify { sshSessionManager.updateStatus("t-sess", SshSessionManager.SessionState.Status.ERROR) }
        coVerify { sshSessionManager.removeSession("t-sess") }
    }

    /**
     * #729 follow-up: a jump whose encrypted key has a wrong/stale stored
     * passphrase (e.g. after a backup restore) fails with JSch's
     * "Incorrect passphrase provided.", thrown synchronously from
     * addIdentity. The direct path treats that as recoverable and prompts
     * (#292); the jump path classified only "Auth fail"-style strings, so
     * the raw JSch message dead-ended as "Jump host: Incorrect passphrase
     * provided." with no way in. It must open the JUMP profile's prompt
     * instead.
     */
    @Test
    fun `a wrong passphrase on the jump leg opens the jump prompt instead of dead-ending (#729)`() = runTest {
        every { sshSessionManager.getSessionsForProfile("jump") } returns emptyList()
        val jump = jumpProfile("PASSWORD").copy(sshPassword = null)
        coEvery { repository.getById("jump") } returns jump
        coEvery { repository.getById("target") } returns terminalTarget()
        coEvery { sshKeyRepository.getAllDecryptedDetailed() } returns
            DecryptedKeys(keys = emptyList(), declined = emptyList())
        every { sshSessionManager.registerSession("target", any(), any()) } returns "t-sess"
        val jumpClient = mockk<sh.haven.core.ssh.SshConnection>(relaxed = true)
        coEvery {
            jumpClient.connect(any(), any(), any(), any(), any(), any(), any(), any(), any())
        } throws com.jcraft.jsch.JSchException("Incorrect passphrase provided.")
        viewModel.jumpClientFactory = { jumpClient }

        viewModel.connectSsh(terminalTarget(), password = "targetpw", keyOnly = false)
        awaitPasswordFallback(settled = true)

        assertSame("the prompt must be for the jump profile", jump, viewModel.passwordFallback.value)
        assertNull("must not dead-end on the raw JSch message", viewModel.error.value)
        coVerify { sshSessionManager.removeSession("t-sess") }
    }

    /**
     * #729 follow-up: the terminal path must NOT hand the target's typed
     * password to the jump leg. resolveAuthMethods reuses that value as the
     * encrypted key's passphrase, so passing it made a key-auth jump try to
     * decrypt its own key with the target's password — "Incorrect passphrase
     * provided." before the jump's own credentials were ever consulted.
     */
    @Test
    fun `the target password is not threaded into the jump leg's auth (#729)`() = runTest {
        every { sshSessionManager.getSessionsForProfile("jump") } returns emptyList()
        val jump = jumpProfile("PASSWORD").copy(sshPassword = null)
        coEvery { repository.getById("jump") } returns jump
        coEvery { repository.getById("target") } returns terminalTarget()
        coEvery { sshKeyRepository.getAllDecryptedDetailed() } returns
            DecryptedKeys(keys = emptyList(), declined = emptyList())
        every { sshSessionManager.registerSession("target", any(), any()) } returns "t-sess"
        val jumpClient = mockk<sh.haven.core.ssh.SshConnection>(relaxed = true)
        val dialedConfig = slot<sh.haven.core.ssh.ConnectionConfig>()
        coEvery {
            jumpClient.connect(capture(dialedConfig), any(), any(), any(), any(), any(), any(), any(), any())
        } throws com.jcraft.jsch.JSchException("Auth fail for methods 'password'")
        viewModel.jumpClientFactory = { jumpClient }

        viewModel.connectSsh(terminalTarget(), password = "targetpw", keyOnly = false)
        awaitPasswordFallback(settled = true)

        // The jump leg dialed with an empty caller password, so a key-auth
        // jump resolves its own stored passphrase and a password-auth jump
        // borrows only its OWN saved password (jumpConnectPassword) — never
        // the dependent's credential.
        val am = dialedConfig.captured.authMethod
        assertTrue(
            "jump leg auth was ${am::class.simpleName}",
            am is sh.haven.core.ssh.ConnectionConfig.AuthMethod.Password,
        )
        assertEquals(
            "the jump leg must not receive the target's password",
            "",
            (am as sh.haven.core.ssh.ConnectionConfig.AuthMethod.Password).password.concatToString(),
        )
    }

    /**
     * #751 part 2: "connect without saving", An ephemeral profile is a
     * runtime-only throwaway (never written to the database), so a successful
     * connect must navigate to the terminal AND must not upsert the profile —
     * repository.save() INSERTs unknown ids, which would silently persist the
     * one-off host into the connections list.
     */
    private fun ephemeralSshProfile(id: String, username: String) = ConnectionProfile(
        id = id, label = "box", host = "box.example.invalid", username = username,
        connectionType = "SSH", authMethods = "PASSWORD",
    ).also { it.ephemeral = true }

    @Test
    fun `an ephemeral connect reaches the terminal without saving the profile`() = runTest {
        every { sshSessionManager.registerSession("eph-1", any(), any()) } returns "eph-sess"
        every { sshSessionManager.isClientShared(any()) } returns true
        every { sshSessionManager.getSession(any()) } returns null
        // finishConnect reads this for the auth-method log label; a relaxed
        // Pair mock's .first is a bare Object and the ConnectionConfig cast
        // throws, failing the connect.
        every { sshSessionManager.getConnectionConfigForProfile(any()) } returns null
        coEvery { sshSessionManager.openShellAndAwaitReady(any(), any(), any()) } returns
            sh.haven.core.ssh.ShellOutcome.Ready("eph-sess")
        viewModel.clientFactory = { _ ->
            mockk<sh.haven.core.ssh.SshConnection>(relaxed = true).also {
                coEvery { it.connect(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns null
            }
        }

        viewModel.connectEphemeral(ephemeralSshProfile("eph-1", username = "u"))
        // finishConnect awaits the shell on Dispatchers.IO, so a single
        // advanceUntilIdle isn't enough — pump like awaitError() until the
        // navigate (or an error) lands.
        val deadline = System.currentTimeMillis() + 10_000
        while (viewModel.navigateToTerminal.value == null &&
            viewModel.error.value == null &&
            System.currentTimeMillis() < deadline
        ) {
            testDispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(20)
        }

        assertNull("error was: ${viewModel.error.value}", viewModel.error.value)
        assertEquals("eph-1", viewModel.navigateToTerminal.value)
        coVerify(exactly = 0) { repository.save(any()) }
    }

    @Test
    fun `answering the ephemeral password prompt with Remember ticked still saves nothing`() = runTest {
        // Blank username raises the fallback up front (connectInner pre-check),
        // carrying the ephemeral marker so the dialog can hide its tick.
        viewModel.connectEphemeral(ephemeralSshProfile("eph-2", username = ""))
        testDispatcher.scheduler.advanceUntilIdle()
        awaitPasswordFallback(settled = true)
        assertNotNull(viewModel.passwordFallback.value)
        assertTrue("the fallback must carry the ephemeral marker",
            viewModel.passwordFallback.value!!.ephemeral)

        every { sshSessionManager.registerSession("eph-2", any(), any()) } returns "eph-sess"
        viewModel.clientFactory = { _ ->
            mockk<sh.haven.core.ssh.SshConnection>(relaxed = true).also {
                coEvery { it.connect(any(), any(), any(), any(), any(), any(), any(), any(), any()) } throws
                    com.jcraft.jsch.JSchException("Auth fail for methods 'password'")
            }
        }
        // The dialog's onConnect passes rememberPassword=true; the VM must
        // downgrade it to null for an ephemeral profile so the persist
        // helpers no-op instead of upserting the throwaway row.
        viewModel.answerPasswordFallback(password = "pw", username = "u", rememberPassword = true)
        awaitError()

        assertNotNull(viewModel.error.value)
        coVerify(exactly = 0) { repository.save(any()) }
    }

    @Test
    fun `an ephemeral RDP connect navigates without saving the profile`() = runTest {
        val rdp = ConnectionProfile(
            id = "eph-3", label = "desk", host = "desk.example.invalid",
            username = "", connectionType = "RDP", rdpUsername = "u",
            keyboardLayout = "es-ES",
        ).also { it.ephemeral = true }
        viewModel.connectEphemeral(rdp)
        testDispatcher.scheduler.advanceUntilIdle()

        assertNotNull(viewModel.navigateToRdp.value)
        assertEquals("desk.example.invalid", viewModel.navigateToRdp.value!!.host)
        assertEquals("es-ES", viewModel.navigateToRdp.value!!.keyboardLayout)
        coVerify(exactly = 0) { repository.save(any()) }
    }

    @Test
    fun `connecting a SPICE profile forwards its keyboardLayout to SpiceNavigation (#606)`() = runTest {
        val spice = ConnectionProfile(
            id = "spice-1", label = "Debian 13", host = "192.168.122.50",
            port = 5900, username = "", connectionType = "SPICE",
            spicePort = 5900, spiceCompression = "LZ4", keyboardLayout = "es-ES",
        )
        viewModel.connect(spice, "")
        testDispatcher.scheduler.advanceUntilIdle()

        assertNotNull(viewModel.navigateToSpice.value)
        assertEquals("192.168.122.50", viewModel.navigateToSpice.value!!.host)
        assertEquals("es-ES", viewModel.navigateToSpice.value!!.keyboardLayout)
        assertEquals("LZ4", viewModel.navigateToSpice.value!!.compression)
    }

    @Test
    fun `saving a profile whose proxy routing changed disconnects existing non-headless SSH session (#777)`() = runTest {
        // #777: when a user connects directly, then edits the profile to add a
        // SOCKS/HTTP proxy and taps the card again, ConnectionsScreen sees
        // ProfileStatus.CONNECTED and calls ensureShellForProfile — reusing the
        // live direct SshConnection unless saving a routing change tears down
        // the stale session.
        val original = ConnectionProfile(
            id = "p-proxy", label = "box", host = "10.0.0.5", username = "u",
            connectionType = "SSH",
        )
        val updated = original.copy(
            proxyType = "SOCKS5", proxyHost = "127.0.0.1", proxyPort = 1080,
        )
        coEvery { repository.getById("p-proxy") } returns original
        val liveSession = SshSessionManager.SessionState(
            sessionId = "sess-1",
            profileId = "p-proxy",
            label = "box",
            client = mockk(relaxed = true),
            status = SshSessionManager.SessionState.Status.CONNECTED,
            headless = false,
        )
        every { sshSessionManager.getSessionsForProfile("p-proxy") } returns listOf(liveSession)
        every { sshSessionManager.sessions } returns MutableStateFlow(mapOf("sess-1" to liveSession))

        viewModel.saveConnection(updated)
        testDispatcher.scheduler.advanceUntilIdle()

        verify { sshSessionManager.removeSession("sess-1") }
    }

    @Test
    fun `reconnect proxy provider re-reads the profile from repository so edited proxy routing takes effect (#777)`() = runTest {
        val initial = ConnectionProfile(
            id = "p-recon", label = "box", host = "box.example.invalid", username = "u",
            connectionType = "SSH", authMethods = "PASSWORD", sshPassword = "pw",
            remoteCommand = "true",
        )
        val withProxy = initial.copy(
            proxyType = "SOCKS5", proxyHost = "127.0.0.1", proxyPort = 1080,
        )
        val expectedProxy = mockk<sh.haven.core.ssh.HavenProxy>(relaxed = true)
        coEvery { repository.getById("p-recon") } returns withProxy
        coEvery { tunnelResolver.havenProxy(withProxy) } returns expectedProxy
        coEvery { tunnelResolver.havenProxy(initial) } returns null

        val providerSlot = slot<suspend () -> sh.haven.core.ssh.HavenProxy?>()
        every { sshSessionManager.registerSession("p-recon", any(), any()) } returns "recon-sess"
        every { sshSessionManager.setReconnectProxyProvider("recon-sess", capture(providerSlot)) } returns Unit
        every { sshSessionManager.isClientShared(any()) } returns true
        every { sshSessionManager.getSession(any()) } returns null
        every { sshSessionManager.getConnectionConfigForProfile(any()) } returns null
        coEvery { sshSessionManager.openShellAndAwaitReady(any(), any(), any()) } returns
            sh.haven.core.ssh.ShellOutcome.Ready("recon-sess")
        viewModel.clientFactory = { _ ->
            mockk<sh.haven.core.ssh.SshConnection>(relaxed = true).also {
                coEvery { it.connect(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns null
            }
        }

        viewModel.connectSsh(initial, password = "pw", keyOnly = false)
        val deadline = System.currentTimeMillis() + 10_000
        while (!providerSlot.isCaptured && System.currentTimeMillis() < deadline) {
            testDispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(20)
        }

        assertTrue("reconnect proxy provider must be registered", providerSlot.isCaptured)
        val resolved = providerSlot.captured.invoke()
        assertSame("reconnect must resolve proxy from fresh repository row", expectedProxy, resolved)
    }

    @Test
    fun `a Key(null) profile with a stored sshPassword still offers saved SSH keys`() = runTest {
        val profile = ConnectionProfile(
            id = "p-key-any", label = "msi-z790", host = "192.168.0.180", username = "ian",
            connectionType = "SSH",
            authType = ConnectionProfile.AuthType.KEY,
            authMethods = "KEY",
            sshPassword = "stored-password",
            remoteCommand = "true",
        )
        coEvery { sshKeyRepository.getAllDecryptedDetailed() } returns DecryptedKeys(
            keys = listOf(
                SshKey(
                    id = "k-haven", label = "haven", keyType = "ssh-ed25519",
                    privateKeyBytes = ByteArray(64), publicKeyOpenSsh = "ssh-ed25519 A",
                    fingerprintSha256 = "SHA256:haven",
                ),
            ),
            declined = emptyList(),
        )
        val configSlot = slot<ConnectionConfig>()
        every { sshSessionManager.registerSession("p-key-any", any(), any()) } returns "key-any-sess"
        every { sshSessionManager.isClientShared(any()) } returns true
        every { sshSessionManager.getSession(any()) } returns null
        every { sshSessionManager.getConnectionConfigForProfile(any()) } returns null
        coEvery { sshSessionManager.openShellAndAwaitReady(any(), any(), any()) } returns
            sh.haven.core.ssh.ShellOutcome.Ready("key-any-sess")
        viewModel.clientFactory = { _ ->
            mockk<sh.haven.core.ssh.SshConnection>(relaxed = true).also {
                coEvery { it.connect(capture(configSlot), any(), any(), any(), any(), any(), any(), any(), any()) } returns null
            }
        }

        viewModel.connect(profile, password = "")
        val deadline = System.currentTimeMillis() + 10_000
        while (!configSlot.isCaptured && System.currentTimeMillis() < deadline) {
            testDispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(20)
        }

        assertTrue("client.connect must be called", configSlot.isCaptured)
        val auth = configSlot.captured.authMethod
        assertTrue(
            "expected PrivateKeys for Key(null) profile with stored password, got $auth",
            auth is ConnectionConfig.AuthMethod.PrivateKeys,
        )
    }

    @Test
    fun `resolveAuthMethod offers saved keys for a KEY profile even when a stored password is present`() = runTest {
        coEvery { sshKeyRepository.getAllDecryptedDetailed() } returns DecryptedKeys(
            keys = listOf(
                SshKey(
                    id = "k-haven", label = "haven", keyType = "ssh-ed25519",
                    privateKeyBytes = ByteArray(64), publicKeyOpenSsh = "ssh-ed25519 A",
                    fingerprintSha256 = "SHA256:haven",
                ),
            ),
            declined = emptyList(),
        )
        val profile = ConnectionProfile(
            id = "p-key", label = "msi-z790", host = "192.168.0.180", username = "ian",
            connectionType = "SSH",
            authType = ConnectionProfile.AuthType.KEY,
            authMethods = "KEY",
            sshPassword = "stored-password",
        )

        val auth = viewModel.resolveAuthMethod(profile, password = "stored-password")

        assertTrue(
            "expected PrivateKeys for KEY profile, got $auth",
            auth is ConnectionConfig.AuthMethod.PrivateKeys,
        )
    }

    @Test
    fun `SSH auth banner surfaces while connect is in progress and logs to ConnectionLog (#781)`() = runTest {
        val profile = ConnectionProfile(
            id = "p-ts-check", label = "ts-host", host = "100.64.0.10", username = "root",
            connectionType = "SSH", remoteCommand = "true",
        )
        coEvery { repository.getById("p-ts-check") } returns profile
        every { sshSessionManager.registerSession("p-ts-check", any(), any()) } returns "ts-sess"
        every { sshSessionManager.isClientShared(any()) } returns true
        every { sshSessionManager.getSession(any()) } returns null
        every { sshSessionManager.getConnectionConfigForProfile(any()) } returns null
        coEvery { sshSessionManager.openShellAndAwaitReady(any(), any(), any()) } returns
            sh.haven.core.ssh.ShellOutcome.Ready("ts-sess")

        val bannerText = "# Tailscale SSH requires an additional check.\n# To authenticate, visit: https://login.tailscale.com/a/1a2b3c4d5e6f"
        val bannerDelivered = java.util.concurrent.CountDownLatch(1)
        val allowFinish = java.util.concurrent.CountDownLatch(1)
        val prompterSlot = slot<sh.haven.core.ssh.KeyboardInteractivePrompter>()
        val verboseLogSlot = slot<String>()
        coEvery {
            connectionLogRepository.logEvent(
                profileId = "p-ts-check",
                status = sh.haven.core.data.db.entities.ConnectionLog.Status.CONNECTED,
                durationMs = any(),
                details = any(),
                verboseLog = capture(verboseLogSlot),
            )
        } returns Unit

        viewModel.clientFactory = { _ ->
            mockk<sh.haven.core.ssh.SshConnection>(relaxed = true).also {
                coEvery {
                    it.connect(any(), any(), any(), capture(prompterSlot), any(), any(), any(), any(), any())
                } coAnswers {
                    prompterSlot.captured.onBanner("root@100.64.0.10:22", bannerText)
                    bannerDelivered.countDown()
                    allowFinish.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    null
                }
            }
        }

        viewModel.connectSsh(profile, password = "pw", keyOnly = false)
        val deadline = System.currentTimeMillis() + 10_000
        while (bannerDelivered.count > 0 && System.currentTimeMillis() < deadline) {
            testDispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(20)
        }

        val activeBanner = viewModel.sshAuthBanner.value
        assertNotNull("sshAuthBanner must be visible while connect waits", activeBanner)
        assertEquals("root@100.64.0.10:22", activeBanner?.destination)
        assertEquals(bannerText, activeBanner?.message)
        assertEquals(listOf("https://login.tailscale.com/a/1a2b3c4d5e6f"), activeBanner?.urls)

        allowFinish.countDown()
        val finishDeadline = System.currentTimeMillis() + 10_000
        while (!verboseLogSlot.isCaptured && System.currentTimeMillis() < finishDeadline) {
            testDispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(20)
        }

        assertNull("sshAuthBanner must clear once connect finishes", viewModel.sshAuthBanner.value)
        assertTrue("ConnectionLog must receive the auth banner", verboseLogSlot.isCaptured)
        assertTrue(
            "Expected banner text in ConnectionLog verboseLog, got: ${verboseLogSlot.captured}",
            verboseLogSlot.captured.contains("https://login.tailscale.com/a/1a2b3c4d5e6f"),
        )
    }

    @Test
    fun `cancelSshAuthBanner disconnects in-flight client and suppresses password fallback (#781)`() = runTest {
        val profile = ConnectionProfile(
            id = "p-ts-cancel", label = "ts-host", host = "100.64.0.10", username = "root",
            connectionType = "SSH", remoteCommand = "true",
        )
        every { sshSessionManager.registerSession("p-ts-cancel", any(), any()) } returns "ts-cancel-sess"
        val bannerDelivered = java.util.concurrent.CountDownLatch(1)
        val disconnectCalled = java.util.concurrent.CountDownLatch(1)
        val prompterSlot = slot<sh.haven.core.ssh.KeyboardInteractivePrompter>()
        val mockClient = mockk<sh.haven.core.ssh.SshConnection>(relaxed = true).also {
            every { it.disconnect() } answers {
                disconnectCalled.countDown()
            }
            coEvery {
                it.connect(any(), any(), any(), capture(prompterSlot), any(), any(), any(), any(), any())
            } coAnswers {
                prompterSlot.captured.onBanner(
                    "root@100.64.0.10:22",
                    "Visit https://login.tailscale.com/a/cancel123",
                )
                bannerDelivered.countDown()
                disconnectCalled.await(5, java.util.concurrent.TimeUnit.SECONDS)
                throw com.jcraft.jsch.JSchException("Auth cancel")
            }
        }
        viewModel.clientFactory = { _ -> mockClient }

        viewModel.connectSsh(profile, password = "", keyOnly = true)
        val deadline = System.currentTimeMillis() + 10_000
        while (bannerDelivered.count > 0 && System.currentTimeMillis() < deadline) {
            testDispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(20)
        }
        assertNotNull("sshAuthBanner must be set before cancel", viewModel.sshAuthBanner.value)

        viewModel.cancelSshAuthBanner()
        val cancelDeadline = System.currentTimeMillis() + 10_000
        while ((disconnectCalled.count > 0 || viewModel.connectingProfileId.value != null) &&
            System.currentTimeMillis() < cancelDeadline
        ) {
            testDispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(20)
        }

        assertEquals("disconnect() must be called on in-flight client", 0L, disconnectCalled.count)
        assertNull("sshAuthBanner must be cleared on cancel", viewModel.sshAuthBanner.value)
        assertNull("cancelled banner connect must not pop passwordFallback", viewModel.passwordFallback.value)
        assertNull("cancelled banner connect must not set error toast", viewModel.error.value)
    }

    @Test
    fun `launchGroup forwards useAndroidShell and prootDistroId and never routes OPENAI to SSH`() = runTest {
        val localProfile = ConnectionProfile(
            id = "local-android",
            label = "Android Shell",
            host = "localhost",
            username = "u0_a123",
            connectionType = "LOCAL",
            groupId = "grp-1",
            useAndroidShell = true,
            prootDistroId = "debian-trixie",
        )
        val openAiProfile = ConnectionProfile(
            id = "openai-1",
            label = "Local LLM",
            host = "10.0.0.50",
            port = 11434,
            username = "",
            connectionType = "OPENAI",
            groupId = "grp-1",
        )
        every { repository.observeAll() } returns flowOf(listOf(localProfile, openAiProfile))
        val fakeKey = sh.haven.core.data.db.entities.SshKey(
            id = "k-1",
            label = "key",
            keyType = "ssh-ed25519",
            privateKeyBytes = ByteArray(16),
            publicKeyOpenSsh = "ssh-ed25519 AAAA",
            fingerprintSha256 = "SHA256:test",
        )
        every { sshKeyRepository.observeAll() } returns flowOf(listOf(fakeKey))
        every { localSessionManager.getSessionsForProfile("local-android") } returns emptyList()
        every {
            localSessionManager.registerSession(
                profileId = "local-android",
                label = "Android Shell",
                useAndroidShell = true,
                prootDistroId = "debian-trixie",
                localShellMode = ConnectionProfile.LocalShellMode.ANDROID_SHELL,
            )
        } returns "local-sess-1"

        val vm = buildViewModel()
        // Activate WhileSubscribed flows (connections, sshKeys, profileStatuses)
        val collectJob = backgroundScope.launch {
            kotlinx.coroutines.flow.combine(vm.connections, vm.sshKeys, vm.profileStatuses) { _, _, _ -> }.collect {}
        }
        testDispatcher.scheduler.advanceUntilIdle()

        vm.launchGroup("grp-1")
        testDispatcher.scheduler.advanceUntilIdle()

        io.mockk.verify(exactly = 1) {
            localSessionManager.registerSession(
                profileId = "local-android",
                label = "Android Shell",
                useAndroidShell = true,
                prootDistroId = "debian-trixie",
                localShellMode = ConnectionProfile.LocalShellMode.ANDROID_SHELL,
            )
        }
        io.mockk.verify(exactly = 0) {
            sshSessionManager.registerSession("openai-1", any(), any())
        }
        collectJob.cancel()
    }

    @Test
    fun `shizuku local profile verifies Shizuku readiness and registers SHIZUKU session without installing proot`() = runTest {
        val shizukuProfile = ConnectionProfile(
            id = "local-shizuku",
            label = "Shizuku Shell",
            host = "localhost",
            username = "",
            connectionType = "LOCAL",
            localShellMode = "SHIZUKU",
        )
        io.mockk.coEvery { localSessionManager.ensureShizukuReady() } returns Unit
        every { localSessionManager.getSessionsForProfile("local-shizuku") } returns emptyList()
        every {
            localSessionManager.registerSession(
                profileId = "local-shizuku",
                label = "Shizuku Shell",
                useAndroidShell = false,
                prootDistroId = null,
                localShellMode = ConnectionProfile.LocalShellMode.SHIZUKU,
            )
        } returns "shizuku-sess-1"

        viewModel.connect(shizukuProfile, "")
        testDispatcher.scheduler.advanceUntilIdle()

        coVerify(exactly = 1) { localSessionManager.ensureShizukuReady() }
        io.mockk.verify(exactly = 1) {
            localSessionManager.registerSession(
                profileId = "local-shizuku",
                label = "Shizuku Shell",
                useAndroidShell = false,
                prootDistroId = null,
                localShellMode = ConnectionProfile.LocalShellMode.SHIZUKU,
            )
        }
        assertEquals("local-shizuku", viewModel.navigateToTerminal.value)
    }

    @Test
    fun `shizuku local profile surfaces error without registering session when Shizuku is unavailable`() = runTest {
        val shizukuProfile = ConnectionProfile(
            id = "local-shizuku-down",
            label = "Shizuku Shell",
            host = "localhost",
            username = "",
            connectionType = "LOCAL",
            localShellMode = "SHIZUKU",
        )
        io.mockk.coEvery { localSessionManager.ensureShizukuReady() } throws
            sh.haven.core.local.ShizukuUnavailableException("Shizuku service is not running.")
        every { localSessionManager.getSessionsForProfile("local-shizuku-down") } returns emptyList()

        viewModel.connect(shizukuProfile, "")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("Shizuku service is not running.", viewModel.error.value)
        org.junit.Assert.assertNull(viewModel.navigateToTerminal.value)
        io.mockk.verify(exactly = 0) {
            localSessionManager.registerSession(any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `parseQuickConnect recognizes shizuku and shizuku scheme`() {
        val plain = viewModel.parseQuickConnect("shizuku")
        org.junit.Assert.assertNotNull(plain)
        assertEquals("LOCAL", plain!!.connectionType)
        assertEquals(ConnectionProfile.LocalShellMode.SHIZUKU, plain.resolvedLocalShellMode)

        val scheme = viewModel.parseQuickConnect("  shizuku:// ")
        org.junit.Assert.assertNotNull(scheme)
        assertEquals("LOCAL", scheme!!.connectionType)
        assertEquals(ConnectionProfile.LocalShellMode.SHIZUKU, scheme.resolvedLocalShellMode)
    }

    @Test
    fun `prepareQuickConnect with ssh -D and -N applies ephemeral SOCKS5 forward without shell or saving`() = runTest {
        val ephemeral = viewModel.prepareQuickConnect("ssh -D 1080 -N alice@proxy.example.com -p 2222")
        org.junit.Assert.assertNotNull(ephemeral)
        assertTrue(ephemeral!!.ephemeral)
        assertTrue(ephemeral.tunnelOnly)
        assertEquals("alice", ephemeral.username)
        assertEquals("proxy.example.com", ephemeral.host)
        assertEquals(2222, ephemeral.port)

        every { sshSessionManager.registerSession(ephemeral.id, any(), any()) } returns "qc-socks-sess"
        every { sshSessionManager.isClientShared("qc-socks-sess") } returns false
        every { sshSessionManager.getSession("qc-socks-sess") } returns null
        every { sshSessionManager.getConnectionConfigForProfile(ephemeral.id) } returns null
        every { sshSessionManager.applyPortForwards(eq("qc-socks-sess"), any()) } returns true
        every { preferencesRepository.mcpTunnelEndpointProfileId } returns flowOf(null)
        coEvery { portForwardRepository.getEnabledForProfile(ephemeral.id) } returns emptyList()
        viewModel.clientFactory = { _ ->
            mockk<sh.haven.core.ssh.SshConnection>(relaxed = true).also {
                coEvery { it.connect(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns null
            }
        }

        viewModel.connect(ephemeral, password = "secret", rememberPassword = null)
        val deadline = System.currentTimeMillis() + 10_000
        var connectedUpdated = false
        while (!connectedUpdated && viewModel.error.value == null && System.currentTimeMillis() < deadline) {
            testDispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(20)
            connectedUpdated = runCatching {
                verify {
                    sshSessionManager.updateStatus(
                        "qc-socks-sess",
                        SshSessionManager.SessionState.Status.CONNECTED,
                    )
                }
                true
            }.getOrDefault(false)
        }

        assertNull("error was: ${viewModel.error.value}", viewModel.error.value)
        assertNull("tunnelOnly (-N) quick connect must not navigate to terminal", viewModel.navigateToTerminal.value)
        coVerify(exactly = 0) { sshSessionManager.openShellAndAwaitReady(any(), any(), any()) }
        val fwdSlot = slot<List<SshSessionManager.PortForwardInfo>>()
        verify(exactly = 1) { sshSessionManager.applyPortForwards(eq("qc-socks-sess"), capture(fwdSlot)) }
        assertEquals(1, fwdSlot.captured.size)
        val fwd = fwdSlot.captured.single()
        assertEquals(SshSessionManager.PortForwardType.DYNAMIC, fwd.type)
        assertEquals("127.0.0.1", fwd.bindAddress)
        assertEquals(1080, fwd.bindPort)
        coVerify(exactly = 0) { repository.save(any()) }
    }

    @Test
    fun `glkvm profile without stored password prompts instead of dialling empty passwd and remembers when requested`() = runTest {
        val glkvm = ConnectionProfile(
            id = "glkvm-1",
            label = "GLKVM",
            host = "glkvm.lan",
            port = 443,
            username = "admin",
            connectionType = "GLKVM",
            glkvmPort = 443,
            glkvmPassword = null,
        )
        viewModel.connect(glkvm, "")
        testDispatcher.scheduler.advanceUntilIdle()

        org.junit.Assert.assertNull(
            "Must not navigate to GLKVM with empty password (kvmd rejects empty passwd with HTTP 400 ValidatorError)",
            viewModel.navigateToGlkvm.value,
        )
        assertEquals(glkvm, viewModel.passwordFallback.value)

        viewModel.answerPasswordFallback("s3cr3t!", rememberPassword = true)
        testDispatcher.scheduler.advanceUntilIdle()

        val nav = viewModel.navigateToGlkvm.value
        org.junit.Assert.assertNotNull("Answering fallback prompt must navigate to GLKVM", nav)
        assertEquals("s3cr3t!", nav!!.password)
        coVerify {
            repository.save(match { it.id == "glkvm-1" && it.glkvmPassword == "s3cr3t!" })
        }
    }

    /**
     * #839: on a stored-token refresh the connect blocks inside
     * connectSession with no OAuth future, so the manager cancel is a
     * no-op and connectRclone's finally has not run. Cancel must still
     * drop the UI wait state, or the spinner stays up ("ignores me").
     */
    @Test
    fun `cancelPendingOAuth clears the spinner on the stored-token refresh path`() = runTest {
        val profile = ConnectionProfile(
            id = "rc1",
            label = "My Drive",
            host = "",
            username = "",
            connectionType = "RCLONE",
            rcloneRemoteName = "gdrive",
            rcloneProvider = "drive",
        )
        every { rcloneSessionManager.getSessionsForProfile("rc1") } returns emptyList()
        every { rcloneSessionManager.registerSession(any(), any()) } returns "sess1"
        // Block like a slow token refresh + root listing; no OAuth future exists.
        every { rcloneSessionManager.connectSession(any(), any(), any()) } answers {
            java.util.concurrent.CountDownLatch(1).await()
        }

        viewModel.connect(profile, password = "")
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("rc1", viewModel.connectingProfileId.value)

        viewModel.cancelPendingOAuth(profile)
        assertNull("Cancel must stop the spinner even with no OAuth future", viewModel.connectingProfileId.value)
    }

    @Test
    fun `cancelPendingOAuth forwards to the manager when a session exists`() = runTest {
        val profile = ConnectionProfile(
            id = "rc1",
            label = "My Drive",
            host = "",
            username = "",
            connectionType = "RCLONE",
            rcloneRemoteName = "gdrive",
            rcloneProvider = "drive",
        )
        every { rcloneSessionManager.getSessionsForProfile("rc1") } returns listOf(
            sh.haven.core.rclone.RcloneSessionManager.SessionState(
                sessionId = "sess1",
                profileId = "rc1",
                label = "My Drive",
                status = sh.haven.core.rclone.RcloneSessionManager.SessionState.Status.CONNECTING,
            ),
        )
        every { rcloneSessionManager.registerSession(any(), any()) } returns "sess1"
        every { rcloneSessionManager.connectSession(any(), any(), any()) } answers {
            java.util.concurrent.CountDownLatch(1).await()
        }

        viewModel.connect(profile, password = "")
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals("rc1", viewModel.connectingProfileId.value)

        viewModel.cancelPendingOAuth(profile)
        verify { rcloneSessionManager.cancelPendingOAuth("sess1") }
        assertNull(viewModel.connectingProfileId.value)
    }

    /** #839: storage connects get the OAuth-length leash, not the SSH 20s. */
    @Test
    fun `connect safety net gives rclone five minutes and everything else twenty seconds`() {
        assertEquals(300_000L, connectSafetyNetDelayMs(isRclone = true))
        assertEquals(20_000L, connectSafetyNetDelayMs(isRclone = false))
    }

    /** #892: multi-factor [Key, Totp] saves password from KeyboardInteractiveDialog and reuses it on next connect. */
    @Test
    fun `keyboard-interactive password prompt offers Remember password and saves sshPassword onto profile`() = runTest {
        val profile = ConnectionProfile(
            id = "p-3fa", label = "bastion", host = "10.0.0.5", username = "alice",
            connectionType = "SSH",
            authType = ConnectionProfile.AuthType.KEY,
            authMethods = "KEY\nTOTP",
            remoteCommand = "true",
        )
        coEvery { sshKeyRepository.getAllDecryptedDetailed() } returns DecryptedKeys(
            keys = listOf(
                SshKey(
                    id = "k-haven", label = "haven", keyType = "ssh-ed25519",
                    privateKeyBytes = ByteArray(64), publicKeyOpenSsh = "ssh-ed25519 A",
                    fingerprintSha256 = "SHA256:haven",
                ),
            ),
            declined = emptyList(),
        )
        val savedProfiles = mutableListOf<ConnectionProfile>()
        coEvery { repository.save(capture(savedProfiles)) } returns Unit
        every { sshSessionManager.registerSession("p-3fa", any(), any()) } returns "3fa-sess"
        every { sshSessionManager.isClientShared(any()) } returns true
        every { sshSessionManager.getSession(any()) } returns null
        every { sshSessionManager.getConnectionConfigForProfile(any()) } returns null
        coEvery { sshSessionManager.openShellAndAwaitReady(any(), any(), any()) } returns
            sh.haven.core.ssh.ShellOutcome.Ready("3fa-sess")

        var seenOtpCanRemember: Boolean? = null
        var seenPwCanRemember: Boolean? = null
        viewModel.clientFactory = { _ ->
            mockk<sh.haven.core.ssh.SshConnection>(relaxed = true).also { conn ->
                coEvery { conn.connect(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
                    val prompter = arg<sh.haven.core.ssh.KeyboardInteractivePrompter?>(3)!!
                    kotlinx.coroutines.coroutineScope {
                        // 1. OTP prompt ("One-time password:") MUST NOT offer Remember password.
                        val otpDeferred = async {
                            prompter.prompt(
                                sh.haven.core.ssh.KeyboardInteractiveChallenge(
                                    destination = "alice@10.0.0.5:22",
                                    name = "PAM OATH",
                                    instruction = "",
                                    prompts = listOf(
                                        sh.haven.core.ssh.KeyboardInteractiveChallenge.Prompt("One-time password: ", echo = false),
                                    ),
                                ),
                            )
                        }
                        val deadline1 = System.currentTimeMillis() + 5_000
                        while (viewModel.keyboardInteractiveAuth.value == null && System.currentTimeMillis() < deadline1) {
                            Thread.sleep(10)
                        }
                        seenOtpCanRemember = viewModel.keyboardInteractiveAuth.value?.canRememberPassword
                        viewModel.submitKeyboardInteractiveResponses(listOf("424242"), rememberPassword = true)
                        otpDeferred.await()

                        // 2. Login password prompt ("Password:") MUST offer Remember password and persist it.
                        val pwDeferred = async {
                            prompter.prompt(
                                sh.haven.core.ssh.KeyboardInteractiveChallenge(
                                    destination = "alice@10.0.0.5:22",
                                    name = "",
                                    instruction = "",
                                    prompts = listOf(
                                        sh.haven.core.ssh.KeyboardInteractiveChallenge.Prompt("Password: ", echo = false),
                                    ),
                                ),
                            )
                        }
                        val deadline2 = System.currentTimeMillis() + 5_000
                        while (viewModel.keyboardInteractiveAuth.value == null && System.currentTimeMillis() < deadline2) {
                            Thread.sleep(10)
                        }
                        seenPwCanRemember = viewModel.keyboardInteractiveAuth.value?.canRememberPassword
                        viewModel.submitKeyboardInteractiveResponses(listOf("server-login-pw"), rememberPassword = true)
                        pwDeferred.await()
                    }
                    null
                }
            }
        }

        viewModel.connectWithKey(profile)
        val deadline = System.currentTimeMillis() + 10_000
        while (savedProfiles.isEmpty() && System.currentTimeMillis() < deadline) {
            testDispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(20)
        }
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("OTP prompt must not offer Remember password", false, seenOtpCanRemember)
        assertEquals("Password prompt must offer Remember password", true, seenPwCanRemember)
        assertTrue("profile must be saved with remembered sshPassword", savedProfiles.any { it.sshPassword == "server-login-pw" })

        // 3. Subsequent connect on [KEY, TOTP] with saved sshPassword automatically includes Password("server-login-pw").
        val savedProfile = savedProfiles.last { it.sshPassword == "server-login-pw" }
        val secondConfigSlot = slot<ConnectionConfig>()
        viewModel.clientFactory = { _ ->
            mockk<sh.haven.core.ssh.SshConnection>(relaxed = true).also {
                coEvery { it.connect(capture(secondConfigSlot), any(), any(), any(), any(), any(), any(), any(), any()) } returns null
            }
        }
        viewModel.connectWithKey(savedProfile)
        val deadline3 = System.currentTimeMillis() + 10_000
        while (!secondConfigSlot.isCaptured && System.currentTimeMillis() < deadline3) {
            testDispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(20)
        }
        assertTrue("second connect must call client.connect", secondConfigSlot.isCaptured)
        val auth = secondConfigSlot.captured.authMethod
        assertTrue("expected Multi(PrivateKeys, Password) for KEY,TOTP with saved sshPassword, got $auth", auth is ConnectionConfig.AuthMethod.Multi)
        val multi = auth as ConnectionConfig.AuthMethod.Multi
        val pwLeaf = multi.methods.filterIsInstance<ConnectionConfig.AuthMethod.Password>().singleOrNull()
        assertNotNull("saved sshPassword must be included in Multi auth chain", pwLeaf)
        assertEquals("server-login-pw", String(pwLeaf!!.password))
    }

    @Test
    fun `keyboard-interactive remembered password survives initial connect with rememberPassword=false`() = runTest {
        val profile = ConnectionProfile(
            id = "p-mfa-initial", label = "mfa-host", host = "10.0.0.6", username = "alice",
            connectionType = "SSH",
            authType = ConnectionProfile.AuthType.PASSWORD,
            authMethods = "PASSWORD\nKEYBOARD_INTERACTIVE",
            remoteCommand = "true",
        )
        val savedProfiles = mutableListOf<ConnectionProfile>()
        coEvery { repository.save(capture(savedProfiles)) } returns Unit
        every { sshSessionManager.registerSession("p-mfa-initial", any(), any()) } returns "mfa-sess"
        every { sshSessionManager.isClientShared(any()) } returns true
        every { sshSessionManager.getSession(any()) } returns null
        every { sshSessionManager.getConnectionConfigForProfile(any()) } returns null
        coEvery { sshSessionManager.openShellAndAwaitReady(any(), any(), any()) } returns
            sh.haven.core.ssh.ShellOutcome.Ready("mfa-sess")

        viewModel.clientFactory = { _ ->
            mockk<sh.haven.core.ssh.SshConnection>(relaxed = true).also { conn ->
                coEvery { conn.connect(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
                    val prompter = arg<sh.haven.core.ssh.KeyboardInteractivePrompter?>(3)!!
                    kotlinx.coroutines.coroutineScope {
                        val pwDeferred = async {
                            prompter.prompt(
                                sh.haven.core.ssh.KeyboardInteractiveChallenge(
                                    destination = "alice@10.0.0.6:22",
                                    name = "",
                                    instruction = "",
                                    prompts = listOf(
                                        sh.haven.core.ssh.KeyboardInteractiveChallenge.Prompt("Password: ", echo = false),
                                    ),
                                ),
                            )
                        }
                        val deadline = System.currentTimeMillis() + 5_000
                        while (viewModel.keyboardInteractiveAuth.value == null && System.currentTimeMillis() < deadline) {
                            Thread.sleep(10)
                        }
                        viewModel.submitKeyboardInteractiveResponses(listOf("ki-remembered-pw"), rememberPassword = true)
                        pwDeferred.await()
                    }
                    null
                }
            }
        }

        // Initial password dialog had rememberPassword=false, then KI dialog checked rememberPassword=true.
        viewModel.connectSsh(
            profile = profile,
            password = "initial-not-remembered",
            keyOnly = false,
            rememberPassword = false,
        )
        val deadline = System.currentTimeMillis() + 10_000
        while (savedProfiles.isEmpty() && System.currentTimeMillis() < deadline) {
            testDispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(20)
        }
        testDispatcher.scheduler.advanceUntilIdle()
        Thread.sleep(50)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(
            "Outer rememberPassword=false must not erase the password just remembered via KeyboardInteractiveDialog",
            "ki-remembered-pw",
            savedProfiles.last().sshPassword,
        )
    }

    @Test
    fun `locked connection blocks unlock and deletion until fresh BiometricGate ALLOW`() = runTest {
        val id = "locked-prod-1"
        val key = sh.haven.core.data.preferences.ProtectedItemKey.connection(id)

        // Locking an unlocked connection requires no prompt.
        coEvery { preferencesRepository.isItemLocked(key) } returns false
        viewModel.toggleConnectionLocked(id, "Unlock connection", "Authenticate")
        testDispatcher.scheduler.advanceUntilIdle()
        coVerify(exactly = 0) { biometricGate.request(any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { preferencesRepository.setItemLocked(key, true) }

        // While locked, a denied unlock leaves the lock intact.
        coEvery { preferencesRepository.isItemLocked(key) } returns true
        coEvery {
            biometricGate.request(
                label = "Unlock connection",
                detail = "Authenticate",
                timeoutMs = any(),
                signature = null,
                requireFreshAuth = true,
            )
        } returns sh.haven.core.data.keystore.BiometricGate.Decision.DENY

        viewModel.toggleConnectionLocked(id, "Unlock connection", "Authenticate")
        testDispatcher.scheduler.advanceUntilIdle()
        coVerify(exactly = 0) { preferencesRepository.setItemLocked(key, false) }

        // While locked, deleteConnection also fails closed when auth is denied.
        coEvery {
            biometricGate.request(
                label = "Delete locked connection",
                detail = "Authenticate",
                timeoutMs = any(),
                signature = null,
                requireFreshAuth = true,
            )
        } returns sh.haven.core.data.keystore.BiometricGate.Decision.DENY
        viewModel.deleteConnection(id, "Delete locked connection", "Authenticate")
        testDispatcher.scheduler.advanceUntilIdle()
        coVerify(exactly = 0) { repository.delete(id) }

        // Explicit ALLOW permits deletion and clears protected-item metadata.
        coEvery {
            biometricGate.request(
                label = "Delete locked connection",
                detail = "Authenticate",
                timeoutMs = any(),
                signature = null,
                requireFreshAuth = true,
            )
        } returns sh.haven.core.data.keystore.BiometricGate.Decision.ALLOW
        viewModel.deleteConnection(id, "Delete locked connection", "Authenticate")
        testDispatcher.scheduler.advanceUntilIdle()
        coVerify(exactly = 1) { repository.delete(id) }
        coVerify(exactly = 1) { preferencesRepository.clearProtectedItem(key) }
    }

    @Test
    fun `TLS transport profile connects with port forwards and hot-updates rules live`() = runTest {
        val tlsProfile = ConnectionProfile(
            id = "p-tls-gw",
            label = "My TLS Tunnel",
            host = "stunnel.example.com",
            port = 443,
            username = "",
            connectionType = "TLS",
            tunnelConfigId = "t-stunnel-99",
        )
        val rule1 = sh.haven.core.data.db.entities.PortForwardRule(
            id = "pf-1",
            profileId = "p-tls-gw",
            type = sh.haven.core.data.db.entities.PortForwardRule.Type.LOCAL,
            bindAddress = "127.0.0.1",
            bindPort = 15432,
            targetHost = "db.internal",
            targetPort = 5432,
        )
        every { portForwardRepository.observeForProfile("p-tls-gw") } returns flowOf(listOf(rule1))
        val connectedState = sh.haven.core.tunnel.StunnelProfileSessionManager.SessionState(
            sessionId = "tls-p-tls-gw",
            profileId = "p-tls-gw",
            label = "My TLS Tunnel",
            status = sh.haven.core.tunnel.StunnelProfileSessionManager.SessionState.Status.CONNECTED,
        )
        coEvery {
            stunnelProfileSessionManager.connect(
                profileId = "p-tls-gw",
                label = "My TLS Tunnel",
                tunnelConfigId = "t-stunnel-99",
                rules = listOf(rule1),
            )
        } returns connectedState

        viewModel.connect(tlsProfile, "")
        testDispatcher.scheduler.advanceUntilIdle()
        coVerify(exactly = 1) {
            stunnelProfileSessionManager.connect("p-tls-gw", "My TLS Tunnel", "t-stunnel-99", listOf(rule1))
        }

        // Live rule save + delete delegates to stunnelProfileSessionManager when CONNECTED.
        every { stunnelProfileSessionManager.getSessionForProfile("p-tls-gw") } returns connectedState
        val rule2 = sh.haven.core.data.db.entities.PortForwardRule(
            id = "pf-2",
            profileId = "p-tls-gw",
            type = sh.haven.core.data.db.entities.PortForwardRule.Type.DYNAMIC,
            bindAddress = "127.0.0.1",
            bindPort = 11080,
        )
        viewModel.savePortForwardRule(rule2)
        testDispatcher.scheduler.advanceUntilIdle()
        coVerify(exactly = 1) { portForwardRepository.save(rule2) }
        coVerify(exactly = 1) { stunnelProfileSessionManager.upsertRule("p-tls-gw", rule2) }

        viewModel.deletePortForwardRule("pf-1", "p-tls-gw")
        testDispatcher.scheduler.advanceUntilIdle()
        coVerify(exactly = 1) { stunnelProfileSessionManager.removeRule("p-tls-gw", "pf-1") }
        coVerify(exactly = 1) { portForwardRepository.delete("pf-1") }
    }

    @Test
    fun `connectJumpHost honors explicit HavenSshEngine sshlib via clientFactory`() = runTest {
        val jp = jumpProfile("PASSWORD").copy(
            sshPassword = "pw",
            sshOptions = "HavenSshEngine sshlib",
        )
        every { sshSessionManager.getSessionsForProfile("jump") } returns emptyList()
        coEvery { repository.getById("jump") } returns jp
        every { sshSessionManager.registerSession("jump", any(), any(), any()) } returns "jump-sess"
        coEvery { tunnelResolver.havenProxy(any()) } throws IllegalStateException("stop-before-dial")
        val mockClient = mockk<sh.haven.core.ssh.SshConnection>(relaxed = true)
        var seenProfile: ConnectionProfile? = null
        viewModel.clientFactory = { profile ->
            seenProfile = profile
            mockClient
        }

        runCatching { viewModel.connectJumpHost("jump", password = "") }
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(
            sh.haven.core.ssh.SshEngine.SSHLIB,
            seenProfile?.let { sh.haven.core.ssh.sshEngineFromOptionsText(it.sshOptions) },
        )
    }

    @Test
    fun `connectJumpHost auto-selects sshlib for ssh-mldsa jump host keys`() = runTest {
        val mldsaKey = SshKey(
            id = "mldsa-1",
            label = "pq-jump",
            keyType = "ssh-mldsa44-ed25519",
            privateKeyBytes = ByteArray(0),
            publicKeyOpenSsh = "ssh-mldsa44-ed25519 AAAA",
            fingerprintSha256 = "SHA256:pq",
        )
        val jp = jumpProfile("").copy(
            authType = ConnectionProfile.AuthType.KEY,
            keyId = "mldsa-1",
        )
        every { sshSessionManager.getSessionsForProfile("jump") } returns emptyList()
        coEvery { repository.getById("jump") } returns jp
        coEvery { sshKeyRepository.getById("mldsa-1") } returns mldsaKey
        every { sshSessionManager.registerSession("jump", any(), any(), any()) } returns "jump-sess"
        coEvery { tunnelResolver.havenProxy(any()) } throws IllegalStateException("stop-before-dial")
        val mockClient = mockk<sh.haven.core.ssh.SshConnection>(relaxed = true)
        var seenProfile: ConnectionProfile? = null
        viewModel.clientFactory = { profile ->
            seenProfile = profile
            mockClient
        }

        runCatching { viewModel.connectJumpHost("jump", password = "") }
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(
            sh.haven.core.ssh.SshEngine.SSHLIB,
            seenProfile?.let { sh.haven.core.ssh.sshEngineFromOptionsText(it.sshOptions) },
        )
    }

    @Test
    fun `connectMosh honors explicit HavenSshEngine sshlib via clientFactory`() = runTest {
        val profile = ConnectionProfile(
            id = "mosh-sshlib",
            label = "mosh",
            host = "127.0.0.1",
            username = "u",
            connectionType = "SSH",
            useMosh = true,
            sshPassword = "pw",
            authMethods = "PASSWORD",
            sshOptions = "HavenSshEngine sshlib",
        )
        every { moshSessionManager.registerSession(any(), any()) } returns "m-sess"
        coEvery { tunnelResolver.havenProxy(any()) } throws IllegalStateException("stop-before-dial")
        val mockClient = mockk<sh.haven.core.ssh.SshConnection>(relaxed = true)
        var seenProfile: ConnectionProfile? = null
        viewModel.clientFactory = { p ->
            seenProfile = p
            mockClient
        }

        viewModel.connectMosh(profile, password = "", keyOnly = false)
        awaitError()

        assertEquals(
            sh.haven.core.ssh.SshEngine.SSHLIB,
            seenProfile?.let { sh.haven.core.ssh.sshEngineFromOptionsText(it.sshOptions) },
        )
    }

    @Test
    fun `connectEternalTerminal auto-selects sshlib for ssh-mldsa keys`() = runTest {
        val mldsaKey = SshKey(
            id = "mldsa-et",
            label = "pq-et",
            keyType = "ssh-mldsa44-ed25519",
            privateKeyBytes = ByteArray(0),
            publicKeyOpenSsh = "ssh-mldsa44-ed25519 AAAA",
            fingerprintSha256 = "SHA256:pq",
            isEncrypted = true,
        )
        val profile = ConnectionProfile(
            id = "et-mldsa",
            label = "et",
            host = "127.0.0.1",
            username = "u",
            connectionType = "SSH",
            useEternalTerminal = true,
            authMethods = "",
            authType = ConnectionProfile.AuthType.KEY,
            keyId = "mldsa-et",
        )
        coEvery { sshKeyRepository.getById("mldsa-et") } returns mldsaKey
        coEvery { sshKeyRepository.getCertificateBytes("mldsa-et") } returns null
        coEvery { sshKeyRepository.getStoredPassphrase("mldsa-et") } returns null
        coEvery { sshKeyRepository.fetchKeyMaterial("mldsa-et") } returns
            KeyMaterial.Available(byteArrayOf(1))
        every { etSessionManager.registerSession(any(), any()) } returns "et-sess"
        coEvery { tunnelResolver.havenProxy(any()) } throws IllegalStateException("stop-before-dial")
        val mockClient = mockk<sh.haven.core.ssh.SshConnection>(relaxed = true)
        var seenProfile: ConnectionProfile? = null
        viewModel.clientFactory = { p ->
            seenProfile = p
            mockClient
        }

        viewModel.connectEternalTerminal(profile, password = "", keyOnly = true)
        awaitError()

        assertEquals(
            "error was: ${viewModel.error.value}",
            sh.haven.core.ssh.SshEngine.SSHLIB,
            seenProfile?.let { sh.haven.core.ssh.sshEngineFromOptionsText(it.sshOptions) },
        )
    }

    @Test
    fun `deployKey merges global RequirePqKex and RefuseRsa and profile sshOptions`() = runTest {
        every { preferencesRepository.sshRequirePqKex } returns flowOf(true)
        every { preferencesRepository.sshRefuseRsa } returns flowOf(true)
        val deployKeyEntity = SshKey(
            id = "k-deploy",
            label = "deploy",
            keyType = "ssh-ed25519",
            privateKeyBytes = ByteArray(0),
            publicKeyOpenSsh = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAITest user@host",
            fingerprintSha256 = "SHA256:test",
        )
        coEvery { sshKeyRepository.getById("k-deploy") } returns deployKeyEntity
        val profile = ConnectionProfile(
            id = "deploy-1",
            label = "server",
            host = "10.0.0.5",
            username = "u",
            connectionType = "SSH",
            authMethods = "PASSWORD",
            sshPassword = "pw",
            sshOptions = "ServerAliveInterval 25",
        )
        val done = java.util.concurrent.CountDownLatch(1)
        val cfgSlot = slot<ConnectionConfig>()
        val mockClient = mockk<sh.haven.core.ssh.SshConnection>(relaxed = true) {
            coEvery {
                connect(capture(cfgSlot), any(), any(), any(), any(), any(), any(), any(), any())
            } returns null
            coEvery { execCommand(any(), any()) } returns sh.haven.core.ssh.ExecResult(0, "", "")
            every { disconnect() } answers { done.countDown() }
        }
        viewModel.clientFactory = { mockClient }

        viewModel.deployKey(profile, "k-deploy", "pw")
        val deadline = System.currentTimeMillis() + 5_000
        while (done.count > 0 && System.currentTimeMillis() < deadline) {
            testDispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(10)
        }
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue("Expected deployKey to call client.connect", cfgSlot.isCaptured)
        assertEquals("yes", cfgSlot.captured.sshOptions["HavenRequirePqKex"])
        assertEquals("yes", cfgSlot.captured.sshOptions["HavenRefuseRsa"])
        assertEquals("25", cfgSlot.captured.sshOptions["ServerAliveInterval"])
    }

    @Test
    fun `deployKey honours explicit per-profile HavenRequirePqKex no override`() = runTest {
        every { preferencesRepository.sshRequirePqKex } returns flowOf(true)
        every { preferencesRepository.sshRefuseRsa } returns flowOf(true)
        val deployKeyEntity = SshKey(
            id = "k-deploy-2",
            label = "deploy2",
            keyType = "ssh-ed25519",
            privateKeyBytes = ByteArray(0),
            publicKeyOpenSsh = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAITest2 user@host",
            fingerprintSha256 = "SHA256:test2",
        )
        coEvery { sshKeyRepository.getById("k-deploy-2") } returns deployKeyEntity
        val profile = ConnectionProfile(
            id = "deploy-2",
            label = "server2",
            host = "10.0.0.6",
            username = "u",
            connectionType = "SSH",
            authMethods = "PASSWORD",
            sshPassword = "pw",
            sshOptions = "HavenRequirePqKex no",
        )
        val done = java.util.concurrent.CountDownLatch(1)
        val cfgSlot = slot<ConnectionConfig>()
        val mockClient = mockk<sh.haven.core.ssh.SshConnection>(relaxed = true) {
            coEvery {
                connect(capture(cfgSlot), any(), any(), any(), any(), any(), any(), any(), any())
            } returns null
            coEvery { execCommand(any(), any()) } returns sh.haven.core.ssh.ExecResult(0, "", "")
            every { disconnect() } answers { done.countDown() }
        }
        viewModel.clientFactory = { mockClient }

        viewModel.deployKey(profile, "k-deploy-2", "pw")
        val deadline = System.currentTimeMillis() + 5_000
        while (done.count > 0 && System.currentTimeMillis() < deadline) {
            testDispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(10)
        }
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue("Expected deployKey to call client.connect", cfgSlot.isCaptured)
        assertEquals("no", cfgSlot.captured.sshOptions["HavenRequirePqKex"])
        assertEquals("yes", cfgSlot.captured.sshOptions["HavenRefuseRsa"])
    }

    @Test
    fun `maybeAutoDeployKey passes merged global and profile sshOptions on probe and deploy connects`() = runTest {
        every { preferencesRepository.sshRequirePqKex } returns flowOf(true)
        every { preferencesRepository.sshRefuseRsa } returns flowOf(true)
        val localKey = SshKey(
            id = "k-auto",
            label = "auto",
            keyType = "ssh-ed25519",
            privateKeyBytes = byteArrayOf(1, 2, 3),
            publicKeyOpenSsh = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIAuto user@host",
            fingerprintSha256 = "SHA256:auto",
            enabledForAuth = true,
        )
        every { sshKeyRepository.observeAll() } returns flowOf(listOf(localKey))
        coEvery { sshKeyRepository.getById("k-auto") } returns localKey
        coEvery { sshKeyRepository.getCertificateBytes("k-auto") } returns null
        coEvery { sshKeyRepository.fetchKeyMaterial("k-auto") } returns
            KeyMaterial.Available(byteArrayOf(1, 2, 3))
        coEvery { sshKeyRepository.getAllDecryptedDetailed() } returns
            DecryptedKeys(keys = listOf(localKey), declined = emptyList())

        val localProfile = ConnectionProfile(
            id = "local-vm",
            label = "vm",
            host = "127.0.0.1",
            username = "u",
            connectionType = "SSH",
            sshOptions = "ServerAliveInterval 10",
        )

        val seenConfigs = java.util.concurrent.CopyOnWriteArrayList<ConnectionConfig>()
        val disconnects = java.util.concurrent.CountDownLatch(2)
        viewModel.clientFactory = { _ ->
            val callIndex = seenConfigs.size
            mockk<sh.haven.core.ssh.SshConnection>(relaxed = true) {
                coEvery {
                    connect(any(), any(), any(), any(), any(), any(), any(), any(), any())
                } coAnswers {
                    val cfg = firstArg<ConnectionConfig>()
                    seenConfigs += cfg
                    if (callIndex == 0) {
                        throw com.jcraft.jsch.JSchException("Auth fail")
                    }
                    null
                }
                coEvery { execCommand(any(), any()) } returns sh.haven.core.ssh.ExecResult(0, "", "")
                every { disconnect() } answers { disconnects.countDown() }
            }
        }

        viewModel.maybeAutoDeployKey(localProfile, "pw")
        val deadline = System.currentTimeMillis() + 5_000
        while (disconnects.count > 0 && System.currentTimeMillis() < deadline) {
            testDispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(10)
        }
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals("Expected probe connect followed by deploy connect", 2, seenConfigs.size)
        for ((idx, cfg) in seenConfigs.withIndex()) {
            assertEquals("connect[$idx] HavenRequirePqKex", "yes", cfg.sshOptions["HavenRequirePqKex"])
            assertEquals("connect[$idx] HavenRefuseRsa", "yes", cfg.sshOptions["HavenRefuseRsa"])
            assertEquals("connect[$idx] ServerAliveInterval", "10", cfg.sshOptions["ServerAliveInterval"])
        }
    }

    @Test
    fun `connectEternalTerminal with jumpProfileId forwards ET port via jump host and logs Phase 2 transport errors`() = runTest {
        val jumpClient = mockk<sh.haven.core.ssh.SshConnection>(relaxed = true) {
            every { setPortForwardingL("127.0.0.1", 0, "10.99.0.15", 2022) } returns 45123
        }
        val jumpSession = SshSessionManager.SessionState(
            sessionId = "jump-sess-1",
            profileId = "jump-prof",
            label = "Bastion",
            status = SshSessionManager.SessionState.Status.CONNECTED,
            client = jumpClient,
        )
        every { sshSessionManager.getSessionsForProfile("jump-prof") } returns listOf(jumpSession)
        every { sshSessionManager.sessions } returns MutableStateFlow(mapOf("jump-sess-1" to jumpSession))
        val mockLease = mockk<SshSessionManager.TunnelLease>(relaxed = true)
        every {
            sshSessionManager.acquireTunnelLease("jump-sess-1", "et-behind-jump", 45123, any())
        } returns mockLease

        val targetBootstrapClient = mockk<sh.haven.core.ssh.SshConnection>(relaxed = true) {
            coEvery {
                connect(any(), any(), any(), any(), any(), any(), any(), any(), any())
            } returns null
            coEvery { execCommand(match { it.contains("etterminal") }, any()) } returns
                sh.haven.core.ssh.ExecResult(
                    exitStatus = 0,
                    stdout = "IDPASSKEY:XXX1234567890abc/0123456789abcdef0123456789abcdef\n",
                    stderr = "",
                )
        }
        viewModel.clientFactory = { targetBootstrapClient }

        val hostSlot = slot<String>()
        val portSlot = slot<Int>()
        val leaseSlot = slot<java.io.Closeable>()
        val errorCbSlot = slot<(String, String?) -> Unit>()
        val connectDone = java.util.concurrent.CountDownLatch(1)
        every { etSessionManager.registerSession("et-behind-jump", "Internal ET") } returns "et-sess-99"
        every {
            etSessionManager.connectSession(
                sessionId = "et-sess-99",
                serverHost = capture(hostSlot),
                etPort = capture(portSlot),
                clientId = "XXX1234567890abc",
                passkey = "0123456789abcdef0123456789abcdef",
                sshClient = targetBootstrapClient,
                verboseBuffer = any(),
                socketDialer = null,
                tunnelLease = capture(leaseSlot),
                onTransportError = capture(errorCbSlot),
            )
        } answers { connectDone.countDown() }

        val profile = ConnectionProfile(
            id = "et-behind-jump",
            label = "Internal ET",
            host = "10.99.0.15",
            port = 22,
            etPort = 2022,
            username = "dev",
            connectionType = "SSH",
            useEternalTerminal = true,
            jumpProfileId = "jump-prof",
            authMethods = "PASSWORD",
            sshPassword = "secret",
        )

        viewModel.connectEternalTerminal(profile, password = "secret", keyOnly = false)
        val deadline = System.currentTimeMillis() + 5_000
        while (connectDone.count > 0 && System.currentTimeMillis() < deadline) {
            testDispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(10)
        }
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue("Expected etSessionManager.connectSession to be called", connectDone.count == 0L)
        assertEquals("127.0.0.1", hostSlot.captured)
        assertEquals(45123, portSlot.captured)
        verify { jumpClient.setPortForwardingL("127.0.0.1", 0, "10.99.0.15", 2022) }
        leaseSlot.captured.close()
        verify { mockLease.close() }

        // Simulate Phase-2 EtTransport failure and verify it logs ConnectionLog.Status.FAILED
        errorCbSlot.captured.invoke("Connection refused (port 2022)", "+5ms [EtTransport] ERROR")
        testDispatcher.scheduler.advanceUntilIdle()

        coVerify {
            connectionLogRepository.logEvent(
                "et-behind-jump",
                sh.haven.core.data.db.entities.ConnectionLog.Status.FAILED,
                details = match { it.contains("10.99.0.15:2022") && it.contains("Connection refused") },
                verboseLog = "+5ms [EtTransport] ERROR",
            )
        }
    }
}
