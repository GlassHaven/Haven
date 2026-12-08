package sh.haven.app.desktop

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import sh.haven.app.usb.UsbDriveVmManager
import sh.haven.core.data.agent.AgentUiCommandBus
import sh.haven.core.data.desktop.DesktopSessionRegistry
import sh.haven.core.data.keystore.BiometricGate
import sh.haven.core.data.preferences.ProtectedItemKey
import sh.haven.core.data.preferences.UserPreferencesRepository
import sh.haven.core.data.repository.ConnectionRepository
import sh.haven.core.local.LocalSessionManager
import sh.haven.core.local.ProotManager
import sh.haven.core.local.SystemVmManager
import sh.haven.core.ssh.SshSessionManager
import sh.haven.core.tunnel.TunnelResolver

@OptIn(ExperimentalCoroutinesApi::class)
class DesktopViewModelProtectedItemTest {

    private val testDispatcher = StandardTestDispatcher()

    private val prootManager = mockk<ProotManager>(relaxed = true)
    private val localSessionManager = mockk<LocalSessionManager>(relaxed = true)
    private val systemVmManager = mockk<SystemVmManager>(relaxed = true)
    private val preferencesRepository = mockk<UserPreferencesRepository>(relaxed = true)
    private val biometricGate = mockk<BiometricGate>(relaxed = true)
    private val usbDriveVmManager = mockk<UsbDriveVmManager>(relaxed = true)
    private val umlDesktopManager = mockk<sh.haven.core.local.uml.UmlDesktopManager>(relaxed = true)

    private lateinit var vm: DesktopViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        every { localSessionManager.prootManager } returns prootManager
        every { prootManager.activeDistroId } returns "alpine-3.21"
        every { prootManager.state } returns MutableStateFlow(ProotManager.SetupState.Ready)
        every { usbDriveVmManager.sessions } returns MutableStateFlow(emptyMap())
        every { umlDesktopManager.state } returns MutableStateFlow(emptyMap())
        every { preferencesRepository.verboseLoggingEnabled } returns flowOf(false)

        vm = DesktopViewModel(
            sshSessionManager = mockk<SshSessionManager>(relaxed = true),
            moshSessionManager = mockk(relaxed = true),
            etSessionManager = mockk(relaxed = true),
            connectionLogRepository = mockk(relaxed = true),
            preferencesRepository = preferencesRepository,
            connectionRepository = mockk<ConnectionRepository>(relaxed = true),
            tunnelResolver = mockk<TunnelResolver>(relaxed = true),
            portKnocker = mockk(relaxed = true),
            agentUiCommandBus = AgentUiCommandBus(),
            localSessionManager = localSessionManager,
            desktopSessionRegistry = DesktopSessionRegistry(),
            presentationManager = mockk(relaxed = true),
            appWindowLauncher = mockk(relaxed = true),
            appWindowShortcutManager = mockk(relaxed = true),
            usbDriveVmManager = usbDriveVmManager,
            umlRecoveryManager = mockk(relaxed = true),
            systemVmManager = systemVmManager,
            umlDesktopManager = umlDesktopManager,
            tlsCertVerifier = mockk(relaxed = true),
            appContext = mockk(relaxed = true),
            biometricGate = biometricGate,
        )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `locked system VM blocks unlock and image deletion until fresh BiometricGate ALLOW`() = runTest {
        val imageId = "debian-12-vm"
        val vmKey = ProtectedItemKey.systemVm(imageId)

        // Locking requires no authentication prompt.
        coEvery { preferencesRepository.isItemLocked(vmKey) } returns false
        vm.toggleItemLocked(vmKey, "Unlock item", "Debian 12")
        testDispatcher.scheduler.advanceUntilIdle()
        coVerify(exactly = 0) { biometricGate.request(any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { preferencesRepository.setItemLocked(vmKey, true) }

        // Denied unlock leaves lock enabled.
        coEvery { preferencesRepository.isItemLocked(vmKey) } returns true
        coEvery {
            biometricGate.request(
                label = "Unlock item",
                detail = "Debian 12",
                timeoutMs = any(),
                signature = null,
                requireFreshAuth = true,
            )
        } returns BiometricGate.Decision.DENY
        vm.toggleItemLocked(vmKey, "Unlock item", "Debian 12")
        testDispatcher.scheduler.advanceUntilIdle()
        coVerify(exactly = 0) { preferencesRepository.setItemLocked(vmKey, false) }

        // Denied delete on locked VM image never touches systemVmManager.deleteImage.
        coEvery {
            biometricGate.request(
                label = "Delete locked item",
                detail = "Debian 12",
                timeoutMs = any(),
                signature = null,
                requireFreshAuth = true,
            )
        } returns BiometricGate.Decision.DENY
        vm.deleteSystemVmImage(imageId, "Delete locked item", "Debian 12")
        testDispatcher.scheduler.advanceUntilIdle()
        coVerify(exactly = 0) { systemVmManager.deleteImage(any()) }

        // Allowed delete removes the VM image and cleans up DataStore keys.
        coEvery {
            biometricGate.request(
                label = "Delete locked item",
                detail = "Debian 12",
                timeoutMs = any(),
                signature = null,
                requireFreshAuth = true,
            )
        } returns BiometricGate.Decision.ALLOW
        vm.deleteSystemVmImage(imageId, "Delete locked item", "Debian 12")
        testDispatcher.scheduler.advanceUntilIdle()
        // Wait for both withContext(Dispatchers.IO) (deleteImage + refreshSystemVmImages)
        // and the post-IO Main continuation (clearProtectedItem) to complete.
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            testDispatcher.scheduler.advanceUntilIdle()
            try {
                coVerify(exactly = 1) { systemVmManager.deleteImage(imageId) }
                coVerify(exactly = 1) { preferencesRepository.clearProtectedItem(vmKey) }
                break
            } catch (_: AssertionError) {
                Thread.sleep(10)
            }
        }
        testDispatcher.scheduler.advanceUntilIdle()
        coVerify(exactly = 1) { systemVmManager.deleteImage(imageId) }
        coVerify(exactly = 1) { preferencesRepository.clearProtectedItem(vmKey) }
    }

    @Test
    fun `locked PRoot distro blocks rootfs wipe when BiometricGate denies`() = runTest {
        val distroId = "ubuntu-24.04"
        val distroKey = ProtectedItemKey.distro(distroId)

        coEvery { preferencesRepository.isItemLocked(distroKey) } returns true
        coEvery {
            biometricGate.request(
                label = "Delete locked item",
                detail = "Ubuntu 24.04",
                timeoutMs = any(),
                signature = null,
                requireFreshAuth = true,
            )
        } returns BiometricGate.Decision.UNAVAILABLE

        vm.deleteDistro(distroId, "Delete locked item", "Ubuntu 24.04")
        testDispatcher.scheduler.advanceUntilIdle()
        verify(exactly = 0) { prootManager.deleteDistro(any()) }
    }
}
