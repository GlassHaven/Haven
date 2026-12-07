package sh.haven.core.local

import android.content.Context
import com.sun.net.httpserver.HttpServer
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import sh.haven.core.data.repository.ProotInstallLogRepository
import sh.haven.core.local.proot.DistroCatalog
import sh.haven.core.local.proot.OciImageClient
import sh.haven.core.local.proot.PackageFamily
import sh.haven.core.local.proot.RootfsFormat
import sh.haven.core.local.proot.RootfsSource
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.zip.GZIPOutputStream

class ProotManagerOciWhiteoutTest {

    private lateinit var tmpBase: File
    private lateinit var manager: ProotManager

    @Before
    fun setUp() {
        tmpBase = Files.createTempDirectory("proot-oci-test").toFile()
        manager = ProotManager(
            context = mockk<Context>(relaxed = true) {
                every { filesDir } returns File(tmpBase, "files").apply { mkdirs() }
                every { cacheDir } returns File(tmpBase, "cache").apply { mkdirs() }
                every { assets.open(any()) } throws java.io.FileNotFoundException("no assets in unit test")
            },
            installLogRepository = mockk<ProotInstallLogRepository>(relaxed = true),
        )
    }

    @After
    fun tearDown() {
        DistroCatalog.registerCustomDistros(emptyList())
        forceDeleteRecursively(tmpBase)
    }

    private fun tarHeader(
        name: String,
        size: Long,
        typeFlag: Byte,
        mode: String = "0644",
        linkName: String = "",
    ): ByteArray {
        val b = ByteArray(512)
        name.toByteArray().copyInto(b, 0)
        mode.toByteArray().copyInto(b, 100)
        "0000000".toByteArray().copyInto(b, 108)
        "0000000".toByteArray().copyInto(b, 116)
        "%011o".format(size).toByteArray().copyInto(b, 124)
        "00000000000".toByteArray().copyInto(b, 136)
        b[156] = typeFlag
        if (linkName.isNotEmpty()) {
            linkName.toByteArray().copyInto(b, 157)
        }
        "ustar  ".toByteArray().copyInto(b, 257)
        "00".toByteArray().copyInto(b, 265)
        for (i in 148 until 156) b[i] = ' '.code.toByte()
        var sum = 0L
        for (x in b) sum += x.toLong()
        "%06o  ".format(sum).toByteArray().copyInto(b, 148)
        return b
    }

    private fun tarFile(name: String, content: String, mode: String = "0644"): ByteArray {
        val body = content.toByteArray(Charsets.UTF_8)
        val pad = (512 - (body.size % 512)) % 512
        return tarHeader(name, body.size.toLong(), '0'.code.toByte(), mode = mode) + body + ByteArray(pad)
    }

    private fun tarDir(name: String, mode: String = "0755"): ByteArray =
        tarHeader(if (name.endsWith("/")) name else "$name/", 0L, '5'.code.toByte(), mode = mode)

    private fun tarSymlink(name: String, target: String): ByteArray =
        tarHeader(name, 0L, '2'.code.toByte(), mode = "0777", linkName = target)

    private fun gzLayerBytes(vararg entries: ByteArray): ByteArray {
        val raw = entries.fold(ByteArray(0)) { acc, e -> acc + e } + ByteArray(1024)
        val gz = ByteArrayOutputStream()
        GZIPOutputStream(gz).use { it.write(raw) }
        return gz.toByteArray()
    }

    @Test
    fun `OCI whiteouts delete lower-layer files and directories and handle out-of-order opaque dirs`() {
        val destDir = File(tmpBase, "whiteout-rootfs")
        val layer1 = File(tmpBase, "layer1.tar.gz").apply {
            writeBytes(
                gzLayerBytes(
                    tarDir("bin"),
                    tarFile("bin/sh", "#!/bin/sh\n", mode = "0755"),
                    tarFile("etc/keep.conf", "v1"),
                    tarFile("etc/obsolete.conf", "remove-me"),
                    tarDir("var/cache/old"),
                    tarFile("var/cache/old/pkg.deb", "stale-pkg"),
                    tarDir("etc/app"),
                    tarFile("etc/app/legacy.yml", "legacy"),
                    tarFile("etc/app/legacy2.yml", "legacy2"),
                ),
            )
        }
        // Layer 2 intentionally places `etc/app/fresh.yml` BEFORE `etc/app/.wh..wh..opq`
        // to verify out-of-order tar whiteout markers only purge lower-layer siblings.
        val layer2 = File(tmpBase, "layer2.tar.gz").apply {
            writeBytes(
                gzLayerBytes(
                    tarFile("etc/.wh.obsolete.conf", ""),
                    tarFile("var/cache/.wh.old", ""),
                    tarFile("etc/app/fresh.yml", "fresh-from-layer2"),
                    tarFile("etc/app/.wh..wh..opq", ""),
                    tarFile("etc/keep.conf", "v2"),
                ),
            )
        }

        val src = RootfsSource(url = "", sha256 = "", format = RootfsFormat.TAR_GZ)
        manager.extractTarball(layer1, destDir, src, applyOciWhiteouts = true, requireBinSh = false)
        manager.extractTarball(layer2, destDir, src, applyOciWhiteouts = true, requireBinSh = true)

        assertEquals("v2", File(destDir, "etc/keep.conf").readText())
        assertFalse(File(destDir, "etc/obsolete.conf").exists())
        assertFalse(File(destDir, "etc/.wh.obsolete.conf").exists())
        assertFalse(File(destDir, "var/cache/old").exists())
        assertFalse(File(destDir, "etc/app/legacy.yml").exists())
        assertFalse(File(destDir, "etc/app/legacy2.yml").exists())
        assertFalse(File(destDir, "etc/app/.wh..wh..opq").exists())
        assertEquals("fresh-from-layer2", File(destDir, "etc/app/fresh.yml").readText())

        val attrs = loadTarAttrs(destDir)
        assertFalse(attrs.containsKey("etc/obsolete.conf"))
        assertFalse(attrs.containsKey("var/cache/old/pkg.deb"))
        assertFalse(attrs.containsKey("etc/app/legacy.yml"))
        assertTrue(attrs.containsKey("etc/app/fresh.yml"))
    }

