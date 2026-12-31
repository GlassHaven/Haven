package sh.haven.feature.terminal

import androidx.compose.ui.graphics.Color
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.connectbot.terminal.AmbiwidthMode
import org.connectbot.terminal.TerminalEmulator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import sh.haven.core.data.db.entities.ConnectionProfile
import sh.haven.core.data.preferences.UserPreferencesRepository
import sh.haven.core.data.repository.ConnectionRepository
import sh.haven.core.ssh.SshClient
import sh.haven.core.ssh.SshSessionManager
import sh.haven.core.ssh.TerminalSession
import sh.haven.feature.terminal.agent.TerminalSessionRegistry

/**
 * JVM-level proof of the connect-time emulator owner's lifecycle (#290 issue
 * #2): the emulator behavior itself needs JNI libvterm, so it's mocked here; the
 * device checklist covers the live tmux-probe timing.
 */
class SshTerminalEmulatorOwnerTest {

    private fun makeOwner(
        sessions: Map<String, SshSessionManager.SessionState>,
    ): Pair<SshTerminalEmulatorOwner, TerminalSessionRegistry> {
        val registry = TerminalSessionRegistry()
        val ssh = mockk<SshSessionManager>(relaxed = true) {
            every { this@mockk.sessions } returns MutableStateFlow(sessions)
        }
        val repo = mockk<ConnectionRepository>(relaxed = true) {
            every { observeAll() } returns flowOf(emptyList())
        }
        val prefs = mockk<UserPreferencesRepository>(relaxed = true) {
            every { verboseLoggingEnabled } returns flowOf(false)
            every { terminalScrollbackRows } returns flowOf(UserPreferencesRepository.DEFAULT_SCROLLBACK_ROWS)
            every { terminalColorScheme } returns flowOf(UserPreferencesRepository.TerminalColorScheme.HAVEN.scheme)
            every { terminalBellNotification } returns flowOf(true)
            every { terminalInlineImages } returns flowOf(UserPreferencesRepository.TerminalInlineImages.ASK)
        }
        val owner = SshTerminalEmulatorOwner(ssh, repo, mockk(relaxed = true), prefs, registry, InlineImageConsentRegistry())
        // No JNI in unit tests — stand in a mock emulator.
        owner.emulatorFactory = SshTerminalEmulatorOwner.EmulatorFactory { _, _, _, _, _, _, _, _ -> mockk(relaxed = true) }
        return owner to registry
    }

    private fun state(id: String) = SshSessionManager.SessionState(
        sessionId = id,
        profileId = "p1",
        label = "lbl",
        status = SshSessionManager.SessionState.Status.CONNECTED,
        client = mockk<SshClient>(relaxed = true),
    )

    @Test
    fun `attach registers the emulator and onReady routes input to the session`() {
        val (owner, registry) = makeOwner(mapOf("s1" to state("s1")))

        val att = owner.attach("s1")
        assertNotNull("attach returns an attachment", att)
        assertNotNull("emulator registered for agent reads at connect", registry.get("s1"))

        val session = mockk<TerminalSession>(relaxed = true)
        att!!.onReady(session)

        owner.bundleFor("s1")!!.inputSink("hi".toByteArray())
        verify { session.sendToSsh(any()) }
    }

    @Test
    fun `setInputSink swaps routing and resetSinks restores it to the session`() {
        val (owner, _) = makeOwner(mapOf("s1" to state("s1")))
        val att = owner.attach("s1")!!
        val session = mockk<TerminalSession>(relaxed = true)
        att.onReady(session)

        val captured = mutableListOf<ByteArray>()
        owner.setInputSink("s1") { captured.add(it) }
        owner.bundleFor("s1")!!.inputSink("a".toByteArray())
        assertEquals("swapped sink received input", 1, captured.size)

        owner.resetSinks("s1")
        owner.bundleFor("s1")!!.inputSink("b".toByteArray())
        // After reset, input goes to the session, not the (now-detached) swapped sink.
        assertEquals("swapped sink no longer receives after reset", 1, captured.size)
        verify { session.sendToSsh(any()) }
    }

