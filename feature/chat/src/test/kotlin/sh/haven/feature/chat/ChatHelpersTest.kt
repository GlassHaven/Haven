package sh.haven.feature.chat

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import sh.haven.core.data.db.entities.ChatConversation
import sh.haven.core.data.db.entities.ChatMessage as SavedChatMessage
import sh.haven.core.data.repository.ChatRepository
import sh.haven.core.openai.AiProtocol
import sh.haven.core.openai.ModelInfo
import sh.haven.core.openai.OpenAiSessionManager

@OptIn(ExperimentalCoroutinesApi::class)
class ChatHelpersTest {

    private val dispatcher = UnconfinedTestDispatcher()

    @Before
    fun setup() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun teardown() {
        unmockkAll()
        Dispatchers.resetMain()
    }

    @Test
    fun `flavour toggle adds switches and removes suffixes while preserving Ollama tags`() {
        val model = "deepseek/deepseek-chat"
        val free = ChatModelFlavours.toggleFlavour(model, ":free")
        assertEquals("deepseek/deepseek-chat:free", free)
        assertEquals(":free", ChatModelFlavours.activeFlavour(free))

        val batch = ChatModelFlavours.toggleFlavour(free, ":batch")
        assertEquals("deepseek/deepseek-chat:batch", batch)
        assertEquals(":batch", ChatModelFlavours.activeFlavour(batch))

        val stripped = ChatModelFlavours.toggleFlavour(batch, ":batch")
        assertEquals("deepseek/deepseek-chat", stripped)
        assertNull(ChatModelFlavours.activeFlavour(stripped))

        // Local Ollama tag like :7b must not be stripped as a routing flavour
        val ollama = "llama3.2:7b"
        assertNull(ChatModelFlavours.activeFlavour(ollama))
        val ollamaFree = ChatModelFlavours.toggleFlavour(ollama, ":free")
        assertEquals("llama3.2:7b:free", ollamaFree)
        assertEquals("llama3.2:7b", ChatModelFlavours.toggleFlavour(ollamaFree, ":free"))
    }

    @Test
    fun `supportsFlavours hides chips on local and non-OpenRouter endpoints unless explicitly active`() {
        // Local Basalt / llama-server over SSH port forward
        assertFalse(
            ChatModelFlavours.supportsFlavours(
                baseUrl = "http://127.0.0.1:8092",
                protocol = AiProtocol.OPENAI,
                models = listOf(ModelInfo("muse-glimmer-1.5-30b")),
                selectedModel = "muse-glimmer-1.5-30b",
            ),
        )
        // Local Ollama tags (:27b, :latest) are not routing flavours
        assertFalse(
            ChatModelFlavours.supportsFlavours(
                baseUrl = "http://127.0.0.1:11434",
                protocol = AiProtocol.OLLAMA,
                models = listOf(ModelInfo("qwen3.6:27b"), ModelInfo("glm-ocr:latest")),
                selectedModel = "qwen3.6:27b",
            ),
        )
        // Direct non-OpenRouter provider
        assertFalse(
            ChatModelFlavours.supportsFlavours(
                baseUrl = "https://api.nexos.ai",
                protocol = AiProtocol.OPENAI,
                models = listOf(ModelInfo("gpt-4o")),
                selectedModel = "gpt-4o",
            ),
        )
        // Non-OPENAI wire protocol even if URL mentions openrouter
        assertFalse(
            ChatModelFlavours.supportsFlavours(
                baseUrl = "https://openrouter.ai/api",
                protocol = AiProtocol.ANTHROPIC,
                models = listOf(ModelInfo("claude-3-7-sonnet")),
                selectedModel = "claude-3-7-sonnet",
            ),
        )
        // OpenRouter direct URL
        assertTrue(
            ChatModelFlavours.supportsFlavours(
                baseUrl = "https://openrouter.ai/api/v1",
                protocol = AiProtocol.OPENAI,
                models = listOf(ModelInfo("openai/gpt-4o-mini")),
                selectedModel = "openai/gpt-4o-mini",
            ),
        )
        // Local proxy / aggregator whose /v1/models advertises routing-flavour IDs
        assertTrue(
            ChatModelFlavours.supportsFlavours(
                baseUrl = "http://127.0.0.1:8317",
                protocol = AiProtocol.OPENAI,
                models = listOf(ModelInfo("deepseek/deepseek-r1:free"), ModelInfo("openai/gpt-4o")),
                selectedModel = "openai/gpt-4o",
            ),
        )
        // Manual `/model :online` override on a local endpoint exposes chips so user can untoggle
        assertTrue(
            ChatModelFlavours.supportsFlavours(
                baseUrl = "http://127.0.0.1:8092",
                protocol = AiProtocol.OPENAI,
                models = listOf(ModelInfo("muse-glimmer-1.5-30b")),
                selectedModel = "muse-glimmer-1.5-30b:online",
            ),
        )
    }

