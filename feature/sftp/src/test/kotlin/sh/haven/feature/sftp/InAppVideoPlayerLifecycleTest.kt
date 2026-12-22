package sh.haven.feature.sftp

import android.content.Context
import io.mockk.every
import io.mockk.mockk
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
import sh.haven.core.data.agent.AgentUiCommandBus
import sh.haven.core.data.preferences.UserPreferencesRepository
import sh.haven.core.ffmpeg.FfmpegExecutor
import sh.haven.core.ffmpeg.HlsStreamServer
import sh.haven.feature.preview.video.MediaPlaybackPolicy
import sh.haven.feature.preview.video.PlaybackBackend
import java.io.File

/**
 * Verifies #961 in-app Media3 player lifecycle in [SftpViewModel]:
 * - opens direct playback (local `file://` or loopback HTTP via [SftpStreamServer])
 * - escalates decoder/container errors automatically to loopback [HlsStreamServer]
 * - never loops when already on [PlaybackBackend.HLS_FALLBACK]
 * - skips HLS escalation when FFmpeg is unavailable or on transport errors
 * - releases published [SftpStreamServer] entries and stops owned [HlsStreamServer]
 *   on close without stopping unrelated streams when HLS was never started
 */
@OptIn(ExperimentalCoroutinesApi::class)
class InAppVideoPlayerLifecycleTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()
    private lateinit var streamServer: SftpStreamServer
    private lateinit var hlsStreamServer: HlsStreamServer
    private lateinit var ffmpegExecutor: FfmpegExecutor

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        streamServer = mockk(relaxed = true)
        hlsStreamServer = mockk(relaxed = true)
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
            hlsStreamServer = hlsStreamServer,
            sftpStreamServer = streamServer,
            pasteQueueDao = mockk(relaxed = true),
            agentUiCommandBus = AgentUiCommandBus(),
            attachCoordinator = mockk(relaxed = true),
            chatAttachBroker = mockk(relaxed = true),
            servedFileTracker = mockk(relaxed = true),
            rootFsClient = mockk(relaxed = true),
            localSessionManager = mockk(relaxed = true),
            appContext = app,
        )
    }

    private fun setProfileMode(vm: SftpViewModel, local: Boolean, activeProfileId: String? = "prof-1") {
        val localField = SftpViewModel::class.java.getDeclaredField("_isLocalProfile")
        localField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        (localField.get(vm) as kotlinx.coroutines.flow.MutableStateFlow<Boolean>).value = local

        val profileField = SftpViewModel::class.java.getDeclaredField("_activeProfileId")
        profileField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        (profileField.get(vm) as kotlinx.coroutines.flow.MutableStateFlow<String?>).value = activeProfileId
    }

    private fun kotlinx.coroutines.test.TestScope.awaitUntil(
        timeoutMs: Long = 2_000L,
        predicate: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            advanceUntilIdle()
            if (predicate()) return
            Thread.sleep(5)
        }
        advanceUntilIdle()
    }

    @Test
    fun `local file opens directly as file URI and close does not stop unrelated HLS`() = runTest(dispatcher) {
        every { ffmpegExecutor.isAvailable() } returns true
        val vm = newViewModel()
        setProfileMode(vm, local = true)

        val entry = SftpEntry(
            name = "My Clip #1.mp4",
            path = "/storage/emulated/0/Movies/My Clip #1.mp4",
            isDirectory = false,
            size = 4096,
            modifiedTime = 0L,
            permissions = "-rw-r--r--",
        )

        vm.openInAppPlayer(entry)
        advanceUntilIdle()

        val state = vm.videoPlayer.value
        assertNotNull(state)
        assertEquals("My Clip #1.mp4", state!!.fileName)
        assertEquals(
            "file:///storage/emulated/0/Movies/My%20Clip%20%231.mp4",
            state.sourceUri,
        )
        assertEquals(PlaybackBackend.DIRECT, state.backend)
        assertFalse(state.loading)
        assertTrue(state.hlsFallbackAvailable)
        assertNull(state.errorMessage)

        vm.closeInAppPlayer()
        assertNull(vm.videoPlayer.value)
        verify(exactly = 0) { hlsStreamServer.stop() }
        verify(exactly = 0) { streamServer.release(any()) }
    }

    @Test
    fun `sftp media escalates decoder error to loopback HLS and cleans up both on close`() = runTest(dispatcher) {
        every { ffmpegExecutor.isAvailable() } returns true
        every { streamServer.start(any()) } returns 41234
        every {
            streamServer.publish(
                path = any(),
                size = any(),
                contentType = any(),
                opener = any(),
                concurrentSafe = any(),
                onRelease = any(),
            )
        } returns "/tok123/movies/demo.mkv"
        every { hlsStreamServer.startFile(any(), any(), true) } answers {
            val hlsDir = File(tmp.root, "hls_stream").apply { mkdirs() }
            File(hlsDir, "stream.m3u8").writeText("#EXTM3U\n#EXTINF:2.0,\nseg000.ts\n")
            45678
        }

        val vm = newViewModel()
        setProfileMode(vm, local = false, activeProfileId = "ssh-1")

        val entry = SftpEntry(
            name = "demo.mkv",
            path = "/movies/demo.mkv",
            isDirectory = false,
            size = 10_000,
            modifiedTime = 0L,
            permissions = "-rw-r--r--",
        )

        vm.openInAppPlayer(entry)
        awaitUntil { vm.videoPlayer.value?.loading == false }

        val direct = vm.videoPlayer.value!!
        assertEquals("http://127.0.0.1:41234/tok123/movies/demo.mkv", direct.sourceUri)
        assertEquals(PlaybackBackend.DIRECT, direct.backend)

        val decoderError = MediaPlaybackPolicy.FALLBACK_ERROR_CODES.first()
        vm.onVideoPlaybackError(decoderError, "Unsupported audio codec")
        awaitUntil { vm.videoPlayer.value?.backend == PlaybackBackend.HLS_FALLBACK }

        val hlsState = vm.videoPlayer.value!!
        assertEquals(PlaybackBackend.HLS_FALLBACK, hlsState.backend)
        assertEquals("http://127.0.0.1:45678/stream.m3u8", hlsState.sourceUri)
        assertFalse(hlsState.preparingHls)
        assertNull(hlsState.errorMessage)
        verify(exactly = 1) {
            hlsStreamServer.startFile("http://127.0.0.1:41234/tok123/movies/demo.mkv", any(), true)
        }

        // A second decoder error while already on HLS must NOT re-trigger fallback.
        vm.onVideoPlaybackError(decoderError, "HLS decode failed")
        advanceUntilIdle()
        assertEquals("HLS decode failed", vm.videoPlayer.value!!.errorMessage)
        verify(exactly = 1) { hlsStreamServer.startFile(any(), any(), any()) }

        // Closing releases both the SftpStreamServer bridge and the owned HLS server.
        vm.closeInAppPlayer()
        assertNull(vm.videoPlayer.value)
        verify(exactly = 1) { hlsStreamServer.stop() }
        verify(exactly = 1) { streamServer.release("/tok123/movies/demo.mkv") }
    }

    @Test
    fun `does not start HLS fallback when ffmpeg is unavailable`() = runTest(dispatcher) {
        every { ffmpegExecutor.isAvailable() } returns false
        val vm = newViewModel()
        setProfileMode(vm, local = true)

        val entry = SftpEntry(
            name = "movie.avi",
            path = "/storage/emulated/0/movie.avi",
            isDirectory = false,
            size = 2048,
            modifiedTime = 0L,
            permissions = "-rw-r--r--",
        )

        vm.openInAppPlayer(entry)
        advanceUntilIdle()

        val decoderError = MediaPlaybackPolicy.FALLBACK_ERROR_CODES.first()
        vm.onVideoPlaybackError(decoderError, "Container not supported")
        advanceUntilIdle()

        val state = vm.videoPlayer.value!!
        assertEquals(PlaybackBackend.DIRECT, state.backend)
        assertEquals("Container not supported", state.errorMessage)
        verify(exactly = 0) { hlsStreamServer.startFile(any(), any(), any()) }
    }

    @Test
    fun `transport errors do not trigger HLS fallback`() = runTest(dispatcher) {
        every { ffmpegExecutor.isAvailable() } returns true
        val vm = newViewModel()
        setProfileMode(vm, local = true)

        val entry = SftpEntry(
            name = "clip.mp4",
            path = "/storage/emulated/0/clip.mp4",
            isDirectory = false,
            size = 2048,
            modifiedTime = 0L,
            permissions = "-rw-r--r--",
        )

        vm.openInAppPlayer(entry)
        advanceUntilIdle()

        // 2004 = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
        vm.onVideoPlaybackError(2004, "HTTP 404")
        advanceUntilIdle()

        val state = vm.videoPlayer.value!!
        assertEquals(PlaybackBackend.DIRECT, state.backend)
        assertEquals("HTTP 404", state.errorMessage)
        verify(exactly = 0) { hlsStreamServer.startFile(any(), any(), any()) }
    }

    @Test
    fun `openInAppPlayerUrl opens loopback HTTP stream directly with HLS fallback armed`() = runTest(dispatcher) {
        every { ffmpegExecutor.isAvailable() } returns true
        val vm = newViewModel()

        vm.openInAppPlayerUrl("http://127.0.0.1:41234/tok/clip.mkv?foo=bar", fileName = null)
        advanceUntilIdle()

        val state = vm.videoPlayer.value
        assertNotNull(state)
        assertEquals("clip.mkv", state!!.fileName)
        assertEquals("http://127.0.0.1:41234/tok/clip.mkv?foo=bar", state.sourceUri)
        assertEquals(PlaybackBackend.DIRECT, state.backend)
        assertTrue(state.hlsFallbackAvailable)
        assertFalse(state.loading)
    }
}
