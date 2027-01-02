package sh.haven.app.desktop

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import sh.haven.core.data.agent.AgentPresentationManager
import sh.haven.core.data.agent.AgentUiCommandBus
import sh.haven.core.data.desktop.DesktopSessionRegistry
import sh.haven.core.data.preferences.UserPreferencesRepository
import sh.haven.core.data.repository.ConnectionLogRepository
import sh.haven.core.data.repository.ConnectionRepository
import sh.haven.core.et.EtSessionManager
import sh.haven.core.knock.PortKnocker
import sh.haven.core.local.LocalSessionManager
import sh.haven.core.local.ProotManager
import sh.haven.core.local.SystemVmManager
import sh.haven.core.local.proot.Arch
import sh.haven.core.local.proot.Distro
import sh.haven.core.local.proot.PackageFamily
import sh.haven.core.local.proot.RootfsSource
import sh.haven.core.mosh.MoshSessionManager
import sh.haven.core.tunnel.TunnelResolver
import sh.haven.app.usb.UsbDriveVmManager

/**
 * #620: tapping "+ <name> (~MB)" in the distro dropdown must NOT start the
 * few-hundred-MB rootfs download directly — it parks the request in
 * [DesktopViewModel.distroPendingAdd] and only downloads on confirm.
 * Regression tests for the download-on-select complaint.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DesktopViewModelDistroAddConfirmTest {

    private val testDispatcher = StandardTestDispatcher()

    private val prootManager = mockk<ProotManager>(relaxed = true)
    private val localSessionManager = mockk<LocalSessionManager>(relaxed = true)
    private val connectionRepository = mockk<ConnectionRepository>(relaxed = true)
    // The VM's init blocks collect these two flows; a relaxed mock returns
    // null for them and the collectors throw, so stub real (empty) ones.
    private val commandBus = sh.haven.core.data.agent.AgentUiCommandBus()
    private val usbSessions = kotlinx.coroutines.flow.MutableStateFlow<Map<String, UsbDriveVmManager.Status>>(emptyMap())
    private val usbDriveVmManager = mockk<UsbDriveVmManager>(relaxed = true)
    private val umlDesktopState =
        kotlinx.coroutines.flow.MutableStateFlow<Map<sh.haven.core.local.uml.UmlDesktopManager.Kind,
            sh.haven.core.local.uml.UmlDesktopManager.DesktopState>>(emptyMap())
    // Relaxed mocks can't fabricate the enum inside the manager's map, so the
    // init collector gets a real empty StateFlow — same reason as usbSessions.
    private val umlDesktopManager = mockk<sh.haven.core.local.uml.UmlDesktopManager>(relaxed = true)
    private val systemVmManager = mockk<SystemVmManager>(relaxed = true)

    private val testDistro = Distro(
        id = "test-distro",
        label = "Test Distro",
        family = PackageFamily.APT,
        rootfsSources = mapOf(
            Arch.X86_64 to RootfsSource(url = "https://example.test/test.tar.gz", sha256 = "abc"),
            Arch.ARM to RootfsSource(url = "https://example.test/test.tar.gz", sha256 = "abc", stripComponents = 1),
        ),
        baselinePackages = emptyList(),
        sizeEstimateMb = 42,
    )

    private lateinit var vm: DesktopViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        every { localSessionManager.prootManager } returns prootManager
        every { prootManager.activeDistroId } returns "alpine-3.21"
        every { usbDriveVmManager.sessions } returns usbSessions
        every { umlDesktopManager.state } returns umlDesktopState
        every { prootManager.state } returns MutableStateFlow(ProotManager.SetupState.Ready)
        coEvery { prootManager.installRootfs() } returns Unit
        coEvery { prootManager.importRootfs(any(), any(), any(), any(), any(), any(), any()) } returns Unit
        coEvery { prootManager.installForeignCatalogDistro(any(), any()) } coAnswers { callOriginal() }
        every { prootManager.launchInstall(any()) } answers {
            CoroutineScope(UnconfinedTestDispatcher()).launch {
                firstArg<suspend () -> Unit>().invoke()
            }
        }
        // foreignDistroId is pure logic on the real manager; a relaxed mock
        // returns "" so the derived-id verify below would never match.
        every { prootManager.foreignDistroId(testDistro, Arch.ARM) } returns "test-distro-armv7"
        vm = DesktopViewModel(
            sshSessionManager = mockk(relaxed = true),
            moshSessionManager = mockk(relaxed = true),
            etSessionManager = mockk(relaxed = true),
            connectionLogRepository = mockk(relaxed = true),
            preferencesRepository = mockk(relaxed = true),
            connectionRepository = connectionRepository,
            tunnelResolver = mockk(relaxed = true),
            portKnocker = mockk(relaxed = true),
            agentUiCommandBus = commandBus,
            localSessionManager = localSessionManager,
            desktopSessionRegistry = mockk(relaxed = true),
            presentationManager = mockk(relaxed = true),
            appWindowLauncher = mockk(relaxed = true),
            appWindowShortcutManager = mockk(relaxed = true),
            usbDriveVmManager = usbDriveVmManager,
            umlRecoveryManager = mockk<sh.haven.app.usb.UmlRecoveryManager>(relaxed = true),
            systemVmManager = systemVmManager,
            umlDesktopManager = umlDesktopManager,
            tlsCertVerifier = mockk(relaxed = true),
            appContext = mockk(relaxed = true),
        )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `requestAddDistro parks the request and does not download`() = runTest {
        vm.requestAddDistro(testDistro)
        advanceUntilIdle()
        assertEquals(
            DesktopViewModel.PendingAdd.Native(testDistro),
            vm.distroPendingAdd.value,
        )
        coVerify(exactly = 0) { prootManager.installRootfs() }
    }

    @Test
    fun `confirmAddDistro downloads once and clears the pending request`() = runTest {
        vm.requestAddDistro(testDistro)
        vm.confirmDistroPendingAdd()
        advanceUntilIdle()
        coVerify(exactly = 1) { prootManager.installRootfs() }
        assertNull(vm.distroPendingAdd.value)
    }

    @Test
    fun `dismissAddDistro never downloads and clears the pending request`() = runTest {
        vm.requestAddDistro(testDistro)
        vm.dismissDistroPendingAdd()
        advanceUntilIdle()
        coVerify(exactly = 0) { prootManager.installRootfs() }
        assertNull(vm.distroPendingAdd.value)
    }

    @Test
    fun `confirm of a foreign add imports under the derived arch id`() = runTest {
        vm.requestAddForeignDistro(testDistro, Arch.ARM)
        assertEquals(
            DesktopViewModel.PendingAdd.Foreign(testDistro, Arch.ARM),
            vm.distroPendingAdd.value,
        )
        coVerify(exactly = 0) { prootManager.importRootfs(any(), any(), any(), any(), any(), any(), any()) }
        vm.confirmDistroPendingAdd()
        advanceUntilIdle()
        coVerify(exactly = 1) {
            prootManager.importRootfs(
                id = "test-distro-armv7",
                label = any(),
                family = PackageFamily.APT,
                source = "https://example.test/test.tar.gz",
                format = any(),
                stripComponents = 1,
                expectedSha256 = "abc",
            )
        }
        assertNull(vm.distroPendingAdd.value)
    }

    @Test
    fun `confirm with nothing pending is a no-op`() = runTest {
        vm.confirmDistroPendingAdd()
        advanceUntilIdle()
        coVerify(exactly = 0) { prootManager.installRootfs() }
        coVerify(exactly = 0) { prootManager.importRootfs(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `guestEngine and chrootNgAvailable delegate to prootManager`() = runTest {
        val engineFlow = MutableStateFlow(ProotManager.GuestEngine.PROOT)
        every { prootManager.guestEngineFlow } returns engineFlow
        every { prootManager.isChrootNgAvailable } returns true

        assertEquals(true, vm.chrootNgAvailable)
        assertEquals(ProotManager.GuestEngine.PROOT, vm.guestEngine.value)

        vm.setGuestEngine(ProotManager.GuestEngine.CHROOT_NG)
        io.mockk.verify(exactly = 1) { prootManager.setGuestEngine(ProotManager.GuestEngine.CHROOT_NG) }
    }

    @Test
    fun `confirmSystemVmImport keeps dialog open on invalid port forward and imports on valid rules`() = runTest {
        vm.openSystemVmImport()
        vm.setSystemVmImportLabel("Android Guest")
        vm.setSystemVmImportSource("/sdcard/Download/android.qcow2")
        vm.setSystemVmImportArch(sh.haven.core.local.VmArch.AARCH64)
        vm.setSystemVmImportPortForwards("22:22") // privileged hostPort < 1024 -> invalid

        vm.confirmSystemVmImport()
        advanceUntilIdle()
        assertEquals("Dialog must stay open so user does not lose draft on typo", true, vm.showSystemVmImport.value)
        assertEquals("Android Guest", vm.systemVmImportLabel.value)
        coVerify(exactly = 0) {
            systemVmManager.importImage(any(), any(), any(), any(), any(), any(), any(), any(), any())
        }

        vm.setSystemVmImportPortForwards("2222:22, 5555")
        vm.confirmSystemVmImport()
        advanceUntilIdle()
        assertEquals(false, vm.showSystemVmImport.value)
        assertEquals("", vm.systemVmImportPortForwards.value)
        coVerify(timeout = 2_000, exactly = 1) {
            systemVmManager.importImage(
                id = "android-guest",
                label = "Android Guest",
                source = "/sdcard/Download/android.qcow2",
                expectedSha256 = null,
                arch = sh.haven.core.local.VmArch.AARCH64,
                gpuMode = sh.haven.core.local.VmGpuMode.STD,
                uefi = false,
                tpm2 = false,
                portForwards = listOf(
                    sh.haven.core.local.VmPortForward(2222, 22),
                    sh.haven.core.local.VmPortForward(5555, 5555),
                ),
            )
        }
    }

    @Test
    fun `saveSystemVmPortsDraft validates before updating stored image options`() = runTest {
        val img = SystemVmManager.VmImage(
            id = "debian",
            label = "Debian 13",
            sizeBytes = 1024L,
            portForwards = listOf(sh.haven.core.local.VmPortForward(2222, 22)),
        )
        vm.openSystemVmPortsDialog(img)
        assertEquals("2222:22", vm.systemVmPortsDraft.value?.spec)

        vm.updateSystemVmPortsDraft("80:80") // invalid hostPort < 1024
        vm.saveSystemVmPortsDraft()
        advanceUntilIdle()
        assertEquals("80:80", vm.systemVmPortsDraft.value?.spec)
        io.mockk.verify(exactly = 0) { systemVmManager.updateImageOptions(any(), any(), any(), any(), any()) }

        vm.updateSystemVmPortsDraft("2222:22, 5555:5555")
        vm.saveSystemVmPortsDraft()
        // saveSystemVmPortsDraft updates on Dispatchers.IO; wait briefly for completion.
        val deadline = System.currentTimeMillis() + 2_000L
        while (vm.systemVmPortsDraft.value != null && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertNull(vm.systemVmPortsDraft.value)
        io.mockk.verify(exactly = 1) {
            systemVmManager.updateImageOptions(
                id = "debian",
                portForwards = listOf(
                    sh.haven.core.local.VmPortForward(2222, 22),
                    sh.haven.core.local.VmPortForward(5555, 5555),
                ),
            )
        }
    }

    @Test
    fun `updatePullOciReference auto-fills slug and label and confirmPullOciImage validates before pulling`() = runTest {
        coEvery { prootManager.pullOciRootfs(any(), any(), any(), any(), any(), any(), any()) } returns Unit

        vm.openPullOciImage()
        org.junit.Assert.assertTrue(vm.showPullOciImage.value)

        // Malformed uppercase repository is flagged inline and blocked on confirm.
        vm.updatePullOciReference("Ubuntu:24.04")
        org.junit.Assert.assertNotNull(vm.pullOciImageDraft.value.error)
        vm.confirmPullOciImage()
        advanceUntilIdle()
        org.junit.Assert.assertTrue(vm.showPullOciImage.value)
        coVerify(exactly = 0) { prootManager.pullOciRootfs(any(), any(), any(), any(), any(), any(), any()) }

        // Valid reference auto-populates id and label unless manually overridden.
        vm.updatePullOciReference("ghcr.io/glasshaven/toolchain:v1.2")
        assertNull(vm.pullOciImageDraft.value.error)
        assertEquals("oci-toolchain-v1.2", vm.pullOciImageDraft.value.id)
        assertEquals("ghcr.io/glasshaven/toolchain:v1.2", vm.pullOciImageDraft.value.label)

        vm.setPullOciImageDraft(
            vm.pullOciImageDraft.value.copy(
                id = "custom-toolchain",
                idManuallyEdited = true,
                archOverride = Arch.X86_64,
                familyOverride = PackageFamily.APT,
            ),
        )
        vm.updatePullOciReference("ghcr.io/glasshaven/toolchain:v1.3")
        assertEquals("custom-toolchain", vm.pullOciImageDraft.value.id)
        assertEquals("ghcr.io/glasshaven/toolchain:v1.3", vm.pullOciImageDraft.value.label)

        vm.confirmPullOciImage()
        advanceUntilIdle()
        org.junit.Assert.assertFalse(vm.showPullOciImage.value)
        coVerify(exactly = 1) {
            prootManager.pullOciRootfs(
                imageReference = "ghcr.io/glasshaven/toolchain:v1.3",
                id = "custom-toolchain",
                label = "ghcr.io/glasshaven/toolchain:v1.3",
                familyOverride = PackageFamily.APT,
                archOverride = Arch.X86_64,
                allowForeignArchFallback = any(),
                ociClient = any(),
            )
        }
    }

    @Test
    fun `openShellForDistro ignores profiles pinned to another distro and emits selected OCI distro id and label`() = runTest {
        val pinnedDebian = sh.haven.core.data.db.entities.ConnectionProfile(
            id = "p-debian-13",
            label = "Debian 13",
            host = "localhost",
            username = "",
            port = 0,
            connectionType = "LOCAL",
            useAndroidShell = false,
            prootDistroId = "debian-trixie",
        )
        val storedProfiles = mutableListOf(pinnedDebian)
        coEvery { connectionRepository.getAll() } answers { storedProfiles.toList() }
        coEvery { connectionRepository.save(any()) } answers {
            val saved = firstArg<sh.haven.core.data.db.entities.ConnectionProfile>()
            storedProfiles.add(saved)
        }
        val ociUbuntu = Distro(
            id = "oci-ubuntu-24.04",
            label = "ubuntu:24.04",
            family = PackageFamily.APT,
            rootfsSources = emptyMap(),
            baselinePackages = emptyList(),
            sizeEstimateMb = 78,
        )
        every { prootManager.installedDistros } returns listOf(ociUbuntu)

        val emitted = java.util.concurrent.CopyOnWriteArrayList<DesktopViewModel.LocalShellRequest>()
        val collectJob = CoroutineScope(UnconfinedTestDispatcher()).launch {
            vm.openLocalShellRequests.collect { emitted.add(it) }
        }
        try {
            vm.openShellForDistro("oci-ubuntu-24.04")
            val deadline = System.currentTimeMillis() + 2_000L
            while (emitted.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(15)
            }
            assertEquals(1, emitted.size)
            val req = emitted.single()
            org.junit.Assert.assertNotEquals("Must not reuse profile pinned to debian-trixie", "p-debian-13", req.profileId)
            assertEquals("oci-ubuntu-24.04", req.prootDistroId)
            assertEquals("ubuntu:24.04", req.label)
            io.mockk.verify(exactly = 1) { prootManager.setActiveDistroId("oci-ubuntu-24.04") }
        } finally {
            collectJob.cancel()
        }
    }

    @Test
    fun `openShellForDistro reuses existing profile when explicitly pinned to target distro`() = runTest {
        val pinnedDebian = sh.haven.core.data.db.entities.ConnectionProfile(
            id = "p-debian-13",
            label = "Debian 13",
            host = "localhost",
            username = "",
            port = 0,
            connectionType = "LOCAL",
            useAndroidShell = false,
            prootDistroId = "debian-trixie",
        )
        val pinnedUbuntu = sh.haven.core.data.db.entities.ConnectionProfile(
            id = "p-ubuntu-24",
            label = "Ubuntu 24.04 Container",
            host = "localhost",
            username = "",
            port = 0,
            connectionType = "LOCAL",
            useAndroidShell = false,
            prootDistroId = "oci-ubuntu-24.04",
        )
        coEvery { connectionRepository.getAll() } returns listOf(pinnedDebian, pinnedUbuntu)

        val emitted = java.util.concurrent.CopyOnWriteArrayList<DesktopViewModel.LocalShellRequest>()
        val collectJob = CoroutineScope(UnconfinedTestDispatcher()).launch {
            vm.openLocalShellRequests.collect { emitted.add(it) }
        }
        try {
            vm.openShellForDistro("oci-ubuntu-24.04")
            val deadline = System.currentTimeMillis() + 2_000L
            while (emitted.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(15)
            }
            assertEquals(1, emitted.size)
            val req = emitted.single()
            assertEquals("p-ubuntu-24", req.profileId)
            assertEquals("oci-ubuntu-24.04", req.prootDistroId)
            assertEquals("Ubuntu 24.04 Container", req.label)
            coVerify(exactly = 0) { connectionRepository.save(any()) }
        } finally {
            collectJob.cancel()
        }
    }

    @Test
    fun `recipe catalog browser loads manifest previews script and imports selected entries`() = runTest {
        val tempDir = java.nio.file.Files.createTempDirectory("haven-vm-catalog").toFile()
        try {
            val repoCtx = mockk<android.content.Context>(relaxed = true) {
                every { filesDir } returns tempDir
            }
            val realRepo = sh.haven.core.local.proot.GuestRecipeRepository(repoCtx)
            every { localSessionManager.guestRecipeRepository } returns realRepo
            every { prootManager.activeDistro } returns testDistro

            val catalogManifest = sh.haven.core.local.proot.GuestRecipeManifest.parse(
                """
                {
                  "schemaVersion": 1,
                  "sourceRepo": "https://example.org/recipes",
                  "packs": [
                    {
                      "id": "gimp",
                      "label": "GIMP",
                      "description": "Image editor.",
                      "packages": {"APT": ["gimp"]},
                      "verifyBinary": "usr/bin/gimp",
                      "appLabel": "GIMP",
                      "appCommand": "gimp"
                    },
                    {
                      "id": "inkscape",
                      "label": "Inkscape",
                      "description": "Vector editor.",
                      "packages": {"APT": ["inkscape"]},
                      "verifyBinary": "usr/bin/inkscape",
                      "appLabel": "Inkscape",
                      "appCommand": "inkscape"
                    }
                  ],
                  "services": [
                    {
                      "id": "redis",
                      "label": "Redis",
                      "description": "In-memory store.",
                      "port": 6379,
                      "packages": {"APT": ["redis-server"]},
                      "verifyBinaries": ["usr/bin/redis-server"],
                      "serviceCommand": "exec redis-server"
                    }
                  ]
                }
                """.trimIndent(),
            )

            vm.openRecipeCatalog(fetchFn = { catalogManifest })
            val loadDeadline = System.currentTimeMillis() + 2_000L
            while (vm.recipeCatalogState.value?.manifest == null && System.currentTimeMillis() < loadDeadline) {
                Thread.sleep(15)
            }
            org.junit.Assert.assertNotNull(vm.recipeCatalogState.value?.manifest)

            vm.inspectRecipeCatalogEntry("gimp")
            assertEquals("gimp", vm.recipeCatalogState.value?.inspectingId)
            org.junit.Assert.assertTrue(
                vm.recipeCatalogState.value?.inspectingScript.orEmpty().contains("apt-get install"),
            )
            vm.clearRecipeCatalogInspection()
            assertNull(vm.recipeCatalogState.value?.inspectingScript)

            vm.toggleRecipeCatalogSelection("gimp")
            vm.toggleRecipeCatalogSelection("redis")
            assertEquals(setOf("gimp", "redis"), vm.recipeCatalogState.value?.selectedIds)

            vm.addSelectedCatalogRecipes()
            val importDeadline = System.currentTimeMillis() + 2_000L
            while (vm.recipeCatalogState.value != null && System.currentTimeMillis() < importDeadline) {
                Thread.sleep(15)
            }
            assertNull(vm.recipeCatalogState.value)
            org.junit.Assert.assertNotNull(realRepo.findPackById("gimp"))
            assertNull(realRepo.findPackById("inkscape"))
            org.junit.Assert.assertNotNull(realRepo.findServicePresetById("redis"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `ociContainers lifecycle actions and logs dialog delegate to OciContainerManager`() = runTest {
        val ociMgr = mockk<sh.haven.core.local.OciContainerManager>(relaxed = true)
        every { prootManager.ociContainerManager } returns ociMgr
        every { prootManager.activeDistroId } returns "redis-alpine"

        val c2 = sh.haven.core.local.OciContainerStatus(
            spec = sh.haven.core.local.OciContainerSpec(
                id = "web",
                name = "web",
                distroId = "nginx-alpine",
                imageRef = "nginx:alpine",
                command = "nginx -g 'daemon off;'",
                composeProject = "stack",
            ),
            state = sh.haven.core.local.OciContainerState.RUNNING,
        )
        val c1 = sh.haven.core.local.OciContainerStatus(
            spec = sh.haven.core.local.OciContainerSpec(
                id = "redis-alpine",
                name = "redis-alpine",
                distroId = "redis-alpine",
                imageRef = "redis:alpine",
                command = "redis-server",
            ),
            state = sh.haven.core.local.OciContainerState.STOPPED,
        )
        val sorted = sortedOciContainers(mapOf("web" to c2, "redis-alpine" to c1))
        assertEquals(listOf("redis-alpine", "web"), sorted.map { it.spec.id })

        every { ociMgr.resolveContainer("web") } returns c2
        every { ociMgr.readLogs("web", 200) } returns listOf("listening on :2080", "ready")
        every { ociMgr.listContainerProcesses("web") } returns listOf(
            sh.haven.core.local.OciContainerProcess(pid = 1001, ppid = 1, state = "S", command = "nginx: master process"),
        )
        every { ociMgr.defaultRunDraftForDistro("redis-alpine") } returns sh.haven.core.local.OciContainerRunDraft(
            distroId = "redis-alpine",
            imageRef = "redis:alpine",
            name = "redis-alpine",
            command = "redis-server",
            portsSpec = "6379:6379",
        )

        vm.openRunActiveOciDistroDialog()
        assertEquals("redis:alpine", vm.ociRunDialog.value?.imageRef)
        vm.updateRunOciContainerDraft(name = "redis-custom", command = "redis-server --appendonly yes", portsSpec = "16379:6379")
        vm.confirmRunOciContainer()

        vm.startOciContainer("redis-alpine")
        vm.stopOciContainer("web", forceKill = true)
        vm.openOciContainerLogs("web")

        val deadline = System.currentTimeMillis() + 2_000L
        while ((vm.ociContainerLogsDialog.value == null || vm.ociRunDialog.value != null) && System.currentTimeMillis() < deadline) {
            Thread.sleep(15)
        }
        assertNull(vm.ociRunDialog.value)
        assertEquals("web", vm.ociContainerLogsDialog.value?.containerId)
        assertEquals(listOf("listening on :2080", "ready"), vm.ociContainerLogsDialog.value?.lines)
        assertEquals(1001, vm.ociContainerLogsDialog.value?.processes?.single()?.pid)

        io.mockk.verify(timeout = 2_000L) {
            ociMgr.createContainerFromDistro(
                distroId = "redis-alpine",
                name = "redis-custom",
                commandOverride = "redis-server --appendonly yes",
                ports = listOf(sh.haven.core.local.proot.ComposePortMapping(published = 16379, target = 6379)),
                autoStart = true,
            )
            ociMgr.startContainer("redis-alpine")
            ociMgr.stopContainer("web", forceKill = true)
        }

        vm.removeOciContainer("web")
        val rmDeadline = System.currentTimeMillis() + 2_000L
        while (vm.ociContainerLogsDialog.value != null && System.currentTimeMillis() < rmDeadline) {
            Thread.sleep(15)
        }
        assertNull(vm.ociContainerLogsDialog.value)
        io.mockk.verify(timeout = 2_000L) { ociMgr.removeContainer("web", force = true) }
    }
}
