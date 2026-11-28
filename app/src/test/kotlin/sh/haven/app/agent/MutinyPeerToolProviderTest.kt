package sh.haven.app.agent

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import sh.haven.core.data.agent.PairedMutinyPeer
import sh.haven.core.data.agent.PairedMutinyPeerRepository
import sh.haven.core.mcp.McpError
import sh.haven.core.ssh.SessionManager
import sh.haven.core.ssh.SshSessionManager
import sh.haven.core.tunnel.mutiny.MutinyMuxSession
import sh.haven.core.tunnel.mutiny.MutinyPeerClient
import sh.haven.core.tunnel.mutiny.MutinySessionTree
import sh.haven.core.tunnel.mutiny.MutinyWorkspacePane
import java.io.File

class MutinyPeerToolProviderTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun testRepo(): PairedMutinyPeerRepository {
        val file = File(tmp.root, "mutiny-peers.json")
        return PairedMutinyPeerRepository(
            storageFileProvider = { file },
            protector = object : PairedMutinyPeerRepository.StringProtector {
                override fun encrypt(plaintext: String): String = "enc:$plaintext"
                override fun decrypt(ciphertext: String): String? = ciphertext.removePrefix("enc:")
            },
        )
    }

    private suspend fun callStructured(handler: ToolHandler, args: JSONObject): JSONObject =
        (handler.handle(args) as ToolResult.Structured).structured

    @Test
    fun `pair list and revoke mutiny peers redact bearer tokens`() = runBlocking {
        val repo = testRepo()
        val client = mockk<MutinyPeerClient>()
        val sshMgr = mockk<SshSessionManager>(relaxed = true)
        val provider = MutinyPeerToolProvider(repo, client, sshMgr)
        val tools = provider.tools()

        val enrolled = PairedMutinyPeer(
            id = "peer-1",
            label = "Workstation",
            url = "http://100.64.0.10:18740/mcp",
            bearerToken = "mty_super_secret_token_value",
            tunnelConfigId = "tun-ts",
            defaultSshProfileId = "ssh-work",
            remoteVersion = "1.0.0",
        )
        coEvery {
            client.pairPeer(
                label = "Workstation",
                url = "http://100.64.0.10:18740/mcp",
                tunnelConfigId = "tun-ts",
                defaultSshProfileId = "ssh-work",
                preSharedToken = null,
                clientName = any(),
                clientVersion = any(),
            )
        } coAnswers {
            repo.upsert(enrolled)
            enrolled
        }

        val pairOut = callStructured(
            tools.getValue("pair_mutiny_peer"),
            JSONObject()
                .put("label", "Workstation")
                .put("url", "http://100.64.0.10:18740/mcp")
                .put("tunnelId", "tun-ts")
                .put("defaultSshProfileId", "ssh-work"),
        )
        assertFalse("bearer token must never appear in pair response", pairOut.toString().contains("mty_super_secret"))
        assertEquals("Workstation", pairOut.getJSONObject("peer").getString("label"))

        val listOut = callStructured(tools.getValue("list_mutiny_peers"), JSONObject())
        assertEquals(1, listOut.getInt("count"))
        assertFalse("bearer token must never appear in list_mutiny_peers", listOut.toString().contains("mty_super_secret"))
        assertEquals("tun-ts", listOut.getJSONArray("peers").getJSONObject(0).getString("tunnelConfigId"))

        val revokeOut = callStructured(
            tools.getValue("revoke_mutiny_peer"),
            JSONObject().put("peer", "Workstation"),
        )
        assertTrue(revokeOut.getBoolean("revoked"))
        assertEquals(0, repo.getAll().size)
    }

    @Test
    fun `get_mutiny_session_tree handoff and present_to_mutiny dispatch and validate args`() = runBlocking {
        val repo = testRepo()
        val peer = PairedMutinyPeer(
            id = "peer-1",
            label = "Studio",
            url = "http://[200:dead:beef::1]:18740/mcp",
            bearerToken = "mty_tok",
        )
        repo.upsert(peer)

        val client = mockk<MutinyPeerClient>()
        val sshMgr = mockk<SshSessionManager>(relaxed = true)
        val sshSession = mockk<SshSessionManager.SessionState>(relaxed = true)
        every { sshSession.chosenSessionName } returns "dev-main"
        every { sshSession.sessionManager } returns SessionManager.ZELLIJ
        every { sshMgr.getSession("sid-42") } returns sshSession

        coEvery { client.getSessionTree("Studio", true) } returns MutinySessionTree(
            peer = peer,
            muxSessions = listOf(
                MutinyMuxSession(
                    id = "tmux::dev",
                    name = "dev",
                    muxKind = "tmux",
                    host = null,
                    subtitle = "workstation",
                    attached = true,
                    busy = false,
                    attention = false,
                    exited = false,
                ),
            ),
            panes = listOf(
                MutinyWorkspacePane(
                    windowId = 1L,
                    tabId = 2L,
                    tabTitle = "dev",
                    paneId = 9L,
                    title = "zsh",
                    cwd = "/home/ian/Code/mutiny",
                ),
            ),
            scannedAtMs = 123456L,
        )
        coEvery {
            client.openSession(
                peerIdOrLabel = "",
                name = "dev-main",
                kind = "zellij",
                host = null,
                mode = "split-right",
            )
        } returns JSONObject().put("status", "ok").put("pane", 12)
        coEvery {
            client.presentNotice("", "Check https://haven.sh", 9L)
        } returns JSONObject().put("status", "ok")
        coEvery {
            client.presentMedia("", "/tmp/diagram.png", null)
        } returns JSONObject().put("status", "ok").put("image_id", 1)

        val provider = MutinyPeerToolProvider(repo, client, sshMgr)
        val tools = provider.tools()

        val tree = callStructured(
            tools.getValue("get_mutiny_session_tree"),
            JSONObject().put("peer", "Studio").put("refresh", true),
        )
        assertEquals(1, tree.getJSONArray("muxSessions").length())
        assertEquals(1, tree.getJSONArray("panes").length())

        val handoff = callStructured(
            tools.getValue("handoff_session_to_mutiny"),
            JSONObject().put("havenSessionId", "sid-42").put("mode", "split-right"),
        )
        assertTrue(handoff.getBoolean("handedOff"))
        assertEquals("dev-main", handoff.getString("sessionName"))
        assertEquals("zellij", handoff.getString("kind"))

        val notice = callStructured(
            tools.getValue("present_to_mutiny"),
            JSONObject().put("pane", 9).put("message", "Check https://haven.sh"),
        )
        assertEquals("notice", notice.getString("presented"))

        val media = callStructured(
            tools.getValue("present_to_mutiny"),
            JSONObject().put("remotePath", "/tmp/diagram.png"),
        )
        assertEquals("media", media.getString("presented"))

        val badPresent = runCatching {
            callStructured(tools.getValue("present_to_mutiny"), JSONObject())
        }.exceptionOrNull() as McpError
        assertEquals(-32602, badPresent.code)
    }
}