    @Test
    fun `merged-usr absolute symlink bin to slash-usr-bin passes hasGuestShell on host`() {
        val destDir = File(tmpBase, "merged-usr-rootfs")
        val layer = File(tmpBase, "merged.tar.gz").apply {
            writeBytes(
                gzLayerBytes(
                    tarSymlink("bin", "/usr/bin"),
                    tarDir("usr/bin"),
                    tarFile("usr/bin/sh", "#!/usr/bin/sh\n", mode = "0755"),
                ),
            )
        }
        val src = RootfsSource(url = "", sha256 = "", format = RootfsFormat.TAR_GZ)
        manager.extractTarball(layer, destDir, src, applyOciWhiteouts = true, requireBinSh = true)
        assertTrue(manager.hasGuestShell(destDir))
    }

    @Test
    fun `pullOciRootfs downloads multi-layer image, applies whiteouts, detects APK family, and writes metadata`() {
        val layer1Bytes = gzLayerBytes(
            tarDir("bin"),
            tarFile("bin/sh", "#!/bin/sh\n", mode = "0755"),
            tarDir("etc"),
            tarFile("etc/os-release", "ID=alpine\nVERSION_ID=3.21.0\n"),
            tarFile("etc/temp-build-token", "secret"),
        )
        val layer2Bytes = gzLayerBytes(
            tarFile("etc/.wh.temp-build-token", ""),
            tarDir("usr/local/bin"),
            tarFile("usr/local/bin/hello", "#!/bin/sh\necho hi\n", mode = "0755"),
        )
        val l1Digest = "sha256:${OciImageClient.sha256Hex(layer1Bytes)}"
        val l2Digest = "sha256:${OciImageClient.sha256Hex(layer2Bytes)}"
        val configBytes = """
            {
              "architecture": "arm64",
              "os": "linux",
              "config": {
                "Env": ["PATH=/usr/local/bin:/usr/bin:/bin", "APP_ENV=prod"],
                "Cmd": ["/bin/sh"]
              }
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val cfgDigest = "sha256:${OciImageClient.sha256Hex(configBytes)}"
        val manifestBytes = """
            {
              "schemaVersion": 2,
              "mediaType": "application/vnd.oci.image.manifest.v1+json",
              "config": { "mediaType": "application/vnd.oci.image.config.v1+json", "digest": "$cfgDigest", "size": ${configBytes.size} },
              "layers": [
                { "mediaType": "application/vnd.oci.image.layer.v1.tar+gzip", "digest": "$l1Digest", "size": ${layer1Bytes.size} },
                { "mediaType": "application/vnd.oci.image.layer.v1.tar+gzip", "digest": "$l2Digest", "size": ${layer2Bytes.size} }
              ]
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            server.createContext("/v2/demo/alpine-app/manifests/3.21") { ex ->
                ex.sendResponseHeaders(200, manifestBytes.size.toLong())
                ex.responseBody.use { it.write(manifestBytes) }
            }
            server.createContext("/v2/demo/alpine-app/blobs/$cfgDigest") { ex ->
                ex.sendResponseHeaders(200, configBytes.size.toLong())
                ex.responseBody.use { it.write(configBytes) }
            }
            server.createContext("/v2/demo/alpine-app/blobs/$l1Digest") { ex ->
                ex.sendResponseHeaders(200, layer1Bytes.size.toLong())
                ex.responseBody.use { it.write(layer1Bytes) }
            }
            server.createContext("/v2/demo/alpine-app/blobs/$l2Digest") { ex ->
                ex.sendResponseHeaders(200, layer2Bytes.size.toLong())
                ex.responseBody.use { it.write(layer2Bytes) }
            }
            server.start()

            val imageRef = "127.0.0.1:${server.address.port}/demo/alpine-app:3.21"
            runBlocking {
                manager.pullOciRootfs(imageReference = imageRef)
            }

            assertEquals(ProotManager.SetupState.Ready, manager.state.value)
            val slug = "oci-alpine-app-3.21"
            assertEquals(slug, manager.activeDistroId)
            val registered = DistroCatalog.lookup(slug)
            assertNotNull(registered)
            assertEquals(PackageFamily.APK, registered!!.family)

            val rootfs = manager.rootfsDirFor(slug)
            assertTrue(File(rootfs, ROOTFS_READY_MARKER).isFile)
            assertFalse("Whiteout must purge lower-layer file", File(rootfs, "etc/temp-build-token").exists())
            assertTrue(File(rootfs, "usr/local/bin/hello").isFile)
            assertTrue(File(rootfs, "etc/profile.d/haven-oci-env.sh").readText().contains("APP_ENV='prod'"))

            val meta = manager.readOciMetadata(slug)
            assertNotNull(meta)
            assertEquals(2, meta!!.layerCount)
            assertEquals(listOf("/bin/sh"), meta.cmd)
        } finally {
            server.stop(0)
        }
    }
}
