package sh.haven.feature.sftp

import android.content.Context
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import sh.haven.core.data.agent.AgentUiCommand
import sh.haven.core.data.agent.AgentUiCommandBus
import sh.haven.core.data.preferences.UserPreferencesRepository
import sh.haven.core.ffmpeg.FfmpegExecutor
import sh.haven.core.ffmpeg.FfmpegResult
import sh.haven.core.local.LocalSessionManager
import sh.haven.core.local.ProotManager
import sh.haven.core.local.proot.Distro
import sh.haven.core.local.proot.GuestToolCatalog
import sh.haven.core.local.proot.PackageFamily
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Verifies #961 ViewModel ownership of a zero-copy shared video bridge entry:
 * - cold-start [AgentUiCommand.OpenSharedVideoConvert] opens without an active profile
 * - dismissing releases the bridge entry immediately
 * - confirming transfers ownership to `convertFile`, passes the loopback URL
 *   to ffmpeg `-i`, and releases the bridge entry once ffmpeg finishes or fails
 * - replacing the dialog entry releases the superseded entry
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SharedVideoConvertLifecycleTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()
    private lateinit var bus: AgentUiCommandBus
    private lateinit var streamServer: SftpStreamServer
    private lateinit var ffmpegExecutor: FfmpegExecutor

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        bus = AgentUiCommandBus()
        streamServer = mockk(relaxed = true)
        ffmpegExecutor = mockk(relaxed = true)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun newViewModel(
        localSessionManager: LocalSessionManager = mockk(relaxed = true),
    ): SftpViewModel {
        val prefs = mockk<UserPreferencesRepository>(relaxed = true)
        every { prefs.sftpSortMode } returns flowOf("NAME_ASC")
        every { prefs.rootFilesEnabled } returns flowOf(false)
        val app = mockk<Context>(relaxed = true)
        every { app.cacheDir } returns tmp.root
        return SftpViewModel(
            sessionManager = mockk(relaxed = true),
            moshSessionManager = mockk(relaxed = true),
            etSessionManager = mockk(relaxed = true),
            smbSessionManager = mockk(relaxed = true),
            rcloneSessionManager = mockk(relaxed = true),
            reticulumSessionManager = mockk(relaxed = true),
            rcloneClient = mockk(relaxed = true),
            repository = mockk(relaxed = true),
            connectionLogRepository = mockk(relaxed = true),
            syncProfileRepository = mockk(relaxed = true),
            ageIdentityRepository = mockk(relaxed = true),
            preferencesRepository = prefs,
            transportSelector = mockk(relaxed = true),
            ffmpegExecutor = ffmpegExecutor,
            hlsStreamServer = mockk(relaxed = true),
            sftpStreamServer = streamServer,
            pasteQueueDao = mockk(relaxed = true),
            agentUiCommandBus = bus,
            attachCoordinator = mockk(relaxed = true),
            chatAttachBroker = mockk(relaxed = true),
            servedFileTracker = mockk(relaxed = true),
            rootFsClient = mockk(relaxed = true),
            localSessionManager = localSessionManager,
            appContext = app,
        )
    }

    private fun guestCapableLocalManager(
        shareStorage: Boolean = true,
    ): Pair<LocalSessionManager, ProotManager> {
        val rootfs = tmp.newFolder("rootfs")
        val ffmpegRel = GuestToolCatalog.FFMPEG_TOOLS.toolBinaries.getValue("ffmpeg")
        File(rootfs, ffmpegRel).apply {
            parentFile!!.mkdirs()
            writeText("#!/bin/sh\n")
        }
        val pm = mockk<ProotManager>(relaxed = true)
        every { pm.isRootfsInstalled } returns true
        every { pm.activeDistro } returns Distro(
            id = "test-ubuntu",
            label = "Test Ubuntu",
            family = PackageFamily.APT,
            rootfsSources = emptyMap(),
            baselinePackages = emptyList(),
            sizeEstimateMb = 100,
        )
        every { pm.activeRootfsDir } returns rootfs
        every { pm.shareStorageWithGuest } returns shareStorage
        val lsm = mockk<LocalSessionManager>(relaxed = true)
        every { lsm.prootManager } returns pm
        return lsm to pm
    }

    @Test
    fun `latched OpenSharedVideoConvert opens dialog without active profile and dismiss releases it`() = runTest(dispatcher) {
        val cmd = AgentUiCommand.OpenSharedVideoConvert(
            name = "clip.mp4",
            size = 4096L,
            streamUrl = "http://127.0.0.1:41234/tok/shared/1/clip.mp4",
            releasePath = "/tok/shared/1/clip.mp4",
            contentType = "video/mp4",
        )
        bus.emit(cmd)

        val vm = newViewModel()
        advanceUntilIdle()

        val entry = vm.convertDialogEntry.value
        assertNotNull(entry)
        assertEquals("clip.mp4", entry!!.name)
        assertEquals(cmd.streamUrl, entry.path)
        assertTrue(vm.convertDialogIsSharedStream.value)

        vm.dismissConvertDialog()
        assertNull(vm.convertDialogEntry.value)
        assertFalse(vm.convertDialogIsSharedStream.value)
        verify(exactly = 1) { streamServer.release(cmd.releasePath) }
    }

    @Test
    fun `confirm keeps bridge alive during convertFile, feeds loopback URL to ffmpeg, then releases on failure`() = runTest(dispatcher) {
        val cmd = AgentUiCommand.OpenSharedVideoConvert(
            name = "clip.mp4",
            size = 4096L,
            streamUrl = "http://127.0.0.1:41234/tok/shared/2/clip.mp4",
            releasePath = "/tok/shared/2/clip.mp4",
            contentType = "video/mp4",
        )
        val released = AtomicBoolean(false)
        every { streamServer.release(cmd.releasePath) } answers {
            released.set(true)
            true
        }
        val argsSlot = slot<List<String>>()
        every { ffmpegExecutor.isAvailable() } returns true
        every { ffmpegExecutor.probe(any(), any()) } returns FfmpegResult(0, "10.0\n", "", false, 1L)
        every { ffmpegExecutor.execute(capture(argsSlot), any()) } returns FfmpegResult(1, "", "boom", false, 1L)

        bus.emit(cmd)
        val vm = newViewModel()
        advanceUntilIdle()
        val entry = vm.convertDialogEntry.value!!

        // Matches SftpScreen confirm button: keep entry alive until convertFile finishes.
        vm.dismissConvertDialog(releaseSharedSource = false)
        verify(exactly = 0) { streamServer.release(cmd.releasePath) }

        vm.convertFile(
            entry = entry,
            container = "mp4",
            videoEncoder = "copy",
            audioEncoder = "copy",
            destination = ConvertDestination.SOURCE_FOLDER,
        )
        val deadline = System.currentTimeMillis() + 5_000L
        while (!released.get() && System.currentTimeMillis() < deadline) {
            advanceUntilIdle()
            if (!released.get()) Thread.sleep(10)
        }
        assertTrue("expected bridge entry to be released after convertFile", released.get())
        verify(exactly = 1) { streamServer.release(cmd.releasePath) }
        assertTrue("args should contain -i ${cmd.streamUrl}: ${argsSlot.captured}", argsSlot.captured.contains("-i"))
        val inputIdx = argsSlot.captured.indexOf("-i")
        assertEquals(cmd.streamUrl, argsSlot.captured[inputIdx + 1])
    }

    @Test
    fun `second OpenSharedVideoConvert releases the first entry`() = runTest(dispatcher) {
        val first = AgentUiCommand.OpenSharedVideoConvert(
            name = "a.mp4",
            size = 100L,
            streamUrl = "http://127.0.0.1:41234/tok/shared/a/a.mp4",
            releasePath = "/tok/shared/a/a.mp4",
            contentType = "video/mp4",
        )
        val second = AgentUiCommand.OpenSharedVideoConvert(
            name = "b.mp4",
            size = 200L,
            streamUrl = "http://127.0.0.1:41234/tok/shared/b/b.mp4",
            releasePath = "/tok/shared/b/b.mp4",
            contentType = "video/mp4",
        )
        bus.emit(first)
        val vm = newViewModel()
        advanceUntilIdle()

        bus.emit(second)
        advanceUntilIdle()

        verify(exactly = 1) { streamServer.release(first.releasePath) }
        verify(exactly = 0) { streamServer.release(second.releasePath) }
        assertEquals("b.mp4", vm.convertDialogEntry.value?.name)
    }

    @Test
    fun `resolveFfmpegBackend keeps bundled default and falls back to guest when absent or requested`() {
        val (lsm, _) = guestCapableLocalManager()
        val vm = newViewModel(lsm)

        every { ffmpegExecutor.isAvailable() } returns true
        assertEquals(SftpViewModel.FfmpegBackend.BUNDLED, vm.resolveFfmpegBackend(preferGuest = false))
        assertEquals(SftpViewModel.FfmpegBackend.GUEST, vm.resolveFfmpegBackend(preferGuest = true))

        every { ffmpegExecutor.isAvailable() } returns false
        assertTrue(vm.ffmpegAvailable)
        assertEquals(SftpViewModel.FfmpegBackend.GUEST, vm.resolveFfmpegBackend(preferGuest = false))
    }

    @Test
    fun `guest ffmpeg transcodes shared loopback URL to Downloads and releases bridge entry`() = runTest(dispatcher) {
        val (lsm, pm) = guestCapableLocalManager(shareStorage = true)
        val cmdSlot = slot<String>()
        coEvery { pm.runCommandInProot(capture(cmdSlot), any()) } returns ("" to 0)
        every { ffmpegExecutor.isAvailable() } returns false

        val cmd = AgentUiCommand.OpenSharedVideoConvert(
            name = "clip.mkv",
            size = 4096L,
            streamUrl = "http://127.0.0.1:41234/tok/shared/g/clip.mkv",
            releasePath = "/tok/shared/g/clip.mkv",
            contentType = "video/x-matroska",
        )
        val released = AtomicBoolean(false)
        every { streamServer.release(cmd.releasePath) } answers {
            released.set(true)
            true
        }

        bus.emit(cmd)
        val vm = newViewModel(lsm)
        vm.downloadsDirOverride = "/storage/emulated/0/Download"
        advanceUntilIdle()
        val entry = vm.convertDialogEntry.value!!

        vm.dismissConvertDialog(releaseSharedSource = false)
        vm.convertFile(
            entry = entry,
            container = "mp4",
            videoEncoder = "copy",
            audioEncoder = "copy",
        )
        val deadline = System.currentTimeMillis() + 5_000L
        while (!released.get() && System.currentTimeMillis() < deadline) {
            advanceUntilIdle()
            if (!released.get()) Thread.sleep(10)
        }

        assertTrue("expected bridge entry to be released after guest transcode", released.get())
        assertTrue("expected guest ffmpeg command, got: ${cmdSlot.captured}", cmdSlot.captured.startsWith("ffmpeg "))
        assertTrue(cmdSlot.captured.contains(cmd.streamUrl))
        assertTrue(cmdSlot.captured.contains("/storage/emulated/0/Download/clip_converted.mp4"))
        assertTrue(cmdSlot.captured.endsWith("< /dev/null"))
        verify(exactly = 0) { ffmpegExecutor.execute(any(), any()) }
    }

    @Test
    fun `installGuestFfmpegTools runs catalog script and flips guestFfmpegState ready`() = runTest(dispatcher) {
        val rootfs = tmp.newFolder("rootfs-install")
        val pm = mockk<ProotManager>(relaxed = true)
        every { pm.isRootfsInstalled } returns true
        every { pm.activeDistro } returns Distro(
            id = "test-ubuntu",
            label = "Test Ubuntu",
            family = PackageFamily.APT,
            rootfsSources = emptyMap(),
            baselinePackages = emptyList(),
            sizeEstimateMb = 100,
        )
        every { pm.activeRootfsDir } returns rootfs
        val lsm = mockk<LocalSessionManager>(relaxed = true)
        every { lsm.prootManager } returns pm

        val scriptSlot = slot<String>()
        coEvery { pm.runCommandInProot(capture(scriptSlot), any()) } answers {
            val rel = GuestToolCatalog.FFMPEG_TOOLS.toolBinaries.getValue("ffmpeg")
            File(rootfs, rel).apply {
                parentFile!!.mkdirs()
                writeText("#!/bin/sh\n")
            }
            "installed" to 0
        }

        val vm = newViewModel(lsm)
        vm.refreshGuestFfmpegState()
        assertFalse(vm.guestFfmpegState.value.ready)
        assertTrue(vm.guestFfmpegState.value.canInstall)

        vm.installGuestFfmpegTools()
        val deadline = System.currentTimeMillis() + 3_000L
        while (!vm.guestFfmpegState.value.ready && System.currentTimeMillis() < deadline) {
            advanceUntilIdle()
            if (!vm.guestFfmpegState.value.ready) Thread.sleep(10)
        }

        assertTrue(vm.guestFfmpegState.value.ready)
        assertFalse(vm.guestFfmpegState.value.installing)
        assertNull(vm.guestFfmpegState.value.error)
        assertTrue(scriptSlot.captured.contains("ffmpeg"))
    }
}
