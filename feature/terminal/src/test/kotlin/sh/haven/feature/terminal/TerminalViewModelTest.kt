package sh.haven.feature.terminal

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk

import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import sh.haven.core.et.EtSessionManager
import sh.haven.core.local.LocalSessionManager
import sh.haven.core.mosh.MoshSessionManager
import sh.haven.core.reticulum.ReticulumSessionManager
import sh.haven.core.ssh.SshClient
import sh.haven.core.ssh.SshSessionManager

class TerminalViewModelTest {

    // The ViewModel's init launches eight `sessions.collect { syncSessions() }`
    // collectors. Without a pinned Main dispatcher viewModelScope falls back
    // to EmptyCoroutineContext and they run on Dispatchers.Default — real
    // threads, parallel with the test body — where a reconcile to zero tabs
    // calls resetModifiers() and drops the Ctrl/Alt locks a test just set.
    private val testDispatcher = StandardTestDispatcher()

    private lateinit var sessionManager: SshSessionManager
    private lateinit var reticulumSessionManager: ReticulumSessionManager
    private lateinit var moshSessionManager: MoshSessionManager
    private lateinit var etSessionManager: EtSessionManager
    private lateinit var localSessionManager: LocalSessionManager
    private lateinit var localSessions: MutableStateFlow<Map<String, LocalSessionManager.SessionState>>
    private lateinit var umlGuestManager: sh.haven.core.local.uml.UmlGuestManager
    private lateinit var btSerialSessionManager: sh.haven.core.btserial.BtSerialSessionManager
    private lateinit var bleSerialSessionManager: sh.haven.core.bleserial.BleSerialSessionManager
    private lateinit var bleSerialSessions:
        MutableStateFlow<Map<String, sh.haven.core.bleserial.BleSerialSessionManager.SessionState>>
    private lateinit var usbSerialSessionManager: sh.haven.core.usbserial.UsbSerialSessionManager
    private lateinit var telnetSessionManager: sh.haven.core.telnet.TelnetSessionManager
    private lateinit var telnetSessions:
        MutableStateFlow<Map<String, sh.haven.core.telnet.TelnetSessionManager.SessionState>>
    private lateinit var sshEmulatorOwner: SshTerminalEmulatorOwner
    private lateinit var connectionRepository: sh.haven.core.data.repository.ConnectionRepository
    private lateinit var attachCoordinator: sh.haven.feature.sftp.attach.TerminalAttachCoordinator
    private lateinit var viewModel: TerminalViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        sessionManager = SshSessionManager(mockk(relaxed = true), mockk(relaxed = true))
        reticulumSessionManager = mockk<ReticulumSessionManager>(relaxed = true) {
            every { sessions } returns MutableStateFlow(emptyMap())
        }
        moshSessionManager = mockk<MoshSessionManager>(relaxed = true) {
            every { sessions } returns MutableStateFlow(emptyMap())
        }
        etSessionManager = mockk<EtSessionManager>(relaxed = true) {
            every { sessions } returns MutableStateFlow(emptyMap())
        }
        localSessions = MutableStateFlow(emptyMap())
        localSessionManager = mockk<LocalSessionManager>(relaxed = true) {
            every { sessions } returns localSessions
        }
        umlGuestManager = mockk<sh.haven.core.local.uml.UmlGuestManager>(relaxed = true) {
            every { sessions } returns MutableStateFlow(emptyMap())
        }
        btSerialSessionManager = mockk(relaxed = true) {
            every { sessions } returns MutableStateFlow(emptyMap())
        }
        // #465: stubbed ONCE here, then driven by mutating the flow. The
        // ViewModel's init launches collectors that read these mocks, so a
        // later `every { sessions } ...` would put MockK into recording mode
        // while another thread is invoking the same mock — which throws
        // MockKException rather than failing an assertion, and only when the
        // collectors happen to be live (CI, loaded runner).
        bleSerialSessions = MutableStateFlow(emptyMap())
        bleSerialSessionManager = mockk(relaxed = true) {
            every { sessions } returns bleSerialSessions
        }
        usbSerialSessionManager = mockk(relaxed = true) {
            every { sessions } returns MutableStateFlow(emptyMap())
        }
        // #465 shape: stubbed ONCE here, then driven by mutating the flow. Not a
        // bare relaxed mock: reconcileSessions reads .sessions.value on every
        // pass, and a relaxed StateFlow hands back a relaxed Map that fails the
        // cast. Same shape as usbSerialSessionManager above.
        telnetSessions = MutableStateFlow(emptyMap())
        telnetSessionManager = mockk(relaxed = true) {
            every { sessions } returns telnetSessions
            // A relaxed mock hands back child mocks for nullable returns, which
            // would make the reattach gate true and let reconcileSessions reach
            // TerminalEmulatorFactory — no main looper here, so it NPEs into the
            // next test. Keep both gates closed (same seam as bundleFor below).
            every { getActiveSession(any()) } returns null
            every { createTerminalSession(any(), any()) } returns null
        }
        // No connect-time bundle in unit tests (the real emulator needs JNI),
        // so the SSH adopt branch skips — matching the old isReadyForTerminal skip.
        sshEmulatorOwner = mockk(relaxed = true) {
            every { bundleFor(any()) } returns null
        }
        connectionRepository = mockk(relaxed = true)
        attachCoordinator = mockk(relaxed = true)
        viewModel = newViewModel()
    }

    private fun newViewModel(
        sudoUnlocker: SudoPasswordUnlocker = mockk(relaxed = true),
    ): TerminalViewModel = TerminalViewModel(
        mockk(relaxed = true),
        sessionManager,
        mockk(relaxed = true), // SshSessionAttacher
        reticulumSessionManager,
        moshSessionManager,
        etSessionManager,
        btSerialSessionManager,
        bleSerialSessionManager,
        usbSerialSessionManager,
        telnetSessionManager,
        mockk<sh.haven.core.usb.UsbBroker>(relaxed = true),
        localSessionManager,
        umlGuestManager,
        mockk(relaxed = true), // HostKeyVerifier
        mockk(relaxed = true), // FidoAuthenticator
        mockk(relaxed = true), // KeystoreSshKeySigner
        mockk(relaxed = true), // UserPreferencesRepository
        InlineImageConsentRegistry(),
        connectionRepository,
        mockk(relaxed = true), // TunnelResolver
        sh.haven.core.data.agent.AgentUiCommandBus(),
        sh.haven.core.data.message.UserMessageBus(),
        attachCoordinator,
        sh.haven.feature.terminal.agent.TerminalSessionRegistry(),
        sshEmulatorOwner,
        mockk(relaxed = true), // BarcodeDecoder
        mockk(relaxed = true), // TextRecognizer
        sudoUnlocker,
    )

    @After
    fun tearDown() {
        // A tab-creating test leaves the VM's collectors and any in-flight
        // withContext(IO) hop alive; their next Main resume lands after
        // resetMain and the uncaught exception is charged to the NEXT test.
        // Pump the dispatcher with real time while Main is still set so
        // those continuations land here instead.
        repeat(30) {
            testDispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(10)
        }
        Dispatchers.resetMain()
        io.mockk.unmockkStatic(android.os.Looper::class)
        io.mockk.unmockkObject(org.connectbot.terminal.TerminalEmulatorFactory.Companion)
    }

    @Test
    fun `initially has no tabs`() {
        assertEquals(0, viewModel.tabs.value.size)
        assertEquals(0, viewModel.activeTabIndex.value)
    }

    // #688: v5.89.24 crashed on launch (NPE in TerminalViewModel.<init>).
    // The #601 fix wrapped syncSessions() in syncMutex.withLock, but the
    // mutex was declared AFTER the init block that launches the session
    // collectors. viewModelScope is Dispatchers.Main.immediate, so a
    // collector's first StateFlow emission runs syncSessions() synchronously
    // inside the constructor - before Kotlin's declaration-order property
    // initialiser assigns the Mutex - dereferencing a null syncMutex. The
    // reporter's stack (HiltViewModelFactory.createViewModel -> <init> ->
    // collect -> emit -> NPE) is exactly that synchronous path. The class
    // harness pins Main to a StandardTestDispatcher, whose launch bodies are
    // queued rather than run in the caller's stack, so no existing test ever
    // executed a collector during construction. This test pins an eager
    // (Unconfined) Main so the first emission runs the reconcile inside the
    // constructor, reproducing the device path: pre-fix the NPE surfaces
    // here, post-fix construction completes.
    @Test
    fun `constructing the view model with an eager main dispatcher does not crash`() {
        val eager = UnconfinedTestDispatcher()
        Dispatchers.setMain(eager)
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        var uncaught: Throwable? = null
        Thread.setDefaultUncaughtExceptionHandler { _, t -> uncaught = t }
        try {
            val vm = try {
                newViewModel()
            } catch (t: Throwable) {
                uncaught = uncaught ?: t
                null
            }
            assertNull("constructing TerminalViewModel on an eager Main dispatcher crashed (#688)", uncaught)
            assertNotNull(vm)
            assertEquals(0, vm!!.tabs.value.size)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previousHandler)
            Dispatchers.setMain(testDispatcher)
        }
    }

    // v5.89.0 bug, user-reported: Take photo / Send file from a LOCAL shell
    // tab passed the local tab's DB profile id as the attach carrier, so the
    // Files tab pre-selected a local destination the pick banner can never
    // confirm (there is no upload protocol to a local destination) and the
    // flow dead-ended with nothing offered. The local profile must be
    // stripped before the request is published so the banner offers remote
    // destinations, exactly as it does for the other attach origins.
    private fun kotlinx.coroutines.test.TestScope.runAttach(
        profileId: String?,
        activeTabCwd: String? = null,
    ) {
        coEvery { attachCoordinator.attach(any(), any(), any()) } returns null
        // Uri.parse is stubbed to null under unit tests (returnDefaultValues),
        // and the flow only forwards the uri — a mock does the same job.
        viewModel.runAttachFlow(
            files = listOf(
                sh.haven.feature.sftp.attach.TerminalAttachCoordinator.AttachFile(
                    mockk<android.net.Uri>(relaxed = true), "photo.jpg", 1234L,
                ),
            ),
            initialProfileId = profileId,
            activeTabCwd = activeTabCwd,
        )
        advanceUntilIdle()
    }

    /** Stub [profileId] as a reachable (non-local) remote profile. */
    private fun stubRemote(profileId: String) {
        coEvery { connectionRepository.getById(profileId) } returns
            sh.haven.core.data.db.entities.ConnectionProfile(
                label = "Server", host = "server.example.com", username = "ian",
            )
    }

    @Test
    fun `attach from a local tab strips the local carrier profile`() = runTest(testDispatcher) {
        coEvery { connectionRepository.getById("profile-under-test") } returns
            sh.haven.core.data.db.entities.ConnectionProfile(
                label = "Local Shell", host = "", username = "", connectionType = "LOCAL",
            )

        runAttach("profile-under-test")

        coVerify(exactly = 1) { attachCoordinator.attach(any(), null, any()) }
    }

    @Test
    fun `attach from a remote tab keeps the carrier profile`() = runTest(testDispatcher) {
        coEvery { connectionRepository.getById("profile-under-test") } returns
            sh.haven.core.data.db.entities.ConnectionProfile(
                label = "Server", host = "server.example.com", username = "ian",
            )

        runAttach("profile-under-test")

        coVerify(exactly = 1) {
            attachCoordinator.attach(any(), "profile-under-test", any())
        }
    }

    @Test
    fun `an empty pick starts no attach`() = runTest(testDispatcher) {
        viewModel.runAttachFlow(files = emptyList(), initialProfileId = "profile-under-test")
        advanceUntilIdle()

        coVerify(exactly = 0) { attachCoordinator.attach(any(), any(), any()) }
    }

    // #981: the picker should open in the tab's current directory. The tab's
    // cwd is the raw OSC 7 payload (`file://host/path`); the flow parses the
    // path component and forwards it with the request.
    @Test
    fun `attach forwards the tab's OSC 7 directory to the picker`() = runTest(testDispatcher) {
        stubRemote("profile-under-test")

        runAttach("profile-under-test", activeTabCwd = "file://server.example.com/home/ian")

        coVerify(exactly = 1) {
            attachCoordinator.attach(any(), "profile-under-test", "/home/ian")
        }
    }

    @Test
    fun `the OSC 7 directory is percent-decoded`() = runTest(testDispatcher) {
        stubRemote("profile-under-test")

        runAttach("profile-under-test", activeTabCwd = "file://h/a%20b/c%C3%A9")

        coVerify(exactly = 1) {
            attachCoordinator.attach(any(), "profile-under-test", "/a b/cé")
        }
    }

    @Test
    fun `a tab that reported no directory attaches without one`() = runTest(testDispatcher) {
        stubRemote("profile-under-test")

        runAttach("profile-under-test", activeTabCwd = null)

        coVerify(exactly = 1) {
            attachCoordinator.attach(any(), "profile-under-test", null)
        }
    }

    @Test
    fun `a local tab's directory is dropped with its carrier profile`() = runTest(testDispatcher) {
        coEvery { connectionRepository.getById("profile-under-test") } returns
            sh.haven.core.data.db.entities.ConnectionProfile(
                label = "Local Shell", host = "", username = "", connectionType = "LOCAL",
            )

        runAttach("profile-under-test", activeTabCwd = "file://localhost/home/ian")

        coVerify(exactly = 1) { attachCoordinator.attach(any(), null, null) }
    }

    @Test
    fun `a non-OSC-7 cwd payload is not forwarded`() = runTest(testDispatcher) {
        stubRemote("profile-under-test")

        // Not a file:// URI (some shells emit a bare path): ambiguous whether
        // it is a path or a host, so the picker opens as it does today.
        runAttach("profile-under-test", activeTabCwd = "/home/ian")

        coVerify(exactly = 1) {
            attachCoordinator.attach(any(), "profile-under-test", null)
        }
    }

    @Test
    fun `a file URI without a path component is not forwarded`() = runTest(testDispatcher) {
        stubRemote("profile-under-test")

        runAttach("profile-under-test", activeTabCwd = "file://server.example.com")

        coVerify(exactly = 1) {
            attachCoordinator.attach(any(), "profile-under-test", null)
        }
    }

    @Test
    fun `syncSessions with no sessions produces no tabs`() {
        runBlocking { viewModel.syncSessions() }
        assertEquals(0, viewModel.tabs.value.size)
    }

    @Test
    fun `syncSessions skips CONNECTING sessions`() {
        val client = mockk<SshClient>(relaxed = true)
        sessionManager.registerSession("profile1", "Server", client)
        // Status is CONNECTING, no shell channel

        runBlocking { viewModel.syncSessions() }
        assertEquals(0, viewModel.tabs.value.size)
    }

    @Test
    fun `syncSessions skips CONNECTED sessions without shell channel`() {
        val client = mockk<SshClient>(relaxed = true)
        val sessionId = sessionManager.registerSession("profile1", "Server", client)
        sessionManager.updateStatus(sessionId, SshSessionManager.SessionState.Status.CONNECTED)
        // No shell channel attached

        runBlocking { viewModel.syncSessions() }
        assertEquals(0, viewModel.tabs.value.size)
    }

    @Test
    fun `selectTab with no tabs is no-op`() {
        viewModel.selectTab(2)
        assertEquals(0, viewModel.activeTabIndex.value)
    }

    @Test
    fun `closeTab removes from session manager`() {
        val client = mockk<SshClient>(relaxed = true)
        val sessionId = sessionManager.registerSession("profile1", "Server", client)
        viewModel.closeTab(sessionId)

        assertEquals(null, sessionManager.getSession(sessionId))
    }

    @Test
    fun `closeTab on a jump host closes its shell without dropping dependent session`() {
        val jumpClient = mockk<SshClient>(relaxed = true)
        val leafClient = mockk<SshClient>(relaxed = true)
        val shell = mockk<sh.haven.core.ssh.ShellChannel>(relaxed = true) {
            every { isConnected } returns true
        }
        val jumpSid = sessionManager.registerSession("server1", "Server 1", jumpClient)
        sessionManager.updateStatus(jumpSid, SshSessionManager.SessionState.Status.CONNECTED)
        sessionManager.attachShellChannel(jumpSid, shell)
        sessionManager.createTerminalSession(jumpSid, { _, _, _ -> })

        val leafSid = sessionManager.registerSession("server2", "Server 2", leafClient)
        sessionManager.setJumpSessionId(leafSid, jumpSid)
        sessionManager.updateStatus(leafSid, SshSessionManager.SessionState.Status.CONNECTED)

        viewModel.closeTab(jumpSid)

        assertEquals(
            "dependent session must survive closing jump host's terminal tab",
            SshSessionManager.SessionState.Status.CONNECTED,
            sessionManager.getSession(leafSid)?.status,
        )
        val jumpState = sessionManager.getSession(jumpSid)
        assertEquals(SshSessionManager.SessionState.Status.CONNECTED, jumpState?.status)
        assertEquals(null, jumpState?.terminalSession)
        assertEquals(null, jumpState?.shellChannel)
        verify(exactly = 0) { jumpClient.disconnect() }
    }

    @Test
    fun `closeTab tears down a BLE-serial session`() {
        // Regression: removeTabAndSync only knew SSH/mosh/et/local/reticulum, so a
        // serial session fell through to reticulum (no-op), stayed alive, and
        // syncSessions rebuilt its tab — the tab wouldn't close.
        val sessionId = "ble-1"
        // Drive the already-stubbed flow rather than re-stubbing the mock (#465).
        bleSerialSessions.value = mapOf(sessionId to mockk(relaxed = true))

        viewModel.closeTab(sessionId)

        verify { bleSerialSessionManager.removeSession(sessionId) }
    }

    @Test
    fun `closeTab tears down a telnet session`() {
        // Regression: removeTabAndSync had no TELNET branch, so a telnet
        // session fell through to reticulum (no-op), stayed CONNECTED, and
        // syncSessions rebuilt its tab — the tab wouldn't close, and every
        // close-then-resync cycle compounded duplicate tabs for one session.
        val sessionId = "telnet-1"
        telnetSessions.value = mapOf(
            sessionId to sh.haven.core.telnet.TelnetSessionManager.SessionState(
                sessionId = sessionId,
                profileId = "profile-telnet",
                label = "Telnet: host:23",
                host = "host",
                port = 23,
                status = sh.haven.core.telnet.TelnetSessionManager.SessionState.Status.CONNECTED,
            )
        )

        viewModel.closeTab(sessionId)

        verify { telnetSessionManager.removeSession(sessionId) }
    }

    @Test
    fun `closeSession removes telnet sessions for the profile`() {
        val sessionId = "telnet-2"
        telnetSessions.value = mapOf(
            sessionId to sh.haven.core.telnet.TelnetSessionManager.SessionState(
                sessionId = sessionId,
                profileId = "profile-telnet",
                label = "Telnet: host:23",
                host = "host",
                port = 23,
                status = sh.haven.core.telnet.TelnetSessionManager.SessionState.Status.CONNECTED,
            )
        )

        viewModel.closeSession("profile-telnet")

        verify { telnetSessionManager.removeAllSessionsForProfile("profile-telnet") }
    }

    @Test
    fun `closeSession removes all sessions for profile`() {
        val c1 = mockk<SshClient>(relaxed = true)
        val c2 = mockk<SshClient>(relaxed = true)
        sessionManager.registerSession("profile1", "Server", c1)
        sessionManager.registerSession("profile1", "Server", c2)

        viewModel.closeSession("profile1")

        assertEquals(0, sessionManager.getSessionsForProfile("profile1").size)
    }

    // #601: a second Reticulum session connected, the notification counted
    // two sessions, but no tab ever appeared and every later sync logged
    // "CONNECTED but not ready for terminal" with no createTerminalSession
    // line. syncSessions snapshots the session maps, then suspends at the
    // withContext(Dispatchers.IO) profile batch; nine collectors fire it
    // concurrently, so a pass whose snapshot predates the new CONNECTED
    // session resumes with a stale activeRnsIds and its removal logic deletes
    // the tab a concurrent pass just created — untracking it without
    // detaching, which leaves reticulumSession non-null forever. The fix
    // serialises syncSessions so a pass can never act on a stale snapshot.
    @Test
    fun `a concurrent syncSessions pass cannot delete a tab it snapshotted away`() =
        runTest(testDispatcher) {
            // Real manager over a mocked transport: createTerminalSession
            // actually sets reticulumSession, so the not-ready gate is the
            // production one rather than a stubbed boolean.
            val transport = mockk<sh.haven.core.reticulum.ReticulumTransport>(relaxed = true)
            // transport.init stays relaxed (returns "") — connectSession only
            // logs the identity; a relaxed mock also matches the null
            // ifac/dialer args, which any() would not.
            val shell = mockk<sh.haven.core.reticulum.RnshShellSession>(relaxed = true)
            // A relaxed mock's Flow completes on collect, which ReticulumSession
            // reads as "output flow ended" → DISCONNECTED. Keep it open.
            every { shell.output } returns
                kotlinx.coroutines.flow.MutableSharedFlow(extraBufferCapacity = 8)
            // A relaxed mock's exitCode.await() completes immediately, which
            // ReticulumSession reads as an exit → onDisconnected → a status
            // emission whose Main-dispatched collector wake can land after
            // resetMain and poison the next test. Keep it pending.
            every { shell.exitCode } returns kotlinx.coroutines.CompletableDeferred()
            coEvery { transport.openSession(any(), any(), any()) } returns shell
            val rnsManager = sh.haven.core.reticulum.ReticulumSessionManager(
                transport, mockk(relaxed = true),
            )
            // The RNS tab branch builds a real TerminalEmulator, whose default
            // looper arg reads Looper.getMainLooper() — null in a plain JVM
            // test, and the $default bridge evaluates it before dispatching to
            // the stubbed create, so both the static and the factory are
            // stubbed. The tab machinery only needs an emulator to exist.
            io.mockk.mockkStatic(android.os.Looper::class)
            every { android.os.Looper.getMainLooper() } returns mockk(relaxed = true)
            io.mockk.mockkObject(org.connectbot.terminal.TerminalEmulatorFactory.Companion)
            every { org.connectbot.terminal.TerminalEmulatorFactory.create(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
                mockk<org.connectbot.terminal.TerminalEmulator>(relaxed = true)
            // The VM reads reticulumSessionManager.sessions.value on every
            // sync — delegate to the real manager's flow so the snapshot it
            // acts on carries the reticulumSession field createTerminalSession
            // sets, exactly as production does.
            every { reticulumSessionManager.sessions } returns rnsManager.sessions
            every { reticulumSessionManager.isReadyForTerminal(any()) } answers {
                val s = rnsManager.sessions.value[firstArg<String>()]
                s?.status == sh.haven.core.reticulum.ReticulumSessionManager.SessionState.Status.CONNECTED &&
                    s.reticulumSession == null
            }
            every { reticulumSessionManager.createTerminalSession(any(), any()) } answers {
                rnsManager.createTerminalSession(firstArg(), secondArg())
            }

            // syncSessions suspends at its withContext(Dispatchers.IO) profile
            // batch — on a real thread, invisible to the test scheduler — so
            // the two passes are launched directly and synchronised on
            // latches: pass A parks inside its batch, pass B runs to tab
            // creation, then pass A resumes on its stale snapshot. This is
            // what nine collectors firing on different emissions do on their
            // own in production.
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val parked = java.util.concurrent.atomic.AtomicBoolean(false)
            var firstFetch = true
            coEvery { connectionRepository.getById("p1") } coAnswers {
                if (firstFetch) {
                    firstFetch = false
                    parked.set(true)
                    gate.await()
                }
                null
            }

            // An SSH session (CONNECTING, so never a tab) gives both passes a
            // profile to fetch — the first fetch parks, the second returns.
            sessionManager.registerSession("p1", "Server", mockk<SshClient>(relaxed = true))

            // Pass A snapshots rnsSessions while it is still empty, then
            // parks in its profile batch.
            val passA = launch { viewModel.syncSessions() }
            withContext(Dispatchers.IO) {
                while (!parked.get()) kotlinx.coroutines.delay(2)
            }

            // The RNS session connects while pass A is parked. The stubbed
            // sessions flow delegates to the manager, so the next snapshot
            // sees it CONNECTED.
            val rnsId = rnsManager.registerSession("rns-p", "RNS", "deadbeef")
            rnsManager.connectSession(rnsId, "/tmp", "127.0.0.1", 37428)

            // Pass B sees the session and creates its tab while A is parked.
            // B's own profile batch runs on a real IO thread, so the wait
            // alternates scheduler steps with wall-clock time; bounded so a
            // fixed pass (post-fix, B queues on the mutex and the tab only
            // appears after A finishes) falls through instead of hanging.
            val passB = launch { viewModel.syncSessions() }
            val deadline = System.currentTimeMillis() + 2_000
            while (viewModel.tabs.value.none { it.transportType == "RETICULUM" } &&
                System.currentTimeMillis() < deadline
            ) {
                testDispatcher.scheduler.advanceUntilIdle()
                Thread.sleep(2)
            }

            // Pass A resumes on its stale snapshot (rnsSessions empty).
            gate.complete(Unit)
            advanceUntilIdle()
            passA.join()
            passB.join()

            // A later reconcile (what every subsequent emission does): the
            // tab must still be there. Pre-fix, pass A deleted it and the
            // not-ready gate skips the session forever.
            viewModel.syncSessions()

            assertEquals(
                "the RNS tab must survive a concurrent sync pass",
                1,
                viewModel.tabs.value.count { it.transportType == "RETICULUM" },
            )

        }

    // #728: the last tab emptying on its own (session exited / transport
    // dropped) returns to Connect only when that session had actually been up
    // for a moment — a connect that fails right away stays put so the error
    // is visible (the #208 flicker). The real-RNS recipe from the #601 test
    // gives a genuine tab whose openedAtMs the reconcile pass carries across.
    private fun stubRealRnsManager(): sh.haven.core.reticulum.ReticulumSessionManager {
        val transport = mockk<sh.haven.core.reticulum.ReticulumTransport>(relaxed = true)
        val shell = mockk<sh.haven.core.reticulum.RnshShellSession>(relaxed = true)
        // A relaxed mock's Flow completes on collect → DISCONNECTED; keep open.
        every { shell.output } returns
            kotlinx.coroutines.flow.MutableSharedFlow(extraBufferCapacity = 8)
        every { shell.exitCode } returns kotlinx.coroutines.CompletableDeferred()
        coEvery { transport.openSession(any(), any(), any()) } returns shell
        val rnsManager = sh.haven.core.reticulum.ReticulumSessionManager(
            transport, mockk(relaxed = true),
        )
        io.mockk.mockkStatic(android.os.Looper::class)
        every { android.os.Looper.getMainLooper() } returns mockk(relaxed = true)
        io.mockk.mockkObject(org.connectbot.terminal.TerminalEmulatorFactory.Companion)
        every { org.connectbot.terminal.TerminalEmulatorFactory.create(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            mockk<org.connectbot.terminal.TerminalEmulator>(relaxed = true)
        every { reticulumSessionManager.sessions } returns rnsManager.sessions
        every { reticulumSessionManager.isReadyForTerminal(any()) } answers {
            val s = rnsManager.sessions.value[firstArg<String>()]
            s?.status == sh.haven.core.reticulum.ReticulumSessionManager.SessionState.Status.CONNECTED &&
                s.reticulumSession == null
        }
        every { reticulumSessionManager.createTerminalSession(any(), any()) } answers {
            rnsManager.createTerminalSession(firstArg(), secondArg())
        }
        // closeTab's removeSession must reach the real manager, or the
        // session stays CONNECTED and the next reconcile rebuilds the tab.
        every { reticulumSessionManager.removeSession(any()) } answers {
            rnsManager.removeSession(firstArg())
        }
        return rnsManager
    }

    private fun awaitRnsTab() {
        val deadline = System.currentTimeMillis() + 2_000
        while (viewModel.tabs.value.none { it.transportType == "RETICULUM" } &&
            System.currentTimeMillis() < deadline
        ) {
            testDispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(2)
        }
    }

    @Test
    fun `the last tab dying after being open returns to Connect`() = runTest(testDispatcher) {
        viewModel.naturalEmptyBounceMinMs = 0L
        val rnsManager = stubRealRnsManager()
        val rnsId = rnsManager.registerSession("rns-p", "RNS", "deadbeef")
        rnsManager.connectSession(rnsId, "/tmp", "127.0.0.1", 37428)
        viewModel.syncSessions()
        awaitRnsTab()
        assertEquals(1, viewModel.tabs.value.size)
        assertEquals(false, viewModel.navigateToConnections.value)

        rnsManager.removeSession(rnsId)
        viewModel.syncSessions()
        advanceUntilIdle()

        assertEquals(0, viewModel.tabs.value.size)
        assertEquals(
            "a session that was up and then died should bounce to Connect",
            true, viewModel.navigateToConnections.value,
        )
    }

    @Test
    fun `the last tab dying right after connect does not bounce`() = runTest(testDispatcher) {
        viewModel.naturalEmptyBounceMinMs = 60_000L
        val rnsManager = stubRealRnsManager()
        val rnsId = rnsManager.registerSession("rns-p", "RNS", "deadbeef")
        rnsManager.connectSession(rnsId, "/tmp", "127.0.0.1", 37428)
        viewModel.syncSessions()
        awaitRnsTab()
        assertEquals(1, viewModel.tabs.value.size)

        rnsManager.removeSession(rnsId)
        viewModel.syncSessions()
        advanceUntilIdle()

        assertEquals(0, viewModel.tabs.value.size)
        assertEquals(
            "a connect that failed right away must stay on Terminal (#208)",
            false, viewModel.navigateToConnections.value,
        )
    }

    @Test
    fun `an explicit close of the last tab returns to Connect even when young`() =
        runTest(testDispatcher) {
            viewModel.naturalEmptyBounceMinMs = 60_000L
            val rnsManager = stubRealRnsManager()
            val rnsId = rnsManager.registerSession("rns-p", "RNS", "deadbeef")
            rnsManager.connectSession(rnsId, "/tmp", "127.0.0.1", 37428)
            viewModel.syncSessions()
            awaitRnsTab()
            assertEquals(1, viewModel.tabs.value.size)

            viewModel.closeTab(rnsId)
            // removeTabAndSync launches syncSessions, which hops to the real
            // Dispatchers.IO for its profile batch — advanceUntilIdle alone
            // can return before that resumes (same shape as the init-reconcile
            // flake above), so pump until the bounce lands, bounded.
            val deadline = System.currentTimeMillis() + 2_000
            while (!viewModel.navigateToConnections.value &&
                System.currentTimeMillis() < deadline
            ) {
                testDispatcher.scheduler.advanceUntilIdle()
                Thread.sleep(10)
            }

            assertEquals(0, viewModel.tabs.value.size)
            assertEquals(
                "an explicit close bounces unconditionally",
                true, viewModel.navigateToConnections.value,
            )
        }

    @Test
    fun `selectTabByProfileId with no matching tab is no-op`() {
        viewModel.selectTabByProfileId("nonexistent")
        assertEquals(0, viewModel.activeTabIndex.value)
    }

    @Test
    fun `selectTabBySessionId with no matching tab is no-op`() {
        viewModel.selectTabBySessionId("nonexistent")
        assertEquals(0, viewModel.activeTabIndex.value)
    }

    // The toolbar dispatches its nav keys by key code, not bytes, so a tapped
    // Ctrl only reaches them through this mask. It was hardcoded to 0, which is
    // why Ctrl+End sent a bare End.
    @Test
    fun `a tapped Ctrl reaches the toolbar's own keys as the vterm mask`() {
        assertEquals(0, viewModel.toolbarModifierMask())

        viewModel.toggleCtrl()
        assertEquals(4, viewModel.toolbarModifierMask())

        viewModel.toggleAlt()
        assertEquals(6, viewModel.toolbarModifierMask())
    }

    @Test
    fun `a one-shot Ctrl is spent by the keystroke that used it`() {
        viewModel.toggleCtrl()
        viewModel.clearStickyModifiers()

        assertEquals(false, viewModel.ctrlActive.value)
        assertEquals(0, viewModel.toolbarModifierMask())
    }

    // #522, round two: the requester's follow-up settled the lock's meaning —
    // locked (blue) means every keypress carries Ctrl until the user taps it
    // off. No keystroke budget: v5.87.8's release-after-two was both broken in
    // practice (a second consume site spent the modifier after ONE press) and
    // not what the requester wanted once they had it under their fingers.
    @Test
    fun `a second Ctrl tap locks it, and it survives one keystroke`() {
        viewModel.toggleCtrl()
        viewModel.toggleCtrl()

        assertEquals(true, viewModel.ctrlLocked.value)
        assertEquals(true, viewModel.ctrlActive.value)

        viewModel.clearStickyModifiers()

        assertEquals("a lock is not spent by one keystroke", true, viewModel.ctrlActive.value)
        assertEquals(4, viewModel.toolbarModifierMask())
    }

    @Test
    fun `a locked Ctrl survives any number of keystrokes`() {
        viewModel.toggleCtrl()
        viewModel.toggleCtrl()

        repeat(5) { viewModel.clearStickyModifiers() }

        assertEquals(true, viewModel.ctrlLocked.value)
        assertEquals(true, viewModel.ctrlActive.value)
        assertEquals(4, viewModel.toolbarModifierMask())
    }

    // #522, round three: the lock outlived the sessions it was locked for.
    // The requester's flow — lock Ctrl, C C to leave Claude Code, D for
    // Ctrl+D to exit the shell — ends the last session with the lock still
    // on, and the next connection started with Ctrl pre-locked. The lock
    // now dies with the last tab. (Deliberately NOT on per-tab close: the
    // toolbar state is shared and a surviving tab may be mid-use of it.)
    @Test
    fun `a locked Ctrl does not survive the last session ending`() {
        viewModel.toggleCtrl()
        viewModel.toggleCtrl()
        viewModel.toggleAlt()
        viewModel.toggleAlt()
        assertEquals(true, viewModel.ctrlLocked.value)
        assertEquals(true, viewModel.altLocked.value)

        // Every session manager is empty, so this reconciles to zero tabs —
        // the state right after Ctrl+D closed the final session.
        runBlocking { viewModel.syncSessions() }

        assertEquals(false, viewModel.ctrlLocked.value)
        assertEquals(false, viewModel.ctrlActive.value)
        assertEquals(false, viewModel.altLocked.value)
        assertEquals(false, viewModel.altActive.value)
        assertEquals(0, viewModel.toolbarModifierMask())
    }

    /**
     * Pins the mechanism behind the modifier-lock flake (five CI sightings, a
     * different family member each time).
     *
     * The ViewModel's init starts eight `sessions.collect { syncSessions() }`
     * collectors and every mocked flow replays `emptyMap()`, so construction
     * queues eight reconciles to zero tabs — each of which calls
     * resetModifiers() and drops the locks. Pinned to the test dispatcher they
     * are inert; running them on purpose here shows exactly what used to land
     * at a random moment on a loaded runner and fail the assertion at the top
     * of the family.
     */
    @Test
    fun `a queued init reconcile is what used to wipe a lock mid-test`() {
        viewModel.toggleCtrl()
        viewModel.toggleCtrl()
        assertEquals("locked before the stray reconcile", true, viewModel.ctrlLocked.value)

        // The reconcile hops to Dispatchers.IO for its profile batch, so its
        // resumption is scheduled back onto the test dispatcher only when the
        // off-main work finishes; a single runCurrent() can observe the lock
        // before the wipe lands (CI flake on a loaded runner, 10-11). Pump
        // until the reconcile completes, bounded.
        val deadline = System.currentTimeMillis() + 2_000
        while (viewModel.ctrlLocked.value && System.currentTimeMillis() < deadline) {
            testDispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(10)
        }

        assertEquals(
            "the init collectors reconcile to zero tabs and clear the lock",
            false,
            viewModel.ctrlLocked.value,
        )
    }

    @Test
    fun `a third Ctrl tap unlocks it immediately`() {
        viewModel.toggleCtrl()
        viewModel.toggleCtrl()
        viewModel.toggleCtrl()

        assertEquals(false, viewModel.ctrlLocked.value)
        assertEquals(false, viewModel.ctrlActive.value)
    }

    @Test
    fun `Ctrl can be locked again after a manual unlock`() {
        viewModel.toggleCtrl()
        viewModel.toggleCtrl()
        viewModel.toggleCtrl()

        viewModel.toggleCtrl()
        viewModel.toggleCtrl()
        viewModel.clearStickyModifiers()

        assertEquals(true, viewModel.ctrlLocked.value)
        assertEquals(true, viewModel.ctrlActive.value)
    }

    @Test
    fun `Alt locks independently of Ctrl`() {
        viewModel.toggleAlt()
        viewModel.toggleAlt()
        viewModel.toggleCtrl()

        viewModel.clearStickyModifiers()

        assertEquals("the one-shot Ctrl is spent", false, viewModel.ctrlActive.value)
        assertEquals("the locked Alt is not", true, viewModel.altActive.value)
        assertEquals(2, viewModel.toolbarModifierMask())
    }

    /** #1032: Ctrl+Space through applyModifiers must emit NUL (0x00) and spend one-shot Ctrl without unlocking locked Ctrl. */
    @Test
    fun `applyModifiers folds Ctrl+Space to NUL and respects Ctrl lock`() {
        viewModel.toggleCtrl()
        org.junit.Assert.assertArrayEquals(
            byteArrayOf(0x00),
            viewModel.applyModifiers(" ".toByteArray()),
        )
        assertEquals(false, viewModel.ctrlActive.value)
        assertEquals(false, viewModel.ctrlLocked.value)

        // Locked Ctrl emits NUL repeatedly and stays locked.
        viewModel.toggleCtrl()
        viewModel.toggleCtrl()
        org.junit.Assert.assertArrayEquals(
            byteArrayOf(0x00),
            viewModel.applyModifiers(" ".toByteArray()),
        )
        assertEquals(true, viewModel.ctrlActive.value)
        assertEquals(true, viewModel.ctrlLocked.value)
    }

    // #713: When the active tab's TerminalEmulator resizes (e.g. active tab in
    // alt-screen reflowing to keyboard height, or rotating), its onResize
    // callback must NOT loop over _tabs.value and call tab.resize(cols, rows)
    // on inactive tabs — because inactive tabs are not composed, their local
    // TerminalEmulator stays at its old dimensions while the remote PTY is
    // resized out from under it, desynchronizing remote vs local dimensions.
    @Test
    fun `resizing one tab does not resize another tab's remote transport out from under its emulator`() =
        runTest(testDispatcher) {
            val sshSession1 = mockk<sh.haven.core.ssh.TerminalSession>(relaxed = true)
            val sshSession2 = mockk<sh.haven.core.ssh.TerminalSession>(relaxed = true)
            val resizeSinks = mutableMapOf<String, (org.connectbot.terminal.TerminalDimensions) -> Unit>()

            val s1 = sessionManager.registerSession("p1", "Server 1", mockk(relaxed = true))
            sessionManager.updateStatus(s1, SshSessionManager.SessionState.Status.CONNECTED)
            val s2 = sessionManager.registerSession("p2", "Server 2", mockk(relaxed = true))
            sessionManager.updateStatus(s2, SshSessionManager.SessionState.Status.CONNECTED)

            val bundle1 = SshTerminalEmulatorOwner.Bundle(
                sessionId = s1,
                profileId = "p1",
                label = "Server 1",
                oscHandler = OscHandler(),
                cwdFlow = MutableStateFlow(null),
                hyperlinkFlow = MutableStateFlow(null),
                mouseTracker = MouseModeTracker(),
                recorder = null,
            ).apply {
                emulator = mockk(relaxed = true)
                feedOutput = { _, _, _ -> }
                session = sshSession1
            }
            val bundle2 = SshTerminalEmulatorOwner.Bundle(
                sessionId = s2,
                profileId = "p2",
                label = "Server 2",
                oscHandler = OscHandler(),
                cwdFlow = MutableStateFlow(null),
                hyperlinkFlow = MutableStateFlow(null),
                mouseTracker = MouseModeTracker(),
                recorder = null,
            ).apply {
                emulator = mockk(relaxed = true)
                feedOutput = { _, _, _ -> }
                session = sshSession2
            }

            every { sshEmulatorOwner.bundleFor(s1) } returns bundle1
            every { sshEmulatorOwner.bundleFor(s2) } returns bundle2
            every { sshEmulatorOwner.setResizeSink(any(), any()) } answers {
                resizeSinks[firstArg()] = secondArg()
            }

            viewModel.syncSessions()
            assertEquals(2, viewModel.tabs.value.size)

            // Active tab 1's emulator fires onResize(51 cols, 23 rows)
            resizeSinks.getValue(s1).invoke(
                org.connectbot.terminal.TerminalDimensions(rows = 23, columns = 51),
            )

            verify(exactly = 1) { sshSession1.resize(51, 23) }
            verify(exactly = 0) { sshSession2.resize(any(), any()) }
        }

    @Test
    fun `triggerSudoFill sends unlocked password and carriage return to active session`() =
        runTest(testDispatcher) {
            val sshSession = mockk<sh.haven.core.ssh.TerminalSession>(relaxed = true)
            val s1 = sessionManager.registerSession("p1", "Server 1", mockk(relaxed = true))
            sessionManager.updateStatus(s1, SshSessionManager.SessionState.Status.CONNECTED)

            val bundle = SshTerminalEmulatorOwner.Bundle(
                sessionId = s1,
                profileId = "p1",
                label = "Server 1",
                oscHandler = OscHandler(),
                cwdFlow = MutableStateFlow(null),
                hyperlinkFlow = MutableStateFlow(null),
                mouseTracker = MouseModeTracker(),
                recorder = null,
            ).apply {
                emulator = mockk(relaxed = true)
                feedOutput = { _, _, _ -> }
                session = sshSession
            }
            bundle.sudoDetector.process("[sudo] password for ian: ".toByteArray(), 0, 25)
            assertEquals("[sudo] password for ian:", bundle.sudoDetector.activePrompt.value)

            every { sshEmulatorOwner.bundleFor(s1) } returns bundle
            val unlocker = mockk<SudoPasswordUnlocker> {
                coEvery { unlock("p1") } returns SudoUnlockResult.Unlocked("s3cret!", hardwareBacked = true)
            }
            val vm = newViewModel(sudoUnlocker = unlocker)
            vm.syncSessions()

            vm.triggerSudoFill(s1)
            testDispatcher.scheduler.advanceUntilIdle()

            assertNull(bundle.sudoDetector.activePrompt.value)
            verify(exactly = 1) {
                sshSession.sendToSsh(match { it.contentEquals("s3cret!\r".toByteArray(Charsets.UTF_8)) })
            }
        }

    @Test
    fun `triggerSudoFill opens password entry prompt when no password stored and saves on submit`() =
        runTest(testDispatcher) {
            val sshSession = mockk<sh.haven.core.ssh.TerminalSession>(relaxed = true)
            val s1 = sessionManager.registerSession("p1", "Server 1", mockk(relaxed = true))
            sessionManager.updateStatus(s1, SshSessionManager.SessionState.Status.CONNECTED)

            val bundle = SshTerminalEmulatorOwner.Bundle(
                sessionId = s1,
                profileId = "p1",
                label = "Server 1",
                oscHandler = OscHandler(),
                cwdFlow = MutableStateFlow(null),
                hyperlinkFlow = MutableStateFlow(null),
                mouseTracker = MouseModeTracker(),
                recorder = null,
            ).apply {
                emulator = mockk(relaxed = true)
                feedOutput = { _, _, _ -> }
                session = sshSession
            }
            every { sshEmulatorOwner.bundleFor(s1) } returns bundle
            val profile = sh.haven.core.data.db.entities.ConnectionProfile(
                id = "p1",
                label = "Server 1",
                host = "10.0.0.1",
                username = "ian",
            )
            coEvery { connectionRepository.getById("p1") } returns profile

            val unlocker = mockk<SudoPasswordUnlocker> {
                coEvery { unlock("p1") } returns SudoUnlockResult.NoPasswordStored("Server 1")
            }
            val vm = newViewModel(sudoUnlocker = unlocker)
            vm.syncSessions()

            vm.triggerSudoFill(s1)
            testDispatcher.scheduler.advanceUntilIdle()

            assertEquals(
                SudoPasswordEntryRequest(sessionId = s1, profileId = "p1", profileLabel = "Server 1"),
                vm.sudoPasswordEntryPrompt.value,
            )

            vm.submitSudoPasswordEntry(sessionId = s1, password = "new-sudo-pass", saveToProfile = true)
            testDispatcher.scheduler.advanceUntilIdle()

            assertNull(vm.sudoPasswordEntryPrompt.value)
            verify(exactly = 1) {
                sshSession.sendToSsh(match { it.contentEquals("new-sudo-pass\r".toByteArray(Charsets.UTF_8)) })
            }
            coVerify(timeout = 2_000, exactly = 1) {
                connectionRepository.save(match { it.id == "p1" && it.sshPassword == "new-sudo-pass" })
            }
        }

    @Test
    fun `setSudoPromptDetectionEnabled false clears active prompt and entry dialog`() =
        runTest(testDispatcher) {
            val sshSession = mockk<sh.haven.core.ssh.TerminalSession>(relaxed = true)
            val s1 = sessionManager.registerSession("p1", "Server 1", mockk(relaxed = true))
            sessionManager.updateStatus(s1, SshSessionManager.SessionState.Status.CONNECTED)

            val bundle = SshTerminalEmulatorOwner.Bundle(
                sessionId = s1,
                profileId = "p1",
                label = "Server 1",
                oscHandler = OscHandler(),
                cwdFlow = MutableStateFlow(null),
                hyperlinkFlow = MutableStateFlow(null),
                mouseTracker = MouseModeTracker(),
                recorder = null,
            ).apply {
                emulator = mockk(relaxed = true)
                feedOutput = { _, _, _ -> }
                session = sshSession
            }
            bundle.sudoDetector.process("[sudo] password for ian: ".toByteArray(), 0, 25)
            every { sshEmulatorOwner.bundleFor(s1) } returns bundle

            val unlocker = mockk<SudoPasswordUnlocker> {
                coEvery { unlock("p1") } returns SudoUnlockResult.NoPasswordStored("Server 1")
            }
            val vm = newViewModel(sudoUnlocker = unlocker)
            vm.syncSessions()

            vm.triggerSudoFill(s1)
            testDispatcher.scheduler.advanceUntilIdle()
            assertEquals("[sudo] password for ian:", bundle.sudoDetector.activePrompt.value)
            assertEquals(
                SudoPasswordEntryRequest(sessionId = s1, profileId = "p1", profileLabel = "Server 1"),
                vm.sudoPasswordEntryPrompt.value,
            )

            vm.setSudoPromptDetectionEnabled(false)
            testDispatcher.scheduler.advanceUntilIdle()

            assertNull(bundle.sudoDetector.activePrompt.value)
            assertNull(vm.sudoPasswordEntryPrompt.value)
        }

    @Test
    fun `splitWithSession syncs activeTabIndex across focusPane moveTab selectTab and auto-unsplits on closeTab`() =
        runTest(testDispatcher) {
            fun registerBundledTab(profileId: String, label: String): String {
                val sshSession = mockk<sh.haven.core.ssh.TerminalSession>(relaxed = true)
                val sid = sessionManager.registerSession(profileId, label, mockk(relaxed = true))
                sessionManager.updateStatus(sid, SshSessionManager.SessionState.Status.CONNECTED)
                val bundle = SshTerminalEmulatorOwner.Bundle(
                    sessionId = sid,
                    profileId = profileId,
                    label = label,
                    oscHandler = OscHandler(),
                    cwdFlow = MutableStateFlow(null),
                    hyperlinkFlow = MutableStateFlow(null),
                    mouseTracker = MouseModeTracker(),
                    recorder = null,
                ).apply {
                    emulator = mockk(relaxed = true)
                    feedOutput = { _, _, _ -> }
                    session = sshSession
                }
                every { sshEmulatorOwner.bundleFor(sid) } returns bundle
                return sid
            }

            val s1 = registerBundledTab("p1", "Workstation")
            val s2 = registerBundledTab("p2", "Local Shell")
            val s3 = registerBundledTab("p3", "Router")

            val vm = newViewModel()
            vm.syncSessions()
            assertEquals(3, vm.tabs.value.size)
            assertEquals(PaneLayout.Single, vm.paneLayout.value)
            assertEquals(0, vm.activeTabIndex.value) // s1 active

            // Split active tab (s1) with s2 -> s1 on left, s2 focused on right (index 1).
            vm.splitWithSession(s2)
            val split1 = vm.paneLayout.value as PaneLayout.SplitH
            assertEquals(s1, split1.leftSessionId)
            assertEquals(s2, split1.rightSessionId)
            assertEquals(SplitSide.RIGHT, split1.focusedSide)
            assertEquals(1, vm.activeTabIndex.value)

            // Focus LEFT -> activeTabIndex moves back to s1 (index 0).
            vm.focusPane(SplitSide.LEFT)
            assertEquals(0, vm.activeTabIndex.value)
            assertEquals(SplitSide.LEFT, (vm.paneLayout.value as PaneLayout.SplitH).focusedSide)

            // Reordering tabs (s1 index 0 -> index 1) preserves sessionId-keyed panes and activeTabIndex.
            vm.moveTab(0, 1)
            assertEquals(listOf(s2, s1, s3), vm.tabs.value.map { it.sessionId })
            assertEquals(1, vm.activeTabIndex.value) // s1 is now at index 1
            val afterMove = vm.paneLayout.value as PaneLayout.SplitH
            assertEquals(s1, afterMove.leftSessionId)
            assertEquals(s2, afterMove.rightSessionId)
            assertEquals(SplitSide.LEFT, afterMove.focusedSide)

            // Resize split clamps cleanly.
            vm.resizeSplit(0.65f)
            assertEquals(0.65f, (vm.paneLayout.value as PaneLayout.SplitH).splitFraction, 0.0001f)

            // Selecting third tab s3 (index 2) swaps s3 into the focused LEFT slot alongside s2 on RIGHT.
            vm.selectTab(2)
            assertEquals(2, vm.activeTabIndex.value)
            val swapped = vm.paneLayout.value as PaneLayout.SplitH
            assertEquals(s3, swapped.leftSessionId)
            assertEquals(s2, swapped.rightSessionId)
            assertEquals(SplitSide.LEFT, swapped.focusedSide)

            // Closing s3 (left pane) auto-unsplits to Single and focuses surviving right pane s2 (now index 0).
            // closeTab on an SSH tab hops to real Dispatchers.IO (explicit detach +
            // syncSessions profile batch), so advanceUntilIdle alone can return
            // before Dispatchers.IO posts back to testDispatcher (#465).
            vm.closeTab(s3)
            val deadline = System.currentTimeMillis() + 2_000
            while (vm.paneLayout.value != PaneLayout.Single &&
                System.currentTimeMillis() < deadline
            ) {
                testDispatcher.scheduler.advanceUntilIdle()
                Thread.sleep(10)
            }
            testDispatcher.scheduler.advanceUntilIdle()
            assertEquals(PaneLayout.Single, vm.paneLayout.value)
            assertEquals(s2, vm.tabs.value[vm.activeTabIndex.value].sessionId)

            // Re-splitting s2 with s1 and calling unsplitPanes() collapses to focused pane while keeping both tabs open.
            vm.splitWithSession(s1)
            assertEquals(s1, (vm.paneLayout.value as PaneLayout.SplitH).focusedSessionId)
            vm.unsplitPanes()
            assertEquals(PaneLayout.Single, vm.paneLayout.value)
            assertEquals(2, vm.tabs.value.size)
            assertEquals(s1, vm.tabs.value[vm.activeTabIndex.value].sessionId)
        }

    @Test
    fun `addSshTabForProfile dials overflow SshClient when shared client rejects shell at MaxSessions`() =
        runTest(testDispatcher) {
            val latch = java.util.concurrent.CountDownLatch(1)
            fun makeLiveShell(): sh.haven.core.ssh.ShellChannel {
                val promptInput = object : java.io.InputStream() {
                    private val greeting = "$ ".toByteArray()
                    private var idx = 0
                    override fun read(): Int {
                        if (idx < greeting.size) return greeting[idx++].toInt() and 0xFF
                        latch.await(5, java.util.concurrent.TimeUnit.SECONDS)
                        return -1
                    }
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (len == 0) return 0
                        if (idx < greeting.size) {
                            val n = minOf(len, greeting.size - idx)
                            System.arraycopy(greeting, idx, b, off, n)
                            idx += n
                            return n
                        }
                        latch.await(5, java.util.concurrent.TimeUnit.SECONDS)
                        return -1
                    }
                    override fun close() {
                        latch.countDown()
                    }
                }
                return sh.haven.core.ssh.ShellChannel(
                    input = promptInput,
                    output = java.io.ByteArrayOutputStream(),
                    resizeFn = { _, _ -> },
                    disconnectFn = { latch.countDown() },
                    connectedProbe = { latch.count > 0 },
                    closedProbe = { latch.count == 0L },
                    exitStatusProbe = { if (latch.count == 0L) 0 else -1 },
                )
            }

            val firstTabCalls = java.util.concurrent.atomic.AtomicInteger(0)
            val sharedClient = mockk<SshClient>(relaxed = true) {
                every { isConnected } returns true
                every { openShellChannel(any(), any(), any()) } answers {
                    if (firstTabCalls.getAndIncrement() == 0) makeLiveShell()
                    else throw sh.haven.core.ssh.SshChannelOpenRejectedException(1)
                }
                every { openTerminalChannel(any(), any(), any(), any(), any()) } answers {
                    if (firstTabCalls.getAndIncrement() == 0) makeLiveShell()
                    else throw sh.haven.core.ssh.SshChannelOpenRejectedException(1)
                }
            }
            var overflowDials = 0
            val overflowClient = mockk<SshClient>(relaxed = true) {
                every { isConnected } returns true
                coEvery { connect(any(), proxy = isNull(), trustedHostCaKeys = any(), hostKeyGate = any()) } returns null
                every { openShellChannel(any(), any(), any()) } answers { makeLiveShell() }
                every { openTerminalChannel(any(), any(), any(), any(), any()) } answers { makeLiveShell() }
            }

            try {
                val s1 = sessionManager.registerSession("p1", "msi-z790", sharedClient)
                sessionManager.storeConnectionConfig(
                    s1,
                    sh.haven.core.ssh.ConnectionConfig(
                        host = "10.1.0.2",
                        port = 22,
                        username = "ian",
                        authMethod = sh.haven.core.ssh.ConnectionConfig.AuthMethod.Password("secret"),
                    ),
                    sh.haven.core.ssh.SessionManager.TMUX,
                )
                assertTrue(
                    kotlinx.coroutines.withContext(Dispatchers.IO) {
                        sessionManager.openShellAndAwaitReady(s1)
                    } is sh.haven.core.ssh.ShellOutcome.Ready,
                )
                sessionManager.updateStatus(s1, SshSessionManager.SessionState.Status.CONNECTED)

                coEvery { connectionRepository.getById("p1") } returns null
                val vm = newViewModel().apply {
                    sshClientFactory = {
                        overflowDials++
                        overflowClient
                    }
                }
                vm.addSshTabForProfile("p1", plain = true)
                testDispatcher.scheduler.advanceUntilIdle()

                val deadline = System.currentTimeMillis() + 3_000
                while (vm.newTabLoading.value && System.currentTimeMillis() < deadline) {
                    testDispatcher.scheduler.advanceUntilIdle()
                    Thread.sleep(10)
                }
                testDispatcher.scheduler.advanceUntilIdle()

                assertEquals(1, overflowDials)
                coVerify(exactly = 1) {
                    overflowClient.connect(any(), proxy = isNull(), trustedHostCaKeys = any(), hostKeyGate = any())
                }
                verify(exactly = 0) { sharedClient.disconnect() }
                val sessions = sessionManager.getSessionsForProfile("p1")
                assertEquals(2, sessions.size)
                val overflowSession = sessions.first { it.sessionId != s1 }
                assertEquals(SshSessionManager.SessionState.Status.CONNECTED, overflowSession.status)
                assertTrue(overflowSession.client === overflowClient)
            } finally {
                latch.countDown()
                sessionManager.disconnectAll()
            }
        }

    @Test
    fun `addSshTabForProfile does not dial overflow SshClient when profile uses FIDO key`() =
        runTest(testDispatcher) {
            val latch = java.util.concurrent.CountDownLatch(1)
            val s1Shell = sh.haven.core.ssh.ShellChannel(
                input = object : java.io.InputStream() {
                    private val greeting = "$ ".toByteArray()
                    private var idx = 0
                    override fun read(): Int {
                        if (idx < greeting.size) return greeting[idx++].toInt() and 0xFF
                        latch.await(5, java.util.concurrent.TimeUnit.SECONDS)
                        return -1
                    }
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (len == 0) return 0
                        if (idx < greeting.size) {
                            val n = minOf(len, greeting.size - idx)
                            System.arraycopy(greeting, idx, b, off, n)
                            idx += n
                            return n
                        }
                        latch.await(5, java.util.concurrent.TimeUnit.SECONDS)
                        return -1
                    }
                    override fun close() { latch.countDown() }
                },
                output = java.io.ByteArrayOutputStream(),
                resizeFn = { _, _ -> },
                disconnectFn = { latch.countDown() },
                connectedProbe = { latch.count > 0 },
                closedProbe = { latch.count == 0L },
                exitStatusProbe = { -1 },
            )
            val firstTabCalls = java.util.concurrent.atomic.AtomicInteger(0)
            val sharedClient = mockk<SshClient>(relaxed = true) {
                every { isConnected } returns true
                every { openShellChannel(any(), any(), any()) } answers {
                    if (firstTabCalls.getAndIncrement() == 0) s1Shell
                    else throw sh.haven.core.ssh.SshChannelOpenRejectedException(1)
                }
                every { openTerminalChannel(any(), any(), any(), any(), any()) } answers {
                    if (firstTabCalls.getAndIncrement() == 0) s1Shell
                    else throw sh.haven.core.ssh.SshChannelOpenRejectedException(1)
                }
            }
            val overflowClient = mockk<SshClient>(relaxed = true)

            try {
                val s1 = sessionManager.registerSession("p1", "msi-z790", sharedClient)
                sessionManager.storeConnectionConfig(
                    s1,
                    sh.haven.core.ssh.ConnectionConfig(
                        host = "10.1.0.2",
                        port = 22,
                        username = "ian",
                        authMethod = sh.haven.core.ssh.ConnectionConfig.AuthMethod.FidoKey(
                            skKeyData = byteArrayOf(1, 2, 3),
                        ),
                    ),
                    sh.haven.core.ssh.SessionManager.TMUX,
                )
                assertTrue(
                    kotlinx.coroutines.withContext(Dispatchers.IO) {
                        sessionManager.openShellAndAwaitReady(s1)
                    } is sh.haven.core.ssh.ShellOutcome.Ready,
                )
                sessionManager.updateStatus(s1, SshSessionManager.SessionState.Status.CONNECTED)

                coEvery { connectionRepository.getById("p1") } returns null
                var fidoOverflowDials = 0
                val vm = newViewModel().apply {
                    sshClientFactory = {
                        fidoOverflowDials++
                        overflowClient
                    }
                }
                vm.addSshTabForProfile("p1", plain = true)
                testDispatcher.scheduler.advanceUntilIdle()

                val deadline = System.currentTimeMillis() + 3_000
                while (vm.newTabLoading.value && System.currentTimeMillis() < deadline) {
                    testDispatcher.scheduler.advanceUntilIdle()
                    Thread.sleep(10)
                }
                testDispatcher.scheduler.advanceUntilIdle()

                assertEquals(0, fidoOverflowDials)
                coVerify(exactly = 0) {
                    overflowClient.connect(any(), proxy = isNull(), trustedHostCaKeys = any(), hostKeyGate = any())
                }
                verify(exactly = 0) { sharedClient.disconnect() }
                // Failed new session was cleaned up; original session remains intact.
                val sessions = sessionManager.getSessionsForProfile("p1")
                assertEquals(1, sessions.size)
                assertEquals(s1, sessions.single().sessionId)
            } finally {
                latch.countDown()
                sessionManager.disconnectAll()
            }
        }

    @Test
    fun `addLocalTabForProfile honours prootDistroIdOverride instead of inheriting older tab distro on shared Local Shell profile`() =
        runTest(testDispatcher) {
            val unpinnedLocalShell = sh.haven.core.data.db.entities.ConnectionProfile(
                id = "p-local-shell",
                label = "Local Shell",
                host = "localhost",
                username = "",
                port = 0,
                connectionType = "LOCAL",
                useAndroidShell = false,
                prootDistroId = null,
            )
            coEvery { connectionRepository.getById("p-local-shell") } returns unpinnedLocalShell
            localSessions.value = mapOf(
                "s-debian" to LocalSessionManager.SessionState(
                    sessionId = "s-debian",
                    profileId = "p-local-shell",
                    label = "debian:trixie-slim",
                    status = LocalSessionManager.SessionState.Status.CONNECTING,
                    prootDistroId = "oci-debian-trixie-slim",
                ),
            )
            every {
                localSessionManager.registerSession(
                    any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                )
            } returns "s-ubuntu"

            viewModel.addLocalTabForProfile(
                profileId = "p-local-shell",
                label = "ubuntu:24.04",
                prootDistroIdOverride = "oci-ubuntu-24.04",
            )
            advanceUntilIdle()

            verify(exactly = 1) {
                localSessionManager.registerSession(
                    profileId = "p-local-shell",
                    label = "ubuntu:24.04",
                    useAndroidShell = false,
                    prootDistroId = "oci-ubuntu-24.04",
                    desktopEnv = any(),
                    localShellMode = sh.haven.core.data.db.entities.ConnectionProfile.LocalShellMode.PROOT,
                    localShellRoot = false,
                    localWorkingDir = null,
                    localColorPrompt = false,
                    localCustomPs1 = null,
                    localShellCommand = null,
                )
            }

            // Without an override, opening the unpinned "Local Shell" profile
            // leaves prootDistroId null (follows global activeDistroId) rather
            // than inheriting s-debian's pinned distro.
            viewModel.addLocalTabForProfile(profileId = "p-local-shell")
            advanceUntilIdle()
            verify(exactly = 1) {
                localSessionManager.registerSession(
                    profileId = "p-local-shell",
                    label = "Local Shell",
                    useAndroidShell = false,
                    prootDistroId = null,
                    desktopEnv = any(),
                    localShellMode = sh.haven.core.data.db.entities.ConnectionProfile.LocalShellMode.PROOT,
                    localShellRoot = false,
                    localWorkingDir = null,
                    localColorPrompt = false,
                    localCustomPs1 = null,
                    localShellCommand = null,
                )
            }
        }
}

