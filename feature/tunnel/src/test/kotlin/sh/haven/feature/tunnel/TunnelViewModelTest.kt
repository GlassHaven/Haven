package sh.haven.feature.tunnel

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.just
import io.mockk.runs
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import sh.haven.core.data.db.entities.TunnelConfig
import sh.haven.core.data.db.entities.TunnelConfigType
import sh.haven.core.data.repository.ConnectionLogRepository
import sh.haven.core.data.repository.TunnelConfigRepository
import sh.haven.core.tunnel.AnyConnectConfigBlob
import sh.haven.core.tunnel.AnyConnectSessionController
import sh.haven.core.tunnel.TunnelManager
import sh.haven.core.tunnel.NetbirdConfigBlob
import sh.haven.core.tunnel.TailscaleConfigBlob

/**
 * Unit tests for the edit path added by GH #666: validation, identity
 * preservation (id / type / createdAt / ownerProfileId all come from the
 * stored row, not the caller), and the "row vanished" case.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TunnelViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var repository: TunnelConfigRepository
    private lateinit var sessions: AnyConnectSessionController
    private lateinit var viewModel: TunnelViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        repository = mockk(relaxed = true)
        val connectionLogRepository = mockk<ConnectionLogRepository>(relaxed = true)
        sessions = mockk(relaxed = true)
        val tunnelManager = mockk<TunnelManager>()
        every { tunnelManager.live } returns MutableStateFlow(emptyMap())
        viewModel = TunnelViewModel(
            repository = repository,
            connectionLogRepository = connectionLogRepository,
            httpClient = OkHttpClient(),
            tunnelManager = tunnelManager,
            anyConnectSessions = sessions,
        )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun existingRow(
        type: TunnelConfigType = TunnelConfigType.WIREGUARD,
        ownerProfileId: String? = null,
    ) = TunnelConfig(
        id = "t1",
        label = "Old Label",
        type = type.name,
        configText = "old-bytes".toByteArray(),
        createdAt = 12345L,
        ownerProfileId = ownerProfileId,
    )

    @Test
    fun zeroTierRejectsInvalidInputsAndPreservesTheSavedNodeOnEdit() = runTest {
        val planet = ByteArray(257).apply {
            // One public root with one IPv4 endpoint, no embedded private key.
            this[0] = 1; this[8] = 1; this[177] = 1; this[178] = 1
            this[249] = 1; this[250] = 4; this[251] = 127; this[254] = 1; this[256] = 1
        }
        viewModel.addZeroTierConfig("Home", "0000000000000000", planet)
        viewModel.addZeroTierConfig("Home", "fedcba9876543210", byteArrayOf(1))
        advanceUntilIdle()
        coVerify(exactly = 0) { repository.save(any()) }

        val rows = mutableListOf<TunnelConfig>()
        coEvery { repository.save(capture(rows)) } just runs
        viewModel.addZeroTierConfig("Home", "FEDCBA9876543210", planet)
        advanceUntilIdle()
        val first = rows.single()
        assertEquals("ZEROTIER", first.type)
        coEvery { repository.getById(first.id) } returns first
        viewModel.updateZeroTierConfig(first.id, "Lab", "8123456789abcdef", planet)
        advanceUntilIdle()
        val edited = rows.last()
        assertEquals(first.id, edited.id)
        assertEquals(first.createdAt, edited.createdAt)
        assertEquals("Lab", edited.label)
        val blob = sh.haven.core.tunnel.ZeroTierConfigBlob.parse(edited.configText)!!
        assertEquals("8123456789abcdef", blob.networkId)
        assertTrue(planet.contentEquals(blob.planetBytes))
    }

    @Test
    fun updateWireguard_blankLabel_setsErrorAndSkipsSave() = runTest {
        viewModel.updateWireguardConfig("t1", "  ", "[Interface]")
        advanceUntilIdle()
        assertEquals("Label is required", viewModel.error.value)
        coVerify(exactly = 0) { repository.save(any()) }
    }

    @Test
    fun updateWireguard_blankConfigText_setsErrorAndSkipsSave() = runTest {
        viewModel.updateWireguardConfig("t1", "New Label", "")
        advanceUntilIdle()
        assertEquals("Config text is required", viewModel.error.value)
        coVerify(exactly = 0) { repository.save(any()) }
    }

    @Test
    fun updateWireguard_happyPath_preservesIdentity() = runTest {
        val existing = existingRow()
        coEvery { repository.getById("t1") } returns existing
        val saved = slot<TunnelConfig>()
        coEvery { repository.save(capture(saved)) } just runs

        viewModel.updateWireguardConfig("t1", "  New Label  ", "[Interface]\nAddress = 10.0.0.2/32")
        advanceUntilIdle()

        val row = saved.captured
        assertEquals("t1", row.id)
        assertEquals("WIREGUARD", row.type)
        assertEquals(12345L, row.createdAt)
        assertNull(row.ownerProfileId)
        assertEquals("New Label", row.label)
        assertEquals("[Interface]\nAddress = 10.0.0.2/32", String(row.configText, Charsets.UTF_8))
        assertEquals("Tunnel \"New Label\" saved", viewModel.message.value)
    }

    @Test
    fun updateWireguard_ownerPreserved() = runTest {
        val existing = existingRow(ownerProfileId = "profile-9")
        coEvery { repository.getById("t1") } returns existing
        val saved = slot<TunnelConfig>()
        coEvery { repository.save(capture(saved)) } just runs

        viewModel.updateWireguardConfig("t1", "New Label", "[Interface]")
        advanceUntilIdle()

        assertEquals("profile-9", saved.captured.ownerProfileId)
    }

    @Test
    fun update_whenRowGone_setsErrorAndSkipsSave() = runTest {
        coEvery { repository.getById("t1") } returns null

        viewModel.updateWireguardConfig("t1", "New Label", "[Interface]")
        advanceUntilIdle()

        assertEquals("Tunnel no longer exists", viewModel.error.value)
        coVerify(exactly = 0) { repository.save(any()) }
    }

    @Test
    fun updateTailscale_badControlUrl_setsErrorAndSkipsSave() = runTest {
        coEvery { repository.getById("t1") } returns existingRow(TunnelConfigType.TAILSCALE)

        viewModel.updateTailscaleConfig("t1", "New Label", "tskey-auth-x", "headscale.example.com")
        advanceUntilIdle()

        assertEquals(
            "Control plane URL must start with https:// (or http:// for local testing)",
            viewModel.error.value,
        )
        coVerify(exactly = 0) { repository.save(any()) }
    }

    @Test
    fun updateTailscale_happyPath_roundTripsBlob() = runTest {
        val existing = existingRow(TunnelConfigType.TAILSCALE)
        coEvery { repository.getById("t1") } returns existing
        val saved = slot<TunnelConfig>()
        coEvery { repository.save(capture(saved)) } just runs

        viewModel.updateTailscaleConfig("t1", "New Label", " tskey-auth-x ", " https://headscale.example.com ")
        advanceUntilIdle()

        val parsed = TailscaleConfigBlob.parse(saved.captured.configText)
        assertEquals("tskey-auth-x", parsed.authKey)
        assertEquals("https://headscale.example.com", parsed.controlURL)
        assertEquals("TAILSCALE", saved.captured.type)
    }

    @Test
    fun updateTailscale_exitNodeId_roundTripsBlob() = runTest {
        val existing = existingRow(TunnelConfigType.TAILSCALE)
        coEvery { repository.getById("t1") } returns existing
        val saved = slot<TunnelConfig>()
        coEvery { repository.save(capture(saved)) } just runs

        viewModel.updateTailscaleConfig("t1", "New Label", "tskey-auth-x", "", " nodeID1234 ")
        advanceUntilIdle()

        // #985: the exit-node selection rides through the blob, trimmed.
        val parsed = TailscaleConfigBlob.parse(saved.captured.configText)
        assertEquals("tskey-auth-x", parsed.authKey)
        assertEquals("", parsed.controlURL)
        assertEquals("nodeID1234", parsed.exitNodeID)
    }

    @Test
    fun addTailscale_exitNodeId_savedInBlob() = runTest {
        val saved = slot<TunnelConfig>()
        coEvery { repository.save(capture(saved)) } just runs

        viewModel.addTailscaleConfig("Home", "tskey-auth-x", "", "nodeID1234")
        advanceUntilIdle()

        val parsed = TailscaleConfigBlob.parse(saved.captured.configText)
        assertEquals("nodeID1234", parsed.exitNodeID)
        assertEquals("TAILSCALE", saved.captured.type)
    }

    @Test
    fun updateNetbird_badManagementUrl_setsErrorAndSkipsSave() = runTest {
        coEvery { repository.getById("t1") } returns existingRow(TunnelConfigType.NETBIRD)

        viewModel.updateNetbirdConfig("t1", "New Label", "NBKEY-x", "netbird.example.com")
        advanceUntilIdle()

        assertEquals(
            "Management URL must start with https:// (or http:// for local testing)",
            viewModel.error.value,
        )
        coVerify(exactly = 0) { repository.save(any()) }
    }

    @Test
    fun updateNetbird_happyPath_roundTripsBlob() = runTest {
        val existing = existingRow(TunnelConfigType.NETBIRD)
        coEvery { repository.getById("t1") } returns existing
        val saved = slot<TunnelConfig>()
        coEvery { repository.save(capture(saved)) } just runs

        viewModel.updateNetbirdConfig(
            "t1", "New Label", " NBKEY-x ", " https://netbird.example.com ", rosenpass = true,
        )
        advanceUntilIdle()

        val parsed = NetbirdConfigBlob.parse(saved.captured.configText)
        assertEquals("NBKEY-x", parsed!!.setupKey)
        assertEquals("https://netbird.example.com", parsed.managementURL)
        assertEquals(true, parsed.rosenpass)
        assertEquals("NETBIRD", saved.captured.type)
    }

    @Test
    fun updateNetbird_withoutRosenpass_defaultsFalse() = runTest {
        val existing = existingRow(TunnelConfigType.NETBIRD)
        coEvery { repository.getById("t1") } returns existing
        val saved = slot<TunnelConfig>()
        coEvery { repository.save(capture(saved)) } just runs

        viewModel.updateNetbirdConfig("t1", "New Label", "NBKEY-x", "")
        advanceUntilIdle()

        val parsed = NetbirdConfigBlob.parse(saved.captured.configText)
        assertEquals(false, parsed!!.rosenpass)
    }

    @Test
    fun addAnyConnect_plainHttpServer_setsErrorAndSkipsSave() = runTest {
        viewModel.addAnyConnectConfig("Corp", AnyConnectForm("http://vpn.example.com", "alice", "pw"))
        advanceUntilIdle()
        assertEquals(
            "Server must use https:// (AnyConnect gateways never use plain http)",
            viewModel.error.value,
        )
        coVerify(exactly = 0) { repository.save(any()) }
    }

    @Test
    fun addAnyConnect_missingUsername_setsErrorAndSkipsSave() = runTest {
        viewModel.addAnyConnectConfig("Corp", AnyConnectForm("vpn.example.com", " ", "pw"))
        advanceUntilIdle()
        assertEquals("Username is required", viewModel.error.value)
        coVerify(exactly = 0) { repository.save(any()) }
    }

    @Test
    fun addAnyConnect_badCertPin_setsErrorAndSkipsSave() = runTest {
        viewModel.addAnyConnectConfig(
            "Corp",
            AnyConnectForm("vpn.example.com", "alice", "pw", serverCert = "not-a-pin"),
        )
        advanceUntilIdle()
        assertEquals(
            "Server certificate must look like pin-sha256:<base64>, sha256:<hex> or sha1:<hex>",
            viewModel.error.value,
        )
        coVerify(exactly = 0) { repository.save(any()) }
    }

    @Test
    fun updateAnyConnect_happyPath_normalisesAndKeepsIdentity() = runTest {
        val existing = existingRow(TunnelConfigType.ANYCONNECT, ownerProfileId = "p9")
        coEvery { repository.getById("t1") } returns existing
        val saved = slot<TunnelConfig>()
        coEvery { repository.save(capture(saved)) } just runs

        viewModel.updateAnyConnectConfig(
            "t1",
            " Corp VPN ",
            AnyConnectForm(
                server = " https://vpn.example.com:8443/eng/ ",
                username = " alice ",
                password = " pw with spaces ",
                authGroup = " Engineering ",
                otpSecret = " JBSWY3DPEHPK3PXP ",
                serverCert = "pin-sha256:S3KaYstbxN7utxyPDQBCHpRA6AlxqG8UgNVY3CQJnRA=",
            ),
        )
        advanceUntilIdle()

        val parsed = AnyConnectConfigBlob.parse(saved.captured.configText)!!
        assertEquals("vpn.example.com:8443/eng", parsed.server)
        assertEquals("alice", parsed.username)
        assertEquals(" pw with spaces ", parsed.password)
        assertEquals("Engineering", parsed.authGroup)
        assertEquals("JBSWY3DPEHPK3PXP", parsed.otpSecret)
        assertEquals("Corp VPN", saved.captured.label)
        assertEquals("ANYCONNECT", saved.captured.type)
        assertEquals("t1", saved.captured.id)
        assertEquals(12345L, saved.captured.createdAt)
        assertEquals("p9", saved.captured.ownerProfileId)
    }

    @Test
    fun anyConnectForm_fromBlob_prefillsEveryField() {
        val blob = AnyConnectConfigBlob("vpn", "u", "p", "g", "o", "x", "c")
        assertEquals(
            AnyConnectForm("vpn", "u", "p", "g", "o", "x", "c", stayConnected = true),
            AnyConnectForm.from(blob),
        )
        assertEquals(AnyConnectForm("", "", ""), AnyConnectForm.from(null))
    }

    private fun anyConnectRow(blob: AnyConnectConfigBlob) = TunnelConfig(
        id = "t1",
        label = "Corp",
        type = TunnelConfigType.ANYCONNECT.name,
        configText = blob.encode(),
        createdAt = 12345L,
    )

    @Test
    fun updateAnyConnect_accountChange_signsOutOldSession() = runTest {
        coEvery { repository.getById("t1") } returns anyConnectRow(AnyConnectConfigBlob("vpn.old.example", "alice", "pw"))
        viewModel.updateAnyConnectConfig("t1", "Corp", AnyConnectForm("vpn.new.example", "alice", "pw"))
        advanceUntilIdle()
        coVerify(exactly = 1) { sessions.disconnect("t1", signOut = true) }
    }

    @Test
    fun updateAnyConnect_passwordChange_disconnectsButKeepsSessionResumable() = runTest {
        coEvery { repository.getById("t1") } returns anyConnectRow(AnyConnectConfigBlob("vpn.example", "alice", "old"))
        viewModel.updateAnyConnectConfig("t1", "Corp", AnyConnectForm("vpn.example", "alice", "new"))
        advanceUntilIdle()
        coVerify(exactly = 1) { sessions.disconnect("t1", signOut = false) }
    }

    @Test
    fun updateAnyConnect_labelOrStayConnectedOnly_leavesTunnelAlone() = runTest {
        coEvery { repository.getById("t1") } returns anyConnectRow(AnyConnectConfigBlob("vpn.example", "alice", "pw"))
        viewModel.updateAnyConnectConfig(
            "t1", "Renamed",
            AnyConnectForm("vpn.example", "alice", "pw", stayConnected = false),
        )
        advanceUntilIdle()
        coVerify(exactly = 0) { sessions.disconnect(any(), any()) }
    }

    @Test
    fun deleteAnyConnect_signsOutBeforeDeleting() = runTest {
        coEvery { repository.getById("t1") } returns anyConnectRow(AnyConnectConfigBlob("vpn.example", "alice", "pw"))
        viewModel.delete("t1")
        advanceUntilIdle()
        coVerify(exactly = 1) { sessions.disconnect("t1", signOut = true) }
        coVerify(exactly = 1) { repository.delete("t1") }
    }

    @Test
    fun addPortForward_validatesLocalPortRemoteHostAndRemotePort() = runTest {
        viewModel.addPortForward("t1", sh.haven.core.tunnel.TunnelForwardProtocol.TCP, "0", "10.0.0.1", "80")
        assertEquals("Local port must be between 1 and 65535", viewModel.error.value)
        viewModel.dismissError()

        viewModel.addPortForward("t1", sh.haven.core.tunnel.TunnelForwardProtocol.TCP, "8080", "   ", "80")
        assertEquals("Remote host is required", viewModel.error.value)
        viewModel.dismissError()

        viewModel.addPortForward("t1", sh.haven.core.tunnel.TunnelForwardProtocol.UDP, "8080", "10.0.0.1", "70000")
        assertEquals("Remote port must be between 1 and 65535", viewModel.error.value)
    }

    @Test
    fun setAutoProxyGuests_updatesStateFlow() = runTest {
        viewModel.setAutoProxyGuests(true)
        assertEquals(true, viewModel.autoProxyGuests.value)
        viewModel.setAutoProxyGuests(false)
        assertEquals(false, viewModel.autoProxyGuests.value)
    }

    @Test
    fun updateNetbird_roundTripsUnderlayTunnelIdAndRejectsSelfRouting() = runTest {
        coEvery { repository.getById("t1") } returns existingRow(TunnelConfigType.NETBIRD)
        viewModel.updateNetbirdConfig(
            id = "t1",
            label = "Home NetBird",
            setupKey = "NBKEY-1",
            managementURL = "https://netbird.lan",
            underlayTunnelId = "t1",
        )
        advanceUntilIdle()
        assertEquals("A tunnel cannot route its underlay through itself", viewModel.error.value)
        coVerify(exactly = 0) { repository.save(any()) }

        viewModel.dismissError()
        val saved = slot<TunnelConfig>()
        coEvery { repository.save(capture(saved)) } just runs
        viewModel.updateNetbirdConfig(
            id = "t1",
            label = "Home NetBird",
            setupKey = "NBKEY-1",
            managementURL = "https://netbird.lan",
            underlayTunnelId = "carrier-wg-1",
        )
        advanceUntilIdle()
        val parsed = NetbirdConfigBlob.parse(saved.captured.configText)!!
        assertEquals("carrier-wg-1", parsed.underlayTunnelId)
    }

    @Test
    fun updateYggdrasil_roundTripsUnderlayTunnelIdAndRejectsSelfRouting() = runTest {
        coEvery { repository.getById("t1") } returns existingRow(TunnelConfigType.YGGDRASIL)
        viewModel.updateYggdrasilConfig(
            id = "t1",
            label = "Home Mesh",
            peers = "tls://192.168.0.180:9001",
            underlayTunnelId = "t1",
        )
        advanceUntilIdle()
        assertEquals("A tunnel cannot route its underlay through itself", viewModel.error.value)
        coVerify(exactly = 0) { repository.save(any()) }

        viewModel.dismissError()
        val saved = slot<TunnelConfig>()
        coEvery { repository.save(capture(saved)) } just runs
        viewModel.updateYggdrasilConfig(
            id = "t1",
            label = "Home Mesh",
            peers = "tls://192.168.0.180:9001",
            underlayTunnelId = "carrier-wg-1",
        )
        advanceUntilIdle()
        val parsed = sh.haven.core.tunnel.YggdrasilConfigBlob.parse(saved.captured.configText)!!
        assertEquals("carrier-wg-1", parsed.underlayTunnelId)
    }

    @Test
    fun updateAnyConnect_roundTripsUnderlayTunnelIdRejectsSelfRoutingAndDisconnectsOnCarrierChange() = runTest {
        coEvery { repository.getById("t1") } returns anyConnectRow(
            AnyConnectConfigBlob("vpn.example", "alice", "pw"),
        )
        viewModel.updateAnyConnectConfig(
            "t1",
            "Corp",
            AnyConnectForm("vpn.example", "alice", "pw", underlayTunnelId = "t1"),
        )
        advanceUntilIdle()
        assertEquals("A tunnel cannot route its underlay through itself", viewModel.error.value)
        coVerify(exactly = 0) { repository.save(any()) }

        viewModel.dismissError()
        val saved = slot<TunnelConfig>()
        coEvery { repository.save(capture(saved)) } just runs
        viewModel.updateAnyConnectConfig(
            "t1",
            "Corp",
            AnyConnectForm("vpn.example", "alice", "pw", underlayTunnelId = "carrier-wg-1"),
        )
        advanceUntilIdle()
        val parsed = AnyConnectConfigBlob.parse(saved.captured.configText)!!
        assertEquals("carrier-wg-1", parsed.underlayTunnelId)
        coVerify(exactly = 1) { sessions.disconnect("t1", signOut = false) }
    }

    @Test
    fun wireguardAndAnyConnect_roundTripUnderlayNetworkAndValidateStrictValues() = runTest {
        viewModel.addWireguardConfig("Lab WG", "[Interface]\nAddress = 10.0.0.2/32", underlayNetwork = "BLUETOOTH")
        advanceUntilIdle()
        assertEquals("Underlay network must be DEFAULT, WIFI, CELLULAR, or ETHERNET", viewModel.error.value)
        coVerify(exactly = 0) { repository.save(any()) }

        viewModel.dismissError()
        val savedWg = slot<TunnelConfig>()
        coEvery { repository.save(capture(savedWg)) } just runs
        viewModel.addWireguardConfig("Lab WG", "[Interface]\nAddress = 10.0.0.2/32", underlayNetwork = "WIFI")
        advanceUntilIdle()
        val wgStored = String(savedWg.captured.configText, Charsets.UTF_8)
        assertEquals(
            sh.haven.core.tunnel.UnderlayNetworkPreference.WIFI,
            sh.haven.core.tunnel.WireguardUnderlayConfig.extract(wgStored),
        )

        // Resetting WireGuard underlay network back to "" (DEFAULT) strips the comment directive.
        coEvery { repository.getById("wg-1") } returns savedWg.captured.copy(id = "wg-1")
        val updatedWg = slot<TunnelConfig>()
        coEvery { repository.save(capture(updatedWg)) } just runs
        viewModel.updateWireguardConfig(
            id = "wg-1",
            label = "Lab WG",
            configText = sh.haven.core.tunnel.WireguardUnderlayConfig.stripDirective(wgStored),
            underlayNetwork = "",
        )
        advanceUntilIdle()
        assertEquals(
            "[Interface]\nAddress = 10.0.0.2/32",
            String(updatedWg.captured.configText, Charsets.UTF_8),
        )

        // Changing AnyConnect underlayNetwork disconnects the live tunnel (keeping session resumable).
        coEvery { repository.getById("t1") } returns anyConnectRow(
            AnyConnectConfigBlob("vpn.example", "alice", "pw"),
        )
        val savedAc = slot<TunnelConfig>()
        coEvery { repository.save(capture(savedAc)) } just runs
        viewModel.updateAnyConnectConfig(
            "t1",
            "Corp",
            AnyConnectForm("vpn.example", "alice", "pw", underlayNetwork = "WIFI"),
        )
        advanceUntilIdle()
        assertEquals("WIFI", AnyConnectConfigBlob.parse(savedAc.captured.configText)!!.underlayNetwork)
        coVerify(exactly = 1) { sessions.disconnect("t1", signOut = false) }
    }

    @Test
    fun addAndUpdateStunnel_validatesPinAndPersistsConfigBlob() = runTest {
        // Missing pin in PINNED_CERT mode is rejected
        viewModel.addStunnelConfig(
            label = "Home stunnel",
            form = StunnelForm(
                server = "proxy.example.com:8443",
                sni = "cdn.example.com",
                trustMode = sh.haven.core.tunnel.StunnelTrustMode.PINNED_CERT,
                pinnedSha256 = "",
            ),
        )
        advanceUntilIdle()
        assertEquals("SHA-256 certificate pin mode requires a certificate fingerprint", viewModel.error.value)
        coVerify(exactly = 0) { repository.save(any()) }

        viewModel.dismissError()
        val pin = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val saved = slot<TunnelConfig>()
        coEvery { repository.save(capture(saved)) } just runs
        viewModel.addStunnelConfig(
            label = "Home stunnel",
            form = StunnelForm(
                server = "proxy.example.com:8443",
                sni = "cdn.example.com",
                upstreamMode = sh.haven.core.tunnel.StunnelUpstreamMode.SOCKS5,
                localPort = "1080",
                trustMode = sh.haven.core.tunnel.StunnelTrustMode.PINNED_CERT,
                pinnedSha256 = "SHA256:${pin.uppercase()}",
                underlayNetwork = "WIFI",
            ),
        )
        advanceUntilIdle()
        assertEquals(TunnelConfigType.STUNNEL.name, saved.captured.type)
        val parsed = sh.haven.core.tunnel.StunnelConfigBlob.parse(saved.captured.configText)!!
        assertEquals("proxy.example.com", parsed.host)
        assertEquals(8443, parsed.port)
        assertEquals("cdn.example.com", parsed.sni)
        assertEquals(1080, parsed.localPort)
        assertEquals(pin, parsed.pinnedSha256)
        assertEquals("WIFI", parsed.underlayNetwork)

        // Self-underlay routing on update is rejected
        coEvery { repository.getById("st-1") } returns saved.captured.copy(id = "st-1")
        viewModel.updateStunnelConfig(
            id = "st-1",
            label = "Home stunnel",
            form = StunnelForm.from(parsed).copy(underlayTunnelId = "st-1"),
        )
        advanceUntilIdle()
        assertEquals("A tunnel cannot route its underlay through itself", viewModel.error.value)
    }

    @Test
    fun stunnelForm_validatesClientCertAuthModes() {
        val missingAlias = StunnelForm(
            server = "mtls.example.com:443",
            clientAuthMode = sh.haven.core.tunnel.StunnelClientAuthMode.KEYCHAIN,
            clientKeyChainAlias = "",
        ).toValidatedBlob()
        assertTrue(missingAlias.isFailure)

        val validAlias = StunnelForm(
            server = "mtls.example.com:443",
            clientAuthMode = sh.haven.core.tunnel.StunnelClientAuthMode.KEYCHAIN,
            clientKeyChainAlias = "galaxy-client-cert",
        ).toValidatedBlob().getOrThrow()
        assertEquals(sh.haven.core.tunnel.StunnelClientAuthMode.KEYCHAIN, validAlias.clientAuthMode)
        assertEquals("galaxy-client-cert", validAlias.clientKeyChainAlias)

        val badPkcs12 = StunnelForm(
            server = "mtls.example.com:443",
            clientAuthMode = sh.haven.core.tunnel.StunnelClientAuthMode.PKCS12,
            clientP12Base64 = "bm90LWEtcDEy",
        ).toValidatedBlob()
        assertTrue(badPkcs12.isFailure)
    }
}
