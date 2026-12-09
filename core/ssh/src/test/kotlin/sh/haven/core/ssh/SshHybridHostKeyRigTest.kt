package sh.haven.core.ssh

import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Paths

/**
 * Runs against a real OpenSSH 10.6 or newer server that has only an `ssh-mldsa44-ed25519`
 * host key and accepts only that key type for user authentication. Such a server is what a
 * profile hits when its operator retires every classical host key (#957).
 *
 * The rig is opt-in; without it every test here is skipped so the unit test task stays hermetic.
 *
 *   docker run -d --rm -p 2222:22 <image with openssh-server >= 10.6, HostKeyAlgorithms ssh-mldsa44-ed25519>
 *   ./gradlew :core:ssh:testDebugUnitTest --tests "sh.haven.core.ssh.SshHybridHostKeyRigTest" \
 *     -Dtest.haven.sshRigPort=2222 -Dtest.haven.sshRigUser=root -Dtest.haven.sshRigPassword=<password> \\
 *     -Dtest.haven.sshRigKey=/path/to/id_mldsa44_ed25519
 *
 * System properties (prefix `test.haven.sshRig`): `Port` (required), `Host` (127.0.0.1), `User`
 * (root), `Password` (empty: skipped when blank) and `Key` (path to an OpenSSH v1
 * `ssh-mldsa44-ed25519` private key whose public half is in the server's authorized_keys).
 */
class SshHybridHostKeyRigTest {

    private fun rig(name: String): String? = System.getProperty("test.haven.sshRig$name")

    private val port = rig("Port")?.toIntOrNull()

    private val rigActive get() = port != null

    @Before
    fun rigConfigured() {
        assumeTrue("set -Dtest.haven.sshRigPort to run the hybrid host key rig", port != null)
        // The app registers the provider that can perform the composite signature at start-up.
        MldsaProviderAvailability.apply()
        // On the host JVM the android.jar stub returns null from Base64; sshlib picks its
        // Android decoder there, so answer it the way the device does (as SshEngineTest does).
        mockkStatic(android.util.Base64::class)
        every { android.util.Base64.decode(any<String>(), any()) } answers {
            java.util.Base64.getMimeDecoder().decode(firstArg<String>())
        }
        every { android.util.Base64.encodeToString(any(), any()) } answers {
            java.util.Base64.getEncoder().encodeToString(firstArg<ByteArray>())
        }
    }

    @After
    fun unmockBase64() {
        if (rigActive) unmockkStatic(android.util.Base64::class)
    }

    private fun config(engine: String?): ConnectionConfig {
        val auth = rig("Key")?.let {
            ConnectionConfig.AuthMethod.PrivateKey(Files.readAllBytes(Paths.get(it)))
        } ?: ConnectionConfig.AuthMethod.Password(rig("Password") ?: error("rig password or key"))
        return ConnectionConfig(
            host = rig("Host") ?: "127.0.0.1",
            port = port!!,
            username = rig("User") ?: "root",
            authMethod = auth,
            sshOptions = engine?.let { mapOf("HavenSshEngine" to it) } ?: emptyMap(),
        )
    }

    private suspend fun runCommand(engine: String?): Pair<KnownHostEntry?, ExecResult> {
        val config = config(engine)
        var presented: KnownHostEntry? = null
        val connection = SshConnectionFactory.create(config)
        try {
            connection.connect(config, hostKeyGate = { presented = it })
            return presented to connection.execCommand("echo rig-ok")
        } finally {
            connection.close()
        }
    }

    @Test
    fun `kotlin engine verifies the hybrid host key and authenticates with a hybrid user key`() =
        runBlocking {
            val (presented, result) = runCommand("sshlib")
            assertEquals("ssh-mldsa44-ed25519", presented?.keyType)
            assertEquals(0, result.exitStatus)
            assertEquals("rig-ok", result.stdout.trim())
        }

    @Test
    fun `a profile without an engine choice and a hybrid key is routed to the kotlin engine`() =
        runBlocking {
            assertTrue(SshConnectionFactory.create(config(null)) is sh.haven.core.ssh.sshlib.SshlibConnection)
            val (presented, result) = runCommand(null)
            assertEquals("ssh-mldsa44-ed25519", presented?.keyType)
            assertEquals("rig-ok", result.stdout.trim())
        }

    /**
     * The state of the forced default engine: the JSch release in use does not implement the key
     * type, so Haven refuses to dial with it and says so. When JSch ships it, turn this into the
     * same assertions as the kotlin engine test.
     */
    @Test
    fun `default engine forced on cannot connect until its library implements the key type`() =
        runBlocking {
            try {
                runCommand("jsch")
                fail("the default engine connected without ssh-mldsa44-ed25519 support")
            } catch (e: Exception) {
                val chain = generateSequence<Throwable>(e) { it.cause }.joinToString(" <- ") { it.toString() }
                // Haven refuses the profile before dialing, with the instruction to switch engines.
                assertTrue("unexpected failure: $chain", chain.contains("requires Haven's sshlib SSH engine"))
            }
        }
}