    @Test
    fun `dispose unregisters the emulator and drops the bundle`() {
        val (owner, registry) = makeOwner(mapOf("s1" to state("s1")))
        owner.attach("s1")
        assertNotNull(registry.get("s1"))

        owner.dispose("s1")
        assertNull("registry entry cleared on dispose", registry.get("s1"))
        assertNull("bundle dropped on dispose", owner.bundleFor("s1"))
    }

    @Test
    fun `a profile's own custom scheme colours its emulator`() {
        val mine = UserPreferencesRepository.TerminalColorScheme.NORD.scheme
            .copy(key = "custom:1", background = 0xFF000000, foreground = 0xFFAAAAFF)
        val ssh = mockk<SshSessionManager>(relaxed = true) {
            every { this@mockk.sessions } returns MutableStateFlow(mapOf("s1" to state("s1")))
        }
        val repo = mockk<ConnectionRepository>(relaxed = true) {
            every { observeAll() } returns flowOf(
                listOf(ConnectionProfile(id = "p1", label = "lbl", host = "h", username = "u", terminalColorScheme = mine.key)),
            )
        }
        val prefs = mockk<UserPreferencesRepository>(relaxed = true) {
            every { terminalColorScheme } returns flowOf(UserPreferencesRepository.TerminalColorScheme.HAVEN.scheme)
            every { terminalCustomSchemes } returns flowOf(listOf(mine))
            every { terminalInlineImages } returns flowOf(UserPreferencesRepository.TerminalInlineImages.ASK)
            every { terminalAmbiwidthMode } returns flowOf(UserPreferencesRepository.TerminalAmbiwidthMode.NARROW)
        }
        val owner = SshTerminalEmulatorOwner(
            ssh, repo, mockk(relaxed = true), prefs, TerminalSessionRegistry(), InlineImageConsentRegistry(),
        )
        var built: Pair<Color, Color>? = null
        owner.emulatorFactory = SshTerminalEmulatorOwner.EmulatorFactory { fg, bg, _, _, _, _, _, _ ->
            built = fg to bg
            mockk(relaxed = true)
        }
        owner.start()

        // The preference caches fill on a background dispatcher.
        val expected = Color(mine.foreground) to Color(mine.background)
        val deadline = System.currentTimeMillis() + 2_000
        do {
            owner.attach("s1")
            if (built == expected) break
            Thread.sleep(20)
        } while (System.currentTimeMillis() < deadline)
        assertEquals(expected, built)
    }

    @Test
    fun `auto-switch wins over an unused manual custom scheme`() {
        val mine = UserPreferencesRepository.TerminalColorScheme.NORD.scheme
            .copy(key = "custom:1", background = 0xFF000000, foreground = 0xFFAAAAFF)
        val light = UserPreferencesRepository.TerminalColorScheme.MODERN_LIGHT.scheme
        val ssh = mockk<SshSessionManager>(relaxed = true) {
            every { this@mockk.sessions } returns MutableStateFlow(mapOf("s1" to state("s1")))
        }
        val repo = mockk<ConnectionRepository>(relaxed = true) {
            every { observeAll() } returns flowOf(emptyList())
        }
        val prefs = mockk<UserPreferencesRepository>(relaxed = true) {
            every { terminalColorScheme } returns flowOf(mine)
            every { terminalAutoSwitchScheme } returns flowOf(true)
            every { terminalLightColorScheme } returns flowOf(light)
            every { terminalCustomSchemes } returns flowOf(listOf(mine))
            every { terminalInlineImages } returns flowOf(UserPreferencesRepository.TerminalInlineImages.ASK)
            every { terminalAmbiwidthMode } returns flowOf(UserPreferencesRepository.TerminalAmbiwidthMode.NARROW)
        }
        val owner = SshTerminalEmulatorOwner(
            ssh, repo, mockk(relaxed = true), prefs, TerminalSessionRegistry(), InlineImageConsentRegistry(),
        )
        var emulator: TerminalEmulator? = null
        var built: Pair<Color, Color>? = null
        owner.emulatorFactory = SshTerminalEmulatorOwner.EmulatorFactory { fg, bg, _, _, _, _, _, _ ->
            built = fg to bg
            mockk<TerminalEmulator>(relaxed = true).also { emulator = it }
        }
        owner.start()

        // The preference caches fill on a background dispatcher.
        val expected = Color(light.foreground) to Color(light.background)
        val deadline = System.currentTimeMillis() + 2_000
        do {
            owner.attach("s1")
            if (built == expected) break
            Thread.sleep(20)
        } while (System.currentTimeMillis() < deadline)
        assertEquals(expected, built)
        verify(exactly = 0) { emulator!!.applyColorScheme(any(), any(), any()) }
    }

