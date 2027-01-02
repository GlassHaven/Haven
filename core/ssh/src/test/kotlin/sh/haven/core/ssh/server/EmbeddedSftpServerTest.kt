package sh.haven.core.ssh.server

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.KeyPair
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpException
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import sh.haven.core.security.SftpServerHostKey
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

class EmbeddedSftpServerTest {

    private lateinit var tempDir: Path
    private lateinit var shareRoot: Path
    private lateinit var outsideDir: Path
    private lateinit var hostKey: SftpServerHostKey
    private val servers = mutableListOf<EmbeddedSftpServer>()

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("haven-embedded-sftp-test")
        shareRoot = Files.createDirectories(tempDir.resolve("share"))
        outsideDir = Files.createDirectories(tempDir.resolve("outside"))
        Files.writeString(outsideDir.resolve("secret.txt"), "top-secret-outside-share")
        hostKey = SftpServerHostKey.fromSeed(ByteArray(32) { (it + 7).toByte() })
    }

    @After
    fun tearDown() {
        for (s in servers) {
            runCatching { s.stop() }
        }
        servers.clear()
        tempDir.toFile().deleteRecursively()
    }

    private data class GeneratedClientKey(
        val privateKeyPem: ByteArray,
        val authorizedLine: String,
    )

    private fun generateJschClientKey(type: Int, comment: String = "test-client"): GeneratedClientKey {
        if (type == KeyPair.ED25519) {
            val ed = SftpServerHostKey.generate()
            return GeneratedClientKey(
                privateKeyPem = sh.haven.core.ssh.SshKeyExporter.toPem(ed.copySeed(), "ssh-ed25519"),
                authorizedLine = "${ed.publicKeyOpenSsh} $comment",
            )
        }
        val jsch = JSch()
        val kp = KeyPair.genKeyPair(jsch, type, if (type == KeyPair.RSA) 2048 else 256)
        return try {
            val privOut = ByteArrayOutputStream()
            kp.writePrivateKey(privOut)
            val pubOut = ByteArrayOutputStream()
            kp.writePublicKey(pubOut, comment)
            GeneratedClientKey(
                privateKeyPem = privOut.toByteArray(),
                authorizedLine = pubOut.toByteArray().decodeToString().trim(),
            )
        } finally {
            kp.dispose()
        }
    }

    private fun connectJsch(
        port: Int,
        privateKeyPem: ByteArray,
        username: String = "haven",
    ): Session {
        val jsch = JSch()
        jsch.addIdentity("client", privateKeyPem, null, null)
        // Pin the exact server host key via known_hosts line so TOFU / host-key auth is exercised too!
        val knownHostLine = "[127.0.0.1]:$port ${hostKey.publicKeyOpenSsh}\n"
        jsch.setKnownHosts(ByteArrayInputStream(knownHostLine.toByteArray(Charsets.US_ASCII)))
        return jsch.getSession(username, "127.0.0.1", port).apply {
            setConfig(
                Properties().apply {
                    put("StrictHostKeyChecking", "yes")
                    put("PreferredAuthentications", "publickey")
                    put("PubkeyAcceptedAlgorithms", "ssh-ed25519,ecdsa-sha2-nistp256,rsa-sha2-256,rsa-sha2-512")
                },
            )
            connect(10_000)
        }
    }

    @Test
    fun `host key seed produces deterministic OpenSSH public key and SHA256 fingerprint`() {
        val second = SftpServerHostKey.fromSeed(ByteArray(32) { (it + 7).toByte() })
        assertEquals(hostKey.publicKeyOpenSsh, second.publicKeyOpenSsh)
        assertEquals(hostKey.fingerprintSha256, second.fingerprintSha256)
        assertTrue(hostKey.publicKeyOpenSsh.startsWith("ssh-ed25519 "))
        assertTrue(hostKey.fingerprintSha256.startsWith("SHA256:"))
    }

    @Test
    fun `writable share supports full SFTP lifecycle with Ed25519 ECDSA and RSA SHA2 client keys`() {
        val edKey = generateJschClientKey(KeyPair.ED25519, "ed25519-laptop")
        val ecdsaKey = generateJschClientKey(KeyPair.ECDSA, "ecdsa-nas")
        val rsaKey = generateJschClientKey(KeyPair.RSA, "rsa-workstation")

        val server = EmbeddedSftpServer(
            hostKey = hostKey,
            backend = ChrootedFileShareBackend(shareRoot.toFile(), readOnly = false),
            initialAuthorizedKeys = listOf(
                SftpAuthorizedClientKey.parse(edKey.authorizedLine),
                SftpAuthorizedClientKey.parse(ecdsaKey.authorizedLine),
                SftpAuthorizedClientKey.parse(rsaKey.authorizedLine),
            ),
        ).also {
            it.start()
            servers += it
        }

        // Verify all 3 public key families authenticate cleanly
        for (clientKey in listOf(edKey, ecdsaKey, rsaKey)) {
            val session = connectJsch(server.boundPort, clientKey.privateKeyPem)
            try {
                val sftp = (session.openChannel("sftp") as ChannelSftp).apply { connect(5_000) }
                assertEquals("/", sftp.pwd())
                sftp.disconnect()
            } finally {
                session.disconnect()
            }
        }

        // Exercise full SFTP CRUD + 256 KiB binary payload over Ed25519
        val session = connectJsch(server.boundPort, edKey.privateKeyPem)
        try {
            val sftp = (session.openChannel("sftp") as ChannelSftp).apply { connect(5_000) }
            sftp.mkdir("/photos")
            val payload = Random(42).nextBytes(256 * 1024 + 317)
            sftp.put(ByteArrayInputStream(payload), "/photos/capture.bin")

            val stat = sftp.stat("/photos/capture.bin")
            assertEquals(payload.size.toLong(), stat.size)

            val downloaded = ByteArrayOutputStream()
            sftp.get("/photos/capture.bin", downloaded)
            assertArrayEquals(payload, downloaded.toByteArray())

            sftp.rename("/photos/capture.bin", "/photos/renamed.bin")
            val names = sftp.ls("/photos")
                .map { (it as ChannelSftp.LsEntry).filename }
                .filter { it != "." && it != ".." }
            assertEquals(listOf("renamed.bin"), names)

            sftp.rm("/photos/renamed.bin")
            sftp.rmdir("/photos")
            sftp.disconnect()
        } finally {
            session.disconnect()
        }
    }

    @Test
    fun `read-only share and read-only client key allow listing and downloads while blocking mutations`() {
        Files.writeString(shareRoot.resolve("camera.jpg"), "immutable-photo-bytes")
        val roClient = generateJschClientKey(KeyPair.ED25519, "backup-pull-only")

        // 1. Folder is read-only by default
        val roServer = EmbeddedSftpServer(
            hostKey = hostKey,
            backend = ChrootedFileShareBackend(shareRoot.toFile()), // readOnly defaults to true
            initialAuthorizedKeys = listOf(SftpAuthorizedClientKey.parse(roClient.authorizedLine, allowWrite = true)),
        ).also {
            it.start()
            servers += it
        }

        connectJsch(roServer.boundPort, roClient.privateKeyPem).let { session ->
            try {
                val sftp = (session.openChannel("sftp") as ChannelSftp).apply { connect(5_000) }
                val out = ByteArrayOutputStream()
                sftp.get("/camera.jpg", out)
                assertEquals("immutable-photo-bytes", out.toByteArray().decodeToString())

                val putErr = assertThrows(SftpException::class.java) {
                    sftp.put(ByteArrayInputStream("tamper".toByteArray()), "/tamper.txt")
                }
                assertEquals(ChannelSftp.SSH_FX_PERMISSION_DENIED, putErr.id)

                val rmErr = assertThrows(SftpException::class.java) {
                    sftp.rm("/camera.jpg")
                }
                assertEquals(ChannelSftp.SSH_FX_PERMISSION_DENIED, rmErr.id)
                assertTrue(Files.exists(shareRoot.resolve("camera.jpg")))
                sftp.disconnect()
            } finally {
                session.disconnect()
            }
        }

        // 2. Folder is writable, but this specific client key has allowWrite = false
        val rwServer = EmbeddedSftpServer(
            hostKey = hostKey,
            backend = ChrootedFileShareBackend(shareRoot.toFile(), readOnly = false),
            initialAuthorizedKeys = listOf(SftpAuthorizedClientKey.parse(roClient.authorizedLine, allowWrite = false)),
        ).also {
            it.start()
            servers += it
        }

        connectJsch(rwServer.boundPort, roClient.privateKeyPem).let { session ->
            try {
                val sftp = (session.openChannel("sftp") as ChannelSftp).apply { connect(5_000) }
                val mkdirErr = assertThrows(SftpException::class.java) {
                    sftp.mkdir("/blocked-dir")
                }
                assertEquals(ChannelSftp.SSH_FX_PERMISSION_DENIED, mkdirErr.id)
                sftp.disconnect()
            } finally {
                session.disconnect()
            }
        }
    }

    @Test
    fun `chroot blocks parent traversal and symbolic links escaping the shared folder`() {
        Files.writeString(shareRoot.resolve("inside.txt"), "safe-inside")
        // Create a symlink inside the share pointing to outsideDir/secret.txt
        val escapeLink = shareRoot.resolve("escape-link.txt")
        Files.createSymbolicLink(escapeLink, outsideDir.resolve("secret.txt"))

        val clientKey = generateJschClientKey(KeyPair.ED25519)
        val server = EmbeddedSftpServer(
            hostKey = hostKey,
            backend = ChrootedFileShareBackend(shareRoot.toFile(), readOnly = false),
            initialAuthorizedKeys = listOf(SftpAuthorizedClientKey.parse(clientKey.authorizedLine)),
        ).also {
            it.start()
            servers += it
        }

        val session = connectJsch(server.boundPort, clientKey.privateKeyPem)
        try {
            val sftp = (session.openChannel("sftp") as ChannelSftp).apply { connect(5_000) }

            // 1. Escaping symlink is omitted from directory listings and rejected on direct access/delete
            val listed = sftp.ls("/").map { (it as ChannelSftp.LsEntry).filename }
            assertTrue("inside.txt" in listed)
            assertFalse("escape-link.txt" in listed)

            val readEscape = assertThrows(SftpException::class.java) {
                sftp.get("/escape-link.txt", ByteArrayOutputStream())
            }
            assertEquals(ChannelSftp.SSH_FX_PERMISSION_DENIED, readEscape.id)

            val rmEscape = assertThrows(SftpException::class.java) {
                sftp.rm("/escape-link.txt")
            }
            assertEquals(ChannelSftp.SSH_FX_PERMISSION_DENIED, rmEscape.id)

            // 2. Parent traversal `../../outside/secret.txt` clamps at share root `/` and never reaches outsideDir
            assertThrows(SftpException::class.java) {
                sftp.get("/../../outside/secret.txt", ByteArrayOutputStream())
            }
            assertEquals("top-secret-outside-share", Files.readString(outsideDir.resolve("secret.txt")))
            sftp.disconnect()
        } finally {
            session.disconnect()
        }
    }

    @Test
    fun `server rejects shell exec port forwarding unauthorized keys and password auth`() {
        val authorized = generateJschClientKey(KeyPair.ED25519, "allowed")
        val unauthorized = generateJschClientKey(KeyPair.ED25519, "stranger")

        val server = EmbeddedSftpServer(
            hostKey = hostKey,
            backend = ChrootedFileShareBackend(shareRoot.toFile(), readOnly = true),
            initialAuthorizedKeys = listOf(SftpAuthorizedClientKey.parse(authorized.authorizedLine)),
        ).also {
            it.start()
            servers += it
        }

        // 1. Unauthorized public key is rejected
        assertThrows(JSchException::class.java) {
            connectJsch(server.boundPort, unauthorized.privateKeyPem)
        }

        // 2. Password auth is rejected
        assertThrows(JSchException::class.java) {
            val jsch = JSch()
            val knownHostLine = "[127.0.0.1]:${server.boundPort} ${hostKey.publicKeyOpenSsh}\n"
            jsch.setKnownHosts(ByteArrayInputStream(knownHostLine.toByteArray()))
            jsch.getSession("haven", "127.0.0.1", server.boundPort).apply {
                setPassword("hunter2")
                setConfig("StrictHostKeyChecking", "yes")
                setConfig("PreferredAuthentications", "password")
                connect(5_000)
            }
        }

        // 3. Authenticated sessions cannot run exec, shell, or direct-tcpip port forwarding
        connectJsch(server.boundPort, authorized.privateKeyPem).let { session ->
            try {
                assertThrows(JSchException::class.java) {
                    (session.openChannel("exec") as ChannelExec).apply {
                        setCommand("id")
                        connect(3_000)
                    }
                }
            } finally {
                session.disconnect()
            }
        }

        connectJsch(server.boundPort, authorized.privateKeyPem).let { session ->
            try {
                // JSch RequestShell sets want_reply=false, so connect() may return before reading SSH_MSG_CHANNEL_CLOSE;
                // verify the server immediately closes the shell channel with zero data delivered.
                val shell = (session.openChannel("shell") as ChannelShell)
                val shellClosedOrRejected = try {
                    shell.inputStream.use { stream ->
                        shell.connect(3_000)
                        val deadline = System.currentTimeMillis() + 3_000L
                        while (!shell.isClosed && System.currentTimeMillis() < deadline) {
                            Thread.sleep(25)
                        }
                        shell.isClosed && stream.read() == -1
                    }
                } catch (_: JSchException) {
                    true
                }
                assertTrue("Expected shell channel to be rejected and closed immediately", shellClosedOrRejected)
            } finally {
                session.disconnect()
            }
        }

        connectJsch(server.boundPort, authorized.privateKeyPem).let { session ->
            try {
                assertThrows(JSchException::class.java) {
                    session.getStreamForwarder("127.0.0.1", 80).connect(3_000)
                }
                assertThrows(JSchException::class.java) {
                    session.setPortForwardingR(0, "127.0.0.1", 80)
                }
            } finally {
                session.disconnect()
            }
        }
    }

    @Test
    fun `active client tracking revocation and folder removal immediately terminate active sessions`() {
        Files.writeString(shareRoot.resolve("hello.txt"), "hello-world")
        val clientKey = generateJschClientKey(KeyPair.ED25519, "revocable-client")
        val parsedKey = SftpAuthorizedClientKey.parse(clientKey.authorizedLine)
        val unavailableNotice = AtomicReference<String?>(null)

        val server = EmbeddedSftpServer(
            hostKey = hostKey,
            backend = ChrootedFileShareBackend(shareRoot.toFile(), readOnly = true),
            initialAuthorizedKeys = listOf(parsedKey),
            onShareUnavailable = { unavailableNotice.set(it) },
        ).also {
            it.start()
            servers += it
        }

        val session = connectJsch(server.boundPort, clientKey.privateKeyPem)
        val sftp = (session.openChannel("sftp") as ChannelSftp).apply { connect(5_000) }
        val active = server.activeSessions()
        assertEquals(1, active.size)
        assertEquals(parsedKey.fingerprintSha256, active[0].keyFingerprintSha256)
        assertEquals("revocable-client", active[0].keyComment)
        assertEquals("haven", active[0].username)

        // Revoke key while session is live: active session is disconnected and reconnect fails
        val disconnectedCount = server.revokeClientKey(parsedKey.fingerprintSha256)
        assertEquals(1, disconnectedCount)
        assertEquals(0, server.activeSessions().size)
        assertThrows(Exception::class.java) {
            sftp.ls("/")
        }
        runCatching { session.disconnect() }

        assertThrows(JSchException::class.java) {
            connectJsch(server.boundPort, clientKey.privateKeyPem)
        }

        // Re-authorize key, reconnect, then simulate folder access loss -> callback fires & session drops
        server.authorizeClientKey(parsedKey)
        val session2 = connectJsch(server.boundPort, clientKey.privateKeyPem)
        val sftp2 = (session2.openChannel("sftp") as ChannelSftp).apply { connect(5_000) }
        shareRoot.toFile().deleteRecursively()
        assertThrows(Exception::class.java) {
            sftp2.ls("/")
        }
        assertNotNull(unavailableNotice.get())
        runCatching { session2.disconnect() }
    }

    @Test
    fun `interoperates with real OpenSSH sftp binary over aes256-gcm and aes256-ctr`() {
        val sftpBin = File("/usr/bin/sftp")
        val sshKeygenBin = File("/usr/bin/ssh-keygen")
        assumeTrue("OpenSSH sftp/ssh-keygen not installed on host", sftpBin.canExecute() && sshKeygenBin.canExecute())

        val keyFile = tempDir.resolve("openssh_ed25519")
        val keygenProc = ProcessBuilder(
            sshKeygenBin.absolutePath,
            "-t", "ed25519",
            "-N", "",
            "-C", "openssh-cli",
            "-f", keyFile.toAbsolutePath().toString(),
        ).redirectErrorStream(true).start()
        assertTrue(keygenProc.waitFor(10, TimeUnit.SECONDS) && keygenProc.exitValue() == 0)

        val pubLine = Files.readString(Path.of("${keyFile.toAbsolutePath()}.pub")).trim()
        Files.writeString(shareRoot.resolve("seed.txt"), "from-haven-phone")

        val server = EmbeddedSftpServer(
            hostKey = hostKey,
            backend = ChrootedFileShareBackend(shareRoot.toFile(), readOnly = false),
            initialAuthorizedKeys = listOf(SftpAuthorizedClientKey.parse(pubLine)),
        ).also {
            it.start()
            servers += it
        }

        val knownHosts = tempDir.resolve("known_hosts")
        Files.writeString(knownHosts, "[127.0.0.1]:${server.boundPort} ${hostKey.publicKeyOpenSsh}\n")

        for (cipher in listOf("aes256-gcm@openssh.com", "aes256-ctr")) {
            val uploadSrc = tempDir.resolve("upload-$cipher.txt")
            val downloadDst = tempDir.resolve("download-$cipher.txt")
            Files.writeString(uploadSrc, "uploaded-via-$cipher")

            val batchFile = tempDir.resolve("batch-$cipher.sftp")
            Files.writeString(
                batchFile,
                """
                ls -l
                get /seed.txt ${downloadDst.toAbsolutePath()}
                put ${uploadSrc.toAbsolutePath()} /from-$cipher.txt
                df
                """.trimIndent() + "\n",
            )

            val proc = ProcessBuilder(
                sftpBin.absolutePath,
                "-v",
                "-P", server.boundPort.toString(),
                "-o", "BatchMode=yes",
                "-o", "StrictHostKeyChecking=yes",
                "-o", "UserKnownHostsFile=${knownHosts.toAbsolutePath()}",
                "-o", "IdentitiesOnly=yes",
                "-o", "Ciphers=$cipher",
                "-i", keyFile.toAbsolutePath().toString(),
                "-b", batchFile.toAbsolutePath().toString(),
                "haven@127.0.0.1",
            ).redirectErrorStream(true).start()
            val outBuf = StringBuffer()
            val readerThread = Thread {
                runCatching {
                    proc.inputStream.bufferedReader().forEachLine { line ->
                        outBuf.append(line).append('\n')
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }
            val finished = proc.waitFor(10, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
            }
            readerThread.join(2_000)
            val output = outBuf.toString()
            assertTrue("OpenSSH sftp ($cipher) timed out:\n$output", finished)
            assertEquals("OpenSSH sftp ($cipher) failed:\n$output", 0, proc.exitValue())
            assertEquals("from-haven-phone", Files.readString(downloadDst))
            assertEquals("uploaded-via-$cipher", Files.readString(shareRoot.resolve("from-$cipher.txt")))
        }
    }
}
