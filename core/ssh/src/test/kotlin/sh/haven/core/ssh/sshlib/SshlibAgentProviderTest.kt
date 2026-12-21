package sh.haven.core.ssh.sshlib

import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.runBlocking
import org.connectbot.sshlib.AgentResult
import org.connectbot.sshlib.AgentSignatureFlags
import org.connectbot.sshlib.AgentSigningContext
import org.connectbot.sshlib.SshKeys
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import sh.haven.core.security.SshKeyGenerator
import sh.haven.core.ssh.AgentSignConfirmation
import sh.haven.core.ssh.AgentSignPurpose
import sh.haven.core.ssh.AgentSignRequest
import sh.haven.core.ssh.ConnectionConfig
import sh.haven.core.ssh.MldsaProviderAvailability
import sh.haven.core.ssh.SshKeyExporter
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class SshlibAgentProviderTest {

    @Before
    fun setUp() {
        MldsaProviderAvailability.apply()
        mockkStatic(android.util.Base64::class)
        every { android.util.Base64.decode(any<String>(), any()) } answers {
            Base64.getMimeDecoder().decode(firstArg<String>())
        }
        every { android.util.Base64.encodeToString(any(), any()) } answers {
            Base64.getEncoder().encodeToString(firstArg<ByteArray>())
        }
        AgentSignConfirmation.confirmer = null
    }

    @After
    fun tearDown() {
        AgentSignConfirmation.confirmer = null
        unmockkStatic(android.util.Base64::class)
    }

    @Test
    fun `selectSignatureAlgorithm maps RSA flags and preserves other key types`() {
        assertEquals("ssh-rsa", SshlibAgentProvider.selectSignatureAlgorithm("ssh-rsa", 0))
        assertEquals(
            "rsa-sha2-256",
            SshlibAgentProvider.selectSignatureAlgorithm("ssh-rsa", AgentSignatureFlags.RSA_SHA2_256),
        )
        assertEquals(
            "rsa-sha2-512",
            SshlibAgentProvider.selectSignatureAlgorithm("ssh-rsa", AgentSignatureFlags.RSA_SHA2_512),
        )
        assertEquals(
            "rsa-sha2-512",
            SshlibAgentProvider.selectSignatureAlgorithm(
                "ssh-rsa",
                AgentSignatureFlags.RSA_SHA2_256 or AgentSignatureFlags.RSA_SHA2_512,
            ),
        )
        assertEquals(
            "ssh-ed25519",
            SshlibAgentProvider.selectSignatureAlgorithm("ssh-ed25519", AgentSignatureFlags.RSA_SHA2_512),
        )
        assertEquals(
            "ssh-mldsa44-ed25519",
            SshlibAgentProvider.selectSignatureAlgorithm("ssh-mldsa44-ed25519", AgentSignatureFlags.RSA_SHA2_512),
        )
    }

    @Test
    fun `sessionLabel matches displayName and non-default port formatting`() {
        assertEquals(
            "alice@example.com",
            SshlibAgentProvider.sessionLabel(
                ConnectionConfig(host = "example.com", port = 22, username = "alice"),
            ),
        )
        assertEquals(
            "bastion (alice@example.com:2222)",
            SshlibAgentProvider.sessionLabel(
                ConnectionConfig(
                    host = "example.com",
                    port = 2222,
                    username = "alice",
                    displayName = "bastion",
                ),
            ),
        )
    }

    @Test
    fun `from skips unsupported and bad keys while loading valid software keys`() = runBlocking {
        val ed25519 = SshKeyGenerator.generate(SshKeyGenerator.KeyType.ED25519, "ed")
        val ed25519Pem = SshKeyExporter.toPem(ed25519.privateKeyBytes, ed25519.type.sshName)
        val badKey = ConnectionConfig.AgentIdentity("broken", "not-a-key".toByteArray())
        val skKey = ConnectionConfig.AgentIdentity("sk", byteArrayOf(1, 2, 3), skKeyData = byteArrayOf(1, 2, 3))
        val hwKey = ConnectionConfig.AgentIdentity(
            "hw",
            ByteArray(0),
            hardwareAlias = "alias-1",
            hardwarePublicKeyOpenSsh = "ecdsa-sha2-nistp256 AAAA",
        )
        val certKey = ConnectionConfig.AgentIdentity(
            "cert",
            ed25519Pem,
            certBytes = "ssh-ed25519-cert-v01@openssh.com AAAA".toByteArray(),
        )
        val logs = mutableListOf<String>()
        val provider = SshlibAgentProvider.from(
            identities = listOf(
                badKey,
                skKey,
                hwKey,
                certKey,
                ConnectionConfig.AgentIdentity("good-ed", ed25519Pem),
            ),
            sessionLabel = "test-session",
            diag = { logs += it },
        )

        val identities = (provider.getIdentities() as AgentResult.Success).value
        assertEquals(1, identities.size)
        assertEquals("good-ed", identities[0].comment)
        assertEquals(
            ed25519.fingerprintSha256,
            AgentSignConfirmation.fingerprint(identities[0].publicKeyBlob),
        )
        assertTrue(logs.any { it.contains("1 loaded, 4 skipped, 5 requested") })

        val unknown = provider.signData(
            AgentSigningContext(
                publicKeyBlob = byteArrayOf(9, 9, 9),
                dataToSign = byteArrayOf(1, 2, 3),
                flags = 0,
                sessionId = byteArrayOf(),
                serverHostKey = byteArrayOf(),
                isBound = false,
            ),
        )
        assertTrue(unknown is AgentResult.Failure)

        provider.clear()
        assertTrue((provider.getIdentities() as AgentResult.Success).value.isEmpty())
        val afterClear = provider.signData(
            AgentSigningContext(
                publicKeyBlob = identities[0].publicKeyBlob,
                dataToSign = byteArrayOf(1, 2, 3),
                flags = 0,
                sessionId = byteArrayOf(),
                serverHostKey = byteArrayOf(),
                isBound = false,
            ),
        )
        assertTrue(afterClear is AgentResult.Failure)
    }

    @Test
    fun `signData produces valid ssh-mldsa44-ed25519 and RSA SHA-2 wire signatures`() = runBlocking {
        val mldsa = SshKeyGenerator.generate(SshKeyGenerator.KeyType.MLDSA44_ED25519, "pq@haven")
        val rsa = SshKeyGenerator.generate(SshKeyGenerator.KeyType.RSA_4096, "rsa@haven")
        val rsaPem = SshKeyExporter.toPem(rsa.privateKeyBytes, rsa.type.sshName)
        val provider = SshlibAgentProvider.from(
            identities = listOf(
                ConnectionConfig.AgentIdentity("pq-key", mldsa.privateKeyBytes),
                ConnectionConfig.AgentIdentity("rsa-key", rsaPem),
            ),
            sessionLabel = "pq-test",
        )
        val identities = (provider.getIdentities() as AgentResult.Success).value
        assertEquals(2, identities.size)

        val payload = "discussion-988-agent-payload".toByteArray()

        val mldsaSigResult = provider.signData(
            AgentSigningContext(
                publicKeyBlob = identities[0].publicKeyBlob,
                dataToSign = payload,
                flags = 0,
                sessionId = byteArrayOf(),
                serverHostKey = byteArrayOf(),
                isBound = false,
            ),
        )
        assertTrue(mldsaSigResult is AgentResult.Success)
        val mldsaSigBytes = (mldsaSigResult as AgentResult.Success).value!!
        assertEquals("ssh-mldsa44-ed25519", readFirstSshString(mldsaSigBytes))
        val mldsaKeyPair = SshKeys.decodePemPrivateKey(mldsa.privateKeyBytes.decodeToString())
        val mldsaVerifier = java.security.Signature.getInstance("MLDSA44-Ed25519-SHA512")
        mldsaVerifier.initVerify(mldsaKeyPair.public)
        mldsaVerifier.update(payload)
        assertTrue(mldsaVerifier.verify(readSecondSshString(mldsaSigBytes)))

        val rsa256 = (
            provider.signData(
                AgentSigningContext(
                    publicKeyBlob = identities[1].publicKeyBlob,
                    dataToSign = payload,
                    flags = AgentSignatureFlags.RSA_SHA2_256,
                    sessionId = byteArrayOf(),
                    serverHostKey = byteArrayOf(),
                    isBound = false,
                ),
            ) as AgentResult.Success
            ).value!!
        assertEquals("rsa-sha2-256", readFirstSshString(rsa256))

        val rsa512 = (
            provider.signData(
                AgentSigningContext(
                    publicKeyBlob = identities[1].publicKeyBlob,
                    dataToSign = payload,
                    flags = AgentSignatureFlags.RSA_SHA2_512,
                    sessionId = byteArrayOf(),
                    serverHostKey = byteArrayOf(),
                    isBound = false,
                ),
            ) as AgentResult.Success
            ).value!!
        assertEquals("rsa-sha2-512", readFirstSshString(rsa512))
    }

    @Test
    fun `signData honors AgentSignConfirmation allow deny and thrown errors`() = runBlocking {
        val ed25519 = SshKeyGenerator.generate(SshKeyGenerator.KeyType.ED25519, "ed")
        val ed25519Pem = SshKeyExporter.toPem(ed25519.privateKeyBytes, ed25519.type.sshName)
        val seen = CopyOnWriteArrayList<AgentSignRequest>()
        val allow = AtomicBoolean(true)
        val boom = AtomicBoolean(false)
        val provider = SshlibAgentProvider.from(
            identities = listOf(ConnectionConfig.AgentIdentity("my-ed", ed25519Pem)),
            sessionLabel = "jump (alice@10.0.0.1)",
            confirmer = {
                sh.haven.core.ssh.AgentSignConfirmer { req ->
                    seen += req
                    if (boom.get()) error("ui crashed")
                    allow.get()
                }
            },
        )
        val identity = (provider.getIdentities() as AgentResult.Success).value.single()
        val sshSigData = buildSshSigPayload("git")
        val ctx = AgentSigningContext(
            publicKeyBlob = identity.publicKeyBlob,
            dataToSign = sshSigData,
            flags = 0,
            sessionId = byteArrayOf(),
            serverHostKey = byteArrayOf(),
            isBound = false,
        )

        val ok = provider.signData(ctx)
        assertTrue(ok is AgentResult.Success)
        assertNotNull((ok as AgentResult.Success).value)
        assertEquals("jump (alice@10.0.0.1)", seen[0].sessionLabel)
        assertEquals("my-ed", seen[0].keyName)
        assertEquals(ed25519.fingerprintSha256, seen[0].fingerprint)
        assertEquals(AgentSignPurpose.SshSig("git"), seen[0].purpose)

        allow.set(false)
        assertTrue(provider.signData(ctx) is AgentResult.Failure)

        allow.set(true)
        boom.set(true)
        assertTrue(provider.signData(ctx) is AgentResult.Failure)
    }

    @Test
    fun `end to end agent forwarding works against local OpenSSH sshd`() = runBlocking {
        val sshdBin = File("/usr/sbin/sshd")
        assumeTrue(
            "local OpenSSH toolchain required",
            sshdBin.canExecute() &&
                File("/usr/bin/ssh-keygen").canExecute() &&
                File("/usr/bin/ssh-add").canExecute() &&
                File("/usr/bin/ssh").canExecute(),
        )
        val tempDir = Files.createTempDirectory("haven-sshlib-agent-").toFile()
        var jumpSshd: Process? = null
        var hopSshd: Process? = null
        val conn = SshlibConnection()
        val noAgentConn = SshlibConnection()
        try {
            val user = System.getProperty("user.name")
            val hostKey = File(tempDir, "host_ed25519")
            val loginKey = File(tempDir, "login_ed25519")
            val fwdEdKey = File(tempDir, "fwd_ed25519")
            val fwdRsaKey = File(tempDir, "fwd_rsa")
            val fwdPassphrase = "haven-test-passphrase"

            runCmd("ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", hostKey.path)
            runCmd("ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-C", "login-only", "-f", loginKey.path)
            runCmd("ssh-keygen", "-q", "-t", "ed25519", "-N", fwdPassphrase, "-C", "fwd-ed", "-f", fwdEdKey.path)
            runCmd("ssh-keygen", "-q", "-t", "rsa", "-b", "2048", "-N", "", "-C", "fwd-rsa", "-f", fwdRsaKey.path)

            val loginAuthKeys = File(tempDir, "auth_login")
            loginAuthKeys.writeText(File("${loginKey.path}.pub").readText())
            val hopAuthKeys = File(tempDir, "auth_hop")
            hopAuthKeys.writeText(File("${fwdEdKey.path}.pub").readText())

            val jumpPort = freePort()
            val hopPort = freePort()
            val jumpCfg = File(tempDir, "sshd_jump.conf").apply {
                writeText(
                    """
                    Port $jumpPort
                    ListenAddress 127.0.0.1
                    HostKey ${hostKey.path}
                    PidFile ${File(tempDir, "jump.pid").path}
                    AuthorizedKeysFile ${loginAuthKeys.path}
                    StrictModes no
                    PubkeyAuthentication yes
                    PasswordAuthentication no
                    KbdInteractiveAuthentication no
                    UsePAM no
                    AllowAgentForwarding yes
                    LogLevel ERROR
                    """.trimIndent() + "\n",
                )
            }
            val hopCfg = File(tempDir, "sshd_hop.conf").apply {
                writeText(
                    """
                    Port $hopPort
                    ListenAddress 127.0.0.1
                    HostKey ${hostKey.path}
                    PidFile ${File(tempDir, "hop.pid").path}
                    AuthorizedKeysFile ${hopAuthKeys.path}
                    StrictModes no
                    PubkeyAuthentication yes
                    PasswordAuthentication no
                    KbdInteractiveAuthentication no
                    UsePAM no
                    AllowAgentForwarding no
                    LogLevel ERROR
                    """.trimIndent() + "\n",
                )
            }

            jumpSshd = ProcessBuilder(sshdBin.path, "-D", "-e", "-f", jumpCfg.path).start()
            hopSshd = ProcessBuilder(sshdBin.path, "-D", "-e", "-f", hopCfg.path).start()
            waitForPort(jumpPort, jumpSshd)
            waitForPort(hopPort, hopSshd)

            val fwdEdFp = runCmd("ssh-keygen", "-lf", "${fwdEdKey.path}.pub").split(Regex("\\s+"))[1]
            val fwdRsaFp = runCmd("ssh-keygen", "-lf", "${fwdRsaKey.path}.pub").split(Regex("\\s+"))[1]
            val loginFp = runCmd("ssh-keygen", "-lf", "${loginKey.path}.pub").split(Regex("\\s+"))[1]

            val requests = CopyOnWriteArrayList<AgentSignRequest>()
            val allowSigning = AtomicBoolean(true)
            AgentSignConfirmation.confirmer = sh.haven.core.ssh.AgentSignConfirmer { req ->
                requests += req
                allowSigning.get()
            }

            val config = ConnectionConfig(
                host = "127.0.0.1",
                port = jumpPort,
                username = user,
                displayName = "local-jump",
                authMethod = ConnectionConfig.AuthMethod.PrivateKey(loginKey.readBytes()),
                forwardAgent = true,
                agentIdentities = listOf(
                    ConnectionConfig.AgentIdentity(
                        label = "fwd-ed-label",
                        keyBytes = fwdEdKey.readBytes(),
                        passphrase = fwdPassphrase.toByteArray(Charsets.UTF_8),
                    ),
                    ConnectionConfig.AgentIdentity(
                        label = "fwd-rsa-label",
                        keyBytes = fwdRsaKey.readBytes(),
                    ),
                ),
            )
            conn.connect(config, connectTimeoutMs = 10_000, hostKeyGate = { })
            assertTrue(conn.isAlive(timeoutMs = 5_000))

            // 1. ssh-add -l exposes ONLY the explicitly forwarded keys (never loginKey).
            val listResult = conn.execCommand("ssh-add -l", timeoutMs = 10_000)
            assertEquals("ssh-add -l failed: ${listResult.stderr}", 0, listResult.exitStatus)
            assertTrue(listResult.stdout, listResult.stdout.contains(fwdEdFp))
            assertTrue(listResult.stdout, listResult.stdout.contains("fwd-ed-label"))
            assertTrue(listResult.stdout, listResult.stdout.contains(fwdRsaFp))
            assertTrue(listResult.stdout, listResult.stdout.contains("fwd-rsa-label"))
            assertFalse("login key leaked to agent: ${listResult.stdout}", listResult.stdout.contains(loginFp))

            // 2. Real SSH onward login through the forwarded sshlib agent channel (Login purpose).
            val hopCmd =
                "ssh -o BatchMode=yes -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null " +
                    "-o IdentitiesOnly=no -o IdentityFile=/dev/null -p $hopPort $user@127.0.0.1 echo hop-ok"
            val hopResult = conn.execCommand(hopCmd, timeoutMs = 15_000)
            assertEquals("onward ssh failed: ${hopResult.stderr}", 0, hopResult.exitStatus)
            assertEquals("hop-ok", hopResult.stdout.trim())
            assertTrue(
                "expected Login confirmation for $user, saw: $requests",
                requests.any { it.keyName == "fwd-ed-label" && it.purpose == AgentSignPurpose.Login(user) },
            )

            // 3. ssh-keygen -Y sign + verify with the RSA forwarded key (SHA-2 flag path).
            val signMsg = File(tempDir, "msg.txt").apply { writeText("hello-rsa-agent\n") }
            val allowedSigners = File(tempDir, "allowed_signers").apply {
                writeText("$user ${File("${fwdRsaKey.path}.pub").readText().trim()}\n")
            }
            val signCmd =
                "ssh-keygen -Y sign -f ${fwdRsaKey.path}.pub -n haven-test ${signMsg.path} && " +
                    "ssh-keygen -Y verify -f ${allowedSigners.path} -I $user -n haven-test " +
                    "-s ${signMsg.path}.sig < ${signMsg.path}"
            val rsaSignResult = conn.execCommand(signCmd, timeoutMs = 15_000)
            assertEquals("RSA ssh-keygen -Y failed: ${rsaSignResult.stderr}", 0, rsaSignResult.exitStatus)
            assertTrue(
                "expected SshSig(haven-test) confirmation for rsa key, saw: $requests",
                requests.any { it.keyName == "fwd-rsa-label" && it.purpose == AgentSignPurpose.SshSig("haven-test") },
            )

            // 4. Denying confirmation fails only the forwarded sign, keeping the session alive.
            allowSigning.set(false)
            val deniedHop = conn.execCommand(hopCmd, timeoutMs = 15_000)
            assertTrue("expected denied onward ssh to fail", deniedHop.exitStatus != 0)
            assertTrue(conn.isAlive(timeoutMs = 5_000))
            assertEquals("still-up", conn.execCommand("echo still-up", timeoutMs = 5_000).stdout.trim())

            // 5. forwardAgent=false must not set SSH_AUTH_SOCK.
            noAgentConn.connect(
                config.copy(forwardAgent = false, agentIdentities = emptyList()),
                connectTimeoutMs = 10_000,
                hostKeyGate = { },
            )
            val sockResult = noAgentConn.execCommand("printf '%s' \"\${SSH_AUTH_SOCK:-unset}\"", timeoutMs = 5_000)
            assertEquals("unset", sockResult.stdout)
        } finally {
            runCatching { noAgentConn.close() }
            runCatching { conn.close() }
            runCatching { jumpSshd?.destroyForcibly() }
            runCatching { hopSshd?.destroyForcibly() }
            runCatching { tempDir.deleteRecursively() }
        }
    }

    private fun readFirstSshString(blob: ByteArray): String {
        val len = ByteBuffer.wrap(blob, 0, 4).int
        return String(blob, 4, len, Charsets.US_ASCII)
    }

    private fun readSecondSshString(blob: ByteArray): ByteArray {
        val buf = ByteBuffer.wrap(blob)
        val firstLen = buf.int
        buf.position(buf.position() + firstLen)
        val secondLen = buf.int
        return ByteArray(secondLen).also { buf.get(it) }
    }

    private fun buildSshSigPayload(namespace: String): ByteArray {
        val out = ByteArrayOutputStream()
        val data = DataOutputStream(out)
        fun writeStr(s: String) {
            val b = s.toByteArray(Charsets.UTF_8)
            data.writeInt(b.size)
            data.write(b)
        }
        out.write("SSHSIG".toByteArray(Charsets.US_ASCII))
        writeStr(namespace)
        writeStr("")
        writeStr("sha512")
        val digest = ByteArray(64)
        data.writeInt(digest.size)
        data.write(digest)
        return out.toByteArray()
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private fun waitForPort(port: Int, proc: Process) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            if (!proc.isAlive) {
                val err = proc.errorStream.bufferedReader().readText()
                error("sshd exited early (${proc.exitValue()}): $err")
            }
            try {
                java.net.Socket("127.0.0.1", port).use { return }
            } catch (_: Exception) {
                Thread.sleep(50)
            }
        }
        error("sshd did not listen on 127.0.0.1:$port within 5s")
    }

    private fun runCmd(vararg args: String): String {
        val proc = ProcessBuilder(*args).redirectErrorStream(false).start()
        assertTrue("command timed out: ${args.joinToString(" ")}", proc.waitFor(10, TimeUnit.SECONDS))
        val stdout = proc.inputStream.bufferedReader().readText()
        val stderr = proc.errorStream.bufferedReader().readText()
        assertEquals("${args.joinToString(" ")} failed: $stderr", 0, proc.exitValue())
        return stdout
    }
}
