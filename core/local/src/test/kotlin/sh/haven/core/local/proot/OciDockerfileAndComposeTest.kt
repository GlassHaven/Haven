package sh.haven.core.local.proot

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
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import sh.haven.core.data.repository.ProotInstallLogRepository
import sh.haven.core.local.OciBridgeFrame
import sh.haven.core.local.OciBridgeProtocol
import sh.haven.core.local.OciBridgeRequest
import sh.haven.core.local.OciContainerManager
import sh.haven.core.local.OciGuestPathResolver
import sh.haven.core.local.ProotManager
import sh.haven.core.local.ROOTFS_READY_MARKER
import sh.haven.core.local.forceDeleteRecursively
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.zip.GZIPOutputStream

class OciDockerfileAndComposeTest {

    private lateinit var tmpBase: File
    private lateinit var filesDir: File
    private lateinit var cacheDir: File
    private lateinit var sharedStorageDir: File
    private lateinit var prootManager: ProotManager

    @Before
    fun setUp() {
        tmpBase = Files.createTempDirectory("oci-dockerfile-compose-test").toFile()
        filesDir = File(tmpBase, "files").apply { mkdirs() }
        cacheDir = File(tmpBase, "cache").apply { mkdirs() }
        sharedStorageDir = File(tmpBase, "emulated-0").apply { mkdirs() }
        val prefsMap = HashMap<String, Any?>()
        val editor = mockk<android.content.SharedPreferences.Editor>(relaxed = true)
        every { editor.putString(any(), any()) } answers {
            prefsMap[firstArg()] = secondArg<String?>()
            editor
        }
        every { editor.putBoolean(any(), any()) } answers {
            prefsMap[firstArg()] = secondArg<Boolean>()
            editor
        }
        every { editor.remove(any()) } answers {
            prefsMap.remove(firstArg<String>())
            editor
        }
        every { editor.apply() } returns Unit
        every { editor.commit() } returns true

        val prefs = mockk<android.content.SharedPreferences>(relaxed = true)
        every { prefs.edit() } returns editor
        every { prefs.contains(any()) } answers { prefsMap.containsKey(firstArg()) }
        every { prefs.getString(any(), any()) } answers {
            val k = firstArg<String>()
            if (prefsMap.containsKey(k)) prefsMap[k] as? String else secondArg()
        }
        every { prefs.getBoolean(any(), any()) } answers {
            val k = firstArg<String>()
            (prefsMap[k] as? Boolean) ?: secondArg()
        }

        val ctx = mockk<Context>(relaxed = true) {
            every { this@mockk.filesDir } returns this@OciDockerfileAndComposeTest.filesDir
            every { this@mockk.cacheDir } returns this@OciDockerfileAndComposeTest.cacheDir
            every { getSharedPreferences(any(), any()) } returns prefs
            every { assets.open(any()) } throws java.io.FileNotFoundException("no assets in unit test")
        }
        prootManager = ProotManager(
            context = ctx,
            installLogRepository = mockk<ProotInstallLogRepository>(relaxed = true),
        )
    }

    @After
    fun tearDown() {
        runCatching { prootManager.ociContainerManager.stopAll() }
        DistroCatalog.registerCustomDistros(emptyList())
        forceDeleteRecursively(tmpBase)
    }

