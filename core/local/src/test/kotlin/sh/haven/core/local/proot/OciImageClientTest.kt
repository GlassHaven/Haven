package sh.haven.core.local.proot

import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

class OciImageClientTest {

    @Test
    fun `parses Docker Hub shorthand, org repo, explicit registry, and digest references`() {
        val bare = OciImageRef.parse("ubuntu")
        assertEquals("https", bare.scheme)
        assertEquals("registry-1.docker.io", bare.registry)
        assertEquals("library/ubuntu", bare.repository)
        assertEquals("latest", bare.tag)
        assertNull(bare.digest)
        assertEquals("ubuntu:latest", bare.canonicalDisplay())
        assertEquals("oci-ubuntu-latest", bare.suggestedDistroSlug())

        val tagged = OciImageRef.parse("docker://ubuntu:24.04")
        assertEquals("registry-1.docker.io", tagged.registry)
        assertEquals("library/ubuntu", tagged.repository)
        assertEquals("24.04", tagged.tag)
        assertEquals("oci-ubuntu-24.04", tagged.suggestedDistroSlug())

        val orgRepo = OciImageRef.parse("bitnami/minideb:bookworm")
        assertEquals("registry-1.docker.io", orgRepo.registry)
        assertEquals("bitnami/minideb", orgRepo.repository)
        assertEquals("bookworm", orgRepo.tag)
        assertEquals("bitnami/minideb:bookworm", orgRepo.canonicalDisplay())

        val ghcr = OciImageRef.parse("ghcr.io/glasshaven/toolchain:v1.2.3")
        assertEquals("https", ghcr.scheme)
        assertEquals("ghcr.io", ghcr.registry)
        assertEquals("glasshaven/toolchain", ghcr.repository)
        assertEquals("v1.2.3", ghcr.tag)
        assertEquals("oci-toolchain-v1.2.3", ghcr.suggestedDistroSlug())

        val loopback = OciImageRef.parse("localhost:5000/dev/box:test")
        assertEquals("http", loopback.scheme)
        assertEquals("localhost:5000", loopback.registry)
        assertEquals("dev/box", loopback.repository)
        assertEquals("test", loopback.tag)

        val digestHex = "a".repeat(64)
        val pinned = OciImageRef.parse("oci://alpine@sha256:$digestHex")
        assertEquals("library/alpine", pinned.repository)
        assertNull(pinned.tag)
        assertEquals("sha256:$digestHex", pinned.digest)
        assertEquals("sha256:$digestHex", pinned.manifestReference)
        assertEquals("oci-alpine-aaaaaaaa", pinned.suggestedDistroSlug())
    }

    @Test
    fun `rejects malformed OCI references`() {
        for (bad in listOf("", "   ", "Ubuntu:24.04", "alpine@sha256:1234", "ftp://ubuntu:24.04", "ubuntu:")) {
            try {
                OciImageRef.parse(bad)
                fail("Expected OciReferenceException for '$bad'")
            } catch (_: OciReferenceException) {
                // expected
            }
        }
    }

    @Test
    fun `parses Bearer WWW-Authenticate challenges`() {
        val dockerHub = BearerAuthChallenge.parse(
            """Bearer realm="https://auth.docker.io/token",service="registry.docker.io",scope="repository:library/ubuntu:pull"""",
        )
        assertNotNull(dockerHub)
        assertEquals("https://auth.docker.io/token", dockerHub!!.realm)
        assertEquals("registry.docker.io", dockerHub.service)
        assertEquals("repository:library/ubuntu:pull", dockerHub.scope)
    }

    @Test
    fun `metadata JSON round-trip and POSIX profile env script preserve PATH and escape quotes`() {
        val meta = OciImageMetadata(
            imageRef = "golang:1.24-bookworm",
            resolvedDigest = "sha256:${"b".repeat(64)}",
            architecture = "arm64",
            os = "linux",
            variant = "v8",
            env = listOf(
                "PATH=/usr/local/go/bin:/usr/local/bin:/usr/bin:/bin",
                "GOPATH=/go",
                "QUOTE_TEST=it's fine",
                "HOME=/should-be-ignored",
                "BAD-KEY=ignored",
            ),
            entrypoint = listOf("/bin/sh"),
            cmd = listOf("-l"),
            workingDir = "/workspace",
            user = "root",
            layerCount = 2,
        )
        val roundTripped = OciImageMetadata.fromJson(meta.toJson())
        assertEquals(meta, roundTripped)

        val script = roundTripped.renderProfileEnvScript()
        assertTrue(script.contains("/usr/local/go/bin"))
        assertTrue(script.contains("export GOPATH='/go'"))
        assertTrue(script.contains("export QUOTE_TEST='it'\\''s fine'"))
        assertFalse(script.contains("HOME="))
        assertFalse(script.contains("BAD-KEY"))
    }