    @Test
    fun `duplicate DataStore emissions do not re-trigger setAmbiwidthMode on attached emulators`() {
        val registry = TerminalSessionRegistry()
        val ssh = mockk<SshSessionManager>(relaxed = true) {
            every { this@mockk.sessions } returns MutableStateFlow(mapOf("s1" to state("s1")))
        }
        val repo = mockk<ConnectionRepository>(relaxed = true) {
            every { observeAll() } returns flowOf(emptyList())
        }
        val ambiwidthFlow = MutableSharedFlow<UserPreferencesRepository.TerminalAmbiwidthMode>(replay = 1)
        val prefs = mockk<UserPreferencesRepository>(relaxed = true) {
            every { verboseLoggingEnabled } returns flowOf(false)
            every { terminalScrollbackRows } returns flowOf(UserPreferencesRepository.DEFAULT_SCROLLBACK_ROWS)
            every { terminalColorScheme } returns flowOf(UserPreferencesRepository.TerminalColorScheme.HAVEN.scheme)
            every { terminalBellNotification } returns flowOf(true)
            every { terminalInlineImages } returns flowOf(UserPreferencesRepository.TerminalInlineImages.ASK)
            every { terminalAmbiwidthMode } returns ambiwidthFlow
        }
        val emulator = mockk<TerminalEmulator>(relaxed = true)
        val owner = SshTerminalEmulatorOwner(ssh, repo, mockk(relaxed = true), prefs, registry, InlineImageConsentRegistry())
        owner.emulatorFactory = SshTerminalEmulatorOwner.EmulatorFactory { _, _, _, _, _, _, _, _ -> emulator }
        owner.start()

        owner.attach("s1")
        // Force lazy emulator creation in the bundle
        assertNotNull(owner.bundleFor("s1")!!.emulator)

        // Emit AUTO_WIDE three times in a row (simulating unrelated DataStore writes)
        ambiwidthFlow.tryEmit(UserPreferencesRepository.TerminalAmbiwidthMode.AUTO_WIDE)
        Thread.sleep(50)
        ambiwidthFlow.tryEmit(UserPreferencesRepository.TerminalAmbiwidthMode.AUTO_WIDE)
        ambiwidthFlow.tryEmit(UserPreferencesRepository.TerminalAmbiwidthMode.AUTO_WIDE)
        Thread.sleep(50)

        verify(timeout = 2_000, exactly = 1) { emulator.setAmbiwidthMode(AmbiwidthMode.AUTO_WIDE, any()) }
    }

