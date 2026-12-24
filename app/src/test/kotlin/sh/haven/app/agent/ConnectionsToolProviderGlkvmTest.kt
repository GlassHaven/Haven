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
}