    @Test
    fun `detectRootfsPackageFamily identifies os-release ID and ID_LIKE`() {
        val dir = Files.createTempDirectory("oci-pkg-family").toFile()
        try {
            File(dir, "etc").mkdirs()
            File(dir, "etc/os-release").writeText("ID=ubuntu\nID_LIKE=debian\n")
            assertEquals(PackageFamily.APT, detectRootfsPackageFamily(dir))

            File(dir, "etc/os-release").writeText("ID=\"wolfi\"\n")
            assertEquals(PackageFamily.APK, detectRootfsPackageFamily(dir))

            File(dir, "etc/os-release").writeText("ID=cachyos\nID_LIKE=\"arch\"\n")
            assertEquals(PackageFamily.PACMAN, detectRootfsPackageFamily(dir))

            File(dir, "etc/os-release").writeText("ID=void\n")
            assertEquals(PackageFamily.XBPS, detectRootfsPackageFamily(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `resolves multi-arch index with Bearer auth, skips attestation manifest, and strips Auth on cross-port CDN redirect`() {
        val cdnSawAuthHeader = AtomicBoolean(false)
        val layerBytes = "fake-tar-payload-verified-by-sha256".toByteArray(Charsets.UTF_8)
        val layerHex = OciImageClient.sha256Hex(layerBytes)
        val layerDigest = "sha256:$layerHex"

        val configJson = """
            {
              "architecture": "arm64",
              "os": "linux",
              "config": {
                "Env": ["PATH=/opt/tool/bin:/usr/bin:/bin", "TOOL_VER=1.0"],
                "Cmd": ["/bin/sh"],
                "WorkingDir": "/work"
              }
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val configDigest = "sha256:${OciImageClient.sha256Hex(configJson)}"

        val arm64Manifest = """
            {
              "schemaVersion": 2,
              "mediaType": "application/vnd.oci.image.manifest.v1+json",
              "config": {
                "mediaType": "application/vnd.oci.image.config.v1+json",
                "size": ${configJson.size},
                "digest": "$configDigest"
              },
              "layers": [
                {
                  "mediaType": "application/vnd.oci.image.layer.v1.tar",
                  "size": ${layerBytes.size},
                  "digest": "$layerDigest"
                }
              ]
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val arm64ManifestDigest = "sha256:${OciImageClient.sha256Hex(arm64Manifest)}"

        val indexJson = """
            {
              "schemaVersion": 2,
              "mediaType": "application/vnd.oci.image.index.v1+json",
              "manifests": [
                {
                  "mediaType": "application/vnd.oci.image.manifest.v1+json",
                  "digest": "sha256:${"f".repeat(64)}",
                  "size": 123,
                  "platform": { "architecture": "unknown", "os": "unknown" },
                  "annotations": { "vnd.docker.reference.type": "attestation-manifest" }
                },
                {
                  "mediaType": "application/vnd.oci.image.manifest.v1+json",
                  "digest": "$arm64ManifestDigest",
                  "size": ${arm64Manifest.size},
                  "platform": { "architecture": "arm64", "os": "linux", "variant": "v8" }
                }
              ]
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val cdnServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val registryServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val cacheDir = Files.createTempDirectory("oci-client-cache").toFile()
        try {
            cdnServer.createContext("/cdn/layer") { ex ->
                if (ex.requestHeaders.getFirst("Authorization") != null) {
                    cdnSawAuthHeader.set(true)
                    ex.sendResponseHeaders(400, -1)
                    ex.close()
                    return@createContext
                }
                ex.sendResponseHeaders(200, layerBytes.size.toLong())
                ex.responseBody.use { it.write(layerBytes) }
            }
            cdnServer.start()
            val cdnPort = cdnServer.address.port

            registryServer.createContext("/token") { ex ->
                val body = """{"token":"secret-registry-jwt"}""".toByteArray(Charsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            registryServer.createContext("/v2/") { ex ->
                val regPort = registryServer.address.port
                val auth = ex.requestHeaders.getFirst("Authorization")
                if (auth != "Bearer secret-registry-jwt") {
                    ex.responseHeaders.add(
                        "WWW-Authenticate",
                        """Bearer realm="http://127.0.0.1:$regPort/token",service="local-reg",scope="repository:team/tool:pull"""",
                    )
                    ex.sendResponseHeaders(401, -1)
                    ex.close()
                    return@createContext
                }
                when (ex.requestURI.path) {
                    "/v2/team/tool/manifests/1.0" -> {
                        ex.sendResponseHeaders(200, indexJson.size.toLong())
                        ex.responseBody.use { it.write(indexJson) }
                    }
                    "/v2/team/tool/manifests/$arm64ManifestDigest" -> {
                        ex.sendResponseHeaders(200, arm64Manifest.size.toLong())
                        ex.responseBody.use { it.write(arm64Manifest) }
                    }
                    "/v2/team/tool/blobs/$configDigest" -> {
                        ex.sendResponseHeaders(200, configJson.size.toLong())
                        ex.responseBody.use { it.write(configJson) }
                    }
                    "/v2/team/tool/blobs/$layerDigest" -> {
                        ex.responseHeaders.add("Location", "http://127.0.0.1:$cdnPort/cdn/layer?sig=presigned")
                        ex.sendResponseHeaders(307, -1)
                        ex.close()
                    }
                    else -> {
                        ex.sendResponseHeaders(404, -1)
                        ex.close()
                    }
                }
            }
            registryServer.start()

            val ref = OciImageRef.parse("127.0.0.1:${registryServer.address.port}/team/tool:1.0")
            val (resolved, layers) = OciImageClient().resolveAndDownloadLayers(
                ref = ref,
                targetArch = Arch.AARCH64,
                cacheDir = cacheDir,
            )

            assertFalse("Authorization header must be stripped on cross-origin CDN redirect", cdnSawAuthHeader.get())
            assertEquals(arm64ManifestDigest, resolved.manifestDigest)
            assertEquals("arm64", resolved.metadata.architecture)
            assertEquals("/work", resolved.metadata.workingDir)
            assertEquals(1, layers.size)
            assertEquals(String(layerBytes, Charsets.UTF_8), layers[0].file.readText(Charsets.UTF_8))
        } finally {
            registryServer.stop(0)
            cdnServer.stop(0)
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun `rejects tampered layer blob on SHA-256 mismatch`() {
        val expectedHex = "c".repeat(64)
        val layerDigest = "sha256:$expectedHex"
        val configJson = """{"architecture":"arm64","os":"linux","config":{}}""".toByteArray(Charsets.UTF_8)
        val configDigest = "sha256:${OciImageClient.sha256Hex(configJson)}"
        val manifest = """
            {
              "schemaVersion": 2,
              "config": { "digest": "$configDigest", "size": ${configJson.size} },
              "layers": [
                { "mediaType": "application/vnd.oci.image.layer.v1.tar", "digest": "$layerDigest", "size": 7 }
              ]
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val cacheDir = Files.createTempDirectory("oci-tamper-cache").toFile()
        try {
            server.createContext("/v2/app/img/manifests/latest") { ex ->
                ex.sendResponseHeaders(200, manifest.size.toLong())
                ex.responseBody.use { it.write(manifest) }
            }
            server.createContext("/v2/app/img/blobs/$configDigest") { ex ->
                ex.sendResponseHeaders(200, configJson.size.toLong())
                ex.responseBody.use { it.write(configJson) }
            }
            server.createContext("/v2/app/img/blobs/$layerDigest") { ex ->
                val tampered = "corrupt".toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(200, tampered.size.toLong())
                ex.responseBody.use { it.write(tampered) }
            }
            server.start()

            val ref = OciImageRef.parse("127.0.0.1:${server.address.port}/app/img:latest")
            try {
                OciImageClient().resolveAndDownloadLayers(ref, Arch.AARCH64, cacheDir)
                fail("Expected OciRegistryException on digest mismatch")
            } catch (e: OciRegistryException) {
                assertTrue(e.message!!.contains("SHA-256 mismatch"))
            }
            assertTrue("No partial files should remain", cacheDir.listFiles().orEmpty().isEmpty())
        } finally {
            server.stop(0)
            cacheDir.deleteRecursively()
        }
    }
}
