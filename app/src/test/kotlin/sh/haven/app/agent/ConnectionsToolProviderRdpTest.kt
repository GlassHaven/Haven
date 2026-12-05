package sh.haven.app.agent

import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.haven.core.data.db.entities.ConnectionProfile
import sh.haven.core.data.repository.ConnectionRepository

class ConnectionsToolProviderRdpTest {

    private fun newProvider(repo: ConnectionRepository): ConnectionsToolProvider =
        ConnectionsToolProvider(
            context = mockk(relaxed = true),
            connectionRepository = repo,
            portForwardRepository = mockk(relaxed = true),
            sshSessionManager = mockk(relaxed = true),
            sessionManagerRegistry = mockk(relaxed = true),
            reticulumSessionManager = mockk(relaxed = true),
            reticulumForwardServer = mockk(relaxed = true),
            agentUiCommandBus = mockk(relaxed = true),
            tunnelConfigRepository = mockk(relaxed = true),
            tunnelManager = mockk(relaxed = true),
            terminalSessionRegistry = mockk(relaxed = true),
            portKnocker = mockk(relaxed = true),
            spaSender = mockk(relaxed = true),
            connectionLogRepository = mockk(relaxed = true),
            sshKeyRepository = mockk(relaxed = true),
            desktopSessionRegistry = mockk(relaxed = true),
            aiRouteRegistry = mockk(relaxed = true),
            headlessSshExec = null,
            pendingAuthPromptHolder = mockk(relaxed = true),
            sessionSelectionHolder = mockk(relaxed = true),
        )

    @Test
    fun `create_connection update_connection and list_connections round-trip rdpUseNla`() = runBlocking {
        val savedById = LinkedHashMap<String, ConnectionProfile>()
        val repo = mockk<ConnectionRepository>(relaxed = true)
        val saveSlot = slot<ConnectionProfile>()
        coEvery { repo.save(capture(saveSlot)) } answers {
            savedById[saveSlot.captured.id] = saveSlot.captured
        }
        coEvery { repo.getById(any()) } answers { savedById[firstArg()] }
        coEvery { repo.getAll() } answers { savedById.values.toList() }

        val tools = newProvider(repo).tools()
        val create = tools.getValue("create_connection")
        val update = tools.getValue("update_connection")
        val list = tools.getValue("list_connections")

        // 1. Default RDP create keeps NLA enabled.
        val defaultJson = create.handle(
            JSONObject()
                .put("label", "Winbox")
                .put("host", "10.0.0.5")
                .put("connectionType", "RDP")
                .put("rdpUsername", "ian"),
        ).structured!!
        val defaultId = defaultJson.getString("id")
        assertTrue(savedById.getValue(defaultId).rdpUseNla)
        assertTrue(defaultJson.getBoolean("rdpUseNla"))

        // 2. Explicit rdpUseNla=false (e.g. KRDP TLS-only PAM login) persists false.
        val krdpJson = create.handle(
            JSONObject()
                .put("label", "KRDP")
                .put("host", "127.0.0.1")
                .put("port", 3390)
                .put("connectionType", "RDP")
                .put("rdpUsername", "ian")
                .put("rdpUseNla", false),
        ).structured!!
        val krdpId = krdpJson.getString("id")
        assertFalse(savedById.getValue(krdpId).rdpUseNla)
        assertFalse(krdpJson.getBoolean("rdpUseNla"))

        // 3. SSH profile does not emit rdpUseNla in list_connections.
        create.handle(
            JSONObject()
                .put("label", "Jump")
                .put("host", "10.0.0.1")
                .put("connectionType", "SSH")
                .put("username", "ian"),
        )
        val listed = list.handle(JSONObject()).structured!!.getJSONArray("connections")
        assertEquals(3, listed.length())
        assertTrue(listed.getJSONObject(0).getBoolean("rdpUseNla"))
        assertFalse(listed.getJSONObject(1).getBoolean("rdpUseNla"))
        assertFalse(listed.getJSONObject(2).has("rdpUseNla"))

        // 4. Disabling NLA via update_connection also clears rdpUseKerberos.
        savedById[defaultId] = savedById.getValue(defaultId).copy(rdpUseKerberos = true)
        val updatedOff = update.handle(
            JSONObject()
                .put("profileId", defaultId)
                .put("rdpUseNla", false),
        ).structured!!
        assertFalse(savedById.getValue(defaultId).rdpUseNla)
        assertFalse(savedById.getValue(defaultId).rdpUseKerberos)
        assertFalse(updatedOff.getBoolean("rdpUseNla"))
    }
}
