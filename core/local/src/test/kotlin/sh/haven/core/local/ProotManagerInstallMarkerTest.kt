package sh.haven.core.local

import android.content.Context
import android.content.pm.ApplicationInfo
import com.sun.net.httpserver.HttpServer
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.haven.core.data.preferences.UserPreferencesRepository
import sh.haven.core.data.repository.ProotInstallLogRepository
import sh.haven.core.local.proot.Arch
import sh.haven.core.local.proot.DistroCatalog
import sh.haven.core.local.proot.PackageFamily
import sh.haven.core.local.proot.RootfsFormat
import sh.haven.core.local.proot.downloadViaPlatform
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream

/**
 * Regression coverage for #262: an extract interrupted partway (app killed
 * mid-install) used to leave a rootfs with `bin/sh` but little else, which
 * counted as "installed" forever. A rootfs is now complete only when the
 * [ROOTFS_READY_MARKER] — written at the end of a successful install — is
 * also present.
 */
class ProotManagerInstallMarkerTest {

    private fun noOpInstallLogRepo(): ProotInstallLogRepository = ProotInstallLogRepository(
        dao = mockk(relaxed = true),
        preferencesRepository = mockk<UserPreferencesRepository> {
            every { connectionLoggingEnabled } returns flowOf(false)
        },
    )

