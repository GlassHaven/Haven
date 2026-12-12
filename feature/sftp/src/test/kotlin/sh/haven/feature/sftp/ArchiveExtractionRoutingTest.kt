package sh.haven.feature.sftp

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import sh.haven.core.data.agent.AgentUiCommandBus
import sh.haven.core.data.preferences.UserPreferencesRepository
import sh.haven.core.local.proot.ArchiveRouteBlock
import sh.haven.feature.archive.ArchiveListPhase
import sh.haven.feature.sftp.transport.FileBackend
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * #959 step 6 — the Files-tab wiring: the extension+local-profile gate, the
 * header sniff → routeArchive decision surface, and the sibling-directory
 * extraction. The AES/NeedsPassword and 7z/HDR-encrypted paths are pinned by
 * the core:local step-3/step-4 suites; this test exercises the ViewModel
 * orchestration around them with fixtures it generates itself.
 *
 * Construction mirrors [EditorLargeFileGuardTest] (plain JUnit + mockk, Main
 * pinned per the VM-test rule).
 */
class ArchiveExtractionRoutingTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()
    private val fakeBackend = mockk<FileBackend>(relaxed = true)

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun newViewModel(): SftpViewModel {
        val bus = mockk<AgentUiCommandBus>(relaxed = true)
        every { bus.commands } returns MutableSharedFlow()
        val prefs = mockk<UserPreferencesRepository>(relaxed = true)
        every { prefs.sftpSortMode } returns flowOf("NAME_ASC")
        every { prefs.rootFilesEnabled } returns flowOf(false)
        val app = mockk<Context>(relaxed = true)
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
            ffmpegExecutor = mockk(relaxed = true),
            hlsStreamServer = mockk(relaxed = true),
            sftpStreamServer = mockk(relaxed = true),
            pasteQueueDao = mockk(relaxed = true),
            agentUiCommandBus = bus,
            attachCoordinator = mockk(relaxed = true),
            chatAttachBroker = mockk(relaxed = true),
            servedFileTracker = mockk(relaxed = true),
            rootFsClient = mockk(relaxed = true),
            appContext = app,
        ).also {
            it.backendOverride = { fakeBackend }
            it.archiveIoDispatcher = dispatcher
            it.isLocalProfileOverride = true
        }
    }

    private fun entry(name: String, path: String, isDirectory: Boolean = false) = SftpEntry(
        name = name,
        path = path,
        isDirectory = isDirectory,
        size = 100L,
        modifiedTime = 0L,
        permissions = if (isDirectory) "drwxr-xr-x" else "-rw-r--r--",
    )

    private fun writeZip(file: File, entries: Map<String, String>) {
        ZipOutputStream(file.outputStream()).use { zos ->
            entries.forEach { (name, content) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray())
                zos.closeEntry()
            }
        }
    }

    @Test
    fun `plain zip lists its entries with a sibling destination preview`() = runTest(dispatcher) {
        val zip = tmp.newFile("data.zip")
        writeZip(zip, mapOf("a.txt" to "hello", "dir/b.txt" to "world"))
        val vm = newViewModel()
        advanceUntilIdle()

        vm.openArchiveExtraction(entry("data.zip", zip.absolutePath))
        advanceUntilIdle()

        val state = vm.archiveExtraction.value
        assertNotNull("overlay state should be non-null", state)
        assertNull("plain zip must not be route-blocked", state!!.routeBlock)
        val phase = state.listPhase
        assertTrue("expected Loaded, got $phase", phase is ArchiveListPhase.Loaded)
        val entries = (phase as ArchiveListPhase.Loaded).entries
        assertEquals(2, entries.size)
        assertTrue(entries.any { it.name == "a.txt" && !it.encrypted && it.sizeBytes == 5L })
        assertTrue(entries.any { it.name == "dir/b.txt" && !it.encrypted })
        assertEquals(
            File(zip.parentFile, "data-extracted").path,
            state.destinationPath,
        )
    }

    @Test
    fun `directory entries never open the overlay`() = runTest(dispatcher) {
        val vm = newViewModel()
        advanceUntilIdle()

        vm.openArchiveExtraction(entry("stuff", tmp.root.absolutePath, isDirectory = true))
        advanceUntilIdle()

        assertNull(vm.archiveExtraction.value)
    }

    @Test
    fun `non-local profiles never open the overlay`() = runTest(dispatcher) {
        val zip = tmp.newFile("data.zip")
        writeZip(zip, mapOf("a.txt" to "hello"))
        val vm = newViewModel()
        vm.isLocalProfileOverride = false
        advanceUntilIdle()

        vm.openArchiveExtraction(entry("data.zip", zip.absolutePath))
        advanceUntilIdle()

        assertNull(vm.archiveExtraction.value)
    }

    @Test
    fun `non-archive extensions never open the overlay`() = runTest(dispatcher) {
        val txt = tmp.newFile("notes.txt")
        txt.writeText("not an archive")
        val vm = newViewModel()
        advanceUntilIdle()

        vm.openArchiveExtraction(entry("notes.txt", txt.absolutePath))
        advanceUntilIdle()

        assertNull(vm.archiveExtraction.value)
    }

    @Test
    fun `corrupt zip fails the listing instead of throwing`() = runTest(dispatcher) {
        val bad = tmp.newFile("bad.zip")
        // Valid ZIP local-file-header magic, then garbage: the central
        // directory parse must fail as a Failed phase, never crash the VM.
        bad.writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()))
        val vm = newViewModel()
        advanceUntilIdle()

        vm.openArchiveExtraction(entry("bad.zip", bad.absolutePath))
        advanceUntilIdle()

        val state = vm.archiveExtraction.value
        assertNotNull(state)
        assertTrue(
            "expected Failed, got ${state!!.listPhase}",
            state.listPhase is ArchiveListPhase.Failed,
        )
    }

    @Test
    fun `rar surfaces the guest-tool block message`() = runTest(dispatcher) {
        val rar = tmp.newFile("packed.rar")
        // Rar!\x1A\x07 + RAR4 marker + padding — enough for the magic sniff.
        rar.writeBytes(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00, 0x00, 0x00, 0x00))
        val vm = newViewModel()
        advanceUntilIdle()

        vm.openArchiveExtraction(entry("packed.rar", rar.absolutePath))
        advanceUntilIdle()

        val state = vm.archiveExtraction.value
        assertNotNull(state)
        assertEquals(ArchiveRouteBlock.RAR, state!!.routeBlock)
    }

    @Test
    fun `extract writes the files into the sibling directory`() = runTest(dispatcher) {
        val zip = tmp.newFile("data.zip")
        writeZip(zip, mapOf("a.txt" to "hello", "dir/b.txt" to "world"))
        val vm = newViewModel()
        advanceUntilIdle()

        vm.openArchiveExtraction(entry("data.zip", zip.absolutePath))
        advanceUntilIdle()
        vm.extractArchive()
        advanceUntilIdle()

        val state = vm.archiveExtraction.value!!
        assertTrue("expected isExtracting cleared, got $state", !state.isExtracting)
        assertNull(state.failureReason)
        val dest = state.extractedTo
        assertNotNull("expected extractedTo, got $state", dest)
        assertEquals(File(zip.parentFile, "data-extracted").path, dest)
        assertEquals("hello", File(dest!!, "a.txt").readText())
        assertEquals("world", File(dest, "dir/b.txt").readText())
    }

    @Test
    fun `a second extraction collides to the -2 suffix`() = runTest(dispatcher) {
        val zip = tmp.newFile("data.zip")
        writeZip(zip, mapOf("a.txt" to "hello"))
        val vm = newViewModel()
        advanceUntilIdle()

        vm.openArchiveExtraction(entry("data.zip", zip.absolutePath))
        advanceUntilIdle()
        vm.extractArchive()
        advanceUntilIdle()
        vm.extractArchive()
        advanceUntilIdle()

        val state = vm.archiveExtraction.value!!
        assertNull(state.failureReason)
        assertEquals(
            File(zip.parentFile, "data-extracted-2").path,
            state.extractedTo,
        )
        assertEquals("hello", File(state.extractedTo!!, "a.txt").readText())
    }
}