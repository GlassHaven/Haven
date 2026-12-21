package sh.haven.core.local.proot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #960 — invariants of the on-demand tool packs and the shape of the
 * generated install script. The matrix tests exist so a future edit can't
 * silently drop the parts #959 Part B depends on for correctness: the Arch
 * `unarchiver` naming, the Alpine RAR gap, and the verified package names.
 */
class GuestToolCatalogTest {

    @Test
    fun `catalog invariants hold for every tool pack`() {
        assertTrue(GuestToolCatalog.PACKS.isNotEmpty())
        for (p in GuestToolCatalog.PACKS) {
            assertTrue("${p.id}: needs at least one family", p.packages.isNotEmpty())
            assertTrue("${p.id}: toolBinaries non-empty", p.toolBinaries.isNotEmpty())
            for ((tool, rel) in p.toolBinaries) {
                assertFalse(
                    "${p.id}: $tool verify path is rootfs-relative (no leading /)",
                    rel.startsWith("/"),
                )
            }
        }
    }

    @Test
    fun `tool pack ids are unique and resolvable`() {
        val ids = GuestToolCatalog.PACKS.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        for (id in ids) assertEquals(id, GuestToolCatalog.byId(id)?.id)
    }

    /** The verified 2026-12-10 matrix (#960). Locks the two traps: Arch has
     *  no `unar` package (it is `unarchiver`), and Alpine has no unar at all. */
    @Test
    fun `archive tools matrix matches the verified per-distro packages`() {
        val pack = GuestToolCatalog.ARCHIVE_TOOLS
        assertEquals(listOf("unar", "7zip"), pack.packages[PackageFamily.APT])
        assertEquals(listOf("7zip"), pack.packages[PackageFamily.APK])
        assertEquals(listOf("unarchiver", "7zip"), pack.packages[PackageFamily.PACMAN])
        assertEquals(listOf("unar", "7zip"), pack.packages[PackageFamily.XBPS])
        // The binaries are uniform across families even where the package
        // names are not (Arch: unarchiver).
        assertEquals("usr/bin/unar", pack.toolBinaries["unar"])
        assertEquals("usr/bin/lsar", pack.toolBinaries["lsar"])
        assertEquals("usr/bin/7z", pack.toolBinaries["7z"])
    }

    @Test
    fun `ffmpeg tools matrix covers all four package families`() {
        val pack = GuestToolCatalog.FFMPEG_TOOLS
        assertEquals(listOf("ffmpeg"), pack.packages[PackageFamily.APT])
        assertEquals(listOf("ffmpeg"), pack.packages[PackageFamily.APK])
        assertEquals(listOf("ffmpeg"), pack.packages[PackageFamily.PACMAN])
        assertEquals(listOf("ffmpeg"), pack.packages[PackageFamily.XBPS])
        assertEquals("usr/bin/ffmpeg", pack.toolBinaries["ffmpeg"])
        assertEquals("usr/bin/ffprobe", pack.toolBinaries["ffprobe"])
        for (family in listOf(PackageFamily.APT, PackageFamily.APK, PackageFamily.PACMAN, PackageFamily.XBPS)) {
            val script = buildToolPackInstallScript(pack, family)
            assertTrue(script.startsWith("set -e\n"))
            assertTrue(script.contains("ffmpeg"))
        }
    }

    /** supportsRar is derived from the matrix and must report the Alpine gap
     *  instead of letting the consumer fail silently (#960 criterion 6). */
    @Test
    fun `archive tools report rar support per family`() {
        val pack = GuestToolCatalog.ARCHIVE_TOOLS
        assertTrue(pack.supportsRar(PackageFamily.APT))
        assertTrue(pack.supportsRar(PackageFamily.PACMAN))
        assertTrue(pack.supportsRar(PackageFamily.XBPS))
        assertFalse("Alpine has no unar in any branch", pack.supportsRar(PackageFamily.APK))
        assertFalse(pack.supportsRar(PackageFamily.NIX))
    }

    @Test
    fun `isToolPresent probes the rootfs-relative binary path`() {
        val pack = GuestToolCatalog.ARCHIVE_TOOLS
        val rootfs = File.createTempFile("haven-tool-test", "").apply {
            delete()
            mkdirs()
        }
        try {
            assertFalse(pack.isToolPresent(rootfs, "unar"))
            assertFalse(pack.isToolPresent(rootfs, "no-such-tool"))
            File(rootfs, "usr/bin").mkdirs()
            File(rootfs, "usr/bin/unar").writeText("#!/bin/sh\n")
            assertTrue(pack.isToolPresent(rootfs, "unar"))
            assertFalse(pack.isToolPresent(rootfs, "7z"))
        } finally {
            rootfs.deleteRecursively()
        }
    }

    /** Every supported family produces a set -e script that updates the
     *  index and installs exactly the matrix's packages. */
    @Test
    fun `install script installs the family packages for every supported family`() {
        val pack = GuestToolCatalog.ARCHIVE_TOOLS
        val expectations = mapOf(
            PackageFamily.APT to "apt-get install",
            PackageFamily.APK to "apk add",
            PackageFamily.PACMAN to "pacman -S --noconfirm --needed",
            PackageFamily.XBPS to "xbps-install -Sy",
        )
        for ((family, installCmd) in expectations) {
            val script = buildToolPackInstallScript(pack, family)
            assertTrue("$family: starts with set -e", script.startsWith("set -e\n"))
            assertTrue("$family: update phase", script.contains("update") || script.contains("-Sy"))
            assertTrue("$family: install phase", script.contains(installCmd))
            for (pkg in pack.packages.getValue(family)) {
                assertTrue("$family: installs $pkg", script.contains(pkg))
            }
        }
    }

    @Test
    fun `install script for an unsupported family fails loudly`() {
        // NIX is absent from the matrix: the builder must throw, not emit an
        // empty or half-written script.
        try {
            buildToolPackInstallScript(GuestToolCatalog.ARCHIVE_TOOLS, PackageFamily.NIX)
            throw AssertionError("expected a failure for an unsupported family")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("archive-tools"))
        }
    }
}