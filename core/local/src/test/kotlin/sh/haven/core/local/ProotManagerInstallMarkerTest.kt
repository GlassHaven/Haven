package sh.haven.core.local

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.haven.core.data.repository.ProotInstallLogRepository
import sh.haven.core.local.proot.Arch
import sh.haven.core.local.proot.DistroCatalog
import sh.haven.core.local.proot.PackageFamily
import java.io.File
import java.nio.file.Files

/**
 * Regression coverage for #262: an extract interrupted partway (app killed
 * mid-install) used to leave a rootfs with `bin/sh` but little else, which
 * counted as "installed" forever. A rootfs is now complete only when the
 * [ROOTFS_READY_MARKER] — written at the end of a successful install — is
 * also present.
 */
class ProotManagerInstallMarkerTest {

    private fun rootfsWithBinSh(): File {
        val root = Files.createTempDirectory("proot-marker-test").toFile()
        File(root, "bin").mkdirs()
        File(root, "bin/sh").writeText("#!/bin/sh\n")
        return root
    }

    @Test
    fun `files-present is true once bin-sh exists`() {
        val root = rootfsWithBinSh()
        assertTrue(rootfsFilesPresent(root))
        forceDeleteRecursively(root)
    }

    @Test
    fun `partial extract (bin-sh but no marker) is NOT complete`() {
        val root = rootfsWithBinSh()
        assertTrue("setup: files are present", rootfsFilesPresent(root))
        assertFalse("a rootfs without the ready marker is incomplete", isRootfsComplete(root))
        forceDeleteRecursively(root)
    }

    @Test
    fun `bin-sh plus ready marker is complete`() {
        val root = rootfsWithBinSh()
        File(root, ROOTFS_READY_MARKER).writeText("ready\n")
        assertTrue(isRootfsComplete(root))
        forceDeleteRecursively(root)
    }

    @Test
    fun `marker without bin-sh is NOT complete`() {
        val root = Files.createTempDirectory("proot-marker-only").toFile()
        File(root, ROOTFS_READY_MARKER).writeText("ready\n")
        assertFalse("marker alone, with no rootfs files, is not a usable install", isRootfsComplete(root))
        forceDeleteRecursively(root)
    }

    @Test
    fun `missing directory is neither present nor complete`() {
        val missing = File(Files.createTempDirectory("proot-marker-missing").toFile(), "nope")
        assertFalse(rootfsFilesPresent(missing))
        assertFalse(isRootfsComplete(missing))
    }

    @Test
    fun `failed foreign-arch install registered in catalog still appears in availableForeignDistros (#840)`() {
        val tmpBase = Files.createTempDirectory("proot-foreign-avail").toFile()
        val filesDir = File(tmpBase, "files").apply { mkdirs() }
        val cacheDir = File(tmpBase, "cache").apply { mkdirs() }
        val ctx = mockk<Context>(relaxed = true) {
            every { this@mockk.filesDir } returns filesDir
            every { this@mockk.cacheDir } returns cacheDir
        }
        try {
            val mgr = ProotManager(
                context = ctx,
                installLogRepository = mockk<ProotInstallLogRepository>(relaxed = true),
            )
            // Wait for ProotManager's async startupInitJob (Dispatchers.IO) before
            // mutating DistroCatalog; a relaxed mock SharedPreferences returns ""
            // for getString() and startupInitJob's loadCustomDistros() would
            // otherwise race and clear DistroCatalog.customDistros mid-test.
            runBlocking { mgr.startupInitJob.join() }
            // Simulate a foreign-arch Arch x86_64 install that extracted bin/sh
            // and registered in customDistros, then failed during post-extract
            // hooks before ROOTFS_READY_MARKER was written.
            val foreignId = mgr.foreignDistroId(DistroCatalog.ARCH_LINUX, Arch.X86_64)
            val rootfs = File(filesDir, "proot/rootfs/$foreignId")
            File(rootfs, "bin").mkdirs()
            File(rootfs, "bin/sh").writeText("#!/bin/sh\n")
            DistroCatalog.registerCustomDistros(
                listOf(DistroCatalog.customDistro(foreignId, "Arch Linux (x86_64)", PackageFamily.PACMAN, 180)),
            )

            val installedBefore = mgr.installedDistros.map { it.id }.toSet()
            assertFalse("incomplete foreign rootfs must not count as installed", foreignId in installedBefore)

            val offeredBefore = mgr.availableForeignDistrosFor(
                host = Arch.AARCH64,
                installedIds = installedBefore,
                loaderAvailable = { it == Arch.X86_64 },
            )
            assertTrue(
                "incomplete foreign-arch distro must remain offered for retry in availableForeignDistros",
                (DistroCatalog.ARCH_LINUX to Arch.X86_64) in offeredBefore,
            )

            // Once the ready marker is written, it moves to installedDistros and leaves availableForeignDistros.
            File(rootfs, ROOTFS_READY_MARKER).writeText("ready\n")
            val installedAfter = mgr.installedDistros.map { it.id }.toSet()
            assertTrue("completed foreign rootfs must count as installed", foreignId in installedAfter)

            val offeredAfter = mgr.availableForeignDistrosFor(
                host = Arch.AARCH64,
                installedIds = installedAfter,
                loaderAvailable = { it == Arch.X86_64 },
            )
            assertFalse(
                "completed foreign-arch distro must not be offered again in availableForeignDistros",
                (DistroCatalog.ARCH_LINUX to Arch.X86_64) in offeredAfter,
            )
        } finally {
            DistroCatalog.registerCustomDistros(emptyList())
            forceDeleteRecursively(tmpBase)
        }
    }
}