    private fun testContext(filesDir: File, cacheDir: File): Context {
        val appInfo = ApplicationInfo().apply { nativeLibraryDir = filesDir.absolutePath }
        return mockk<Context>(relaxed = true) {
            every { this@mockk.filesDir } returns filesDir
            every { this@mockk.cacheDir } returns cacheDir
            every { this@mockk.applicationInfo } returns appInfo
            every { this@mockk.assets.open(any()) } throws java.io.FileNotFoundException("unit test")
            every { this@mockk.assets.list(any()) } returns emptyArray()
        }
    }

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
        val ctx = testContext(filesDir, cacheDir)
        try {
            val mgr = ProotManager(
                context = ctx,
                installLogRepository = noOpInstallLogRepo(),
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

    @Test
    fun `retrying incomplete foreign-arch catalog install skips redownload and preserves cached packages and user files (#840)`() = runBlocking {
        val tmpBase = Files.createTempDirectory("proot-foreign-resume").toFile()
        val filesDir = File(tmpBase, "files").apply { mkdirs() }
        val cacheDir = File(tmpBase, "cache").apply { mkdirs() }
        val ctx = testContext(filesDir, cacheDir)
        try {
            val mgr = ProotManager(
                context = ctx,
                installLogRepository = noOpInstallLogRepo(),
            )
            mgr.startupInitJob.join()
            mgr.commandRunnerOverride = { _, _, _ -> "Total Installed Size: 10.0 MiB\n" to 0 }

            val foreignId = mgr.foreignDistroId(DistroCatalog.ARCH_LINUX, Arch.X86_64)
            val rootfs = File(filesDir, "proot/rootfs/$foreignId")
            File(rootfs, "bin").mkdirs()
            File(rootfs, "bin/sh").writeText("#!/bin/sh\n")
            File(rootfs, ROOTFS_ARCH_MARKER).writeText("${Arch.X86_64.abi}\n")
            val cachedPkg = File(rootfs, "var/cache/pacman/pkg/sway-1.11-1-x86_64.pkg.tar.zst").apply {
                parentFile?.mkdirs()
                writeText("cached-pkg-payload")
            }
            val userNote = File(rootfs, "root/notes.txt").apply {
                parentFile?.mkdirs()
                writeText("keep my work")
            }

            // Source points to an unreachable port: must NOT re-download or wipe rootfs.
            val archSource = DistroCatalog.ARCH_LINUX.rootfsSources.getValue(Arch.X86_64)
            mgr.importRootfs(
                id = foreignId,
                label = "Arch Linux (x86_64)",
                family = PackageFamily.PACMAN,
                source = "https://127.0.0.1:1/archlinux-x86_64.tar.xz",
                format = RootfsFormat.TAR_XZ,
                stripComponents = 1,
                expectedSha256 = archSource.sha256,
            )

            assertEquals(ProotManager.SetupState.Ready, mgr.state.value)
            assertTrue("ready marker written after resumed post-extract setup", isRootfsComplete(rootfs))
            assertEquals("cached-pkg-payload", cachedPkg.readText())
            assertEquals("keep my work", userNote.readText())
        } finally {
            DistroCatalog.registerCustomDistros(emptyList())
            forceDeleteRecursively(tmpBase)
        }
    }

    @Test
    fun `retry after failed foreign-arch hook targets failed distro even if activeDistroId reverted (#840)`() = runBlocking {
        val tmpBase = Files.createTempDirectory("proot-foreign-retry").toFile()
        val filesDir = File(tmpBase, "files").apply { mkdirs() }
        val cacheDir = File(tmpBase, "cache").apply { mkdirs() }
        val ctx = testContext(filesDir, cacheDir)
        try {
            val mgr = ProotManager(
                context = ctx,
                installLogRepository = noOpInstallLogRepo(),
            )
            mgr.startupInitJob.join()

            // Completed default Alpine install is active.
            val alpineRoot = File(filesDir, "proot/rootfs/${DistroCatalog.DEFAULT_ID}").apply {
                File(this, "bin").mkdirs()
                File(this, "bin/sh").writeText("#!/bin/sh\n")
                File(this, ROOTFS_READY_MARKER).writeText("ready\n")
            }
            assertTrue(isRootfsComplete(alpineRoot))

            // Incomplete Arch x86_64 install fails on first hook attempt, then succeeds on retry().
            val foreignId = mgr.foreignDistroId(DistroCatalog.ARCH_LINUX, Arch.X86_64)
            val archRoot = File(filesDir, "proot/rootfs/$foreignId").apply {
                File(this, "bin").mkdirs()
                File(this, "bin/sh").writeText("#!/bin/sh\n")
                File(this, ROOTFS_ARCH_MARKER).writeText("${Arch.X86_64.abi}\n")
            }
            var attempt = 0
            mgr.commandRunnerOverride = { _, _, _ ->
                attempt++
                if (attempt == 1) "mirror timeout" to 1 else "Total Installed Size: 5.0 MiB\n" to 0
            }

            val archSource = DistroCatalog.ARCH_LINUX.rootfsSources.getValue(Arch.X86_64)
            mgr.importRootfs(
                id = foreignId,
                label = "Arch Linux (x86_64)",
                family = PackageFamily.PACMAN,
                source = "https://127.0.0.1:1/archlinux-x86_64.tar.xz",
                format = RootfsFormat.TAR_XZ,
                stripComponents = 1,
                expectedSha256 = archSource.sha256,
            )
            assertTrue("first attempt fails in BootstrapHook", mgr.state.value is ProotManager.SetupState.Error)

            // Simulate UI reverting activeDistroId back to Alpine while preserving the Error banner (#840).
            mgr.setActiveDistroId(DistroCatalog.DEFAULT_ID, preserveErrorState = true)
            assertTrue("Error banner preserved across activeDistroId revert", mgr.state.value is ProotManager.SetupState.Error)
            mgr.retry()

            assertEquals(ProotManager.SetupState.Ready, mgr.state.value)
            assertEquals(foreignId, mgr.activeDistroId)
            assertTrue("Arch x86_64 completed on retry()", isRootfsComplete(archRoot))
        } finally {
            DistroCatalog.registerCustomDistros(emptyList())
            forceDeleteRecursively(tmpBase)
        }
    }

    @Test
    fun `importRootfs reuses sha256-verified cached tarball without redownloading (#840)`() = runBlocking {
        val tmpBase = Files.createTempDirectory("proot-cached-tar").toFile()
        val filesDir = File(tmpBase, "files").apply { mkdirs() }
        val cacheDir = File(tmpBase, "cache").apply { mkdirs() }
        val ctx = testContext(filesDir, cacheDir)
        try {
            val mgr = ProotManager(
                context = ctx,
                installLogRepository = noOpInstallLogRepo(),
            )
            mgr.startupInitJob.join()
            mgr.commandRunnerOverride = { _, _, _ -> "Total Installed Size: 1.0 MiB\n" to 0 }

            // Build a valid minimal tar.gz in cacheDir/$slug-import.tar via exportTarball.
            val seedDir = File(tmpBase, "seed").apply {
                File(this, "bin").mkdirs()
                File(this, "bin/sh").writeText("#!/bin/sh\n")
            }
            val gzBytes = ByteArrayOutputStream().also { raw ->
                mgr.exportTarball(seedDir, raw)
            }.toByteArray()
            val sha256 = MessageDigest.getInstance("SHA-256").digest(gzBytes).joinToString("") { "%02x".format(it) }

            val slug = "custom-cached"
            File(cacheDir, "$slug-import.tar").writeBytes(gzBytes)

            mgr.importRootfs(
                id = slug,
                label = "Custom Cached",
                family = PackageFamily.APK,
                source = "https://127.0.0.1:1/unreachable.tar.gz",
                format = RootfsFormat.TAR_GZ,
                stripComponents = 0,
                expectedSha256 = sha256,
            )

            assertEquals(ProotManager.SetupState.Ready, mgr.state.value)
            assertTrue(isRootfsComplete(File(filesDir, "proot/rootfs/$slug")))
            assertFalse("completed install cleans up cached archive", File(cacheDir, "$slug-import.tar").exists())
        } finally {
            DistroCatalog.registerCustomDistros(emptyList())
            forceDeleteRecursively(tmpBase)
        }
    }

    @Test
    fun `downloadViaPlatform resumes from partial file using HTTP Range (#840)`() {
        val tmpDir = Files.createTempDirectory("proot-range-resume").toFile()
        val fullPayload = ByteArray(32_768) { idx -> ((idx * 31 + 7) and 0xFF).toByte() }
        val splitOffset = 12_345
        var receivedRangeHeader: String? = null
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/rootfs.tar.xz") { exchange ->
            val range = exchange.requestHeaders.getFirst("Range")
            receivedRangeHeader = range
            if (range != null && range.startsWith("bytes=")) {
                val start = range.removePrefix("bytes=").substringBefore('-').toInt()
                val tail = fullPayload.copyOfRange(start, fullPayload.size)
                exchange.responseHeaders.add("Content-Range", "bytes $start-${fullPayload.size - 1}/${fullPayload.size}")
                exchange.sendResponseHeaders(206, tail.size.toLong())
                exchange.responseBody.use { it.write(tail) }
            } else {
                exchange.sendResponseHeaders(200, fullPayload.size.toLong())
                exchange.responseBody.use { it.write(fullPayload) }
            }
        }
        server.start()
        try {
            val dest = File(tmpDir, "archlinux-x86_64.tar.xz")
            val part = File(tmpDir, "archlinux-x86_64.tar.xz.part")
            part.writeBytes(fullPayload.copyOfRange(0, splitOffset))

            val progressSeen = mutableListOf<Int>()
            val url = "http://127.0.0.1:${server.address.port}/rootfs.tar.xz"
            downloadViaPlatform(url, dest) { pct -> progressSeen.add(pct) }

            assertEquals("bytes=$splitOffset-", receivedRangeHeader)
            assertTrue("final file assembled", dest.isFile)
            assertFalse("part file moved into place", part.exists())
            assertTrue("assembled payload matches byte-for-byte", fullPayload.contentEquals(dest.readBytes()))
            assertEquals(100, progressSeen.last())
        } finally {
            server.stop(0)
            forceDeleteRecursively(tmpDir)
        }
    }

    @Test
    fun `migrateDesktopConfigs seeds Sway and fuzzel configs into non-root guest user home (#840)`() = runBlocking {
        val tmpBase = Files.createTempDirectory("proot-sway-nonroot").toFile()
        val filesDir = File(tmpBase, "files").apply { mkdirs() }
        val cacheDir = File(tmpBase, "cache").apply { mkdirs() }
        val ctx = testContext(filesDir, cacheDir)
        try {
            val mgr = ProotManager(
                context = ctx,
                installLogRepository = noOpInstallLogRepo(),
            )
            mgr.startupInitJob.join()
            mgr.setGuestUsername("amber")
            val rootfs = mgr.activeRootfsDir.apply {
                File(this, "bin").mkdirs()
                File(this, "bin/sh").writeText("#!/bin/sh\n")
                File(this, "etc").mkdirs()
                File(this, "etc/passwd").writeText("root:x:0:0:root:/root:/bin/sh\n")
                File(this, "etc/group").writeText("root:x:0:\n")
                File(this, ROOTFS_READY_MARKER).writeText("ready\n")
            }

            mgr.migrateDesktopConfigs(ProotManager.DesktopEnvironment.SWAY)

            val userSwayCfg = File(rootfs, "home/amber/.config/sway/config")
            val userFuzzelCfg = File(rootfs, "home/amber/.config/fuzzel/fuzzel.ini")
            val userFootCfg = File(rootfs, "home/amber/.config/foot/foot.ini")
            val userCacheDir = File(rootfs, "home/amber/.cache")
            assertTrue("non-root Sway config seeded", userSwayCfg.exists())
            assertTrue("HEADLESS-1 output enabled", userSwayCfg.readText().contains("output HEADLESS-1 enable"))
            assertTrue("non-root fuzzel config seeded", userFuzzelCfg.exists())
            assertTrue("non-root foot config seeded", userFootCfg.exists())
            assertTrue("non-root .cache directory created", userCacheDir.isDirectory)
        } finally {
            forceDeleteRecursively(tmpBase)
        }
    }

    @Test
    fun `interrupted foreign-arch bootstrap surfaces resumable Error on cold start instead of install-distro-first (#840)`() = runBlocking {
        val tmpBase = Files.createTempDirectory("proot-coldstart-resume").toFile()
        val filesDir = File(tmpBase, "files").apply { mkdirs() }
        val cacheDir = File(tmpBase, "cache").apply { mkdirs() }
        val prefsMap = java.util.concurrent.ConcurrentHashMap<String, Any?>()
        val prefs = mockk<android.content.SharedPreferences>(relaxed = true) {
            every { getString(any(), any()) } answers { prefsMap[firstArg<String>()] as? String ?: secondArg() }
            every { getBoolean(any(), any()) } answers { prefsMap[firstArg<String>()] as? Boolean ?: secondArg() }
            every { edit() } answers {
                val editor = mockk<android.content.SharedPreferences.Editor>(relaxed = true)
                every { editor.putString(any(), any()) } answers {
                    val v = secondArg<String?>()
                    if (v == null) prefsMap.remove(firstArg()) else prefsMap[firstArg()] = v
                    editor
                }
                every { editor.putBoolean(any(), any()) } answers {
                    prefsMap[firstArg()] = secondArg<Boolean>()
                    editor
                }
                every { editor.remove(any()) } answers {
                    prefsMap.remove(firstArg())
                    editor
                }
                editor
            }
        }
        // Provide a dummy executable libproot.so so `prootManager.isReady` reflects rootfs readiness.
        File(filesDir, "libproot.so").apply {
            writeText("#!/bin/sh\n")
            setExecutable(true)
        }
        val appInfo = ApplicationInfo().apply { nativeLibraryDir = filesDir.absolutePath }
        val ctx = mockk<Context>(relaxed = true) {
            every { this@mockk.filesDir } returns filesDir
            every { this@mockk.cacheDir } returns cacheDir
            every { this@mockk.applicationInfo } returns appInfo
            every { getSharedPreferences("proot-manager", Context.MODE_PRIVATE) } returns prefs
            every { this@mockk.assets.open(any()) } throws java.io.FileNotFoundException("unit test")
            every { this@mockk.assets.list(any()) } returns emptyArray()
        }
        try {
            val foreignId = "archlinux-x86_64"
            prefsMap["active_distro_id"] = foreignId
            prefsMap["custom_distros_json"] =
                """[{"id":"$foreignId","label":"Arch Linux (x86_64)","family":"PACMAN","sizeMb":250}]"""
            val archRoot = File(filesDir, "proot/rootfs/$foreignId").apply {
                File(this, "usr/bin").mkdirs()
                File(this, "usr/bin/sh").writeText("#!/bin/sh\n")
                File(this, ROOTFS_ARCH_MARKER).writeText("${Arch.X86_64.abi}\n")
                File(this, ROOTFS_INSTALLING_MARKER).writeText("installing\n")
            }

            // Simulate relaunch after Android killed the app mid-`pacman -Syu`.
            val mgr = ProotManager(
                context = ctx,
                installLogRepository = noOpInstallLogRepo(),
            )
            mgr.startupInitJob.join()

            assertEquals("interrupted foreign distro stays active instead of reverting to Alpine", foreignId, mgr.activeDistroId)
            val err = mgr.state.value as? ProotManager.SetupState.Error
            assertTrue("cold start surfaces resumable SetupState.Error, got ${mgr.state.value}", err != null)
            assertEquals(ProotManager.Phase.BootstrapHook, err!!.phase)
            assertFalse("marker backfill must not falsely mark interrupted install complete", File(archRoot, ROOTFS_READY_MARKER).exists())

            val revBeforeRetry = mgr.catalogRev.value
            mgr.commandRunnerOverride = { _, _, _ -> "Total Installed Size: 12.0 MiB\n" to 0 }
            mgr.retry()

            assertEquals(ProotManager.SetupState.Ready, mgr.state.value)
            assertTrue(mgr.isReady)
            assertTrue(isRootfsComplete(archRoot))
            assertFalse(File(archRoot, ROOTFS_INSTALLING_MARKER).exists())
            assertTrue("catalogRev increments on completion so Compose UI recomposes", mgr.catalogRev.value > revBeforeRetry)
        } finally {
            DistroCatalog.registerCustomDistros(emptyList())
            forceDeleteRecursively(tmpBase)
        }
    }

    @Test
    fun `migrateDesktopConfigs upgrades stale Haven Sway and fuzzel defaults on start (#840)`() = runBlocking {
        val tmpBase = Files.createTempDirectory("proot-sway-migrate").toFile()
        val filesDir = File(tmpBase, "files").apply { mkdirs() }
        val cacheDir = File(tmpBase, "cache").apply { mkdirs() }
        val ctx = testContext(filesDir, cacheDir)
        try {
            val mgr = ProotManager(
                context = ctx,
                installLogRepository = noOpInstallLogRepo(),
            )
            mgr.startupInitJob.join()
            val rootfs = mgr.activeRootfsDir.apply {
                File(this, "bin").mkdirs()
                File(this, "bin/sh").writeText("#!/bin/sh\n")
                File(this, ROOTFS_READY_MARKER).writeText("ready\n")
            }
            val swayCfg = File(rootfs, "root/.config/sway/config").apply {
                parentFile?.mkdirs()
                writeText("# Haven nested-wayland default config — edit freely.\noutput HEADLESS-1 mode 1280x720@60\n")
            }
            val fuzzelCfg = File(rootfs, "root/.config/fuzzel/fuzzel.ini").apply {
                parentFile?.mkdirs()
                writeText("[main]\nlaunch-prefix=/usr/local/bin/launch\n")
            }

            mgr.migrateDesktopConfigs(ProotManager.DesktopEnvironment.SWAY)

            assertTrue(swayCfg.readText().contains("1280x720@60Hz"))
            assertTrue(swayCfg.readText().contains("output HEADLESS-1 dpms on"))
            assertFalse(fuzzelCfg.readText().contains("launch-prefix="))
            assertEquals(
                "$DESKTOP_CONFIG_SCHEMA_VERSION",
                File(rootfs, "root/.haven-desktop-config-version").readText().trim(),
            )
        } finally {
            forceDeleteRecursively(tmpBase)
        }
    }

    @Test
    fun `launchInstall ignores duplicate concurrent call while an install is active (#840)`() = runBlocking {
        val tmpBase = Files.createTempDirectory("proot-launch-single-flight").toFile()
        val filesDir = File(tmpBase, "files").apply { mkdirs() }
        val cacheDir = File(tmpBase, "cache").apply { mkdirs() }
        val ctx = testContext(filesDir, cacheDir)
        try {
            val mgr = ProotManager(
                context = ctx,
                installLogRepository = noOpInstallLogRepo(),
            )
            mgr.startupInitJob.join()

            val started = kotlinx.coroutines.CompletableDeferred<Unit>()
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val runs = java.util.concurrent.atomic.AtomicInteger(0)

            val first = mgr.launchInstall {
                runs.incrementAndGet()
                started.complete(Unit)
                gate.await()
            }
            started.await()
            val second = mgr.launchInstall {
                runs.incrementAndGet()
            }
            assertTrue("duplicate launchInstall must return the active job", first === second)
            assertEquals(1, runs.get())

            gate.complete(Unit)
            first.join()

            val third = mgr.launchInstall {
                runs.incrementAndGet()
            }
            third.join()
            assertEquals("a new install may start once the prior job completes", 2, runs.get())
        } finally {
            forceDeleteRecursively(tmpBase)
        }
    }

    @Test
    fun `importRootfs selects foreign catalog distro before download starts (#840)`() = runBlocking {
        val tmpBase = Files.createTempDirectory("proot-foreign-active-dl").toFile()
        val filesDir = File(tmpBase, "files").apply { mkdirs() }
        val cacheDir = File(tmpBase, "cache").apply { mkdirs() }
        val ctx = testContext(filesDir, cacheDir)
        val observedActiveDuringDownload = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val observedLabelDuringDownload = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val observedInstalledDuringDownload = java.util.concurrent.atomic.AtomicBoolean(true)
        lateinit var mgr: ProotManager
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/archlinux-x86_64.tar.xz") { exchange ->
                observedActiveDuringDownload.set(mgr.activeDistroId)
                observedLabelDuringDownload.set(DistroCatalog.lookup(mgr.activeDistroId)?.label)
                observedInstalledDuringDownload.set(mgr.installedDistros.any { it.id == "archlinux-x86_64" })
                exchange.sendResponseHeaders(500, -1)
                exchange.close()
            }
            start()
        }
        try {
            mgr = ProotManager(
                context = ctx,
                installLogRepository = noOpInstallLogRepo(),
            )
            mgr.startupInitJob.join()
            assertEquals(DistroCatalog.DEFAULT_ID, mgr.activeDistroId)

            val url = "http://127.0.0.1:${server.address.port}/archlinux-x86_64.tar.xz"
            mgr.importRootfs(
                id = "archlinux-x86_64",
                label = "Arch Linux (x86_64)",
                family = PackageFamily.PACMAN,
                source = url,
                format = RootfsFormat.TAR_XZ,
                stripComponents = 1,
                expectedSha256 = "0".repeat(64),
            )

            assertEquals("archlinux-x86_64", observedActiveDuringDownload.get())
            assertEquals("Arch Linux (x86_64)", observedLabelDuringDownload.get())
            assertFalse(
                "pending foreign catalog distro must not count as installed before extraction",
                observedInstalledDuringDownload.get(),
            )
        } finally {
            server.stop(0)
            DistroCatalog.registerCustomDistros(emptyList())
            forceDeleteRecursively(tmpBase)
        }
    }
}