    @Test
    fun `closeShellOnly transition to shell-less tunnel carrier disposes bundle`() {
        val sessionsFlow = MutableStateFlow(
            mapOf("s1" to state("s1").copy(shellChannel = mockk(relaxed = true))),
        )
        val registry = TerminalSessionRegistry()
        val ssh = mockk<SshSessionManager>(relaxed = true) {
            every { this@mockk.sessions } returns sessionsFlow
        }
        val repo = mockk<ConnectionRepository>(relaxed = true) {
            every { observeAll() } returns flowOf(emptyList())
        }
        val prefs = mockk<UserPreferencesRepository>(relaxed = true) {
            every { verboseLoggingEnabled } returns flowOf(false)
            every { terminalScrollbackRows } returns flowOf(UserPreferencesRepository.DEFAULT_SCROLLBACK_ROWS)
            every { terminalColorScheme } returns flowOf(UserPreferencesRepository.TerminalColorScheme.HAVEN.scheme)
            every { terminalBellNotification } returns flowOf(true)
            every { terminalInlineImages } returns flowOf(UserPreferencesRepository.TerminalInlineImages.ASK)
            every { terminalAmbiwidthMode } returns flowOf(UserPreferencesRepository.TerminalAmbiwidthMode.NARROW)
        }
        val owner = SshTerminalEmulatorOwner(ssh, repo, mockk(relaxed = true), prefs, registry, InlineImageConsentRegistry())
        owner.emulatorFactory = SshTerminalEmulatorOwner.EmulatorFactory { _, _, _, _, _, _, _, _ -> mockk(relaxed = true) }
        owner.start()
        owner.attach("s1")
        assertNotNull(owner.bundleFor("s1"))

        // Simulate closeShellOnly (#764): session remains in map as a tunnel carrier
        // (tunnelOpened = true) with shellChannel and terminalSession cleared.
        sessionsFlow.value = mapOf(
            "s1" to state("s1").copy(tunnelOpened = true, shellChannel = null, terminalSession = null),
        )
        val deadline = System.currentTimeMillis() + 2_000
        while ((owner.bundleFor("s1") != null || registry.get("s1") != null) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertNull("bundle disposed when session becomes shell-less tunnel carrier", owner.bundleFor("s1"))
        assertNull("registry entry cleared when session becomes shell-less tunnel carrier", registry.get("s1"))
    }

    @Test
    fun `reattaching shell on tunnel carrier replaces bundle without disposing new emulator`() {
        val sessionsFlow = MutableStateFlow(
            mapOf("s1" to state("s1").copy(tunnelOpened = true, shellChannel = null, terminalSession = null)),
        )
        val registry = TerminalSessionRegistry()
        val ssh = mockk<SshSessionManager>(relaxed = true) {
            every { this@mockk.sessions } returns sessionsFlow
        }
        val repo = mockk<ConnectionRepository>(relaxed = true) {
            every { observeAll() } returns flowOf(emptyList())
        }
        val prefs = mockk<UserPreferencesRepository>(relaxed = true) {
            every { verboseLoggingEnabled } returns flowOf(false)
            every { terminalScrollbackRows } returns flowOf(UserPreferencesRepository.DEFAULT_SCROLLBACK_ROWS)
            every { terminalColorScheme } returns flowOf(UserPreferencesRepository.TerminalColorScheme.HAVEN.scheme)
            every { terminalBellNotification } returns flowOf(true)
            every { terminalInlineImages } returns flowOf(UserPreferencesRepository.TerminalInlineImages.ASK)
            every { terminalAmbiwidthMode } returns flowOf(UserPreferencesRepository.TerminalAmbiwidthMode.NARROW)
        }
        val emulators = mutableListOf<TerminalEmulator>()
        val owner = SshTerminalEmulatorOwner(ssh, repo, mockk(relaxed = true), prefs, registry, InlineImageConsentRegistry())
        owner.emulatorFactory = SshTerminalEmulatorOwner.EmulatorFactory { _, _, _, _, _, _, _, _ ->
            mockk<TerminalEmulator>(relaxed = true).also { emulators.add(it) }
        }
        owner.start()

        // Simulate ensureShellForProfile -> openShellAndAwaitReady:
        // attachShellChannel sets shellChannel non-null before createTerminalSession -> attach("s1").
        sessionsFlow.value = mapOf(
            "s1" to state("s1").copy(tunnelOpened = true, shellChannel = mockk(relaxed = true), terminalSession = null),
        )
        owner.attach("s1")
        val bundle = owner.bundleFor("s1")
        assertNotNull("re-attached bundle should remain active", bundle)
        assertNotNull("emulatorOrNull should be non-null while open", bundle!!.emulatorOrNull())
        Thread.sleep(100)
        assertNotNull("collector must not dispose bundle while shellChannel is non-null", owner.bundleFor("s1"))
        verify(exactly = 0) { emulators.last().close() }

        // Disposing marks bundle closed so emulatorOrNull returns null immediately.
        owner.dispose("s1", bundle)
        assertNull("emulatorOrNull returns null after dispose", bundle.emulatorOrNull())
        verify(exactly = 1) { emulators.last().close() }
    }
}