    @Test
    fun `filterModels matches substring case-insensitively and strips flavour suffix from query`() {
        val models = listOf(
            ModelInfo("openai/gpt-4o-mini"),
            ModelInfo("deepseek/deepseek-r1"),
            ModelInfo("anthropic/claude-3.7-sonnet"),
        )
        assertEquals(3, ChatModelFlavours.filterModels(models, "  ").size)
        assertEquals(
            listOf("deepseek/deepseek-r1"),
            ChatModelFlavours.filterModels(models, "DEEPSEEK").map { it.id },
        )
        assertEquals(
            listOf("deepseek/deepseek-r1"),
            ChatModelFlavours.filterModels(models, "deepseek:free").map { it.id },
        )
    }

    @Test
    fun `slash commands suggest and parse composer commands`() {
        assertEquals(10, ChatSlashCommands.suggestionsFor("/").size)
        assertEquals(
            listOf("/memory"),
            ChatSlashCommands.suggestionsFor("/mem").map { it.command },
        )
        assertEquals(
            listOf("/remember"),
            ChatSlashCommands.suggestionsFor("/rem").map { it.command },
        )
        assertEquals(
            listOf("/model"),
            ChatSlashCommands.suggestionsFor("/mo").map { it.command },
        )
        assertEquals(
            listOf("/mcp"),
            ChatSlashCommands.suggestionsFor("/mc").map { it.command },
        )
        assertEquals(
            listOf("/system"),
            ChatSlashCommands.suggestionsFor("/sy").map { it.command },
        )
        assertEquals(
            listOf("/effort"),
            ChatSlashCommands.suggestionsFor("/ef").map { it.command },
        )
        assertTrue(ChatSlashCommands.suggestionsFor("hello /model").isEmpty())

        assertEquals(
            ChatSlashCommands.ParsedSlashCommand.NewSession,
            ChatSlashCommands.parse("/new"),
        )
        assertEquals(
            ChatSlashCommands.ParsedSlashCommand.ClearTranscript,
            ChatSlashCommands.parse("/clear"),
        )
        assertEquals(
            ChatSlashCommands.ParsedSlashCommand.ToggleSave,
            ChatSlashCommands.parse("/save"),
        )
        assertEquals(
            ChatSlashCommands.ParsedSlashCommand.OpenHistory,
            ChatSlashCommands.parse("/history"),
        )
        assertEquals(
            ChatSlashCommands.ParsedSlashCommand.OpenMcpServers,
            ChatSlashCommands.parse("/mcp"),
        )
        assertEquals(
            ChatSlashCommands.ParsedSlashCommand.SelectModel(null),
            ChatSlashCommands.parse("/model"),
        )
        assertEquals(
            ChatSlashCommands.ParsedSlashCommand.SelectModel(":free"),
            ChatSlashCommands.parse("/model :free"),
        )
        assertEquals(
            ChatSlashCommands.ParsedSlashCommand.SelectModel("deepseek/deepseek-r1:free"),
            ChatSlashCommands.parse("/model deepseek/deepseek-r1:free"),
        )
        assertEquals(
            ChatSlashCommands.ParsedSlashCommand.SystemPrompt(null),
            ChatSlashCommands.parse("/system"),
        )
        assertEquals(
            ChatSlashCommands.ParsedSlashCommand.SystemPrompt("You are concise.\nNo fluff."),
            ChatSlashCommands.parse("/system You are concise.\nNo fluff."),
        )
        assertEquals(
            ChatSlashCommands.ParsedSlashCommand.SetEffort(null),
            ChatSlashCommands.parse("/effort"),
        )
        assertEquals(
            ChatSlashCommands.ParsedSlashCommand.SetEffort("high"),
            ChatSlashCommands.parse("/effort high"),
        )
        assertEquals(
            ChatSlashCommands.ParsedSlashCommand.SetEffort("none"),
            ChatSlashCommands.parse("/effort off"),
        )
        assertEquals(
            ChatSlashCommands.ParsedSlashCommand.SetEffort("default"),
            ChatSlashCommands.parse("/effort default"),
        )
        assertNull(ChatSlashCommands.parse("/effort invalid_tier"))
        assertNull(ChatSlashCommands.parse("/unknown"))
    }

