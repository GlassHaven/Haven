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
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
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
import sh.haven.core.local.LocalSessionManager
import sh.haven.core.local.ProotManager
import sh.haven.core.local.proot.ArchiveRouteBlock
import sh.haven.core.local.proot.Distro
import sh.haven.core.local.proot.GuestToolCatalog
import sh.haven.core.local.proot.PackageFamily
import sh.haven.feature.archive.ArchiveEntryUi
import sh.haven.feature.archive.ArchiveListPhase
import sh.haven.feature.sftp.transport.FileBackend
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * #959 step 6 — the Files-tab wiring: the extension+local-profile gate, the
 * header sniff → routeArchive decision surface, and the sibling-directory
 * extraction. Step 8 adds the guest-tool side: the gate probe, the
 * install/re-list flow, and the guest extract commands. The AES/NeedsPassword
 * and 7z/HDR-encrypted paths are pinned by the core:local step-3/step-4
 * suites; this test exercises the ViewModel orchestration around them with
 * fixtures it generates itself plus the copied core:local fixtures.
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

    private fun newViewModel(
        localSessionManager: LocalSessionManager = mockk(relaxed = true),
    ): SftpViewModel {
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
            localSessionManager = localSessionManager,
            appContext = app,
        ).also {
            it.backendOverride = { fakeBackend }
            it.archiveIoDispatcher = dispatcher
            it.isLocalProfileOverride = true
        }
    }

    /**
     * #959 step 8 — a LocalSessionManager whose ProotManager reports the given
     * gate state: rootfs [rootfsInstalled], [family], and [tools] materialized
     * as binaries under activeRootfsDir (what GuestToolPack.isToolPresent
     * probes). [shareStorage] drives the storage-share toggle.
     */
    private fun guestProot(
        family: PackageFamily,
        tools: List<String>,
        shareStorage: Boolean = true,
        rootfsInstalled: Boolean = true,
    ): Pair<LocalSessionManager, ProotManager> {
        val rootfs = tmp.newFolder("rootfs")
        val pm = mockk<ProotManager>(relaxed = true)
        every { pm.isRootfsInstalled } returns rootfsInstalled
        every { pm.activeDistro } returns Distro(
            id = "test-distro",
            label = "Test Distro",
            family = family,
            rootfsSources = emptyMap(),
            baselinePackages = emptyList(),
            sizeEstimateMb = 100,
        )
        every { pm.activeRootfsDir } returns rootfs
        every { pm.shareStorageWithGuest } returns shareStorage
        tools.forEach { tool ->
            val rel = GuestToolCatalog.ARCHIVE_TOOLS.toolBinaries[tool]
            if (rel != null) {
                val bin = File(rootfs, rel)
                bin.parentFile?.mkdirs()
                bin.writeText("#!/bin/sh\n")
            }
        }
        val lsm = mockk<LocalSessionManager>(relaxed = true)
        every { lsm.prootManager } returns pm
        return lsm to pm
    }

    /** Copies a classpath fixture (feature/sftp/src/test/resources) into tmp. */
    private fun fixtureResource(name: String, sub: String): File {
        val stream = checkNotNull(javaClass.getResourceAsStream("/$sub/$name")) { "missing fixture $sub/$name" }
        val out = tmp.newFile(name)
        stream.use { input -> out.outputStream().use(input::copyTo) }
        return out
    }

    private fun writeRarStub(file: File) {
        // Rar!\x1A\x07 + RAR4 marker + padding — enough for the magic sniff.
        file.writeBytes(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00, 0x00, 0x00, 0x00))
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

    // ---- #959 step 8: guest-tool routing ----

    @Test
    fun `rar with ready guest tools routes guest-only and asks for a password`() = runTest(dispatcher) {
        val rar = tmp.newFile("packed.rar")
        writeRarStub(rar)
        val (lsm, _) = guestProot(PackageFamily.APT, listOf("unar", "7z"))
        val vm = newViewModel(lsm)
        vm.guestStoragePathVisibleOverride = true
        advanceUntilIdle()

        vm.openArchiveExtraction(entry("packed.rar", rar.absolutePath))
        advanceUntilIdle()

        val state = vm.archiveExtraction.value!!
        assertNull("guest-routed rar must not be blocked", state.routeBlock)
        assertEquals(ArchiveListPhase.GuestOnly, state.listPhase)
        assertTrue("guest rar should show the password field", state.showPassword)
        assertFalse(state.guestToolsInstallable)
        assertFalse(state.guestToolsUnsupported)
    }

    @Test
    fun `rar on a distro without unar is unsupported`() = runTest(dispatcher) {
        val rar = tmp.newFile("packed.rar")
        writeRarStub(rar)
        // APT with only 7z present: Ready, but no unar for RAR.
        val (lsm, _) = guestProot(PackageFamily.APT, listOf("7z"))
        val vm = newViewModel(lsm)
        vm.guestStoragePathVisibleOverride = true
        advanceUntilIdle()

        vm.openArchiveExtraction(entry("packed.rar", rar.absolutePath))
        advanceUntilIdle()

        val state = vm.archiveExtraction.value!!
        assertEquals(ArchiveRouteBlock.RAR, state.routeBlock)
        assertFalse("a Ready gate offers no install", state.guestToolsInstallable)
        assertTrue("no unar means the generic unsupported message", state.guestToolsUnsupported)
    }

    @Test
    fun `rar on a distro that can install the tools offers install`() = runTest(dispatcher) {
        val rar = tmp.newFile("packed.rar")
        writeRarStub(rar)
        val (lsm, _) = guestProot(PackageFamily.APT, emptyList())
        val vm = newViewModel(lsm)
        vm.guestStoragePathVisibleOverride = true
        advanceUntilIdle()

        vm.openArchiveExtraction(entry("packed.rar", rar.absolutePath))
        advanceUntilIdle()

        val state = vm.archiveExtraction.value!!
        assertEquals(ArchiveRouteBlock.RAR, state.routeBlock)
        assertTrue(state.guestToolsInstallable)
        assertFalse(state.guestToolsUnsupported)
        assertEquals(ArchiveListPhase.Loaded(emptyList<ArchiveEntryUi>()), state.listPhase)
    }

    @Test
    fun `rar without a distro installed offers neither install nor the generic message`() = runTest(dispatcher) {
        val rar = tmp.newFile("packed.rar")
        writeRarStub(rar)
        val (lsm, _) = guestProot(PackageFamily.APT, listOf("unar"), rootfsInstalled = false)
        val vm = newViewModel(lsm)
        advanceUntilIdle()

        vm.openArchiveExtraction(entry("packed.rar", rar.absolutePath))
        advanceUntilIdle()

        val state = vm.archiveExtraction.value!!
        assertEquals(ArchiveRouteBlock.RAR, state.routeBlock)
        assertFalse(state.guestToolsInstallable)
        assertFalse(state.guestToolsUnsupported)
    }

    @Test
    fun `hidden storage makes ready guest tools unusable`() = runTest(dispatcher) {
        val rar = tmp.newFile("packed.rar")
        writeRarStub(rar)
        val (lsm, _) = guestProot(PackageFamily.APT, listOf("unar", "7z"), shareStorage = false)
        val vm = newViewModel(lsm)
        vm.guestStoragePathVisibleOverride = true
        advanceUntilIdle()

        vm.openArchiveExtraction(entry("packed.rar", rar.absolutePath))
        advanceUntilIdle()

        val state = vm.archiveExtraction.value!!
        assertEquals(ArchiveRouteBlock.RAR, state.routeBlock)
        assertFalse(state.guestToolsInstallable)
        assertTrue(state.guestToolsUnsupported)
    }

    @Test
    fun `install success runs the catalog script and re-lists into the guest route`() = runTest(dispatcher) {
        val rar = tmp.newFile("packed.rar")
        writeRarStub(rar)
        val (lsm, pm) = guestProot(PackageFamily.APT, emptyList())
        val scriptSlot = slot<String>()
        coEvery { pm.runCommandInProot(capture(scriptSlot), any(), any()) } answers {
            // The install script "succeeds"; materialize unar so the
            // post-install binary verification passes.
            val bin = File(pm.activeRootfsDir, "usr/bin/unar")
            bin.parentFile?.mkdirs()
            bin.writeText("#!/bin/sh\n")
            "" to 0
        }
        val vm = newViewModel(lsm)
        vm.guestStoragePathVisibleOverride = true
        advanceUntilIdle()

        vm.openArchiveExtraction(entry("packed.rar", rar.absolutePath))
        advanceUntilIdle()
        assertTrue(vm.archiveExtraction.value!!.guestToolsInstallable)

        vm.installGuestArchiveTools()
        advanceUntilIdle()

        assertTrue("script should install unar", scriptSlot.captured.contains("unar"))
        assertTrue("script should install the 7zip package", scriptSlot.captured.contains("7zip"))
        val state = vm.archiveExtraction.value!!
        assertFalse(state.isInstallingGuestTools)
        assertNull(state.guestInstallFailure)
        assertNull("re-list should route to the guest", state.routeBlock)
        assertEquals(ArchiveListPhase.GuestOnly, state.listPhase)
    }

    @Test
    fun `install failure surfaces the tool output tail`() = runTest(dispatcher) {
        val rar = tmp.newFile("packed.rar")
        writeRarStub(rar)
        val (lsm, pm) = guestProot(PackageFamily.APT, emptyList())
        coEvery { pm.runCommandInProot(any(), any(), any()) } returns ("Reading package lists...\nE: Unable to locate package unar\n" to 100)
        val vm = newViewModel(lsm)
        vm.guestStoragePathVisibleOverride = true
        advanceUntilIdle()

        vm.openArchiveExtraction(entry("packed.rar", rar.absolutePath))
        advanceUntilIdle()
        vm.installGuestArchiveTools()
        advanceUntilIdle()

        val state = vm.archiveExtraction.value!!
        assertFalse(state.isInstallingGuestTools)
        val failure = state.guestInstallFailure
        assertNotNull(failure)
        assertTrue("failure should carry the tool tail, got $failure", failure!!.contains("Unable to locate package"))
    }

    @Test
    fun `guest extract of a rar runs unar and reports the destination`() = runTest(dispatcher) {
        val rar = tmp.newFile("packed.rar")
        writeRarStub(rar)
        val (lsm, pm) = guestProot(PackageFamily.APT, listOf("unar", "7z"))
        val cmdSlot = slot<String>()
        coEvery { pm.runCommandInProot(capture(cmdSlot), any(), any()) } returns ("" to 0)
        val vm = newViewModel(lsm)
        vm.guestStoragePathVisibleOverride = true
        advanceUntilIdle()

        vm.openArchiveExtraction(entry("packed.rar", rar.absolutePath))
        advanceUntilIdle()
        vm.extractArchive()
        advanceUntilIdle()

        val state = vm.archiveExtraction.value!!
        assertFalse(state.isExtracting)
        assertNull(state.failureReason)
        assertEquals(File(rar.parentFile, "packed-extracted").path, state.extractedTo)
        val cmd = cmdSlot.captured
        assertTrue("expected a unar command, got $cmd", cmd.startsWith("unar -D"))
        assertTrue(cmd.contains("'${rar.absolutePath}'"))
        assertTrue(cmd.endsWith("< /dev/null"))
    }

    @Test
    fun `zipcrypto zip lists natively with encrypted badges and routes whole to the guest`() = runTest(dispatcher) {
        val zip = fixtureResource("zipcrypto.zip", "zip")
        val (lsm, _) = guestProot(PackageFamily.APT, listOf("7z"))
        val vm = newViewModel(lsm)
        vm.guestStoragePathVisibleOverride = true
        advanceUntilIdle()

        vm.openArchiveExtraction(entry("zipcrypto.zip", zip.absolutePath))
        advanceUntilIdle()

        val state = vm.archiveExtraction.value!!
        assertNull("guest-routed zip must not be blocked", state.routeBlock)
        assertTrue(state.showPassword)
        val phase = state.listPhase
        assertTrue("expected Loaded, got $phase", phase is ArchiveListPhase.Loaded)
        val entries = (phase as ArchiveListPhase.Loaded).entries
        assertTrue(entries.isNotEmpty())
        assertTrue("the crypto entry should carry the encrypted badge", entries.any { it.encrypted })
    }

    @Test
    fun `zipcrypto extract with a password runs 7z with -p`() = runTest(dispatcher) {
        val zip = fixtureResource("zipcrypto.zip", "zip")
        val (lsm, pm) = guestProot(PackageFamily.APT, listOf("7z"))
        val cmdSlot = slot<String>()
        coEvery { pm.runCommandInProot(capture(cmdSlot), any(), any()) } returns ("" to 0)
        val vm = newViewModel(lsm)
        vm.guestStoragePathVisibleOverride = true
        advanceUntilIdle()

        vm.openArchiveExtraction(entry("zipcrypto.zip", zip.absolutePath))
        advanceUntilIdle()
        vm.onArchivePasswordChange("s3cret")
        vm.extractArchive()
        advanceUntilIdle()

        val state = vm.archiveExtraction.value!!
        assertFalse(state.isExtracting)
        assertNull(state.failureReason)
        val cmd = cmdSlot.captured
        assertTrue("expected a 7z command, got $cmd", cmd.startsWith("7z x -y"))
        assertTrue(cmd.contains("-p's3cret'"))
    }

    @Test
    fun `header-encrypted 7z routes guest-only`() = runTest(dispatcher) {
        val z7 = fixtureResource("encrypted-mhe.7z", "7z")
        val (lsm, _) = guestProot(PackageFamily.APT, listOf("7z"))
        val vm = newViewModel(lsm)
        vm.guestStoragePathVisibleOverride = true
        advanceUntilIdle()

        vm.openArchiveExtraction(entry("encrypted-mhe.7z", z7.absolutePath))
        advanceUntilIdle()

        val state = vm.archiveExtraction.value!!
        assertNull(state.routeBlock)
        assertEquals(ArchiveListPhase.GuestOnly, state.listPhase)
        assertTrue(state.showPassword)
    }
}