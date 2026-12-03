package sh.haven.core.local.proot

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuestServiceCatalogTest {

    @Test
    fun `MariaDB preset covers APK APT PACMAN and XBPS on loopback 3306`() {
        val preset = GuestServiceCatalog.MARIADB
        assertEquals("mariadb", preset.id)
        assertEquals(3306, preset.port)
        assertEquals(
            setOf(
                PackageFamily.APK,
                PackageFamily.APT,
                PackageFamily.PACMAN,
                PackageFamily.XBPS,
            ),
            preset.packages.keys,
        )
        assertTrue(preset.serviceCommand.contains("--no-defaults"))
        assertTrue(preset.serviceCommand.contains("--user=root"))
        assertTrue(preset.serviceCommand.contains("--bind-address=127.0.0.1"))
        assertTrue(preset.serviceCommand.contains("--port=3306"))
        assertTrue(preset.serviceCommand.contains("--innodb-use-native-aio=0"))
    }

    @Test
    fun `buildServicePresetInstallScript emits family ops config guard and datadir init`() {
        val preset = GuestServiceCatalog.MARIADB
        val script = buildServicePresetInstallScript(
            preset = preset,
            pkgs = preset.packages.getValue(PackageFamily.APT),
            family = PackageFamily.APT,
        )
        assertTrue(script.startsWith("set -e\n"))
        assertTrue(script.contains("apt-get install -y --no-install-recommends --fix-missing mariadb-server mariadb-client"))
        assertTrue(script.contains("grep -qxF '[client]' '/root/.my.cnf'"))
        assertTrue(script.contains("mariadb-install-db"))
        assertTrue(script.contains("--datadir=/var/lib/haven-mariadb"))
        assertTrue(script.contains("--auth-root-authentication-method=normal"))
    }

    @Test
    fun `isBinaryPresent checks usr bin and usr sbin mariadbd locations`() {
        val rootfs = Files.createTempDirectory("haven-mariadb-rootfs").toFile()
        try {
            assertFalse(GuestServiceCatalog.MARIADB.isBinaryPresent(rootfs))
            val sbinBin = File(rootfs, "usr/sbin/mariadbd").apply {
                parentFile?.mkdirs()
                writeText("#!/bin/sh\n")
            }
            assertTrue(sbinBin.exists())
            assertTrue(GuestServiceCatalog.MARIADB.isBinaryPresent(rootfs))
        } finally {
            rootfs.deleteRecursively()
        }
    }

    @Test
    fun `Ollama preset binds loopback 11434 restricts to 64-bit arches and pins release digests`() {
        val preset = GuestServiceCatalog.OLLAMA
        assertEquals("ollama", preset.id)
        assertEquals(11434, preset.port)
        assertEquals(setOf(Arch.AARCH64, Arch.X86_64), preset.supportedArches)
        assertEquals(
            setOf(
                PackageFamily.APK,
                PackageFamily.APT,
                PackageFamily.PACMAN,
                PackageFamily.XBPS,
            ),
            preset.packages.keys,
        )
        assertTrue(preset.serviceCommand.contains("OLLAMA_HOST=127.0.0.1:11434"))
        assertTrue(preset.serviceCommand.contains("OLLAMA_MODELS=/var/lib/haven-ollama/models"))
        assertTrue(preset.serviceCommand.contains("serve"))

        val apkScript = buildServicePresetInstallScript(
            preset = preset,
            pkgs = preset.packages.getValue(PackageFamily.APK),
            family = PackageFamily.APK,
        )
        assertTrue(apkScript.contains("aarch64|arm64|x86_64|amd64"))
        assertTrue(apkScript.contains("alpine/v3.23/community"))
        assertTrue(apkScript.contains("29e1dd8826628d73c49655b497c70cb3f3c40f7d0d43ca8f8a150a4e6e4dbc72"))
        assertTrue(apkScript.contains("8eb99f9dd91c82f4c51a2c891415bfbdf07bd43f627d82514c47dfd613d2070f"))

        // Round-trip through GuestRecipeManifest to confirm strict schema compliance.
        val json = GuestRecipeManifest.toJson(GuestRecipeManifest.builtIn())
        val parsed = GuestRecipeManifest.parse(json)
        assertTrue(parsed.services.any { it.id == "ollama" && it.port == 11434 })
    }

    @Test
    fun `Ollama isBinaryPresent checks usr bin and usr local bin`() {
        val rootfs = Files.createTempDirectory("haven-ollama-rootfs").toFile()
        try {
            assertFalse(GuestServiceCatalog.OLLAMA.isBinaryPresent(rootfs))
            val localBin = File(rootfs, "usr/local/bin/ollama").apply {
                parentFile?.mkdirs()
                writeText("#!/bin/sh\n")
            }
            assertTrue(localBin.exists())
            assertTrue(GuestServiceCatalog.OLLAMA.isBinaryPresent(rootfs))
        } finally {
            rootfs.deleteRecursively()
        }
    }
}