    @Test
    fun `loadConversation and newConversation manage saved session state`() {
        val sessionManager = mockk<OpenAiSessionManager>()
        every { sessionManager.getSessionsForProfile("p1") } returns listOf(
            OpenAiSessionManager.SessionState(
                sessionId = "s1",
                profileId = "p1",
                label = "OpenRouter",
                baseUrl = "https://openrouter.ai/api/v1",
                status = OpenAiSessionManager.SessionState.Status.CONNECTED,
                models = listOf(ModelInfo("openai/gpt-4o-mini")),
            ),
        )
        val chatRepo = mockk<ChatRepository>(relaxed = true)
        val conv = ChatConversation(id = "c1", profileId = "p1", title = "Saved session")
        every { chatRepo.observeAll() } returns flowOf(listOf(conv))
        coEvery { chatRepo.getConversation("c1") } returns conv
        coEvery { chatRepo.getMessages("c1") } returns listOf(
            SavedChatMessage(
                id = "m1",
                conversationId = "c1",
                role = "user",
                content = "ping",
            ),
            SavedChatMessage(
                id = "m2",
                conversationId = "c1",
                role = "assistant",
                content = "pong",
                model = "deepseek/deepseek-chat:free",
                reasoning = "thought about ping",
            ),
        )

        val vm = ChatViewModel(
            openAiSessionManager = sessionManager,
            connectionRepository = mockk(relaxed = true),
            chatRepository = chatRepo,
            openAiClient = mockk(relaxed = true),
            tunnelResolver = mockk(relaxed = true),
            chatAttachBroker = sh.haven.core.data.attach.ChatAttachBroker(),
            chatRemoteReader = mockk(relaxed = true),
            context = mockk(relaxed = true),
        )

        vm.attach("p1")
        assertEquals(1, vm.ui.value.savedConversations.size)
        assertEquals("openai/gpt-4o-mini", vm.ui.value.selectedModel)
        assertTrue(vm.ui.value.showFlavours)

        vm.toggleModelFlavour(":free")
        assertEquals("openai/gpt-4o-mini:free", vm.ui.value.selectedModel)

        vm.loadConversation("c1")
        assertTrue(vm.ui.value.saveEnabled)
        assertEquals("c1", vm.ui.value.activeConversationId)
        assertEquals(2, vm.ui.value.messages.size)
        assertEquals("thought about ping", vm.ui.value.messages[1].reasoning)
        assertEquals("deepseek/deepseek-chat:free", vm.ui.value.selectedModel)

        vm.deleteSavedConversation("c1")
        coVerify { chatRepo.deleteConversation("c1") }
        assertFalse(vm.ui.value.saveEnabled)
        assertNull(vm.ui.value.activeConversationId)

        vm.newConversation()
        assertTrue(vm.ui.value.messages.isEmpty())

        // Attaching to a local Basalt profile hides flavour chips unless manually toggled
        every { sessionManager.getSessionsForProfile("local-muse") } returns listOf(
            OpenAiSessionManager.SessionState(
                sessionId = "s2",
                profileId = "local-muse",
                label = "Muse Glimmer 1.5 30B",
                baseUrl = "http://127.0.0.1:8092",
                status = OpenAiSessionManager.SessionState.Status.CONNECTED,
                models = listOf(
                    ModelInfo(
                        id = "muse-glimmer-1.5-30b",
                        supportedReasoningEfforts = listOf("xhigh", "high", "medium", "low", "none"),
                        defaultReasoningEffort = "medium",
                    ),
                ),
            ),
        )
        vm.attach("local-muse")
        assertFalse(vm.ui.value.showFlavours)
        assertTrue(vm.ui.value.showEffortSelector)
        assertEquals(listOf("none", "low", "medium", "high", "xhigh"), vm.ui.value.supportedReasoningEfforts)
        assertEquals("medium", vm.ui.value.defaultReasoningEffort)
        vm.setReasoningEffort("high")
        assertEquals("high", vm.ui.value.reasoningEffort)
        vm.setReasoningEffort("default")
        assertNull(vm.ui.value.reasoningEffort)

        vm.setSessionSystemPrompt("Reply in plain text.")
        assertEquals("Reply in plain text.", vm.ui.value.effectiveSystemPrompt)
        assertTrue(vm.ui.value.hasSessionSystemOverride)
        vm.resetSessionSystemPrompt()
        assertFalse(vm.ui.value.hasSessionSystemOverride)

        vm.toggleModelFlavour(":online")
        assertTrue(vm.ui.value.showFlavours)
        vm.toggleModelFlavour(":online")
        assertFalse(vm.ui.value.showFlavours)
    }