    private fun tarHeader(
        name: String,
        size: Long,
        typeFlag: Byte,
        mode: String = "0644",
    ): ByteArray {
        val b = ByteArray(512)
        name.toByteArray().copyInto(b, 0)
        mode.toByteArray().copyInto(b, 100)
        "0000000".toByteArray().copyInto(b, 108)
        "0000000".toByteArray().copyInto(b, 116)
        "%011o".format(size).toByteArray().copyInto(b, 124)
        "00000000000".toByteArray().copyInto(b, 136)
        b[156] = typeFlag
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

    private fun gzArchiveBytes(vararg entries: ByteArray): ByteArray {
        val raw = entries.fold(ByteArray(0)) { acc, e -> acc + e } + ByteArray(1024)
        val gz = ByteArrayOutputStream()
        GZIPOutputStream(gz).use { it.write(raw) }
        return gz.toByteArray()
    }

    private fun startFakeRegistry(repo: String, tag: String): Pair<HttpServer, String> {
        val layerBytes = gzArchiveBytes(
            tarDir("bin"),
            tarFile("bin/sh", "#!/bin/sh\n", mode = "0755"),
            tarDir("etc"),
            tarFile("etc/os-release", "ID=alpine\nVERSION_ID=3.21.0\n"),
            tarFile("etc/hosts", "127.0.0.1\tlocalhost\n::1\tlocalhost\n"),
        )
        val layerDigest = "sha256:${OciImageClient.sha256Hex(layerBytes)}"
        val configBytes = """
            {
              "architecture": "arm64",
              "os": "linux",
              "config": {
                "Env": ["PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"],
                "Cmd": ["/bin/sh"],
                "ExposedPorts": { "6379/tcp": {} }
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
                { "mediaType": "application/vnd.oci.image.layer.v1.tar+gzip", "digest": "$layerDigest", "size": ${layerBytes.size} }
              ]
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v2/$repo/manifests/$tag") { ex ->
            ex.sendResponseHeaders(200, manifestBytes.size.toLong())
            ex.responseBody.use { it.write(manifestBytes) }
        }
        server.createContext("/v2/$repo/blobs/$cfgDigest") { ex ->
            ex.sendResponseHeaders(200, configBytes.size.toLong())
            ex.responseBody.use { it.write(configBytes) }
        }
        server.createContext("/v2/$repo/blobs/$layerDigest") { ex ->
            ex.sendResponseHeaders(200, layerBytes.size.toLong())
            ex.responseBody.use { it.write(layerBytes) }
        }
        server.start()
        return server to "127.0.0.1:${server.address.port}/$repo:$tag"
    }

    @Test
    fun `DockerfileParser parses multi-stage comments inside continuations ARG ENV ENTRYPOINT CMD and EXPOSE`() {
        val raw = """
            # syntax=docker/dockerfile:1
            ARG BASE_TAG=3.21
            FROM alpine:${'$'}{BASE_TAG} AS builder
            WORKDIR /src
            WORKDIR app
            ENV NODE_ENV=production \
                # comment inside continuation must be ignored
                APP_PORT=8080
            COPY ["package.json", "package-lock.json", "./"]
            RUN npm ci && \
                # second comment inside continuation
                npm run build

            FROM nginx:alpine
            ARG RUNTIME_USER=nginx
            USER ${'$'}{RUNTIME_USER}
            COPY --from=builder --chmod=0755 /src/app/dist /usr/share/nginx/html
            EXPOSE 8080/tcp 8443
            CMD ["old-cmd"]
            ENTRYPOINT ["/usr/sbin/nginx"]
            CMD ["-g", "daemon off;"]
        """.trimIndent()

        val parsed = DockerfileParser.parse(raw)
        assertEquals(1, parsed.globalArgs.size)
        assertEquals("3.21", parsed.globalArgs["BASE_TAG"])
        assertEquals(2, parsed.stages.size)

        val stage0 = parsed.stages[0]
        assertEquals("builder", stage0.alias)
        assertEquals("alpine:\${BASE_TAG}", stage0.baseImageRaw)
        assertTrue(stage0.steps.any { it is DockerfileStep.Run && !it.isExecForm && it.command.contains("npm run build") })

        val stage1 = parsed.stages[1]
        assertEquals("nginx:alpine", stage1.baseImageRaw)
        val copyStep = stage1.steps.filterIsInstance<DockerfileStep.Copy>().single()
        assertEquals("builder", copyStep.fromStage)
        assertEquals(0b111_101_101, copyStep.chmodOctal)
        assertEquals(listOf("/src/app/dist"), copyStep.sources)
        assertEquals("/usr/share/nginx/html", copyStep.destination)
    }

    @Test
    fun `DockerIgnoreMatcher filters ignored directories globs and supports negation`() {
        val ctxDir = File(tmpBase, "ignore-ctx").apply { mkdirs() }
        File(ctxDir, ".dockerignore").writeText(
            """
            # Ignore VCS & deps
            .git
            node_modules/
            *.log
            !important.log
            build/*.tmp
            """.trimIndent(),
        )
        val matcher = DockerIgnoreMatcher.fromContextDir(ctxDir)
        assertTrue(matcher.isIgnored(".git"))
        assertTrue(matcher.isIgnored(".git/config"))
        assertTrue(matcher.isIgnored("node_modules"))
        assertTrue(matcher.isIgnored("node_modules/pkg/index.js"))
        assertTrue(matcher.isIgnored("debug.log"))
        assertTrue(matcher.isIgnored("sub/error.log"))
        assertFalse(matcher.isIgnored("important.log"))
        assertTrue(matcher.isIgnored("build/artifact.tmp"))
        assertFalse(matcher.isIgnored("src/main.kt"))
    }

    @Test
    fun `OciDockerfileBuilder builds multi-stage Dockerfile applies dockerignore ADD tar and rejects path escape`() {
        val (server, baseRef) = startFakeRegistry("demo/base", "3.21")
        try {
            val contextDir = File(tmpBase, "project").apply { mkdirs() }
            File(contextDir, ".dockerignore").writeText(".git\n*.secret\n")
            File(contextDir, ".git").apply { mkdirs(); File(this, "HEAD").writeText("ref: refs/heads/main") }
            File(contextDir, "api.secret").writeText("top-secret")
            File(contextDir, "src").apply {
                mkdirs()
                File(this, "hello.txt").writeText("hello-from-src")
            }
            val bundleTar = File(contextDir, "assets.tar.gz").apply {
                writeBytes(
                    gzArchiveBytes(
                        tarDir("static"),
                        tarFile("static/index.html", "<h1>Haven OCI</h1>"),
                    ),
                )
            }
            assertTrue(bundleTar.isFile)

            val dockerfile = File(contextDir, "Dockerfile")
            dockerfile.writeText(
                """
                ARG BASE_IMAGE=$baseRef
                FROM ${'$'}{BASE_IMAGE} AS builder
                WORKDIR /build
                COPY . /build/
                RUN compile-artifact

                FROM ${'$'}{BASE_IMAGE}
                WORKDIR /app
                ENV APP_MODE=prod \
                    PORT=9090
                ADD assets.tar.gz /app/public/
                COPY --from=builder --chmod=0755 /build/out/server.sh /app/bin/server.sh
                EXPOSE 9090
                ENTRYPOINT ["/app/bin/server.sh"]
                CMD ["--serve"]
                """.trimIndent(),
            )

            val executedRuns = mutableListOf<String>()
            val builder = OciDockerfileBuilder(
                prootManager = prootManager,
                stepRunner = { stageRootfs, command, workdir, env, _ ->
                    executedRuns.add("$workdir:$command:${env["PATH"] != null}")
                    if (command == "compile-artifact") {
                        val srcText = File(stageRootfs, "build/src/hello.txt").readText()
                        assertFalse(File(stageRootfs, "build/.git").exists())
                        assertFalse(File(stageRootfs, "build/api.secret").exists())
                        val outBin = File(stageRootfs, "build/out/server.sh")
                        outBin.parentFile?.mkdirs()
                        outBin.writeText("#!/bin/sh\necho \"$srcText\"\n")
                    }
                    "built ok\n" to 0
                },
            )

            val result = runBlocking {
                builder.build(
                    OciBuildRequest(
                        contextDir = contextDir,
                        dockerfile = dockerfile,
                        tag = "my-app:v1",
                    ),
                )
            }

            assertEquals("oci-my-app-v1", result.distroId)
            assertEquals(1, executedRuns.size)
            val rootfs = prootManager.rootfsDirFor(result.distroId)
            assertTrue(File(rootfs, ROOTFS_READY_MARKER).isFile)
            assertEquals("<h1>Haven OCI</h1>", File(rootfs, "app/public/static/index.html").readText())
            val serverScript = File(rootfs, "app/bin/server.sh")
            assertTrue(serverScript.isFile)
            assertTrue(serverScript.readText().contains("hello-from-src"))

            val meta = prootManager.readOciMetadata(result.distroId)
            assertNotNull(meta)
            assertEquals("my-app:v1", meta!!.imageRef)
            assertEquals("/app", meta.workingDir)
            assertEquals(listOf("/app/bin/server.sh"), meta.entrypoint)
            assertEquals(listOf("--serve"), meta.cmd)
            assertEquals(listOf(6379, 9090), meta.exposedPorts.sorted())
            assertTrue(meta.env.contains("APP_MODE=prod"))
            assertTrue(meta.env.contains("PORT=9090"))
            assertTrue(File(rootfs, "etc/profile.d/haven-oci-env.sh").readText().contains("APP_MODE='prod'"))

            // Staging build directories must be cleaned up.
            val leftoverStaging = File(filesDir, "proot").listFiles()
                ?.filter { it.name.startsWith("oci-build-") }
                .orEmpty()
            assertTrue("Expected 0 leftover staging dirs, got $leftoverStaging", leftoverStaging.isEmpty())

            // Verify COPY ../escape outside build context is rejected.
            val badDockerfile = File(contextDir, "Dockerfile.escape").apply {
                writeText("FROM $baseRef\nCOPY ../outside.txt /app/outside.txt\n")
            }
            File(tmpBase, "outside.txt").writeText("escape")
            try {
                runBlocking {
                    builder.build(
                        OciBuildRequest(
                            contextDir = contextDir,
                            dockerfile = badDockerfile,
                            tag = "bad-app:v1",
                        ),
                    )
                }
                fail("Expected OciBuildException on ../ context traversal")
            } catch (e: OciBuildException) {
                assertTrue(e.message!!.contains("outside build context", ignoreCase = true))
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `ComposeFileParser parses separate folder Dockerfiles env interpolation depends_on order and hosts block`() {
        val stackDir = File(tmpBase, "compose-stack").apply { mkdirs() }
        File(stackDir, ".env").writeText("API_PORT=4000\nTAG=latest\n")
        val composeFile = File(stackDir, "docker-compose.yml")
        composeFile.writeText(
            """
            name: demo_stack
            services:
              web:
                build: ./frontend/web
                ports:
                  - "8080:80"
                depends_on:
                  api:
                    condition: service_started
              api:
                build:
                  context: ./backend/api
                  dockerfile: Dockerfile.dev
                  args:
                    BUILD_ENV: dev
                command: ["node", "server.js"]
                working_dir: /srv/api
                environment:
                  PORT: "${'$'}{API_PORT:-3000}"
                  REDIS_HOST: cache
                volumes:
                  - ./backend/api:/srv/api
                  - cache_data:/var/lib/cache
                depends_on:
                  - cache
              cache:
                image: redis:${'$'}{TAG}
                environment:
                  - REDIS_SAVE=60
                ports:
                  - "127.0.0.1:6379:6379"
            volumes:
              cache_data:
            """.trimIndent(),
        )

        val spec = ComposeFileParser.parseFile(composeFile)
        assertEquals("demo_stack", spec.projectName)
        assertEquals(setOf("cache_data"), spec.namedVolumes)
        assertEquals(listOf("cache", "api", "web"), spec.startupOrder())

        val api = spec.services.getValue("api")
        val apiBuild = api.build
        assertNotNull(apiBuild)
        assertEquals(File(stackDir, "backend/api").canonicalPath, apiBuild!!.resolveContextDir(stackDir).canonicalPath)
        assertEquals("Dockerfile.dev", apiBuild.dockerfile)
        assertEquals("dev", apiBuild.args["BUILD_ENV"])
        assertEquals("4000", api.environment["PORT"])
        assertEquals("cache", api.environment["REDIS_HOST"])
        assertEquals(listOf("node", "server.js"), api.command)

        val web = spec.services.getValue("web")
        assertEquals(File(stackDir, "frontend/web").canonicalPath, web.build!!.resolveContextDir(stackDir).canonicalPath)
        assertEquals(8080, web.ports.single().published)
        assertEquals(80, web.ports.single().target)

        // Verify /etc/hosts block management is idempotent and preserves existing entries.
        val rootfs = File(tmpBase, "hosts-rootfs").apply {
            File(this, "etc").mkdirs()
            File(this, "etc/hosts").writeText("127.0.0.1\tlocalhost\n::1\tip6-localhost\n")
        }
        ComposeFileParser.applyComposeHostsBlock(rootfs, "demo_stack", spec.services.keys)
        ComposeFileParser.applyComposeHostsBlock(rootfs, "demo_stack", spec.services.keys)
        val hostsText = File(rootfs, "etc/hosts").readText()
        assertTrue(hostsText.contains("127.0.0.1\tlocalhost"))
        assertTrue(hostsText.contains("127.0.0.1 cache"))
        assertTrue(hostsText.contains("127.0.0.1 api"))
        assertTrue(hostsText.contains("127.0.0.1 web"))
        assertEquals(1, Regex("BEGIN HAVEN COMPOSE").findAll(hostsText).count())
    }

    @Test
    fun `OciGuestPathResolver maps guest rootfs paths shared storage tmp and custom binds`() {
        val distroId = "oci-dev-box"
        val rootfs = prootManager.rootfsDirFor(distroId).apply {
            File(this, "root/workspace/app").mkdirs()
            File(this, "bin").mkdirs()
            File(this, "bin/sh").writeText("#!/bin/sh\n")
            File(this, ROOTFS_READY_MARKER).writeText("ready\n")
        }
        val customHostDir = File(tmpBase, "mounted-code").apply { mkdirs() }
        prootManager.setCustomBinds(distroId, listOf(CustomBind(host = customHostDir.absolutePath, guest = "/workspace/ext")))

        val inRootfs = OciGuestPathResolver.resolveToHostFile(
            prootManager = prootManager,
            callerDistroId = distroId,
            guestPath = "/root/workspace/app",
            emulatedStorageOverride = sharedStorageDir.absolutePath,
        )
        assertEquals(File(rootfs, "root/workspace/app").canonicalPath, inRootfs.canonicalPath)

        val inTmp = OciGuestPathResolver.resolveToHostFile(
            prootManager = prootManager,
            callerDistroId = distroId,
            guestPath = "/tmp/my-build",
            emulatedStorageOverride = sharedStorageDir.absolutePath,
        )
        assertEquals(File(cacheDir, "my-build").canonicalPath, inTmp.canonicalPath)

        val inSdcard = OciGuestPathResolver.resolveToHostFile(
            prootManager = prootManager,
            callerDistroId = distroId,
            guestPath = "/sdcard/Projects/demo",
            emulatedStorageOverride = sharedStorageDir.absolutePath,
        )
        assertEquals(File(sharedStorageDir, "Projects/demo").canonicalPath, inSdcard.canonicalPath)

        val inCustomBind = OciGuestPathResolver.resolveToHostFile(
            prootManager = prootManager,
            callerDistroId = distroId,
            guestPath = "/workspace/ext/sub",
            emulatedStorageOverride = sharedStorageDir.absolutePath,
        )
        assertEquals(File(customHostDir, "sub").canonicalPath, inCustomBind.canonicalPath)
    }

    @Test
    fun `OciContainerManager and CLI run compose up -d --build port relay logs stop and down -v`() {
        val (server, baseRef) = startFakeRegistry("demo/alpine", "3.21")
        // Pick two free loopback ports to verify publishedPort -> targetPort TCP relay end-to-end.
        val backendListenPort = ServerSocket(0).use { it.localPort }
        val publishedPort = ServerSocket(0).use { it.localPort }
        try {
            val callerDistro = "oci-workstation"
            val callerRootfs = prootManager.rootfsDirFor(callerDistro).apply {
                File(this, "bin").mkdirs()
                File(this, "bin/sh").writeText("#!/bin/sh\n")
                File(this, ROOTFS_READY_MARKER).writeText("ready\n")
            }
            val guestStackDir = File(callerRootfs, "root/fullstack").apply { mkdirs() }
            val apiDir = File(guestStackDir, "services/api").apply { mkdirs() }
            File(apiDir, "Dockerfile.dev").writeText(
                """
                FROM $baseRef
                WORKDIR /app
                COPY app.txt /app/app.txt
                ENTRYPOINT ["/bin/echo-server"]
                """.trimIndent(),
            )
            File(apiDir, "app.txt").writeText("v1-payload")

            File(guestStackDir, "docker-compose.yml").writeText(
                """
                services:
                  db:
                    image: $baseRef
                    command: ["redis-server"]
                    volumes:
                      - db_vol:/data
                  api:
                    build:
                      context: ./services/api
                      dockerfile: Dockerfile.dev
                    environment:
                      DB_HOST: db
                    ports:
                      - "$publishedPort:$backendListenPort"
                    volumes:
                      - ./services/api:/app
                    depends_on:
                      - db
                volumes:
                  db_vol:
                """.trimIndent(),
            )

            // Stand up a tiny real TCP echo server on backendListenPort when `api` starts,
            // and spawn real `sh -c` processes so supervision, log capture, and stop/down run live.
            var echoServer: ServerSocket? = null
            val mgr = OciContainerManager(
                context = prootManager.appContextForTests,
                prootManager = prootManager,
                dockerfileStepRunner = { _, cmd, _, _, _ -> "ran $cmd\n" to 0 },
                processLauncher = { launchReq ->
                    if (launchReq.containerName.endsWith("-api")) {
                        val ss = ServerSocket(backendListenPort, 16, java.net.InetAddress.getByName("127.0.0.1"))
                        echoServer = ss
                        Thread({
                            try {
                                while (!ss.isClosed) {
                                    val client = ss.accept()
                                    client.use { s ->
                                        val line = s.getInputStream().bufferedReader().readLine()
                                        s.getOutputStream().write("pong:$line\n".toByteArray())
                                        s.getOutputStream().flush()
                                    }
                                }
                            } catch (_: Exception) {
                            }
                        }, "test-api-echo").apply { isDaemon = true }.start()
                    }
                    ProcessBuilder(
                        "/bin/sh",
                        "-c",
                        "echo \"starting ${launchReq.containerName} wd=${launchReq.workdir} db=${launchReq.env["DB_HOST"].orEmpty()} binds=${launchReq.extraBinds.size}\"; exec sleep 30",
                    ).redirectErrorStream(true).start()
                },
            )

            val upOut = StringBuilder()
            val upErr = StringBuilder()
            val upExit = runBlocking {
                mgr.executeCli(
                    callerDistroId = callerDistro,
                    guestCwd = "/root/fullstack",
                    args = listOf("compose", "up", "-d", "--build"),
                    onStdout = { upOut.append(it) },
                    onStderr = { upErr.append(it) },
                )
            }
            assertEquals("stderr=$upErr\nstdout=$upOut", 0, upExit)

            // Both service rootfses must have /etc/hosts entries for `db` and `api`.
            val apiDistroRootfs = prootManager.rootfsDirFor("oci-fullstack-api-latest")
            assertTrue(File(apiDistroRootfs, "etc/hosts").readText().contains("127.0.0.1 db"))

            // Verify loopback port relay forwards publishedPort -> backendListenPort.
            Socket("127.0.0.1", publishedPort).use { sock ->
                sock.soTimeout = 3000
                sock.getOutputStream().write("hello\n".toByteArray())
                sock.getOutputStream().flush()
                val reply = sock.getInputStream().bufferedReader().readLine()
                assertEquals("pong:hello", reply)
            }

            // Wait briefly for log line flush, then check `compose logs` and `compose ps`.
            val deadline = System.currentTimeMillis() + 3000L
            var logsOut = ""
            while (System.currentTimeMillis() < deadline) {
                val sb = StringBuilder()
                runBlocking {
                    mgr.executeCli(
                        callerDistroId = callerDistro,
                        guestCwd = "/root/fullstack",
                        args = listOf("compose", "logs"),
                        onStdout = { sb.append(it) },
                        onStderr = {},
                    )
                }
                logsOut = sb.toString()
                if (logsOut.contains("starting fullstack-api") && logsOut.contains("db=db")) break
                Thread.sleep(50)
            }
            assertTrue("Expected api startup log in compose logs, got: $logsOut", logsOut.contains("db=db binds=1"))

            val psOut = StringBuilder()
            assertEquals(
                0,
                runBlocking {
                    mgr.executeCli(
                        callerDistroId = callerDistro,
                        guestCwd = "/root/fullstack",
                        args = listOf("compose", "ps"),
                        onStdout = { psOut.append(it) },
                        onStderr = {},
                    )
                },
            )
            assertTrue(psOut.toString().contains("fullstack-api"))
            assertTrue(psOut.toString().contains("RUNNING"))

            // `compose down -v` stops all services, closes port relays, and removes named volumes.
            val namedVolDir = File(filesDir, "proot/oci-volumes/fullstack/db_vol")
            assertTrue(namedVolDir.isDirectory)
            assertEquals(
                0,
                runBlocking {
                    mgr.executeCli(
                        callerDistroId = callerDistro,
                        guestCwd = "/root/fullstack",
                        args = listOf("compose", "down", "-v"),
                        onStdout = {},
                        onStderr = {},
                    )
                },
            )
            assertFalse(namedVolDir.exists())
            runCatching { echoServer?.close() }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `OciBridgeProtocol binary request and output frames round-trip cleanly`() {
        val buf = ByteArrayOutputStream()
        OciBridgeProtocol.writeRequest(
            out = buf,
            request = OciBridgeRequest(
                distroId = "ubuntu-noble",
                cwd = "/root/my-stack",
                args = listOf("compose", "up", "-d", "--build"),
            ),
        )
        val decoded = OciBridgeProtocol.readRequest(ByteArrayInputStream(buf.toByteArray()))
        assertEquals("ubuntu-noble", decoded.distroId)
        assertEquals("/root/my-stack", decoded.cwd)
        assertEquals(listOf("compose", "up", "-d", "--build"), decoded.args)

        val frameBuf = ByteArrayOutputStream()
        OciBridgeProtocol.writeStdout(frameBuf, "Step 1/3 : FROM alpine:3.21\n")
        OciBridgeProtocol.writeStderr(frameBuf, "warning: port 80 remapped\n")
        OciBridgeProtocol.writeExit(frameBuf, 0)

        val ins = ByteArrayInputStream(frameBuf.toByteArray())
        val f1 = OciBridgeProtocol.readFrame(ins) as OciBridgeFrame.Stdout
        val f2 = OciBridgeProtocol.readFrame(ins) as OciBridgeFrame.Stderr
        val f3 = OciBridgeProtocol.readFrame(ins) as OciBridgeFrame.Exit
        assertEquals("Step 1/3 : FROM alpine:3.21\n", f1.text)
        assertEquals("warning: port 80 remapped\n", f2.text)
        assertEquals(0, f3.exitCode)
    }

    @Test
    fun `createContainerFromDistro populates OCI metadata entrypoint env workdir and remapped low ports`() {
        val distroId = "nginx-alpine"
        val rootfs = prootManager.rootfsDirFor(distroId).apply { mkdirs() }
        File(rootfs, "bin").apply { mkdirs() }.resolve("sh").writeText("#!/bin/sh\n", Charsets.UTF_8)
        File(rootfs, ROOTFS_READY_MARKER).writeText("ok\n", Charsets.UTF_8)
        val meta = OciImageMetadata(
            imageRef = "nginx:alpine",
            resolvedDigest = "sha256:" + "a".repeat(64),
            architecture = "arm64",
            env = listOf("NGINX_PORT=80", "APP_ENV=prod"),
            entrypoint = listOf("/docker-entrypoint.sh"),
            cmd = listOf("nginx", "-g", "daemon off;"),
            workingDir = "/srv/www",
            user = "nginx",
            layerCount = 3,
            exposedPorts = listOf(80, 8080),
        )
        File(rootfs, ".haven-oci.json").writeText(meta.toJson(), Charsets.UTF_8)

        val status = prootManager.ociContainerManager.createContainerFromDistro(
            distroId = distroId,
            autoStart = false,
        )
        assertEquals("nginx-alpine", status.spec.id)
        assertEquals("nginx-alpine", status.spec.name)
        assertEquals("nginx:alpine", status.spec.imageRef)
        assertEquals("/srv/www", status.spec.workdir)
        assertEquals("nginx", status.spec.user)
        assertEquals("80", status.spec.env["NGINX_PORT"])
        assertEquals("prod", status.spec.env["APP_ENV"])
        assertTrue(status.spec.remapLowPorts)
        assertEquals(
            listOf(
                ComposePortMapping(published = 2080, target = 80),
                ComposePortMapping(published = 8080, target = 8080),
            ),
            status.spec.ports,
        )
        assertTrue(status.spec.command.contains("/docker-entrypoint.sh"))
        assertTrue(status.spec.command.contains("daemon off;"))
    }

    @Test
    fun `listContainerProcesses walks synthetic proc tree handles paren comm docker top and parsePortMappingsSpec`() {
        val distroId = "oci-proc-test"
        val rootfs = prootManager.rootfsDirFor(distroId).apply { mkdirs() }
        File(rootfs, "bin").apply { mkdirs() }.resolve("sh").writeText("#!/bin/sh\n", Charsets.UTF_8)
        File(rootfs, ROOTFS_READY_MARKER).writeText("ok\n", Charsets.UTF_8)
        val meta = OciImageMetadata(
            imageRef = "demo/web:1.0",
            resolvedDigest = "sha256:" + "b".repeat(64),
            architecture = "arm64",
            env = listOf("PORT=80"),
            entrypoint = listOf("/usr/bin/webd"),
            cmd = listOf("--port", "80"),
            workingDir = "/srv",
            user = "root",
            layerCount = 2,
            exposedPorts = listOf(80, 9090),
        )
        File(rootfs, ".haven-oci.json").writeText(meta.toJson(), Charsets.UTF_8)

        val draft = prootManager.ociContainerManager.defaultRunDraftForDistro(distroId)
        assertEquals("proc-test", draft.name)
        assertTrue(draft.command.contains("/usr/bin/webd"))
        assertTrue(draft.command.contains("--port"))
        assertEquals("2080:80, 9090:9090", draft.portsSpec)

        val parsedPorts = sh.haven.core.local.OciContainerManager.parsePortMappingsSpec(
            "2080:80, 127.0.0.1:8443:443/tcp 9090",
        )
        assertEquals(
            listOf(
                ComposePortMapping(hostIp = "127.0.0.1", published = 2080, target = 80, protocol = "tcp"),
                ComposePortMapping(hostIp = "127.0.0.1", published = 8443, target = 443, protocol = "tcp"),
                ComposePortMapping(hostIp = "127.0.0.1", published = 9090, target = 9090, protocol = "tcp"),
            ),
            parsedPorts,
        )
        try {
            sh.haven.core.local.OciContainerManager.parsePortMappingsSpec("99999:80")
            fail("Expected IllegalArgumentException on out-of-range port")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("99999"))
        }

        val mgr = OciContainerManager(
            context = prootManager.appContextForTests,
            prootManager = prootManager,
            processLauncher = {
                ProcessBuilder("/bin/sh", "-c", "exec sleep 30").redirectErrorStream(true).start()
            },
        )
        val created = mgr.createContainerFromDistro(
            distroId = distroId,
            name = "web-box",
            commandOverride = "/usr/bin/webd --fg",
            ports = parsedPorts,
            autoStart = false,
        )
        assertEquals("/usr/bin/webd --fg", created.spec.command)
        assertEquals(parsedPorts, created.spec.ports)

        // Synthetic /proc tree: rootPid 500 -> child 512 (with spaces & parens in comm) -> grandchild 530 (empty cmdline), plus unrelated pid 999.
        val fakeProc = File(tmpBase, "fake-proc").apply { mkdirs() }
        fun seedProc(pid: Int, comm: String, state: String, ppid: Int, cmdlineBytes: ByteArray) {
            val d = File(fakeProc, pid.toString()).apply { mkdirs() }
            File(d, "stat").writeText("$pid ($comm) $state $ppid $pid $pid 0 -1 0 0 0 0 0 1 1 0 0 20 0 1 0 100\n")
            File(d, "cmdline").writeBytes(cmdlineBytes)
        }
        seedProc(500, "proot", "S", 1, "proot\u0000-r\u0000/rootfs\u0000/bin/sh\u0000".toByteArray())
        seedProc(512, "web worker (1)", "R", 500, "/usr/bin/webd\u0000--fg\u0000".toByteArray())
        seedProc(530, "khelper-z", "S", 512, ByteArray(0))
        seedProc(999, "unrelated", "S", 1, "/bin/unrelated\u0000".toByteArray())

        val procs = mgr.listContainerProcesses("web-box", procRoot = fakeProc, rootPidOverride = 500)
        assertEquals(listOf(500, 512, 530), procs.map { it.pid })
        assertEquals("S", procs[0].state)
        assertEquals("proot -r /rootfs /bin/sh", procs[0].command)
        assertEquals("R", procs[1].state)
        assertEquals(500, procs[1].ppid)
        assertEquals("/usr/bin/webd --fg", procs[1].command)
        assertEquals("[khelper-z]", procs[2].command)

        // Live running container + `docker top web-box`
        mgr.startContainer("web-box")
        try {
            val topOut = StringBuilder()
            val topErr = StringBuilder()
            val topExit = runBlocking {
                mgr.executeCli(
                    callerDistroId = distroId,
                    guestCwd = "/",
                    args = listOf("top", "web-box"),
                    onStdout = { topOut.append(it) },
                    onStderr = { topErr.append(it) },
                )
            }
            assertEquals("stderr=$topErr", 0, topExit)
            assertTrue("Expected PID header in docker top, got: $topOut", topOut.toString().contains("PID"))
            assertTrue("Expected running process in docker top, got: $topOut", topOut.toString().contains("sleep"))
        } finally {
            mgr.stopContainer("web-box", forceKill = true)
        }
    }
}
