package sh.haven.feature.sftp

import android.content.Context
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

    private fun newViewModel(): SftpViewModel {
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
            localSessionManager = mockk(relaxed = true),
            appContext = app,
        )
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
}