    @Test
    fun `mcp haven slash commands and ChatHavenMcpTools category and lazy scoping work`() {
        assertEquals(
            ChatSlashCommands.ParsedSlashCommand.OpenMcpServers,
            ChatSlashCommands.parse("/mcp"),
        )
        assertEquals(
            ChatSlashCommands.ParsedSlashCommand.ConfigureHavenMcp(ChatSlashCommands.HavenMcpSlashAction.TOGGLE),
            ChatSlashCommands.parse("/mcp haven"),
        )
        assertEquals(
            ChatSlashCommands.ParsedSlashCommand.ConfigureHavenMcp(ChatSlashCommands.HavenMcpSlashAction.ENABLE),
            ChatSlashCommands.parse("/mcp haven on"),
        )
        assertEquals(
            ChatSlashCommands.ParsedSlashCommand.ConfigureHavenMcp(ChatSlashCommands.HavenMcpSlashAction.DISABLE),
            ChatSlashCommands.parse("/mcp haven off"),
        )
        assertEquals(
            ChatSlashCommands.ParsedSlashCommand.ConfigureHavenMcp(ChatSlashCommands.HavenMcpSlashAction.MODE_LAZY),
            ChatSlashCommands.parse("/mcp haven lazy"),
        )
        assertEquals(
            ChatSlashCommands.ParsedSlashCommand.ConfigureHavenMcp(ChatSlashCommands.HavenMcpSlashAction.MODE_CATEGORIES),
            ChatSlashCommands.parse("/mcp haven categories"),
        )
        assertNull(ChatSlashCommands.parse("/mcp unknown"))

        val sampleTools = listOf(
            sh.haven.core.openai.ChatToolSpec(
                name = "list_connections",
                description = "List saved connection profiles (e.g. SSH, VNC). Extra detail sentence removed in compact mode.",
                inputSchemaJson = """{"type":"object","properties":{}}""",
            ),
            sh.haven.core.openai.ChatToolSpec(
                name = "capture_desktop",
                description = "Capture a screenshot of a VNC or RDP desktop tab. Second sentence trimmed.",
                inputSchemaJson = """{"type":"object","properties":{"sessionId":{"type":"string","description":"Desktop session id (e.g. s-1). More prose."}},"required":["sessionId"]}""",
            ),
        )

        val connOnly = ChatHavenMcpTools.filterAndCompactByCategories(
            sampleTools,
            setOf(sh.haven.core.data.agent.McpToolCategory.CONNECTIONS),
        )
        assertEquals(1, connOnly.size)
        assertEquals("list_connections", connOnly.single().name)
        assertEquals("List saved connection profiles (e.g. SSH, VNC).", connOnly.single().description)

        val metaTools = ChatHavenMcpTools.buildLazyMetaTools(sampleTools)
        assertEquals(listOf("haven_list_tools", "haven_call_tool"), metaTools.map { it.name })
        assertTrue(metaTools.first().description.contains("connections (1)"))
        assertTrue(metaTools.first().description.contains("desktop (1)"))

        val overview = ChatHavenMcpTools.executeLazyListTools(sampleTools, org.json.JSONObject())
        assertTrue(overview.contains("connections (1 tools)"))
        assertTrue(overview.contains("desktop (1 tools)"))

        val searchOut = ChatHavenMcpTools.executeLazyListTools(
            sampleTools,
            org.json.JSONObject().put("category", "desktop"),
        )
        assertTrue(searchOut.contains("capture_desktop [desktop]"))
        assertTrue(searchOut.contains("sessionId*:string"))

        val exactOut = ChatHavenMcpTools.executeLazyListTools(
            sampleTools,
            org.json.JSONObject().put("tool", "capture_desktop"),
        )
        assertTrue(exactOut.contains("Second sentence trimmed."))
    }

