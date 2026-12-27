package sh.haven.app.agent

import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import sh.haven.core.data.db.entities.ConnectionProfile
import sh.haven.core.data.repository.ConnectionRepository

class ConnectionsToolProviderGlkvmTest {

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
    fun `create_connection and update_connection set the GLKVM mouse mode`() = runBlocking {
        val saved = LinkedHashMap<String, ConnectionProfile>()
        val repo = mockk<ConnectionRepository>(relaxed = true)
        val slot = slot<ConnectionProfile>()
        coEvery { repo.save(capture(slot)) } answers { saved[slot.captured.id] = slot.captured }
        coEvery { repo.getById(any()) } answers { saved[firstArg()] }
        val tools = newProvider(repo).tools()
        fun args() = JSONObject().put("label", "KVM").put("host", "10.0.0.9").put("connectionType", "GLKVM")

        val created = tools.getValue("create_connection")
            .handle(args().put("glkvmMouseMode", "Relative")).structured!!
        val id = created.getString("id")
        assertEquals("RELATIVE", saved.getValue(id).glkvmMouseMode)
        assertEquals("relative", created.getString("glkvmMouseMode"))

        val update = tools.getValue("update_connection")
        update.handle(JSONObject().put("profileId", id).put("label", "Rack"))
        assertEquals("RELATIVE", saved.getValue(id).glkvmMouseMode)

        val auto = update.handle(JSONObject().put("profileId", id).put("glkvmMouseMode", "auto")).structured!!
        assertNull(saved.getValue(id).glkvmMouseMode)
        assertEquals("auto", auto.getString("glkvmMouseMode"))

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { update.handle(JSONObject().put("profileId", id).put("glkvmMouseMode", "sideways")) }
        }
        Unit
    }

    @Test
    fun `create_connection and update_connection manage OPENAI aiRoute and openaiSystemPrompt`() = runBlocking {
        val saved = LinkedHashMap<String, ConnectionProfile>()
        val repo = mockk<ConnectionRepository>(relaxed = true)
        val slot = slot<ConnectionProfile>()
        coEvery { repo.save(capture(slot)) } answers { saved[slot.captured.id] = slot.captured }
        coEvery { repo.getById(any()) } answers { saved[firstArg()] }
        coEvery { repo.getAll() } answers { saved.values.toList() }

        val sshCarrier = ConnectionProfile(
            id = "ssh-carrier-1",
            label = "msi-z790",
            host = "192.168.0.180",
            port = 22,
            username = "ian",
            connectionType = "SSH",
        )
        saved[sshCarrier.id] = sshCarrier
        val vncNonCarrier = ConnectionProfile(
            id = "vnc-1",
            label = "Desktop",
            host = "127.0.0.1",
            port = 5901,
            username = "",
            connectionType = "VNC",
        )
        saved[vncNonCarrier.id] = vncNonCarrier

        val tools = newProvider(repo).tools()
        val created = tools.getValue("create_connection").handle(
            JSONObject()
                .put("label", "Muse Glimmer")
                .put("connectionType", "OPENAI")
                .put("host", "127.0.0.1")
                .put("port", 8092)
                .put("openaiSystemPrompt", "  Be concise.  ")
                .put("aiRouteProfileId", sshCarrier.id),
        ).structured!!

        val id = created.getString("id")
        assertEquals("SSH", saved.getValue(id).aiRouteType)
        assertEquals(sshCarrier.id, saved.getValue(id).aiRouteProfileId)
        assertEquals("Be concise.", saved.getValue(id).openaiSystemPrompt)
        assertEquals("SSH", created.getString("aiRouteType"))
        assertEquals(sshCarrier.id, created.getString("aiRouteProfileId"))
        assertEquals("Be concise.", created.getString("systemPrompt"))

        val update = tools.getValue("update_connection")
        // Clear route and system prompt with empty strings
        val cleared = update.handle(
            JSONObject()
                .put("profileId", id)
                .put("aiRouteType", "NONE")
                .put("openaiSystemPrompt", ""),
        ).structured!!
        assertNull(saved.getValue(id).aiRouteType)
        assertNull(saved.getValue(id).aiRouteProfileId)
        assertNull(saved.getValue(id).openaiSystemPrompt)
        assertEquals(false, cleared.has("aiRouteType"))
        assertEquals(false, cleared.has("systemPrompt"))

        // Reject a non-SSH/RETICULUM profile as AI route carrier
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                update.handle(JSONObject().put("profileId", id).put("aiRouteProfileId", vncNonCarrier.id))
            }
        }
        Unit
    }
}
