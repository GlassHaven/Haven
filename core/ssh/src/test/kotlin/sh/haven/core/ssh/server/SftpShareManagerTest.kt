package sh.haven.core.ssh.server

import android.content.Context
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import sh.haven.core.security.SftpServerHostKey
import sh.haven.core.ssh.SshKeyExporter
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties

class SftpShareManagerTest {

    private lateinit var tempDir: Path
    private lateinit var hostKey: SftpServerHostKey
    private lateinit var clientPrivPem: ByteArray
    private lateinit var clientAuthorizedKey: SftpAuthorizedClientKey
    private var currentWifiSnapshot: SftpWifiNetworkSnapshot = SftpWifiNetworkSnapshot()
    private var wifiChangeCallback: (() -> Unit)? = null
    private var foregroundStartedCount = 0
    private var foregroundStoppedCount = 0
    private var blockForegroundServiceStart = false
    private var blockedBootProfile: SftpShareProfile? = null
    private var allFilesAccessGranted = true
    private lateinit var profileStore: InMemorySftpShareProfileStore
    private lateinit var manager: SftpShareManager

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("haven-sftp-share-mgr-test")
        Files.writeString(tempDir.resolve("note.txt"), "lan-share-ok")
        hostKey = SftpServerHostKey.fromSeed(ByteArray(32) { (it + 3).toByte() })
        val clientKey = SftpServerHostKey.generate()
        clientPrivPem = SshKeyExporter.toPem(clientKey.copySeed(), "ssh-ed25519")
        clientAuthorizedKey = SftpAuthorizedClientKey.parse("${clientKey.publicKeyOpenSsh} home-nas", allowWrite = false)
        currentWifiSnapshot = SftpWifiNetworkSnapshot()
        wifiChangeCallback = null
        foregroundStartedCount = 0
        foregroundStoppedCount = 0
        blockForegroundServiceStart = false
        blockedBootProfile = null
        allFilesAccessGranted = true
        profileStore = InMemorySftpShareProfileStore()
        manager = createManager()
    }

    private fun createManager(
        retryDelays: List<Long> = listOf(25L, 40L, 60L),
    ): SftpShareManager = SftpShareManager(
        context = mockk<Context>(relaxed = true),
        registry = null,
        hostKeyProvider = { hostKey },
        wifiSnapshotProvider = { currentWifiSnapshot },
        foregroundHooks = object : SftpShareManager.ForegroundHooks {
            override fun onShareStarted() {
                if (blockForegroundServiceStart) {
                    throw IllegalStateException("ForegroundServiceStartNotAllowedException")
                }
                foregroundStartedCount++
            }

            override fun onShareStopped(hasOtherForegroundSessions: Boolean) {
                foregroundStoppedCount++
            }

            override fun registerWifiCallback(onWifiChanged: () -> Unit): (() -> Unit)? {
                wifiChangeCallback = onWifiChanged
                return { wifiChangeCallback = null }
            }

            override fun onBackgroundStartBlocked(profile: SftpShareProfile, reason: String) {
                blockedBootProfile = profile
            }
        },
        profileStore = profileStore,
        hasAllFilesAccessProvider = { allFilesAccessGranted },
        retryDelaysMs = retryDelays,
    )

    @After
    fun tearDown() {
        manager.stopShare()
        tempDir.toFile().deleteRecursively()
    }

    private fun connectAndListRoot(port: Int, knownHostsLine: String): List<String> {
        val jsch = JSch().apply {
            addIdentity("nas", clientPrivPem, null, null)
            setKnownHosts(ByteArrayInputStream("$knownHostsLine\n".toByteArray()))
        }
        val session = jsch.getSession("haven", "127.0.0.1", port).apply {
            setConfig(Properties().apply {
                put("StrictHostKeyChecking", "yes")
                put("PreferredAuthentications", "publickey")
            })
            connect(5_000)
        }
        return try {
            val sftp = (session.openChannel("sftp") as ChannelSftp).apply { connect(5_000) }
            sftp.ls("/").map { (it as ChannelSftp.LsEntry).filename }
        } finally {
            session.disconnect()
        }
    }

    @Test
    fun `refuses LAN share without active Wi-Fi and never falls back to wildcard bind`() {
        currentWifiSnapshot = SftpWifiNetworkSnapshot()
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
        currentWifiSnapshot = SftpWifiNetworkSnapshot(addresses = listOf(InetAddress.getByName("127.0.0.1")))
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
        currentWifiSnapshot = SftpWifiNetworkSnapshot()
        wifiChangeCallback?.invoke()

        assertFalse(manager.isRunning)
        assertEquals("Wi-Fi disconnected", manager.state.value.lastStopReason)
        assertEquals(1, foregroundStoppedCount)
        assertThrows(Exception::class.java) {
            sftp.ls("/")
        }
        session.disconnect()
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

    @Test
    fun `profile codec round-trips per-key write permissions, trusted Wi-Fi filters, and pause latch`() {
        val rwKey = SftpAuthorizedClientKey.parse("${SftpServerHostKey.generate().publicKeyOpenSsh} workstation", allowWrite = true)
        val profile = SftpShareProfile(
            id = "home-nas",
            label = "Home NAS",
            sourceKind = SftpShareSourceKind.SHARED_STORAGE,
            target = tempDir.toString(),
            folderLabel = "Shared storage",
            port = 8022,
            username = "haven",
            readOnly = false,
            authorizedKeys = listOf(clientAuthorizedKey, rwKey),
            autoStartOnTrustedWifi = true,
            trustedSubnetsCidr = listOf("192.168.10.0/24", "fd00:1234::/64"),
            trustedGatewayAddresses = listOf("192.168.10.1"),
            trustedSsids = listOf("HomeWiFi"),
            resumeAfterBoot = true,
            pausedByUser = true,
        )
        val json = SftpShareProfileJsonCodec.encodeAll(listOf(profile))
        val decoded = SftpShareProfileJsonCodec.decodeAll(json).single()
        assertEquals(profile.id, decoded.id)
        assertEquals(profile.label, decoded.label)
        assertEquals(SftpShareSourceKind.SHARED_STORAGE, decoded.sourceKind)
        assertEquals(false, decoded.authorizedKeys[0].allowWrite)
        assertEquals(true, decoded.authorizedKeys[1].allowWrite)
        assertEquals(listOf("192.168.10.0/24", "fd00:1234::/64"), decoded.trustedSubnetsCidr)
        assertEquals(listOf("192.168.10.1"), decoded.trustedGatewayAddresses)
        assertEquals(listOf("HomeWiFi"), decoded.trustedSsids)
        assertTrue(decoded.resumeAfterBoot)
        assertTrue(decoded.pausedByUser)
    }

    @Test
    fun `trusted Wi-Fi profile auto-activates, stops on untrusted Wi-Fi, reconnects on return, and respects deliberate stop`() {
        val profile = SftpShareProfile(
            id = "home-nas",
            label = "Home NAS",
            sourceKind = SftpShareSourceKind.LOCAL_DIRECTORY,
            target = tempDir.toString(),
            folderLabel = "Camera",
            port = 0,
            readOnly = true,
            authorizedKeys = listOf(clientAuthorizedKey),
            autoStartOnTrustedWifi = true,
            trustedSubnetsCidr = listOf("127.0.0.0/8"),
            trustedGatewayAddresses = listOf("127.0.0.1"),
            trustedSsids = listOf("HomeLAN"),
            resumeAfterBoot = true,
        )
        // Save profile while away from home (no Wi-Fi) -> standing Wi-Fi callback armed, server idle
        manager.saveProfile(profile)
        assertFalse(manager.isRunning)
        assertNotNull(wifiChangeCallback)

        // Join an untrusted coffee-shop Wi-Fi (127.0.0.1 IP, wrong gateway 10.9.0.1) -> stays closed
        currentWifiSnapshot = SftpWifiNetworkSnapshot(
            addresses = listOf(InetAddress.getByName("127.0.0.1")),
            gatewayAddresses = listOf(InetAddress.getByName("10.9.0.1")),
            ssid = "CoffeeShop",
        )
        wifiChangeCallback?.invoke()
        assertFalse(manager.isRunning)

        // Return home (gateway matches 127.0.0.1, even with Android redacting SSID to null!) -> auto-starts!
        currentWifiSnapshot = SftpWifiNetworkSnapshot(
            addresses = listOf(InetAddress.getByName("127.0.0.1")),
            gatewayAddresses = listOf(InetAddress.getByName("127.0.0.1")),
            ssid = null,
        )
        wifiChangeCallback?.invoke()
        assertTrue(manager.isRunning)
        assertEquals("home-nas", manager.state.value.activeProfileId)
        assertTrue("note.txt" in connectAndListRoot(manager.state.value.port, manager.state.value.knownHostsLine))

        // Complete Wi-Fi disconnect -> stops immediately
        currentWifiSnapshot = SftpWifiNetworkSnapshot()
        wifiChangeCallback?.invoke()
        assertFalse(manager.isRunning)

        // Return home hours later -> automatically serves again without opening Haven
        currentWifiSnapshot = SftpWifiNetworkSnapshot(
            addresses = listOf(InetAddress.getByName("127.0.0.1")),
            gatewayAddresses = listOf(InetAddress.getByName("127.0.0.1")),
            ssid = "HomeLAN",
        )
        wifiChangeCallback?.invoke()
        assertTrue(manager.isRunning)

        // User taps deliberate Stop -> latches pausedByUser = true even across Wi-Fi reconnect & reboot
        manager.stopShare(userInitiated = true)
        assertFalse(manager.isRunning)
        assertTrue(manager.profiles.value.single().pausedByUser)

        currentWifiSnapshot = SftpWifiNetworkSnapshot()
        wifiChangeCallback?.invoke()
        currentWifiSnapshot = SftpWifiNetworkSnapshot(
            addresses = listOf(InetAddress.getByName("127.0.0.1")),
            gatewayAddresses = listOf(InetAddress.getByName("127.0.0.1")),
            ssid = "HomeLAN",
        )
        wifiChangeCallback?.invoke()
        assertFalse("Deliberately stopped profile must not auto-start behind user's back", manager.isRunning)

        // Simulating app restart / reboot preserves pausedByUser latch
        val restartedManager = createManager()
        restartedManager.evaluateBootAutoResume()
        assertFalse(restartedManager.isRunning)

        // Explicit resume clears the latch and starts immediately on trusted Wi-Fi
        restartedManager.resumeProfile("home-nas")
        assertTrue(restartedManager.isRunning)
        restartedManager.stopShare()
    }

    @Test
    fun `SSID-only profile waits for confirmation when Android redacts SSID`() {
        val ssidOnlyProfile = SftpShareProfile(
            id = "office-wifi",
            label = "Office Wi-Fi",
            sourceKind = SftpShareSourceKind.LOCAL_DIRECTORY,
            target = tempDir.toString(),
            port = 0,
            authorizedKeys = listOf(clientAuthorizedKey),
            autoStartOnTrustedWifi = true,
            trustedSsids = listOf("OfficeCorp"),
        )
        currentWifiSnapshot = SftpWifiNetworkSnapshot(
            addresses = listOf(InetAddress.getByName("127.0.0.1")),
            ssid = "<unknown ssid>",
        )
        manager.saveProfile(ssidOnlyProfile)
        assertFalse(manager.isRunning)
        assertEquals("office-wifi", manager.state.value.awaitingNetworkConfirmationProfileId)

        // User confirms the current Wi-Fi network -> starts cleanly
        val confirmed = manager.confirmCurrentWifiForProfile("office-wifi")
        assertTrue(confirmed.running)
        assertNull(confirmed.awaitingNetworkConfirmationProfileId)
    }

    @Test
    fun `unexpected server socket crash recovers automatically via bounded retry and stops on persistent port conflict`() {
        currentWifiSnapshot = SftpWifiNetworkSnapshot(addresses = listOf(InetAddress.getByName("127.0.0.1")))
        val initial = manager.startShare(
            source = SftpShareSource.LocalDirectory(tempDir.toFile(), "Camera"),
            authorizedKeys = listOf(clientAuthorizedKey),
            port = 0,
            loopbackOnly = false,
        )
        val assignedPort = initial.port
        val initialGen = manager.serverGenerationForTest
        assertTrue(initial.running)

        // Simulate unexpected OS listener socket reset -> manager automatically recovers on the same port
        manager.simulateUnexpectedServerExitForTest()
        val deadline = System.currentTimeMillis() + 10_000L
        while ((!manager.isRunning || manager.serverGenerationForTest <= initialGen) &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(15L)
        }
        assertTrue("Expected bounded retry to restore SFTP server", manager.isRunning && manager.serverGenerationForTest > initialGen)
        assertEquals(assignedPort, manager.state.value.port)
        assertTrue("note.txt" in connectAndListRoot(assignedPort, manager.state.value.knownHostsLine))
        manager.stopShare()

        // Now test persistent port conflict on a fresh listener port: atomically grab conflictPort under lock
        val conflictStart = manager.startShare(
            source = SftpShareSource.LocalDirectory(tempDir.toFile(), "Camera"),
            authorizedKeys = listOf(clientAuthorizedKey),
            port = 0,
            loopbackOnly = false,
        )
        val conflictPort = conflictStart.port
        ServerSocket().use { blocker ->
            blocker.reuseAddress = true
            manager.simulateUnexpectedServerExitForTest {
                blocker.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), conflictPort))
            }
            assertTrue("Test setup should bind port $conflictPort", blocker.isBound)

            val failDeadline = System.currentTimeMillis() + 10_000L
            while ((manager.isRunning || !manager.state.value.lastStopReason.orEmpty().startsWith("Stopped after 3 failed restart attempts")) &&
                System.currentTimeMillis() < failDeadline
            ) {
                Thread.sleep(15L)
            }
            assertFalse(manager.isRunning)
            assertTrue(
                "Expected bounded retry exhaustion message, got: ${manager.state.value.lastStopReason}",
                manager.state.value.lastStopReason.orEmpty().startsWith("Stopped after 3 failed restart attempts"),
            )
        }
    }

    @Test
    fun `EmbeddedSftpServer fires onUnexpectedExit even when socket closes before acceptLoop enters accept`() {
        val backend = ChrootedFileShareBackend(tempDir.toFile(), readOnly = true)
        repeat(100) { iter ->
            val exited = java.util.concurrent.CountDownLatch(1)
            val srv = EmbeddedSftpServer(
                bindAddress = InetAddress.getByName("127.0.0.1"),
                requestedPort = 0,
                hostKey = hostKey,
                backend = backend,
                requiredUsername = "haven",
                initialAuthorizedKeys = listOf(clientAuthorizedKey),
                onUnexpectedExit = { exited.countDown() },
            )
            srv.start()
            srv.simulateUnexpectedListenerCloseForTest()
            try {
                assertTrue(
                    "Iteration $iter missed onUnexpectedExit when listener closed immediately after start()",
                    exited.await(2, java.util.concurrent.TimeUnit.SECONDS),
                )
            } finally {
                srv.stop()
            }
        }
    }

    @Test
    fun `SharedStorage checks All-files access and boot FGS block triggers notification hook`() {
        allFilesAccessGranted = false
        val denied = assertThrows(IOException::class.java) {
            manager.startShare(
                source = SftpShareSource.SharedStorage(tempDir.toFile(), "Shared storage"),
                authorizedKeys = listOf(clientAuthorizedKey),
                port = 0,
                loopbackOnly = true,
            )
        }
        assertTrue(denied.message.orEmpty().contains("MANAGE_EXTERNAL_STORAGE"))

        allFilesAccessGranted = true
        val ok = manager.startShare(
            source = SftpShareSource.SharedStorage(tempDir.toFile(), "Shared storage"),
            authorizedKeys = listOf(clientAuthorizedKey),
            port = 0,
            loopbackOnly = true,
        )
        assertTrue(ok.running)
        assertTrue("note.txt" in connectAndListRoot(ok.port, ok.knownHostsLine))
        manager.stopShare()

        // Boot auto-resume when Android blocks background ForegroundService launch -> invokes notification fallback hook
        val bootProfile = SftpShareProfile(
            id = "boot-nas",
            label = "Boot NAS",
            sourceKind = SftpShareSourceKind.SHARED_STORAGE,
            target = tempDir.toString(),
            port = 0,
            authorizedKeys = listOf(clientAuthorizedKey),
            autoStartOnTrustedWifi = true,
            resumeAfterBoot = true,
        )
        profileStore.saveProfiles(listOf(bootProfile))
        currentWifiSnapshot = SftpWifiNetworkSnapshot(addresses = listOf(InetAddress.getByName("127.0.0.1")))
        blockForegroundServiceStart = true

        val bootManager = createManager()
        bootManager.evaluateBootAutoResume()
        assertFalse(bootManager.isRunning)
        assertEquals("boot-nas", blockedBootProfile?.id)
    }
}