    @Test
    fun `personal memory slash commands, hot index builder, and read-only tool gating work`() {
        assertEquals(
            ChatSlashCommands.ParsedSlashCommand.ConfigureMemory(ChatSlashCommands.MemorySlashAction.OPEN_SHEET),
            ChatSlashCommands.parse("/memory"),
        )
        assertEquals(
            ChatSlashCommands.ParsedSlashCommand.ConfigureMemory(ChatSlashCommands.MemorySlashAction.MODE_AUTO),
            ChatSlashCommands.parse("/memory auto"),
        )
        assertEquals(
            ChatSlashCommands.ParsedSlashCommand.ConfigureMemory(ChatSlashCommands.MemorySlashAction.MODE_ASK),
            ChatSlashCommands.parse("/memory ask"),
        )
        assertEquals(
            ChatSlashCommands.ParsedSlashCommand.ConfigureMemory(ChatSlashCommands.MemorySlashAction.MODE_READ_ONLY),
            ChatSlashCommands.parse("/memory readonly"),
        )
        assertEquals(
            ChatSlashCommands.ParsedSlashCommand.ConfigureMemory(ChatSlashCommands.MemorySlashAction.LOCK_NOW),
            ChatSlashCommands.parse("/memory lock"),
        )
        assertEquals(
            ChatSlashCommands.ParsedSlashCommand.QuickRemember("Tone :: Warm, direct, and technical"),
            ChatSlashCommands.parse("/remember Tone :: Warm, direct, and technical"),
        )

        val (qKey, qTitle, qBody) = ChatPersonalMemory.parseQuickRemember("Tone :: Warm, direct, and technical")
        assertEquals("tone", qKey)
        assertEquals("Tone", qTitle)
        assertEquals("Warm, direct, and technical", qBody)

        val memories = listOf(
            sh.haven.core.data.db.entities.ChatMemory(
                id = "1",
                profileId = "p1",
                memoryKey = "core_bond",
                shelf = "relationship",
                title = "Core dynamic",
                hook = "Trusted daily sounding board",
                body = "Collaborates closely on software architecture and personal reflections.",
                pinned = true,
                updatedAt = 200L,
            ),
            sh.haven.core.data.db.entities.ChatMemory(
                id = "2",
                profileId = "p1",
                memoryKey = "coffee_pref",
                shelf = "preference",
                title = "Coffee preference",
                hook = "Black pour-over at 7am",
                body = "Prefers Ethiopian light-roast pour-over, never sugar.",
                pinned = false,
                updatedAt = 100L,
            ),
        )

        val prompt = ChatPersonalMemory.buildSystemPromptSection(memories, ChatMemoryMode.AUTO_NOTICE)!!
        assertTrue(prompt.contains("### Pinned Core Memories"))
        assertTrue(prompt.contains("Collaborates closely on software architecture"))
        assertTrue(prompt.contains("- [coffee_pref] Coffee preference — Black pour-over at 7am"))
        // Unpinned body stays out of the hot index until memory_read is called!
        assertFalse(prompt.contains("Ethiopian light-roast"))

        val readBody = ChatPersonalMemory.formatReadResult(memories, "coffee_pref")
        assertTrue(readBody.contains("Ethiopian light-roast"))

        assertEquals(
            listOf("memory_read", "memory_search", "memory_save", "memory_delete"),
            ChatPersonalMemory.buildToolSpecs(ChatMemoryMode.AUTO_NOTICE).map { it.name },
        )
        assertEquals(
            listOf("memory_read", "memory_search"),
            ChatPersonalMemory.buildToolSpecs(ChatMemoryMode.READ_ONLY).map { it.name },
        )
        assertTrue(ChatPersonalMemory.buildToolSpecs(ChatMemoryMode.OFF).isEmpty())
    }
}
