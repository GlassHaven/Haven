package sh.haven.core.ssh.server

import android.content.Context
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import sh.haven.core.security.SftpServerHostKey
import sh.haven.core.ssh.SshKeyExporter
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties

class SftpShareManagerTest {

    private lateinit var tempDir: Path
    private lateinit var hostKey: SftpServerHostKey
    private lateinit var clientPrivPem: ByteArray
    private lateinit var clientAuthorizedKey: SftpAuthorizedClientKey
    private var currentWifiIps: List<InetAddress> = emptyList()
    private var wifiChangeCallback: (() -> Unit)? = null
    private var foregroundStartedCount = 0
    private var foregroundStoppedCount = 0
    private lateinit var manager: SftpShareManager

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("haven-sftp-share-mgr-test")
        Files.writeString(tempDir.resolve("note.txt"), "lan-share-ok")
        hostKey = SftpServerHostKey.fromSeed(ByteArray(32) { (it + 3).toByte() })
        val clientKey = SftpServerHostKey.generate()
        clientPrivPem = SshKeyExporter.toPem(clientKey.copySeed(), "ssh-ed25519")
        clientAuthorizedKey = SftpAuthorizedClientKey.parse("${clientKey.publicKeyOpenSsh} home-nas")
        currentWifiIps = emptyList()
        wifiChangeCallback = null
        foregroundStartedCount = 0
        foregroundStoppedCount = 0

        manager = SftpShareManager(
            context = mockk<Context>(relaxed = true),
            registry = null,
            hostKeyProvider = { hostKey },
            wifiAddressesProvider = { currentWifiIps },
            foregroundHooks = object : SftpShareManager.ForegroundHooks {
                override fun onShareStarted() {
                    foregroundStartedCount++
                }

                override fun onShareStopped(hasOtherForegroundSessions: Boolean) {
                    foregroundStoppedCount++
                }

                override fun registerWifiCallback(onWifiChanged: () -> Unit): (() -> Unit)? {
                    wifiChangeCallback = onWifiChanged
                    return { wifiChangeCallback = null }
                }
            },
        )
    }

    @After
    fun tearDown() {
        manager.stopShare()
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `refuses LAN share without active Wi-Fi and never falls back to wildcard bind`() {
        currentWifiIps = emptyList()
        val err = assertThrows(IOException::class.java) {
            manager.startShare(
                source = SftpShareSource.LocalDirectory(tempDir.toFile(), "Camera"),
                authorizedKeys = listOf(clientAuthorizedKey),
                port = 0,
                loopbackOnly = false,
            )
        }
        assertTrue(err.message.orEmpty().contains("Wi-Fi"))
        assertFalse(manager.isRunning)
    }

    @Test
    fun `Wi-Fi loss immediately stops listener and active SFTP sessions`() {
        // Use 127.0.0.1 as a simulated Wi-Fi interface address in JVM tests
        currentWifiIps = listOf(InetAddress.getByName("127.0.0.1"))
        val started = manager.startShare(
            source = SftpShareSource.LocalDirectory(tempDir.toFile(), "Camera"),
            authorizedKeys = listOf(clientAuthorizedKey),
            port = 0,
            readOnly = true,
            loopbackOnly = false,
        )
        assertTrue(started.running)
        assertEquals("127.0.0.1", started.bindAddress)
        assertEquals("sftp://haven@127.0.0.1:${started.port}", started.connectionUri)
        assertEquals(1, foregroundStartedCount)

        // Connect a real JSch SFTP client
        val jsch = JSch().apply {
            addIdentity("nas", clientPrivPem, null, null)
            setKnownHosts(ByteArrayInputStream("${started.knownHostsLine}\n".toByteArray()))
        }
        val session = jsch.getSession("haven", "127.0.0.1", started.port).apply {
            setConfig(Properties().apply {
                put("StrictHostKeyChecking", "yes")
                put("PreferredAuthentications", "publickey")
            })
            connect(5_000)
        }
        val sftp = (session.openChannel("sftp") as ChannelSftp).apply { connect(5_000) }
        val names = sftp.ls("/").map { (it as ChannelSftp.LsEntry).filename }
        assertTrue("note.txt" in names)

        // Simulate leaving home Wi-Fi -> listener & active session tear down immediately
        currentWifiIps = emptyList()
        wifiChangeCallback?.invoke()

        assertFalse(manager.isRunning)
        assertEquals("Wi-Fi disconnected", manager.state.value.lastStopReason)
        assertEquals(1, foregroundStoppedCount)
        assertThrows(Exception::class.java) {
            sftp.ls("/")
        }
        runCatching { session.disconnect() }
    }

    @Test
    fun `loopback share supports live key authorization and revocation`() {
        val state = manager.startShare(
            source = SftpShareSource.LocalDirectory(tempDir.toFile(), "FieldProject"),
            authorizedKeys = listOf(clientAuthorizedKey),
            port = 0,
            loopbackOnly = true,
            durationMinutes = 30,
        )
        assertTrue(state.running)
        assertTrue(state.loopbackOnly)
        assertEquals(1, state.authorizedKeys.size)

        val extraKey = SftpServerHostKey.generate()
        val added = manager.authorizeClientKey("${extraKey.publicKeyOpenSsh} laptop-2", allowWrite = false)
        assertEquals(2, manager.state.value.authorizedKeys.size)

        manager.revokeClientKey(added.fingerprintSha256)
        assertEquals(1, manager.state.value.authorizedKeys.size)
        assertEquals(clientAuthorizedKey.fingerprintSha256, manager.state.value.authorizedKeys.single().fingerprintSha256)
    }
}
