package sh.haven.core.data.update

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.URLDecoder
import java.nio.file.Files

class EditionMigrationLinksTest {

    @Test
    fun `obtainiumApkFilterRegex isolates full, storage, and terminal release APKs`() {
        val assets = listOf(
            "haven-6.1.8-arm64-release.apk",
            "haven-6.1.8-arm64-storage-release.apk",
            "haven-6.1.8-arm64-terminal-release.apk",
            "haven-6.1.8-x64-release.apk",
            "app-arm64-full-release.aab",
            "SHA256SUMS",
        )

        val fullRe = Regex(EditionMigrationLinks.obtainiumApkFilterRegex(UpdateChecker.Flavour.FULL, "arm64"))
        val storageRe = Regex(EditionMigrationLinks.obtainiumApkFilterRegex(UpdateChecker.Flavour.STORAGE, "arm64"))
        val terminalRe = Regex(EditionMigrationLinks.obtainiumApkFilterRegex(UpdateChecker.Flavour.TERMINAL, "arm64"))

        assertEquals(listOf("haven-6.1.8-arm64-release.apk"), assets.filter { fullRe.containsMatchIn(it) })
        assertEquals(listOf("haven-6.1.8-arm64-storage-release.apk"), assets.filter { storageRe.containsMatchIn(it) })
        assertEquals(listOf("haven-6.1.8-arm64-terminal-release.apk"), assets.filter { terminalRe.containsMatchIn(it) })
    }

    @Test
    fun `buildObtainiumDeepLink produces valid obtainium app URI with nested apkFilterRegEx`() {
        val link = EditionMigrationLinks.buildObtainiumDeepLink(UpdateChecker.Flavour.TERMINAL, "arm64")
        assertTrue(link.startsWith("obtainium://app/"))
        assertFalse("URLEncoder '+' must be normalized to %20", link.contains("+"))

        val decodedJson = URLDecoder.decode(link.removePrefix("obtainium://app/"), "UTF-8")
        val outer = JSONObject(decodedJson)
        assertEquals("sh.haven.app", outer.getString("id"))
        assertEquals("https://github.com/GlassHaven/Haven", outer.getString("url"))
        assertEquals("GlassHaven", outer.getString("author"))
        assertEquals("Haven (Terminal)", outer.getString("name"))

        val additional = JSONObject(outer.getString("additionalSettings"))
        assertEquals(false, additional.getBoolean("includePrereleases"))
        assertTrue(
            Regex(additional.getString("apkFilterRegEx"))
                .matches("haven-6.1.8-arm64-terminal-release.apk"),
        )
    }

    @Test
    fun `inspectUninstallImpact counts ready proot distros, qcow2 VM images, and hardware keys`() {
        val root = Files.createTempDirectory("haven-migration-impact").toFile()
        try {
            val filesDir = File(root, "files").apply { mkdirs() }
            val cacheDir = File(root, "cache").apply { mkdirs() }

            // Ready distro (counted) vs incomplete distro without marker (ignored)
            val alpine = File(filesDir, "proot/rootfs/alpine").apply { mkdirs() }
            File(alpine, ".haven-rootfs-ready").writeText("ready\n")
            File(filesDir, "proot/rootfs/debian-partial").mkdirs()

            // Ready qcow2 image (counted) vs label metadata file (ignored)
            val vmDir = File(cacheDir, "system-vm").apply { mkdirs() }
            File(vmDir, "alpine-vm.qcow2").writeText("qcow2")
            File(vmDir, "alpine-vm.label").writeText("Alpine VM")

            val impact = EditionMigrationLinks.inspectUninstallImpact(
                filesDir = filesDir,
                cacheDir = cacheDir,
                hardwareSshKeyCount = 2,
            )
            assertEquals(2, impact.hardwareSshKeyCount)
            assertEquals(1, impact.installedProotCount)
            assertEquals(1, impact.installedVmCount)
            assertTrue(impact.hasLocalDataWarnings)

            val clean = EditionMigrationLinks.inspectUninstallImpact(
                filesDir = File(root, "empty-files"),
                cacheDir = File(root, "empty-cache"),
                hardwareSshKeyCount = 0,
            )
            assertFalse(clean.hasLocalDataWarnings)
        } finally {
            root.deleteRecursively()
        }
    }
}
