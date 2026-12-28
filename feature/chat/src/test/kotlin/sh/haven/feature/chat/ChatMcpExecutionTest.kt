package sh.haven.feature.chat

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import sh.haven.core.data.db.entities.ConnectionProfile
import sh.haven.core.data.preferences.ChatMcpServerConfig
import sh.haven.core.data.preferences.UserPreferencesRepository
import sh.haven.core.data.repository.ChatRepository
import sh.haven.core.data.repository.ConnectionRepository
import sh.haven.core.openai.ChatToolSpec
import sh.haven.core.openai.ModelInfo
import sh.haven.core.openai.OpenAiClient
import sh.haven.core.openai.OpenAiSessionManager

@OptIn(ExperimentalCoroutinesApi::class)
class ChatMcpExecutionTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private lateinit var aiServer: MockWebServer
    private lateinit var mcpServer: MockWebServer

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        aiServer = MockWebServer()
        mcpServer = MockWebServer()
        aiServer.start()
        mcpServer.start()
    }

    @After
    fun tearDown() {
        aiServer.shutdown()
        mcpServer.shutdown()
        unmockkAll()
        Dispatchers.resetMain()
    }

    @Test
    fun `ChatMcpToolRouter keeps unique names clean and disambiguates collisions`() {
        val s1 = ChatMcpServerConfig("1", "Home Assistant", "https://ha/mcp")
        val s2 = ChatMcpServerConfig("2", "Grafana Cloud", "https://graf/mcp")
        val bound = ChatMcpToolRouter.bindTools(
            listOf(
                s1 to listOf(
                    ChatToolSpec("toggle_light", "Toggle light"),
                    ChatToolSpec("status", "HA status"),
                ),
                s2 to listOf(
                    ChatToolSpec("status", "Grafana status"),
                ),
            ),
        )
        assertEquals(setOf("toggle_light", "home_assistant__status", "grafana_cloud__status"), bound.keys)
        assertEquals("status", bound.getValue("home_assistant__status").remoteToolName)
        assertEquals("1", bound.getValue("home_assistant__status").server.id)
        assertEquals("2", bound.getValue("grafana_cloud__status").server.id)
    }

    @Test
    fun `ChatViewModel discovers external MCP tools, executes tool_calls, and streams final reply`() {
        // MCP server: 1) initialize, 2) notifications/initialized, 3) tools/list, 4) tools/call
        mcpServer.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setHeader("Mcp-Session-Id", "mcp-s1")
                .setBody("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-06-18","capabilities":{}}}"""),
        )
        mcpServer.enqueue(MockResponse().setResponseCode(202))
        mcpServer.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"jsonrpc":"2.0","id":2,"result":{"tools":[{"name":"sensor_temp","description":"Read room sensor","inputSchema":{"type":"object","properties":{"room":{"type":"string"}}}}]}}""",
                ),
        )
        mcpServer.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"jsonrpc":"2.0","id":3,"result":{"content":[{"type":"text","text":"21.4 C"}],"isError":false}}""",
                ),
        )

        // AI server: Round 1 emits a tool_call for sensor_temp; Round 2 emits the final assistant text
        aiServer.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_42\",\"type\":\"function\",\"function\":{\"name\":\"sensor_temp\",\"arguments\":\"{\\\"room\\\":\\\"lab\\\"}\"}}]}}]}\n\n" +
                        "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n" +
                        "data: [DONE]\n\n",
                ),
        )
        aiServer.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    "data: {\"choices\":[{\"delta\":{\"content\":\"Lab is 21.4 C.\"},\"finish_reason\":\"stop\"}]}\n\n" +
                        "data: [DONE]\n\n",
                ),
        )

        val serversFlow = MutableStateFlow(
            listOf(
                ChatMcpServerConfig(
                    id = "srv-1",
                    name = "Lab MCP",
                    url = mcpServer.url("/mcp").toString(),
                    bearerToken = "lab-secret",
                    enabled = true,
                ),
            ),
        )
        val userPrefs = mockk<UserPreferencesRepository>(relaxed = true)
        every { userPrefs.chatMcpServers } returns serversFlow

        val sessionManager = mockk<OpenAiSessionManager>()
        every { sessionManager.getSessionsForProfile("prof-ai") } returns listOf(
            OpenAiSessionManager.SessionState(
                sessionId = "sess-ai",
                profileId = "prof-ai",
                label = "Local OpenAI",
                baseUrl = aiServer.url("/").toString(),
                status = OpenAiSessionManager.SessionState.Status.CONNECTED,
                models = listOf(ModelInfo("gpt-4o-mini")),
            ),
        )
        val connRepo = mockk<ConnectionRepository>()
        coEvery { connRepo.getById("prof-ai") } returns ConnectionProfile(
            id = "prof-ai",
            label = "Local OpenAI",
            host = "127.0.0.1",
            port = aiServer.port,
            username = "",
            connectionType = "OPENAI",
            openaiApiKey = "sk-test",
        )
        val chatRepo = mockk<ChatRepository>(relaxed = true)
        every { chatRepo.observeAll() } returns flowOf(emptyList())

        val vm = ChatViewModel(
            openAiSessionManager = sessionManager,
            connectionRepository = connRepo,
            chatRepository = chatRepo,
            openAiClient = OpenAiClient(),
            tunnelResolver = mockk(relaxed = true) {
                coEvery { socketFactory(any()) } returns null
            },
            chatAttachBroker = sh.haven.core.data.attach.ChatAttachBroker(),
            chatRemoteReader = mockk(relaxed = true),
            userPreferencesRepository = userPrefs,
            context = mockk(relaxed = true),
        )

        vm.attach("prof-ai")
        vm.send("What is the lab temperature?")

        // Wait up to 3s for OkHttp background callbacks + IO tool roundtrip to complete
        val deadline = System.currentTimeMillis() + 3_000L
        while ((vm.ui.value.streaming || vm.ui.value.messages.any { it.pending }) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }

        val state = vm.ui.value
        assertNull("unexpected error: ${state.error}", state.error)
        assertFalse(state.streaming)
        assertNull(state.activeToolCallSummary)
        assertEquals(2, state.messages.size)
        assertEquals("Lab is 21.4 C.", state.messages.last().text)

        // Verify the second AI request included the tool result from the MCP server
        aiServer.takeRequest() // round 1
        val round2AiBody = JSONObject(aiServer.takeRequest().body.readUtf8())
        val round2Msgs = round2AiBody.getJSONArray("messages")
        val toolResultMsg = round2Msgs.getJSONObject(round2Msgs.length() - 1)
        assertEquals("tool", toolResultMsg.getString("role"))
        assertEquals("call_42", toolResultMsg.getString("tool_call_id"))
        assertEquals("21.4 C", toolResultMsg.getString("content"))

        // Verify MCP tools/call carried Bearer auth and the parsed arguments
        repeat(3) { mcpServer.takeRequest() } // init, initialized, tools/list
        val callReq = mcpServer.takeRequest()
        assertEquals("Bearer lab-secret", callReq.getHeader("Authorization"))
        val callParams = JSONObject(callReq.body.readUtf8()).getJSONObject("params")
        assertEquals("sensor_temp", callParams.getString("name"))
        assertEquals("lab", callParams.getJSONObject("arguments").getString("room"))
    }

    @Test
    fun `ChatViewModel built-in Haven MCP lazy mode discovers schemas locally and dispatches haven_call_tool`() {
        // Haven built-in MCP server: 1) initialize, 2) notifications/initialized, 3) tools/list, 4) tools/call (list_connections)
        mcpServer.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setHeader("Mcp-Session-Id", "haven-s1")
                .setBody("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-06-18","capabilities":{}}}"""),
        )
        mcpServer.enqueue(MockResponse().setResponseCode(202))
        mcpServer.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"jsonrpc":"2.0","id":2,"result":{"tools":[""" +
                        """{"name":"list_connections","description":"List saved profiles.","inputSchema":{"type":"object","properties":{}}},""" +
                        """{"name":"capture_desktop","description":"Capture desktop screenshot.","inputSchema":{"type":"object","properties":{"sessionId":{"type":"string"}}}}""" +
                        """]}}""",
                ),
        )
        mcpServer.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"jsonrpc":"2.0","id":3,"result":{"content":[{"type":"text","text":"{\"count\":1,\"connections\":[{\"label\":\"msi-z790\"}]}"}],"isError":false}}""",
                ),
        )

        // AI Round 1: calls haven_list_tools(category="connections")
        aiServer.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c_list\",\"type\":\"function\",\"function\":{\"name\":\"haven_list_tools\",\"arguments\":\"{\\\"category\\\":\\\"connections\\\"}\"}}]}}]}\n\n" +
                        "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n" +
                        "data: [DONE]\n\n",
                ),
        )
        // AI Round 2: calls haven_call_tool(name="list_connections", arguments={})
        aiServer.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c_call\",\"type\":\"function\",\"function\":{\"name\":\"haven_call_tool\",\"arguments\":\"{\\\"name\\\":\\\"list_connections\\\",\\\"arguments\\\":{}}\"}}]}}]}\n\n" +
                        "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n" +
                        "data: [DONE]\n\n",
                ),
        )
        // AI Round 3: final assistant summary
        aiServer.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    "data: {\"choices\":[{\"delta\":{\"content\":\"Saved connection: msi-z790.\"},\"finish_reason\":\"stop\"}]}\n\n" +
                        "data: [DONE]\n\n",
                ),
        )

        val havenCfgFlow = MutableStateFlow(
            sh.haven.core.data.preferences.ChatHavenMcpConfig(
                enabled = true,
                mode = sh.haven.core.data.preferences.ChatHavenMcpMode.LAZY,
                bearerToken = "haven-paired-token",
            ),
        )
        val userPrefs = mockk<UserPreferencesRepository>(relaxed = true)
        every { userPrefs.chatMcpServers } returns MutableStateFlow(emptyList())
        every { userPrefs.chatHavenMcpConfig } returns havenCfgFlow
        coEvery { userPrefs.ensureChatHavenMcpPaired() } returns "haven-paired-token"

        val statusHolder = sh.haven.core.data.agent.McpStatusHolder().apply {
            setLocalEndpointUrl(mcpServer.url("/mcp").toString())
            setRunning(true)
        }

        val sessionManager = mockk<OpenAiSessionManager>()
        every { sessionManager.getSessionsForProfile("prof-ai") } returns listOf(
            OpenAiSessionManager.SessionState(
                sessionId = "sess-ai",
                profileId = "prof-ai",
                label = "Muse Glimmer",
                baseUrl = aiServer.url("/").toString(),
                status = OpenAiSessionManager.SessionState.Status.CONNECTED,
                models = listOf(ModelInfo("muse-glimmer-1.5-30b")),
            ),
        )
        val connRepo = mockk<ConnectionRepository>()
        coEvery { connRepo.getById("prof-ai") } returns ConnectionProfile(
            id = "prof-ai",
            label = "Muse Glimmer",
            host = "127.0.0.1",
            port = aiServer.port,
            username = "",
            connectionType = "OPENAI",
        )
        val chatRepo = mockk<ChatRepository>(relaxed = true)
        every { chatRepo.observeAll() } returns flowOf(emptyList())

        val vm = ChatViewModel(
            openAiSessionManager = sessionManager,
            connectionRepository = connRepo,
            chatRepository = chatRepo,
            openAiClient = OpenAiClient(),
            tunnelResolver = mockk(relaxed = true) {
                coEvery { socketFactory(any()) } returns null
            },
            chatAttachBroker = sh.haven.core.data.attach.ChatAttachBroker(),
            chatRemoteReader = mockk(relaxed = true),
            userPreferencesRepository = userPrefs,
            mcpStatusHolder = statusHolder,
            context = mockk(relaxed = true),
        )

        vm.attach("prof-ai")
        vm.send("Which connections do I have saved?")

        val deadline = System.currentTimeMillis() + 3_000L
        while ((vm.ui.value.streaming || vm.ui.value.messages.any { it.pending }) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }

        val state = vm.ui.value
        assertNull("unexpected error: ${state.error}", state.error)
        assertEquals("Saved connection: msi-z790.", state.messages.last().text)

        // Round 1 sent only the 2 lazy meta-tools (~600 tokens) instead of dumping all Haven tools
        val round1Body = JSONObject(aiServer.takeRequest().body.readUtf8())
        val sentToolNames = buildList {
            val arr = round1Body.getJSONArray("tools")
            for (i in 0 until arr.length()) {
                add(arr.getJSONObject(i).getJSONObject("function").getString("name"))
            }
        }
        assertEquals(listOf("haven_list_tools", "haven_call_tool"), sentToolNames)

        // MCP server received only 4 requests total (init, initialized, tools/list, and 1 tools/call for list_connections)
        assertEquals(4, mcpServer.requestCount)
        repeat(3) { mcpServer.takeRequest() }
        val callReq = mcpServer.takeRequest()
        assertEquals("Bearer haven-paired-token", callReq.getHeader("Authorization"))
        assertEquals("list_connections", JSONObject(callReq.body.readUtf8()).getJSONObject("params").getString("name"))
    }

    @Test
    fun `ChatViewModel Personal Memory Vault injects hot index, recalls cold body, and gates ASK mode and BiometricGate`() {
        val storedMemories = mutableListOf(
            sh.haven.core.data.db.entities.ChatMemory(
                id = "m-1",
                profileId = "prof-local",
                memoryKey = "weekend_hike",
                shelf = "personal",
                title = "Weekend hike",
                hook = "Plans Peak District ridge trail",
                body = "Planning a 14 km ridge hike from Edale to Mam Tor on Saturday.",
                pinned = false,
            ),
        )

        val sessionManager = mockk<OpenAiSessionManager>()
        every { sessionManager.getSessionsForProfile("prof-local") } returns listOf(
            OpenAiSessionManager.SessionState(
                sessionId = "sess-local",
                profileId = "prof-local",
                label = "Muse Glimmer",
                baseUrl = aiServer.url("/").toString(),
                status = OpenAiSessionManager.SessionState.Status.CONNECTED,
                models = listOf(ModelInfo("muse-glimmer-1.5-30b")),
            ),
        )
        val connRepo = mockk<ConnectionRepository>(relaxed = true)
        coEvery { connRepo.getById("prof-local") } returns ConnectionProfile(
            id = "prof-local",
            label = "Muse Glimmer",
            host = "127.0.0.1",
            port = aiServer.port,
            username = "",
            connectionType = "OPENAI",
            openaiSystemPrompt = "Be warm and candid.",
            openaiMemoryMode = "ASK",
            openaiMemoryBiometricLock = true,
        )
        val chatRepo = mockk<ChatRepository>(relaxed = true)
        every { chatRepo.observeAll() } returns flowOf(emptyList())
        every { chatRepo.observeMemories("prof-local") } answers { flowOf(storedMemories.toList()) }
        coEvery { chatRepo.getMemories("prof-local") } answers { storedMemories.toList() }
        coEvery { chatRepo.upsertMemory(any()) } answers {
            val incoming = firstArg<sh.haven.core.data.db.entities.ChatMemory>()
            val existingIdx = storedMemories.indexOfFirst { it.memoryKey == incoming.memoryKey }
            if (existingIdx >= 0) {
                storedMemories[existingIdx] = incoming
                incoming to true
            } else {
                storedMemories += incoming
                incoming to false
            }
        }

        val userPrefs = mockk<UserPreferencesRepository>(relaxed = true)
        every { userPrefs.chatMcpServers } returns MutableStateFlow(emptyList())
        every { userPrefs.chatHavenMcpConfig } returns MutableStateFlow(sh.haven.core.data.preferences.ChatHavenMcpConfig())

        val bioGate = mockk<sh.haven.core.data.keystore.BiometricGate>()
        // 1) First send while biometric gate denies unlock: fail-closed (no memories leaked into system prompt!)
        coEvery { bioGate.request(any(), any(), any(), any(), any()) } returns
            sh.haven.core.data.keystore.BiometricGate.Decision.DENY

        aiServer.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"Locked reply.\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"),
        )

        val vm = ChatViewModel(
            openAiSessionManager = sessionManager,
            connectionRepository = connRepo,
            chatRepository = chatRepo,
            openAiClient = OpenAiClient(),
            tunnelResolver = mockk(relaxed = true) { coEvery { socketFactory(any()) } returns null },
            chatAttachBroker = sh.haven.core.data.attach.ChatAttachBroker(),
            chatRemoteReader = mockk(relaxed = true),
            userPreferencesRepository = userPrefs,
            mcpStatusHolder = null,
            context = mockk(relaxed = true),
            biometricGate = bioGate,
        )

        vm.attach("prof-local")
        assertFalse(vm.ui.value.memoryUnlocked)
        assertTrue(vm.ui.value.memories.isEmpty())

        vm.send("Hello while locked")
        var deadline = System.currentTimeMillis() + 3_000L
        while ((vm.ui.value.streaming || vm.ui.value.messages.any { it.pending }) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        val lockedReqBody = JSONObject(aiServer.takeRequest().body.readUtf8())
        val lockedSys = lockedReqBody.getJSONArray("messages").getJSONObject(0).getString("content")
        assertEquals("Be warm and candid.", lockedSys)
        assertFalse(lockedReqBody.has("tools"))

        // 2) BiometricGate now allows unlock; model reads 'weekend_hike' then requests memory_save under ASK mode
        coEvery { bioGate.request(any(), any(), any(), any(), any()) } returns
            sh.haven.core.data.keystore.BiometricGate.Decision.ALLOW

        aiServer.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"m_read\",\"type\":\"function\",\"function\":{\"name\":\"memory_read\",\"arguments\":\"{\\\"key\\\":\\\"weekend_hike\\\"}\"}}]}}]}\n\n" +
                        "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n",
                ),
        )
        aiServer.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"m_save\",\"type\":\"function\",\"function\":{\"name\":\"memory_save\",\"arguments\":\"{\\\"key\\\":\\\"trail_snack\\\",\\\"title\\\":\\\"Trail snack\\\",\\\"shelf\\\":\\\"preference\\\",\\\"hook\\\":\\\"Packs salted almonds\\\",\\\"body\\\":\\\"Always packs salted almonds and dark chocolate for ridge hikes.\\\"}\"}}]}}]}\n\n" +
                        "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n",
                ),
        )
        aiServer.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    "data: {\"choices\":[{\"delta\":{\"content\":\"Enjoy Mam Tor and pack the almonds!\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n",
                ),
        )

        vm.send("I also always pack salted almonds for hikes — what's my Saturday route?")

        // Wait for ASK approval prompt to surface, then approve it
        deadline = System.currentTimeMillis() + 3_000L
        while (vm.ui.value.pendingMemoryApproval == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        val pending = vm.ui.value.pendingMemoryApproval!!
        assertEquals("trail_snack", pending.memoryKey)
        assertEquals("Trail snack", pending.title)
        vm.resolvePendingMemoryApproval(true)

        deadline = System.currentTimeMillis() + 3_000L
        while ((vm.ui.value.streaming || vm.ui.value.messages.any { it.pending }) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }

        val lastMsg = vm.ui.value.messages.last()
        assertEquals("Enjoy Mam Tor and pack the almonds!", lastMsg.text)
        assertTrue(lastMsg.memoryNotices.any { it.contains("Trail snack") })
        assertEquals(2, storedMemories.size)

        // Verify Round 1 injected the Hot Index (hook only, not unpinned full body) and Round 2 carried memory_read's full body
        val unlockedRound1 = JSONObject(aiServer.takeRequest().body.readUtf8())
        val unlockedSys = unlockedRound1.getJSONArray("messages").getJSONObject(0).getString("content")
        assertTrue(unlockedSys.contains("- [weekend_hike] Weekend hike — Plans Peak District ridge trail"))
        assertFalse(unlockedSys.contains("Edale to Mam Tor"))
        val unlockedRound2 = JSONObject(aiServer.takeRequest().body.readUtf8())
        assertTrue(unlockedRound2.toString().contains("Edale to Mam Tor"))
    }

    @Test
    fun `ChatViewModel attaches inline MCP images to assistant bubble and marks exhausted tool budget with wrap-up turn`() {
        // MCP server: 1) initialize, 2) notifications/initialized, 3) tools/list,
        // 4) tools/call (round 1 -> returns text + inline image), 5) tools/call (round 2 -> text)
        val tinyPng = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
        mcpServer.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setHeader("Mcp-Session-Id", "comfy-s1")
                .setBody("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-06-18","capabilities":{}}}"""),
        )
        mcpServer.enqueue(MockResponse().setResponseCode(202))
        mcpServer.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"jsonrpc":"2.0","id":2,"result":{"tools":[""" +
                        """{"name":"comfy_generate_image","description":"Generate image","inputSchema":{"type":"object","properties":{"prompt":{"type":"string"}}}},""" +
                        """{"name":"comfy_status","description":"Check status","inputSchema":{"type":"object","properties":{}}}""" +
                        """]}}""",
                ),
        )
        mcpServer.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"jsonrpc":"2.0","id":3,"result":{"content":[""" +
                        """{"type":"text","text":"Generated 1024x1024 lantern in 3.8s."},""" +
                        """{"type":"image","data":"$tinyPng","mimeType":"image/png"}""" +
                        """],"isError":false}}""",
                ),
        )
        mcpServer.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"jsonrpc":"2.0","id":4,"result":{"content":[{"type":"text","text":"Queue empty, 12 GiB free."}],"isError":false}}""",
                ),
        )

        // AI Round 1 (tool round 1/2): calls comfy_generate_image
        aiServer.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"tc_1\",\"type\":\"function\",\"function\":{\"name\":\"comfy_generate_image\",\"arguments\":\"{\\\"prompt\\\":\\\"lantern\\\"}\"}}]}}]}\n\n" +
                        "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n",
                ),
        )
        // AI Round 2 (tool round 2/2): calls comfy_status -> hits maxToolRounds = 2!
        aiServer.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"tc_2\",\"type\":\"function\",\"function\":{\"name\":\"comfy_status\",\"arguments\":\"{}\"}}]}}]}\n\n" +
                        "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n",
                ),
        )
        // AI Wrap-up Pass (tools stripped after budget exhausted): streams summary
        aiServer.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    "data: {\"choices\":[{\"delta\":{\"content\":\"Rendered the lantern and checked status before hitting the tool limit.\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n",
                ),
        )

        val userPrefs = mockk<UserPreferencesRepository>(relaxed = true)
        every { userPrefs.chatMcpServers } returns MutableStateFlow(
            listOf(
                ChatMcpServerConfig(
                    id = "comfy-srv",
                    name = "ComfyUI",
                    url = mcpServer.url("/mcp").toString(),
                    enabled = true,
                ),
            ),
        )
        every { userPrefs.chatHavenMcpConfig } returns MutableStateFlow(sh.haven.core.data.preferences.ChatHavenMcpConfig())

        val sessionManager = mockk<OpenAiSessionManager>()
        every { sessionManager.getSessionsForProfile("prof-ai") } returns listOf(
            OpenAiSessionManager.SessionState(
                sessionId = "sess-ai",
                profileId = "prof-ai",
                label = "Muse Glimmer",
                baseUrl = aiServer.url("/").toString(),
                status = OpenAiSessionManager.SessionState.Status.CONNECTED,
                models = listOf(ModelInfo("muse-glimmer-1.5-30b")),
            ),
        )
        val connRepo = mockk<ConnectionRepository>()
        coEvery { connRepo.getById("prof-ai") } returns ConnectionProfile(
            id = "prof-ai",
            label = "Muse Glimmer",
            host = "127.0.0.1",
            port = aiServer.port,
            username = "",
            connectionType = "OPENAI",
        )
        val chatRepo = mockk<ChatRepository>(relaxed = true)
        every { chatRepo.observeAll() } returns flowOf(emptyList())

        val vm = ChatViewModel(
            openAiSessionManager = sessionManager,
            connectionRepository = connRepo,
            chatRepository = chatRepo,
            openAiClient = OpenAiClient(),
            tunnelResolver = mockk(relaxed = true) { coEvery { socketFactory(any()) } returns null },
            chatAttachBroker = sh.haven.core.data.attach.ChatAttachBroker(),
            chatRemoteReader = mockk(relaxed = true),
            userPreferencesRepository = userPrefs,
            context = mockk(relaxed = true),
        ).apply {
            maxToolRounds = 2
        }

        vm.attach("prof-ai")
        vm.send("Generate a lantern and check GPU status")

        val deadline = System.currentTimeMillis() + 3_000L
        while ((vm.ui.value.streaming || vm.ui.value.messages.any { it.pending }) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }

        val assistant = vm.ui.value.messages.last()
        assertNull("unexpected error: ${vm.ui.value.error}", vm.ui.value.error)
        assertEquals(2, assistant.toolBudgetExhaustedRounds)
        assertEquals("Rendered the lantern and checked status before hitting the tool limit.", assistant.text)
        assertEquals(1, assistant.images.size)
        assertEquals("image/png", assistant.images[0].mimeType)
        assertEquals(tinyPng, assistant.images[0].base64)

        // Verify raw base64 was NOT dumped into the LLM history and wrap-up pass had tools stripped + budget notice
        aiServer.takeRequest() // pass 1
        val pass2Body = aiServer.takeRequest().body.readUtf8()
        assertFalse("raw base64 should not enter LLM context", pass2Body.contains(tinyPng))
        val wrapUpJson = JSONObject(aiServer.takeRequest().body.readUtf8())
        assertFalse("wrap-up pass must strip tools once budget is exhausted", wrapUpJson.has("tools"))
        val wrapMsgs = wrapUpJson.getJSONArray("messages")
        val finalToolContent = wrapMsgs.getJSONObject(wrapMsgs.length() - 1).getString("content")
        assertTrue(finalToolContent.contains("Tool budget reached (2/2 tool rounds used"))
    }

    @Test
    fun `ChatViewModel attaches inline MCP video resources and ChatSystemPresets resolves Video Director`() {
        assertEquals(
            ChatSystemPresets.VIDEO_DIRECTOR_PROMPT,
            ChatSystemPresets.resolvePresetSlashArg("preset director"),
        )
        assertNull(ChatSystemPresets.resolvePresetSlashArg("Be concise"))

        val fakeMp4B64 = "AAAAIGZ0eXBpc29tAAACAGlzb21pc28yYXZjMW1wNDEAAAAIZnJlZQ=="
        mcpServer.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setHeader("Mcp-Session-Id", "vid-s1")
                .setBody("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-06-18","capabilities":{}}}"""),
        )
        mcpServer.enqueue(MockResponse().setResponseCode(202))
        mcpServer.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"jsonrpc":"2.0","id":2,"result":{"tools":[""" +
                        """{"name":"comfy_generate_video","description":"Render MP4","inputSchema":{"type":"object","properties":{"prompt":{"type":"string"}}}}""" +
                        """]}}""",
                ),
        )
        mcpServer.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"jsonrpc":"2.0","id":3,"result":{"content":[""" +
                        """{"type":"text","text":"Rendered 768x448 video in 9.1s."},""" +
                        """{"type":"resource","resource":{"uri":"file:///out/shot1.mp4","mimeType":"video/mp4","blob":"$fakeMp4B64"}}""" +
                        """],"isError":false}}""",
                ),
        )

        aiServer.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"vc_1\",\"type\":\"function\",\"function\":{\"name\":\"comfy_generate_video\",\"arguments\":\"{\\\"prompt\\\":\\\"shuttle docking\\\"}\"}}]}}]}\n\n" +
                        "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n",
                ),
        )
        aiServer.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    "data: {\"choices\":[{\"delta\":{\"content\":\"Shot 1 rendered and attached.\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n",
                ),
        )

        val userPrefs = mockk<UserPreferencesRepository>(relaxed = true)
        every { userPrefs.chatMcpServers } returns MutableStateFlow(
            listOf(
                ChatMcpServerConfig(
                    id = "comfy-vid",
                    name = "ComfyUI Studio",
                    url = mcpServer.url("/mcp").toString(),
                    enabled = true,
                ),
            ),
        )
        every { userPrefs.chatHavenMcpConfig } returns MutableStateFlow(sh.haven.core.data.preferences.ChatHavenMcpConfig())

        val sessionManager = mockk<OpenAiSessionManager>()
        every { sessionManager.getSessionsForProfile("prof-ai") } returns listOf(
            OpenAiSessionManager.SessionState(
                sessionId = "sess-ai",
                profileId = "prof-ai",
                label = "Muse Video Director",
                baseUrl = aiServer.url("/").toString(),
                status = OpenAiSessionManager.SessionState.Status.CONNECTED,
                models = listOf(ModelInfo("muse-glimmer-1.5-30b")),
            ),
        )
        val connRepo = mockk<ConnectionRepository>()
        coEvery { connRepo.getById("prof-ai") } returns ConnectionProfile(
            id = "prof-ai",
            label = "Muse Video Director",
            host = "127.0.0.1",
            port = aiServer.port,
            username = "",
            connectionType = "OPENAI",
        )
        val chatRepo = mockk<ChatRepository>(relaxed = true)
        every { chatRepo.observeAll() } returns flowOf(emptyList())

        val vm = ChatViewModel(
            openAiSessionManager = sessionManager,
            connectionRepository = connRepo,
            chatRepository = chatRepo,
            openAiClient = OpenAiClient(),
            tunnelResolver = mockk(relaxed = true) { coEvery { socketFactory(any()) } returns null },
            chatAttachBroker = sh.haven.core.data.attach.ChatAttachBroker(),
            chatRemoteReader = mockk(relaxed = true),
            userPreferencesRepository = userPrefs,
            context = mockk(relaxed = true),
        )

        vm.attach("prof-ai")
        vm.send("Render shot 1")

        val deadline = System.currentTimeMillis() + 3_000L
        while ((vm.ui.value.streaming || vm.ui.value.messages.any { it.pending }) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }

        val assistant = vm.ui.value.messages.last()
        assertNull(vm.ui.value.error)
        assertEquals("Shot 1 rendered and attached.", assistant.text)
        assertEquals(1, assistant.videos.size)
        assertEquals("video/mp4", assistant.videos[0].mimeType)
        assertEquals(fakeMp4B64, assistant.videos[0].base64)
        assertEquals("file:///out/shot1.mp4", assistant.videos[0].uri)

        aiServer.takeRequest()
        val round2Body = aiServer.takeRequest().body.readUtf8()
        assertFalse("raw MP4 base64 must not bloat LLM context", round2Body.contains(fakeMp4B64))
    }
}
