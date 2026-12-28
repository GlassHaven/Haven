package sh.haven.feature.chat

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import sh.haven.core.data.agent.McpStatusHolder
import sh.haven.core.data.agent.McpToolCategory
import sh.haven.core.data.db.entities.ChatConversation
import sh.haven.core.data.db.entities.ChatMemory
import sh.haven.core.data.db.entities.ChatMessage as SavedChatMessage
import sh.haven.core.data.images.ChatImagePrep
import sh.haven.core.data.keystore.BiometricGate
import sh.haven.core.data.preferences.ChatHavenMcpConfig
import sh.haven.core.data.preferences.ChatHavenMcpMode
import sh.haven.core.data.preferences.ChatMcpServerConfig
import sh.haven.core.data.preferences.UserPreferencesRepository
import sh.haven.core.data.repository.ChatRepository
import sh.haven.core.data.repository.ConnectionRepository
import sh.haven.core.openai.AiProtocol
import sh.haven.core.openai.ChatChunk
import sh.haven.core.openai.ChatImage
import sh.haven.core.openai.ChatMessage
import sh.haven.core.openai.ChatToolCall
import sh.haven.core.openai.ChatVideo
import sh.haven.core.openai.ExternalMcpClient
import sh.haven.core.openai.ModelInfo
import sh.haven.core.openai.OpenAiClient
import sh.haven.core.openai.OpenAiSessionManager
import sh.haven.core.tunnel.TunnelResolver
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

/** Default maximum MCP/memory tool-call roundtrips within a single user send (#807). */
internal const val DEFAULT_CHAT_MAX_TOOL_ROUNDS = 20

/** One bubble in the chat transcript. [pending] = still streaming in. */
data class ChatUiMessage(
    val id: String,
    val role: String,
    val text: String,
    val pending: Boolean = false,
    val model: String? = null,
    /** Streamed or persisted reasoning / thinking trace (`to=self`), if any. */
    val reasoning: String = "",
    /** Visible inline badges recording memory writes/deletes performed during this turn. */
    val memoryNotices: List<String> = emptyList(),
    /** Non-null (`> 0`) when the assistant consumed all allowed tool-call rounds in this turn. */
    val toolBudgetExhaustedRounds: Int? = null,
    /** Images attached to this turn (vision or inline MCP tool outputs). Empty for plain text turns. */
    val images: List<ChatImage> = emptyList(),
    /** Playable video clips attached to this turn from MCP tools (e.g. ComfyUI MP4 renders). */
    val videos: List<ChatVideo> = emptyList(),
)

/** Interactive prompt surfaced when [ChatMemoryMode.ASK] gates a model-requested memory write/delete. */
data class PendingMemoryApproval(
    val id: String = UUID.randomUUID().toString(),
    val isDelete: Boolean,
    val isUpdate: Boolean = false,
    val memoryKey: String,
    val shelf: ChatMemoryShelf = ChatMemoryShelf.PERSONAL,
    val title: String,
    val hook: String = "",
    val body: String = "",
    val pinned: Boolean = false,
)

/** An image queued in the composer, not yet sent. [preview] is a small thumbnail for the staged row. */
data class StagedImage(
    val id: String,
    val image: ChatImage,
    val preview: android.graphics.Bitmap?,
)

data class ChatUiState(
    val profileId: String? = null,
    val label: String = "",
    val baseUrl: String = "",
    val protocol: AiProtocol = AiProtocol.OPENAI,
    val models: List<ModelInfo> = emptyList(),
    val selectedModel: String? = null,
    /** Default system prompt saved on the OPENAI profile, if any. */
    val profileSystemPrompt: String? = null,
    /** Per-session system prompt override when [hasSessionSystemOverride] is true. */
    val sessionSystemPrompt: String? = null,
    val hasSessionSystemOverride: Boolean = false,
    /** Explicit reasoning-effort override (`none`/`low`/`medium`/`high`/`xhigh`); null = server default. */
    val reasoningEffort: String? = null,
    val messages: List<ChatUiMessage> = emptyList(),
    val streaming: Boolean = false,
    /** Opt-in save: false = ephemeral (memory only), true = persisted encrypted. */
    val saveEnabled: Boolean = false,
    val activeConversationId: String? = null,
    val savedConversations: List<ChatConversation> = emptyList(),
    /** Per-profile Personal Memory Vault policy (`OFF`, `AUTO_NOTICE`, `ASK`, `READ_ONLY`). */
    val memoryMode: ChatMemoryMode = ChatMemoryMode.OFF,
    /** When true, reading, injecting, or editing memories requires an active BiometricGate unlock. */
    val memoryBiometricLock: Boolean = false,
    /** True when `!memoryBiometricLock` or unlocked for the active foreground session. */
    val memoryUnlocked: Boolean = true,
    /** Decrypted memories for [profileId]; empty while locked so titles/hooks fail closed. */
    val memories: List<ChatMemory> = emptyList(),
    /** Active model-initiated memory write/delete awaiting user confirmation in [ChatMemoryMode.ASK]. */
    val pendingMemoryApproval: PendingMemoryApproval? = null,
    /** Built-in on-device Haven MCP configuration (one-tap toggle + category / lazy scoping). */
    val havenMcp: ChatHavenMcpConfig = ChatHavenMcpConfig(),
    /** Live loopback URL published by Haven's running MCP server, if started. */
    val havenMcpEndpointUrl: String? = null,
    val havenMcpRunning: Boolean = false,
    /** External streamable-HTTP MCP servers configured for tool execution (#807). */
    val mcpServers: List<ChatMcpServerConfig> = emptyList(),
    /** Summary of the external MCP tool call currently running, if any (#807). */
    val activeToolCallSummary: String? = null,
    /** Images staged in the composer, awaiting the next send. */
    val staged: List<StagedImage> = emptyList(),
    val error: String? = null,
) {
    val showFlavours: Boolean
        get() = ChatModelFlavours.supportsFlavours(
            baseUrl = baseUrl,
            protocol = protocol,
            models = models,
            selectedModel = selectedModel,
        )

    val effectiveSystemPrompt: String?
        get() = (if (hasSessionSystemOverride) sessionSystemPrompt else profileSystemPrompt)
            ?.trim()?.takeIf { it.isNotEmpty() }

    val supportedReasoningEfforts: List<String>
        get() = ChatReasoningEfforts.availableEfforts(models, selectedModel)

    val defaultReasoningEffort: String?
        get() = ChatReasoningEfforts.defaultEffortFor(models, selectedModel)

    val showEffortSelector: Boolean
        get() = supportedReasoningEfforts.isNotEmpty() || reasoningEffort != null
}

/**
 * The chat surface for a CONNECTED OPENAI profile. Ephemeral by default —
 * the transcript lives only in this ViewModel and is discarded with the
 * session. The save toggle opts in: the conversation row is created on the
 * spot, existing messages are back-filled, and every later message is
 * persisted through [ChatRepository] (encrypted at rest). Un-saving deletes
 * the rows.
 */
@HiltViewModel
class ChatViewModel private constructor(
    private val openAiSessionManager: OpenAiSessionManager,
    private val connectionRepository: ConnectionRepository,
    private val chatRepository: ChatRepository,
    private val openAiClient: OpenAiClient,
    private val tunnelResolver: TunnelResolver,
    private val chatAttachBroker: sh.haven.core.data.attach.ChatAttachBroker,
    private val chatRemoteReader: sh.haven.core.data.attach.ChatRemoteReader,
    private val userPreferencesRepository: UserPreferencesRepository?,
    private val mcpStatusHolder: McpStatusHolder?,
    private val biometricGate: BiometricGate?,
    private val context: Context,
    unusedMarker: Boolean,
) : ViewModel() {

    @Inject
    constructor(
        openAiSessionManager: OpenAiSessionManager,
        connectionRepository: ConnectionRepository,
        chatRepository: ChatRepository,
        openAiClient: OpenAiClient,
        tunnelResolver: TunnelResolver,
        chatAttachBroker: sh.haven.core.data.attach.ChatAttachBroker,
        chatRemoteReader: sh.haven.core.data.attach.ChatRemoteReader,
        userPreferencesRepository: UserPreferencesRepository,
        mcpStatusHolder: McpStatusHolder,
        biometricGate: BiometricGate,
        @ApplicationContext context: Context,
    ) : this(
        openAiSessionManager = openAiSessionManager,
        connectionRepository = connectionRepository,
        chatRepository = chatRepository,
        openAiClient = openAiClient,
        tunnelResolver = tunnelResolver,
        chatAttachBroker = chatAttachBroker,
        chatRemoteReader = chatRemoteReader,
        userPreferencesRepository = userPreferencesRepository,
        mcpStatusHolder = mcpStatusHolder,
        biometricGate = biometricGate,
        context = context,
        unusedMarker = true,
    )

    /** Secondary constructor for unit tests injecting [McpStatusHolder] and optional [BiometricGate]. */
    constructor(
        openAiSessionManager: OpenAiSessionManager,
        connectionRepository: ConnectionRepository,
        chatRepository: ChatRepository,
        openAiClient: OpenAiClient,
        tunnelResolver: TunnelResolver,
        chatAttachBroker: sh.haven.core.data.attach.ChatAttachBroker,
        chatRemoteReader: sh.haven.core.data.attach.ChatRemoteReader,
        userPreferencesRepository: UserPreferencesRepository,
        mcpStatusHolder: McpStatusHolder?,
        context: Context,
        biometricGate: BiometricGate? = null,
    ) : this(
        openAiSessionManager = openAiSessionManager,
        connectionRepository = connectionRepository,
        chatRepository = chatRepository,
        openAiClient = openAiClient,
        tunnelResolver = tunnelResolver,
        chatAttachBroker = chatAttachBroker,
        chatRemoteReader = chatRemoteReader,
        userPreferencesRepository = userPreferencesRepository,
        mcpStatusHolder = mcpStatusHolder,
        biometricGate = biometricGate,
        context = context,
        unusedMarker = true,
    )

    /** Secondary constructor kept for unit tests that do not inject [McpStatusHolder]. */
    constructor(
        openAiSessionManager: OpenAiSessionManager,
        connectionRepository: ConnectionRepository,
        chatRepository: ChatRepository,
        openAiClient: OpenAiClient,
        tunnelResolver: TunnelResolver,
        chatAttachBroker: sh.haven.core.data.attach.ChatAttachBroker,
        chatRemoteReader: sh.haven.core.data.attach.ChatRemoteReader,
        userPreferencesRepository: UserPreferencesRepository,
        context: Context,
    ) : this(
        openAiSessionManager = openAiSessionManager,
        connectionRepository = connectionRepository,
        chatRepository = chatRepository,
        openAiClient = openAiClient,
        tunnelResolver = tunnelResolver,
        chatAttachBroker = chatAttachBroker,
        chatRemoteReader = chatRemoteReader,
        userPreferencesRepository = userPreferencesRepository,
        mcpStatusHolder = null,
        biometricGate = null,
        context = context,
        unusedMarker = true,
    )

    /** Secondary constructor kept for unit tests that do not exercise MCP prefs. */
    constructor(
        openAiSessionManager: OpenAiSessionManager,
        connectionRepository: ConnectionRepository,
        chatRepository: ChatRepository,
        openAiClient: OpenAiClient,
        tunnelResolver: TunnelResolver,
        chatAttachBroker: sh.haven.core.data.attach.ChatAttachBroker,
        chatRemoteReader: sh.haven.core.data.attach.ChatRemoteReader,
        context: Context,
    ) : this(
        openAiSessionManager = openAiSessionManager,
        connectionRepository = connectionRepository,
        chatRepository = chatRepository,
        openAiClient = openAiClient,
        tunnelResolver = tunnelResolver,
        chatAttachBroker = chatAttachBroker,
        chatRemoteReader = chatRemoteReader,
        userPreferencesRepository = null,
        mcpStatusHolder = null,
        biometricGate = null,
        context = context,
        unusedMarker = false,
    )

    private data class McpClientCacheKey(
        val url: String,
        val bearerToken: String?,
        val tunnelConfigId: String?,
        val readTimeoutSeconds: Long = 30,
    )

    private val _ui = MutableStateFlow(ChatUiState())
    val ui: StateFlow<ChatUiState> = _ui.asStateFlow()

    private var streamJob: Job? = null
    private var conversationsJob: Job? = null
    private var memoriesJob: Job? = null
    private var mcpServersJob: Job? = null
    private var havenMcpJob: Job? = null
    private var havenStatusJob: Job? = null
    private var conversationId: String? = null
    private val mcpClients = ConcurrentHashMap<McpClientCacheKey, ExternalMcpClient>()
    private val unlockedMemoryProfiles = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var pendingMemoryDecision: CompletableDeferred<Boolean>? = null

    /** Composer staging cap; bounds the request payload a single send can reach. */
    private val maxStagedImages = 4

    /** Remote-attach read cap, applied against the file's stat and its spooled bytes. */
    private val attachMaxBytes = 20L * 1024 * 1024

    /** Maximum MCP/memory tool-call roundtrips within a single user send (#807). */
    internal var maxToolRounds: Int = DEFAULT_CHAT_MAX_TOOL_ROUNDS

    init {
        val prefs = userPreferencesRepository
        if (prefs != null) {
            mcpServersJob = viewModelScope.launch {
                runCatching {
                    prefs.chatMcpServers.collect { servers ->
                        _ui.update { it.copy(mcpServers = servers) }
                    }
                }
            }
            havenMcpJob = viewModelScope.launch {
                runCatching {
                    prefs.chatHavenMcpConfig.collect { cfg ->
                        _ui.update { it.copy(havenMcp = cfg) }
                    }
                }
            }
        }
        val status = mcpStatusHolder
        if (status != null) {
            havenStatusJob = viewModelScope.launch {
                launch {
                    status.localEndpointUrl.collect { url ->
                        _ui.update { it.copy(havenMcpEndpointUrl = url) }
                    }
                }
                launch {
                    status.activity.collect { act ->
                        _ui.update { it.copy(havenMcpRunning = act.running) }
                    }
                }
            }
        }
    }

    /**
     * Point the screen at a profile (the OPENAI connect flow navigates here).
     * Re-attaching to a different profile resets the transcript — one active
     * conversation per profile-session.
     */
    fun attach(profileId: String) {
        if (_ui.value.profileId == profileId) return
        streamJob?.cancel()
        conversationsJob?.cancel()
        memoriesJob?.cancel()
        pendingMemoryDecision?.complete(false)
        pendingMemoryDecision = null
        conversationId = null
        val session = openAiSessionManager.getSessionsForProfile(profileId)
            .firstOrNull { it.status == OpenAiSessionManager.SessionState.Status.CONNECTED }
        _ui.update { current ->
            ChatUiState(
                profileId = profileId,
                label = session?.label ?: profileId,
                baseUrl = session?.baseUrl.orEmpty(),
                protocol = session?.protocol ?: AiProtocol.OPENAI,
                models = session?.models.orEmpty(),
                selectedModel = session?.models?.firstOrNull()?.id,
                havenMcp = current.havenMcp,
                havenMcpEndpointUrl = current.havenMcpEndpointUrl,
                havenMcpRunning = current.havenMcpRunning,
                mcpServers = current.mcpServers,
            )
        }
        viewModelScope.launch {
            val prof = runCatching { connectionRepository.getById(profileId) }.getOrNull()
            val savedPrompt = prof?.openaiSystemPrompt?.trim()?.takeIf { it.isNotEmpty() }
            val memMode = ChatMemoryMode.fromStored(prof?.openaiMemoryMode)
            val bioLock = prof?.openaiMemoryBiometricLock ?: false
            val unlocked = !bioLock || (profileId in unlockedMemoryProfiles)
            _ui.update { s ->
                if (s.profileId == profileId) {
                    s.copy(
                        profileSystemPrompt = savedPrompt,
                        memoryMode = memMode,
                        memoryBiometricLock = bioLock,
                        memoryUnlocked = unlocked,
                        memories = if (unlocked) s.memories else emptyList(),
                    )
                } else {
                    s
                }
            }
            if (unlocked) {
                startObservingMemories(profileId)
            }
        }
        conversationsJob = viewModelScope.launch {
            runCatching {
                chatRepository.observeAll().collect { all ->
                    _ui.update { s ->
                        s.copy(savedConversations = all.filter { it.profileId == profileId })
                    }
                }
            }
        }
    }

    private fun startObservingMemories(profileId: String) {
        memoriesJob?.cancel()
        memoriesJob = viewModelScope.launch {
            runCatching {
                chatRepository.observeMemories(profileId).collect { list ->
                    _ui.update { s ->
                        if (s.profileId == profileId && s.memoryUnlocked) {
                            s.copy(memories = list)
                        } else {
                            s
                        }
                    }
                }
            }
        }
    }

    fun selectModel(id: String) = _ui.update { it.copy(selectedModel = id) }

    fun toggleModelFlavour(suffix: String) = _ui.update { s ->
        val current = s.selectedModel ?: return@update s
        s.copy(selectedModel = ChatModelFlavours.toggleFlavour(current, suffix))
    }

    /** Override the system prompt for this live session (`""` suppresses even the profile default). */
    fun setSessionSystemPrompt(prompt: String) = _ui.update { s ->
        s.copy(
            sessionSystemPrompt = prompt.trim().takeIf { it.isNotEmpty() },
            hasSessionSystemOverride = true,
        )
    }

    /** Revert any session-level system prompt override back to [ChatUiState.profileSystemPrompt]. */
    fun resetSessionSystemPrompt() = _ui.update { s ->
        s.copy(
            sessionSystemPrompt = null,
            hasSessionSystemOverride = false,
        )
    }

    /** Save [prompt] onto the underlying OPENAI [ConnectionProfile] and align the active session with it. */
    fun saveProfileSystemPrompt(prompt: String) {
        val profileId = _ui.value.profileId ?: return
        val cleaned = prompt.trim().takeIf { it.isNotEmpty() }
        _ui.update { s ->
            s.copy(
                profileSystemPrompt = cleaned,
                sessionSystemPrompt = null,
                hasSessionSystemOverride = false,
            )
        }
        viewModelScope.launch {
            val existing = connectionRepository.getById(profileId) ?: return@launch
            connectionRepository.save(existing.copy(openaiSystemPrompt = cleaned))
        }
    }

    /** Set or clear (`null` / `"default"`) the reasoning effort sent with completions. */
    fun setReasoningEffort(effort: String?) {
        val (valid, normalized) = ChatReasoningEfforts.parseEffortArg(effort)
        if (!valid) return
        _ui.update { it.copy(reasoningEffort = normalized) }
    }

    /** Enable or disable Haven's built-in on-device MCP server for AI chat turns. */
    fun setHavenMcpEnabled(enabled: Boolean) {
        _ui.update { it.copy(havenMcp = it.havenMcp.copy(enabled = enabled)) }
        userPreferencesRepository?.let { prefs ->
            viewModelScope.launch {
                val updated = prefs.setChatHavenMcpEnabled(enabled)
                _ui.update { it.copy(havenMcp = updated) }
            }
        }
    }

    fun setHavenMcpMode(mode: ChatHavenMcpMode, alsoEnable: Boolean = false) {
        _ui.update { s ->
            s.copy(
                havenMcp = s.havenMcp.copy(
                    mode = mode,
                    enabled = if (alsoEnable) true else s.havenMcp.enabled,
                ),
            )
        }
        userPreferencesRepository?.let { prefs ->
            viewModelScope.launch {
                val updated = prefs.setChatHavenMcpMode(mode, alsoEnable = alsoEnable)
                _ui.update { it.copy(havenMcp = updated) }
            }
        }
    }

    fun toggleHavenMcpCategory(category: McpToolCategory) {
        _ui.update { s ->
            val current = s.havenMcp.categories
            val next = if (category in current) current - category else current + category
            s.copy(havenMcp = s.havenMcp.copy(categories = next))
        }
        userPreferencesRepository?.let { prefs ->
            viewModelScope.launch {
                val updated = prefs.toggleChatHavenMcpCategory(category)
                _ui.update { it.copy(havenMcp = updated) }
            }
        }
    }

    fun handleHavenMcpSlash(action: ChatSlashCommands.HavenMcpSlashAction) {
        when (action) {
            ChatSlashCommands.HavenMcpSlashAction.TOGGLE -> setHavenMcpEnabled(!_ui.value.havenMcp.enabled)
            ChatSlashCommands.HavenMcpSlashAction.ENABLE -> setHavenMcpEnabled(true)
            ChatSlashCommands.HavenMcpSlashAction.DISABLE -> setHavenMcpEnabled(false)
            ChatSlashCommands.HavenMcpSlashAction.MODE_LAZY -> setHavenMcpMode(ChatHavenMcpMode.LAZY, alsoEnable = true)
            ChatSlashCommands.HavenMcpSlashAction.MODE_CATEGORIES ->
                setHavenMcpMode(ChatHavenMcpMode.CATEGORIES, alsoEnable = true)
        }
    }

    // ---- Per-profile Personal Memory Vault controls ----

    fun setMemoryMode(mode: ChatMemoryMode) {
        val profileId = _ui.value.profileId ?: return
        _ui.update { it.copy(memoryMode = mode) }
        viewModelScope.launch {
            val existing = connectionRepository.getById(profileId) ?: return@launch
            connectionRepository.save(existing.copy(openaiMemoryMode = mode.name))
            if (mode.isEnabled && _ui.value.memoryBiometricLock && !_ui.value.memoryUnlocked) {
                requestVaultUnlock(profileId, requireFresh = true)
            }
        }
    }

    fun setMemoryBiometricLock(enabled: Boolean) {
        val profileId = _ui.value.profileId ?: return
        viewModelScope.launch {
            // Require biometric verification before toggling the lock (especially turning it off!).
            val gate = biometricGate
            if (gate != null) {
                val label = runCatching {
                    context.getString(R.string.chat_memory_biometric_prompt, _ui.value.label)
                }.getOrDefault("Unlock Personal Memory Vault")
                val decision = gate.request(label = label, requireFreshAuth = true)
                if (decision != BiometricGate.Decision.ALLOW) return@launch
            }
            val existing = connectionRepository.getById(profileId) ?: return@launch
            connectionRepository.save(existing.copy(openaiMemoryBiometricLock = enabled))
            if (enabled) {
                unlockedMemoryProfiles.add(profileId)
            }
            _ui.update { s ->
                if (s.profileId == profileId) {
                    s.copy(memoryBiometricLock = enabled, memoryUnlocked = true)
                } else {
                    s
                }
            }
            startObservingMemories(profileId)
        }
    }

    fun unlockMemoryVault() {
        val profileId = _ui.value.profileId ?: return
        viewModelScope.launch {
            requestVaultUnlock(profileId, requireFresh = true)
        }
    }

    fun lockMemoryVaultNow() {
        val profileId = _ui.value.profileId ?: return
        if (!_ui.value.memoryBiometricLock) return
        unlockedMemoryProfiles.remove(profileId)
        memoriesJob?.cancel()
        memoriesJob = null
        _ui.update { s ->
            if (s.profileId == profileId) s.copy(memoryUnlocked = false, memories = emptyList()) else s
        }
    }

    private suspend fun requestVaultUnlock(profileId: String, requireFresh: Boolean): Boolean {
        val gate = biometricGate
        if (gate != null) {
            val label = runCatching {
                context.getString(R.string.chat_memory_biometric_prompt, _ui.value.label)
            }.getOrDefault("Unlock Personal Memory Vault")
            val decision = gate.request(label = label, requireFreshAuth = requireFresh)
            if (decision != BiometricGate.Decision.ALLOW) return false
        }
        unlockedMemoryProfiles.add(profileId)
        _ui.update { s ->
            if (s.profileId == profileId) s.copy(memoryUnlocked = true) else s
        }
        startObservingMemories(profileId)
        return true
    }

    fun saveUserMemory(
        existingId: String? = null,
        title: String,
        shelf: ChatMemoryShelf,
        hook: String,
        body: String,
        pinned: Boolean,
        explicitKey: String? = null,
    ) {
        val profileId = _ui.value.profileId ?: return
        val cleanTitle = title.trim()
        val cleanBody = body.trim().ifEmpty { cleanTitle }
        if (cleanTitle.isEmpty()) return
        val normKey = ChatPersonalMemory.normalizeKey(explicitKey?.takeIf { it.isNotBlank() } ?: cleanTitle)
        val normHook = ChatPersonalMemory.normalizeHook(hook, cleanBody)

        viewModelScope.launch {
            if (_ui.value.memoryBiometricLock && !_ui.value.memoryUnlocked) {
                if (!requestVaultUnlock(profileId, requireFresh = true)) return@launch
            }
            if (_ui.value.memoryMode == ChatMemoryMode.OFF) {
                _ui.update { it.copy(memoryMode = ChatMemoryMode.AUTO_NOTICE) }
                connectionRepository.getById(profileId)?.let { prof ->
                    connectionRepository.save(prof.copy(openaiMemoryMode = ChatMemoryMode.AUTO_NOTICE.name))
                }
            }
            if (existingId != null) {
                val prev = _ui.value.memories.firstOrNull { it.id == existingId }
                if (prev != null && prev.memoryKey != normKey) {
                    chatRepository.deleteMemoryById(existingId)
                }
            }
            chatRepository.upsertMemory(
                ChatMemory(
                    id = existingId ?: UUID.randomUUID().toString(),
                    profileId = profileId,
                    memoryKey = normKey,
                    shelf = shelf.wireName,
                    title = cleanTitle,
                    hook = normHook,
                    body = cleanBody,
                    pinned = pinned,
                ),
            )
            startObservingMemories(profileId)
        }
    }

    fun quickRemember(rawNote: String) {
        val (key, title, body) = ChatPersonalMemory.parseQuickRemember(rawNote)
        saveUserMemory(
            existingId = null,
            title = title,
            shelf = ChatMemoryShelf.PERSONAL,
            hook = ChatPersonalMemory.normalizeHook(null, body),
            body = body,
            pinned = false,
            explicitKey = key,
        )
    }

    fun toggleMemoryPinned(memory: ChatMemory) {
        val profileId = _ui.value.profileId ?: return
        if (_ui.value.memoryBiometricLock && !_ui.value.memoryUnlocked) return
        viewModelScope.launch {
            chatRepository.upsertMemory(memory.copy(pinned = !memory.pinned, updatedAt = System.currentTimeMillis()))
        }
    }

    fun deleteUserMemory(id: String) {
        if (_ui.value.memoryBiometricLock && !_ui.value.memoryUnlocked) return
        viewModelScope.launch {
            chatRepository.deleteMemoryById(id)
        }
    }

    fun resolvePendingMemoryApproval(approved: Boolean) {
        _ui.update { it.copy(pendingMemoryApproval = null) }
        pendingMemoryDecision?.complete(approved)
        pendingMemoryDecision = null
    }

    fun addMcpServer(name: String, url: String, bearerToken: String?) {
        val trimmedUrl = url.trim()
        if (!trimmedUrl.startsWith("http://", ignoreCase = true) &&
            !trimmedUrl.startsWith("https://", ignoreCase = true)
        ) {
            _ui.update { it.copy(error = context.getString(R.string.chat_mcp_invalid_url)) }
            return
        }
        val entry = ChatMcpServerConfig(
            id = UUID.randomUUID().toString(),
            name = name.trim().ifEmpty { trimmedUrl },
            url = trimmedUrl,
            bearerToken = bearerToken?.trim()?.takeIf { it.isNotEmpty() },
            enabled = true,
        )
        val updated = _ui.value.mcpServers + entry
        _ui.update { it.copy(mcpServers = updated) }
        userPreferencesRepository?.let { prefs ->
            viewModelScope.launch { prefs.setChatMcpServers(updated) }
        }
    }

    fun toggleMcpServer(id: String, enabled: Boolean) {
        val updated = _ui.value.mcpServers.map { if (it.id == id) it.copy(enabled = enabled) else it }
        _ui.update { it.copy(mcpServers = updated) }
        userPreferencesRepository?.let { prefs ->
            viewModelScope.launch { prefs.setChatMcpServers(updated) }
        }
    }

    fun removeMcpServer(id: String) {
        val removed = _ui.value.mcpServers.filter { it.id == id }
        removed.forEach { s ->
            mcpClients.keys.removeIf { it.url == s.url }
        }
        val updated = _ui.value.mcpServers.filterNot { it.id == id }
        _ui.update { it.copy(mcpServers = updated) }
        userPreferencesRepository?.let { prefs ->
            viewModelScope.launch { prefs.setChatMcpServers(updated) }
        }
    }

    /** Start a fresh ephemeral session on the attached profile (#807). */
    fun newConversation() {
        streamJob?.cancel()
        streamJob = null
        conversationId = null
        _ui.update { s ->
            s.copy(
                messages = emptyList(),
                streaming = false,
                saveEnabled = false,
                activeConversationId = null,
                activeToolCallSummary = null,
                staged = emptyList(),
                error = null,
            )
        }
    }

    /** Load a previously saved conversation into the active transcript (#807). */
    fun loadConversation(id: String) {
        val profileId = _ui.value.profileId ?: return
        streamJob?.cancel()
        streamJob = null
        viewModelScope.launch {
            val conv = chatRepository.getConversation(id) ?: return@launch
            if (conv.profileId != profileId) return@launch
            val savedMessages = chatRepository.getMessages(id)
            val uiMessages = savedMessages.map { m ->
                val (restoredImages, restoredVideos) = deserializeAttachments(m.attachments)
                ChatUiMessage(
                    id = m.id,
                    role = m.role,
                    text = m.content,
                    pending = false,
                    model = m.model,
                    reasoning = m.reasoning.orEmpty(),
                    images = restoredImages,
                    videos = restoredVideos,
                )
            }
            val lastModel = savedMessages.lastOrNull { !it.model.isNullOrBlank() }?.model
            conversationId = id
            _ui.update { s ->
                s.copy(
                    messages = uiMessages,
                    streaming = false,
                    saveEnabled = true,
                    activeConversationId = id,
                    selectedModel = lastModel ?: s.selectedModel,
                    activeToolCallSummary = null,
                    staged = emptyList(),
                    error = null,
                )
            }
        }
    }

    /** Delete a saved conversation; if it was the active one, revert to unsaved (#807). */
    fun deleteSavedConversation(id: String) {
        viewModelScope.launch {
            chatRepository.deleteConversation(id)
        }
        if (conversationId == id) {
            conversationId = null
            _ui.update { it.copy(saveEnabled = false, activeConversationId = null) }
        }
    }

    /**
     * Decode + downscale a picked/captured image and stage it for the next
     * send. Undecodable URIs surface through the existing error slot.
     */
    fun stageImage(uri: Uri) {
        viewModelScope.launch {
            val prepared = ChatImagePrep.prepare(context, uri)
            if (prepared == null) {
                _ui.update { it.copy(error = context.getString(R.string.chat_attach_failed)) }
                return@launch
            }
            val staged = StagedImage(
                id = UUID.randomUUID().toString(),
                image = ChatImage(prepared.mimeType, prepared.base64),
                preview = ChatImagePrep.decodePreview(prepared.base64),
            )
            _ui.update { s ->
                if (s.staged.size >= maxStagedImages) s else s.copy(staged = s.staged + staged)
            }
        }
    }

    fun removeStaged(id: String) =
        _ui.update { s -> s.copy(staged = s.staged.filterNot { it.id == id }) }

    /**
     * Attach a file picked from the Files tab (the namespace-attach round
     * trip): arms the [ChatAttachBroker] pick and waits for the SFTP screen
     * to confirm a file, then reads it through the backend-agnostic
     * [ChatRemoteReader] (stat-capped) and stages it like any other image.
     */
    fun stageRemoteImage() {
        viewModelScope.launch {
            val pick = chatAttachBroker.awaitPick() ?: return@launch
            val bytes = try {
                chatRemoteReader.read(pick.profileId, pick.path, attachMaxBytes)
            } catch (e: Exception) {
                _ui.update {
                    it.copy(
                        error = e.message
                            ?: context.getString(R.string.chat_attach_failed),
                    )
                }
                return@launch
            }
            val prepared = ChatImagePrep.prepare(bytes)
            if (prepared == null) {
                _ui.update { it.copy(error = context.getString(R.string.chat_attach_failed)) }
                return@launch
            }
            val staged = StagedImage(
                id = UUID.randomUUID().toString(),
                image = ChatImage(prepared.mimeType, prepared.base64),
                preview = ChatImagePrep.decodePreview(prepared.base64),
            )
            _ui.update { s ->
                if (s.staged.size >= maxStagedImages) s else s.copy(staged = s.staged + staged)
            }
        }
    }

    fun send(text: String) {
        val state = _ui.value
        val profileId = state.profileId ?: return
        val model = state.selectedModel ?: return
        val trimmed = text.trim()
        if ((trimmed.isEmpty() && state.staged.isEmpty()) || state.streaming) return

        val stagedImages = state.staged.map { it.image }
        val workingHistory = (
            state.messages
                .filter { !it.pending }
                .map { ChatMessage(role = it.role, content = it.text, images = it.images) } +
                ChatMessage("user", trimmed, stagedImages)
            ).toMutableList()

        val userMsg = ChatUiMessage(
            id = UUID.randomUUID().toString(),
            role = "user",
            text = trimmed,
            images = stagedImages,
        )
        val assistantId = UUID.randomUUID().toString()
        _ui.update {
            it.copy(
                messages = it.messages + userMsg +
                    ChatUiMessage(id = assistantId, role = "assistant", text = "", pending = true),
                streaming = true,
                activeToolCallSummary = null,
                staged = emptyList(),
                error = null,
            )
        }

        val hadUserMessage = state.messages.any { it.role == "user" }
        val conversation = ensureConversation(profileId)
        if (conversation != null) {
            viewModelScope.launch {
                if (!hadUserMessage && trimmed.isNotEmpty()) {
                    chatRepository.rename(conversation, trimmed.take(80))
                }
                chatRepository.saveMessage(
                    SavedChatMessage(
                        conversationId = conversation,
                        role = "user",
                        content = trimmed,
                        attachments = serializeAttachments(stagedImages),
                    ),
                )
            }
        }

        val enabledMcpServers = state.mcpServers.filter { it.enabled }
        val havenMcpSnap = state.havenMcp
        val requestedEffort = state.reasoningEffort

        streamJob = viewModelScope.launch {
            val profile = connectionRepository.getById(profileId) ?: run {
                fail("Profile disappeared")
                return@launch
            }
            val effectiveMemoryMode = ChatMemoryMode.fromStored(
                if (state.memoryMode != ChatMemoryMode.OFF || profile.openaiMemoryMode == null) {
                    state.memoryMode.name
                } else {
                    profile.openaiMemoryMode
                },
            )
            val bioLock = profile.openaiMemoryBiometricLock || state.memoryBiometricLock
            val vaultReady = if (!effectiveMemoryMode.isEnabled) {
                false
            } else if (!bioLock || profileId in unlockedMemoryProfiles) {
                true
            } else {
                requestVaultUnlock(profileId, requireFresh = false)
            }
            var currentMemories = if (vaultReady) {
                chatRepository.getMemories(profileId)
            } else {
                emptyList()
            }

            val baseSystemPrompt = (
                if (state.hasSessionSystemOverride) state.sessionSystemPrompt
                else state.profileSystemPrompt ?: profile.openaiSystemPrompt
                )?.trim()?.takeIf { it.isNotEmpty() }
            val memorySystemSection = if (vaultReady) {
                ChatPersonalMemory.buildSystemPromptSection(currentMemories, effectiveMemoryMode)
            } else {
                null
            }
            val activeSystemPrompt = listOfNotNull(baseSystemPrompt, memorySystemSection)
                .joinToString("\n\n")
                .takeIf { it.isNotBlank() }
            if (activeSystemPrompt != null && workingHistory.none { it.role == "system" }) {
                workingHistory.add(0, ChatMessage(role = "system", content = activeSystemPrompt))
            }
            val routed = sh.haven.core.openai.AiRoute.isRouted(
                profile.aiRouteType, profile.aiRouteProfileId,
            )
            val session = openAiSessionManager.getSessionsForProfile(profileId)
                .firstOrNull { it.status == OpenAiSessionManager.SessionState.Status.CONNECTED }
            val tunnelFactory = if (routed) null else tunnelResolver.socketFactory(profile)
            val dial = sh.haven.core.openai.AiRoute.dialFactory(
                routed = routed,
                routeFactory = session?.routeSocketFactory,
                tunnelFactory = tunnelFactory,
                tunnelConfigured = if (routed) false else profile.tunnelConfigId != null,
            )
            val client = when (val d = dial) {
                is sh.haven.core.openai.AiRoute.Dial.Refused -> {
                    fail(d.reason)
                    return@launch
                }
                is sh.haven.core.openai.AiRoute.Dial.Via -> openAiClient.buildClient(d.factory)
            }
            val protocol = sh.haven.core.openai.AiProtocol.fromStored(profile.aiProtocol)
            val baseUrl = sessionBaseUrl(profileId)
            val pathPrefix = profile.openaiPathPrefix?.ifBlank { null }
            val apiKey = profile.openaiApiKey?.ifBlank { null }

            try {
                val mcpHttpClient by lazy {
                    openAiClient.buildClient(if (routed) null else tunnelFactory)
                }
                val localLoopbackHttpClient by lazy {
                    openAiClient.buildClient(null)
                }
                fun clientForServer(srv: ChatMcpServerConfig): ExternalMcpClient {
                    val isBuiltInHaven = srv.id == ChatHavenMcpConfig.BUILTIN_SERVER_ID
                    // Haven's built-in MCP server always runs on this device's 127.0.0.1 loopback
                    // Haven's built-in MCP server always runs on this device's 127.0.0.1 loopback
                    // (never over a remote profile tunnel) and needs a 75s read timeout to cover
                    // the 55s interactive per-tool consent sheet window. External MCP servers
                    // (e.g. dual-GPU ComfyUI video diffusion over SSH port forwards) can take
                    // several minutes on hero 720p renders, so use a 600s read timeout while
                    // keeping fast 10s connect fail-over.
                    val timeoutSec = if (isBuiltInHaven) 75L else 600L
                    val key = McpClientCacheKey(
                        url = srv.url,
                        bearerToken = srv.bearerToken,
                        tunnelConfigId = if (isBuiltInHaven || routed) null else profile.tunnelConfigId,
                        readTimeoutSeconds = timeoutSec,
                    )
                    return mcpClients.getOrPut(key) {
                        ExternalMcpClient(
                            httpClient = if (isBuiltInHaven) localLoopbackHttpClient else mcpHttpClient,
                            endpointUrl = srv.url,
                            bearerToken = srv.bearerToken,
                            readTimeoutSeconds = timeoutSec,
                        )
                    }
                }

                var havenSyntheticServer: ChatMcpServerConfig? = null
                var havenAllTools: List<sh.haven.core.openai.ChatToolSpec> = emptyList()
                val discovered = mutableListOf<Pair<ChatMcpServerConfig, List<sh.haven.core.openai.ChatToolSpec>>>()

                if (havenMcpSnap.enabled) {
                    val pairedToken = userPreferencesRepository?.ensureChatHavenMcpPaired()
                        ?.takeIf { it.isNotBlank() }
                        ?: havenMcpSnap.bearerToken
                    val liveUrl = mcpStatusHolder?.localEndpointUrl?.value?.takeIf { it.isNotBlank() }
                        ?: withTimeoutOrNull(2_500L) {
                            mcpStatusHolder?.localEndpointUrl?.first { !it.isNullOrBlank() }
                        }
                        ?: ChatHavenMcpConfig.DEFAULT_LOCAL_URL
                    val havenSrv = ChatMcpServerConfig(
                        id = ChatHavenMcpConfig.BUILTIN_SERVER_ID,
                        name = ChatHavenMcpConfig.BUILTIN_SERVER_NAME,
                        url = liveUrl,
                        bearerToken = pairedToken,
                        enabled = true,
                    )
                    havenSyntheticServer = havenSrv
                    havenAllTools = try {
                        clientForServer(havenSrv).listTools()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        throw IllegalStateException("${havenSrv.name}: ${e.message ?: e.javaClass.simpleName}", e)
                    }
                    val exposedHavenTools = when (havenMcpSnap.mode) {
                        ChatHavenMcpMode.CATEGORIES ->
                            ChatHavenMcpTools.filterAndCompactByCategories(havenAllTools, havenMcpSnap.categories)
                        ChatHavenMcpMode.LAZY ->
                            ChatHavenMcpTools.buildLazyMetaTools(havenAllTools)
                    }
                    if (exposedHavenTools.isNotEmpty()) {
                        discovered += havenSrv to exposedHavenTools
                    }
                }

                for (srv in enabledMcpServers) {
                    val toolsForSrv = try {
                        clientForServer(srv).listTools()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        throw IllegalStateException("${srv.name}: ${e.message ?: e.javaClass.simpleName}", e)
                    }
                    discovered += srv to toolsForSrv
                }

                val boundTools = if (discovered.isEmpty()) {
                    emptyMap()
                } else {
                    ChatMcpToolRouter.bindTools(discovered)
                }
                val localMemoryTools = if (vaultReady) {
                    ChatPersonalMemory.buildToolSpecs(effectiveMemoryMode)
                } else {
                    emptyList()
                }
                val localMemoryToolNames = localMemoryTools.map { it.name }.toSet()
                val toolSpecs = localMemoryTools + boundTools.values.map { it.spec }

                val roundLimit = maxToolRounds.coerceAtLeast(1)
                var round = 0
                var budgetExhausted = false
                while (true) {
                    val roundText = StringBuilder()
                    val roundToolCalls = mutableListOf<ChatToolCall>()
                    val allowToolsThisPass = !budgetExhausted && round < roundLimit

                    openAiClient.chatCompletionStream(
                        client = client,
                        base = baseUrl,
                        prefix = pathPrefix,
                        apiKey = apiKey,
                        model = model,
                        messages = workingHistory,
                        protocol = protocol,
                        tools = if (allowToolsThisPass) toolSpecs else emptyList(),
                        reasoningEffort = requestedEffort,
                    ).collect { chunk ->
                        if (chunk.delta.isNotEmpty() || chunk.reasoningDelta.isNotEmpty()) {
                            roundText.append(chunk.delta)
                            applyChunk(assistantId, chunk)
                        }
                        if (allowToolsThisPass && chunk.toolCalls.isNotEmpty()) {
                            roundToolCalls += chunk.toolCalls
                        }
                    }

                    if (!allowToolsThisPass || roundToolCalls.isEmpty() || toolSpecs.isEmpty()) {
                        break
                    }

                    workingHistory += ChatMessage(
                        role = "assistant",
                        content = roundText.toString(),
                        toolCalls = roundToolCalls,
                    )
                    if (roundText.isNotEmpty() && !roundText.endsWith("\n")) {
                        applyChunk(assistantId, ChatChunk(delta = "\n\n"))
                    }

                    for (tc in roundToolCalls) {
                        val argsObj = runCatching { JSONObject(tc.argumentsJson) }.getOrElse { JSONObject() }
                        if (vaultReady && tc.name in ChatPersonalMemory.ALL_TOOL_NAMES) {
                            _ui.update { it.copy(activeToolCallSummary = "Memory: ${tc.name}") }
                            val memResult = executeLocalMemoryTool(
                                profileId = profileId,
                                assistantId = assistantId,
                                mode = effectiveMemoryMode,
                                currentMemoriesProvider = { currentMemories },
                                onMemoriesChanged = { currentMemories = it },
                                toolName = tc.name,
                                args = argsObj,
                            )
                            workingHistory += ChatMessage(
                                role = "tool",
                                content = memResult,
                                toolCallId = tc.id,
                                toolName = tc.name,
                            )
                            continue
                        }
                        val bound = boundTools[tc.name]
                        if (bound == null && tc.name !in localMemoryToolNames) {
                            workingHistory += ChatMessage(
                                role = "tool",
                                content = "Unknown tool: ${tc.name}",
                                toolCallId = tc.id,
                                toolName = tc.name,
                            )
                            continue
                        } else if (bound == null) {
                            continue
                        }
                        val isBuiltInLazy = bound.server.id == ChatHavenMcpConfig.BUILTIN_SERVER_ID &&
                            havenMcpSnap.mode == ChatHavenMcpMode.LAZY

                        val resultText = if (isBuiltInLazy && bound.remoteToolName == ChatHavenMcpTools.LIST_META_TOOL) {
                            _ui.update {
                                it.copy(activeToolCallSummary = "${bound.server.name}: ${ChatHavenMcpTools.LIST_META_TOOL}")
                            }
                            ChatHavenMcpTools.executeLazyListTools(havenAllTools, argsObj)
                        } else if (isBuiltInLazy && bound.remoteToolName == ChatHavenMcpTools.CALL_META_TOOL) {
                            val targetTool = argsObj.optString("name").trim()
                            val targetArgs = argsObj.optJSONObject("arguments") ?: JSONObject()
                            if (targetTool.isEmpty()) {
                                "Error: '${ChatHavenMcpTools.CALL_META_TOOL}' requires a non-empty 'name' parameter."
                            } else {
                                _ui.update {
                                    it.copy(activeToolCallSummary = "${bound.server.name}: $targetTool")
                                }
                                try {
                                    val srv = havenSyntheticServer ?: bound.server
                                    val mcpRes = clientForServer(srv).callTool(targetTool, targetArgs)
                                    if (!mcpRes.isError) {
                                        if (mcpRes.images.isNotEmpty()) {
                                            appendAssistantImages(assistantId, prepareMcpImages(mcpRes.images))
                                        }
                                        if (mcpRes.videos.isNotEmpty()) {
                                            appendAssistantVideos(assistantId, mcpRes.videos)
                                        }
                                    }
                                    if (mcpRes.isError) "Error: ${mcpRes.content}" else mcpRes.content
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    "MCP error: ${e.message ?: e.javaClass.simpleName}"
                                }
                            }
                        } else {
                            _ui.update {
                                it.copy(activeToolCallSummary = "${bound.server.name}: ${bound.remoteToolName}")
                            }
                            try {
                                val mcpRes = clientForServer(bound.server).callTool(bound.remoteToolName, argsObj)
                                if (!mcpRes.isError) {
                                    if (mcpRes.images.isNotEmpty()) {
                                        appendAssistantImages(assistantId, prepareMcpImages(mcpRes.images))
                                    }
                                    if (mcpRes.videos.isNotEmpty()) {
                                        appendAssistantVideos(assistantId, mcpRes.videos)
                                    }
                                }
                                if (mcpRes.isError) "Error: ${mcpRes.content}" else mcpRes.content
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                "MCP error: ${e.message ?: e.javaClass.simpleName}"
                            }
                        }
                        workingHistory += ChatMessage(
                            role = "tool",
                            content = resultText,
                            toolCallId = tc.id,
                            toolName = tc.name,
                        )
                    }
                    _ui.update { it.copy(activeToolCallSummary = null) }
                    round++
                    if (round >= roundLimit) {
                        budgetExhausted = true
                        markToolBudgetExhausted(assistantId, round)
                        val lastToolIdx = workingHistory.indexOfLast { it.role == "tool" }
                        if (lastToolIdx >= 0) {
                            val prev = workingHistory[lastToolIdx]
                            val budgetNotice = "\n\n[Haven notice: Tool budget reached ($round/$roundLimit tool rounds used in this turn). " +
                                "No further tool calls are available in this turn; summarize what you found or completed so far " +
                                "and let the user know they can reply to continue.]"
                            workingHistory[lastToolIdx] = prev.copy(content = prev.content + budgetNotice)
                        }
                    }
                }

                finalizeMessage(assistantId, model)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(e.message ?: e.javaClass.simpleName)
                finalizeMessage(assistantId, model)
            }
        }
    }

    /** Cancel the in-flight stream; whatever streamed in stays as the bubble text. */
    fun stopStreaming() {
        streamJob?.cancel()
        streamJob = null
        pendingMemoryDecision?.complete(false)
        pendingMemoryDecision = null
        val pending = _ui.value.messages.filter { it.pending }
        _ui.update { s ->
            s.copy(
                messages = if (pending.isNotEmpty()) {
                    s.messages.map { if (it.pending) it.copy(pending = false) else it }
                } else {
                    s.messages
                },
                streaming = false,
                activeToolCallSummary = null,
                pendingMemoryApproval = null,
            )
        }
    }

    private suspend fun executeLocalMemoryTool(
        profileId: String,
        assistantId: String,
        mode: ChatMemoryMode,
        currentMemoriesProvider: () -> List<ChatMemory>,
        onMemoriesChanged: (List<ChatMemory>) -> Unit,
        toolName: String,
        args: JSONObject,
    ): String {
        val current = currentMemoriesProvider()
        return when (toolName) {
            ChatPersonalMemory.TOOL_READ ->
                ChatPersonalMemory.formatReadResult(current, args.optString("key"))
            ChatPersonalMemory.TOOL_SEARCH ->
                ChatPersonalMemory.formatSearchResult(
                    current,
                    args.optString("query"),
                    args.optString("shelf"),
                )
            ChatPersonalMemory.TOOL_SAVE -> {
                if (!mode.allowsModelWrites) {
                    return "Error: Personal Memory Vault is in read-only mode."
                }
                val rawTitle = args.optString("title").trim()
                val rawKey = args.optString("key").trim().ifEmpty { rawTitle }
                val rawBody = args.optString("body").trim().ifEmpty { rawTitle }
                if (rawKey.isEmpty() || rawTitle.isEmpty()) {
                    return "Error: 'key' and 'title' are required for ${ChatPersonalMemory.TOOL_SAVE}."
                }
                val normKey = ChatPersonalMemory.normalizeKey(rawKey)
                val shelf = ChatMemoryShelf.fromRaw(args.optString("shelf"))
                val normHook = ChatPersonalMemory.normalizeHook(args.optString("hook"), rawBody)
                val existing = current.firstOrNull { it.memoryKey == normKey }
                val pinned = if (args.has("pinned")) args.optBoolean("pinned", false) else (existing?.pinned ?: false)

                if (mode == ChatMemoryMode.ASK) {
                    val approved = awaitMemoryApproval(
                        PendingMemoryApproval(
                            isDelete = false,
                            isUpdate = existing != null,
                            memoryKey = normKey,
                            shelf = shelf,
                            title = rawTitle,
                            hook = normHook,
                            body = rawBody,
                            pinned = pinned,
                        ),
                    )
                    if (!approved) {
                        return "User declined saving memory '$rawTitle'."
                    }
                }

                val (saved, wasUpdate) = chatRepository.upsertMemory(
                    ChatMemory(
                        profileId = profileId,
                        memoryKey = normKey,
                        shelf = shelf.wireName,
                        title = rawTitle,
                        hook = normHook,
                        body = rawBody,
                        pinned = pinned,
                    ),
                )
                onMemoriesChanged(chatRepository.getMemories(profileId))
                val notice = runCatching {
                    if (wasUpdate) {
                        context.getString(R.string.chat_memory_notice_updated, saved.title)
                    } else {
                        context.getString(R.string.chat_memory_notice_saved, saved.title)
                    }
                }.getOrNull()?.takeIf { it.isNotBlank() }
                    ?: if (wasUpdate) "Updated memory: ${saved.title}" else "Remembered: ${saved.title}"
                appendMemoryNotice(assistantId, notice)
                if (wasUpdate) {
                    "Updated memory '${saved.memoryKey}' (${shelf.wireName})."
                } else {
                    "Saved memory '${saved.memoryKey}' (${shelf.wireName})."
                }
            }
            ChatPersonalMemory.TOOL_DELETE -> {
                if (!mode.allowsModelWrites) {
                    return "Error: Personal Memory Vault is in read-only mode."
                }
                val rawKey = args.optString("key").trim()
                if (rawKey.isEmpty()) return "Error: 'key' is required for ${ChatPersonalMemory.TOOL_DELETE}."
                val normKey = ChatPersonalMemory.normalizeKey(rawKey)
                val target = current.firstOrNull {
                    it.memoryKey.equals(rawKey, ignoreCase = true) ||
                        it.memoryKey.equals(normKey, ignoreCase = true)
                } ?: return "No memory found for key '$rawKey'."

                if (mode == ChatMemoryMode.ASK) {
                    val approved = awaitMemoryApproval(
                        PendingMemoryApproval(
                            isDelete = true,
                            isUpdate = false,
                            memoryKey = target.memoryKey,
                            shelf = ChatMemoryShelf.fromRaw(target.shelf),
                            title = target.title,
                            hook = target.hook,
                            body = target.body,
                            pinned = target.pinned,
                        ),
                    )
                    if (!approved) {
                        return "User declined deleting memory '${target.title}'."
                    }
                }

                chatRepository.deleteMemoryByKey(profileId, target.memoryKey)
                onMemoriesChanged(chatRepository.getMemories(profileId))
                val notice = runCatching {
                    context.getString(R.string.chat_memory_notice_deleted, target.title)
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Forgot: ${target.title}"
                appendMemoryNotice(assistantId, notice)
                "Deleted memory '${target.memoryKey}'."
            }
            else -> "Unknown memory tool: $toolName"
        }
    }

    private suspend fun awaitMemoryApproval(request: PendingMemoryApproval): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        pendingMemoryDecision?.complete(false)
        pendingMemoryDecision = deferred
        _ui.update { it.copy(pendingMemoryApproval = request) }
        return try {
            withTimeoutOrNull(60_000L) { deferred.await() } ?: false
        } finally {
            if (pendingMemoryDecision === deferred) {
                pendingMemoryDecision = null
            }
            _ui.update { s ->
                if (s.pendingMemoryApproval?.id == request.id) s.copy(pendingMemoryApproval = null) else s
            }
        }
    }

    private suspend fun prepareMcpImages(raw: List<ChatImage>): List<ChatImage> = raw.mapNotNull { img ->
        val cleaned = img.base64.trim()
        if (cleaned.isEmpty()) return@mapNotNull null
        val fallback = ChatImage(img.mimeType.ifBlank { "image/png" }, cleaned)
        // Under ~560 KB binary, pass straight through without re-compressing (and keep pure-JVM tests working).
        if (cleaned.length <= 750_000) {
            fallback
        } else {
            val decoded = runCatching {
                android.util.Base64.decode(cleaned, android.util.Base64.DEFAULT)
            }.getOrNull()
            val prepared = if (decoded != null && decoded.isNotEmpty()) {
                runCatching { ChatImagePrep.prepare(decoded, maxDim = 1536, quality = 85) }.getOrNull()
            } else {
                null
            }
            if (prepared != null) ChatImage(prepared.mimeType, prepared.base64) else fallback
        }
    }

    private fun appendAssistantImages(assistantId: String, newImages: List<ChatImage>) {
        if (newImages.isEmpty()) return
        _ui.update { s ->
            s.copy(
                messages = s.messages.map { m ->
                    if (m.id == assistantId) m.copy(images = m.images + newImages) else m
                },
            )
        }
    }

    private fun appendAssistantVideos(assistantId: String, newVideos: List<ChatVideo>) {
        if (newVideos.isEmpty()) return
        _ui.update { s ->
            s.copy(
                messages = s.messages.map { m ->
                    if (m.id == assistantId) m.copy(videos = m.videos + newVideos) else m
                },
            )
        }
    }

    private fun markToolBudgetExhausted(assistantId: String, usedRounds: Int) {
        _ui.update { s ->
            s.copy(
                messages = s.messages.map { m ->
                    if (m.id == assistantId) m.copy(toolBudgetExhaustedRounds = usedRounds) else m
                },
            )
        }
    }

    private fun appendMemoryNotice(assistantId: String, notice: String) {
        _ui.update { s ->
            s.copy(
                messages = s.messages.map { m ->
                    if (m.id == assistantId) {
                        m.copy(memoryNotices = (m.memoryNotices + notice).distinct())
                    } else {
                        m
                    }
                },
            )
        }
    }

    fun clearError() = _ui.update { it.copy(error = null) }

    /**
     * Toggle the save opt-in. Turning it on creates the encrypted conversation
     * row and back-fills everything already in the transcript; turning it off
     * deletes the rows (the in-memory transcript is untouched).
     */
    fun toggleSave() {
        val state = _ui.value
        val profileId = state.profileId ?: return
        if (!state.saveEnabled) {
            val conversation = ensureConversation(profileId, force = true)
            if (conversation == null) return
            viewModelScope.launch {
                state.messages.forEach { m ->
                    chatRepository.saveMessage(
                        SavedChatMessage(
                            conversationId = conversation,
                            role = m.role,
                            content = m.text,
                            model = m.model,
                            reasoning = m.reasoning.takeIf { it.isNotBlank() },
                            attachments = serializeAttachments(m.images, m.videos),
                        ),
                    )
                }
            }
            _ui.update { it.copy(saveEnabled = true, activeConversationId = conversation) }
        } else {
            val id = conversationId
            if (id != null) {
                viewModelScope.launch { chatRepository.deleteConversation(id) }
            }
            conversationId = null
            _ui.update { it.copy(saveEnabled = false, activeConversationId = null) }
        }
    }

    private fun ensureConversation(profileId: String, force: Boolean = false): String? {
        conversationId?.let { return it }
        val state = _ui.value
        if (!state.saveEnabled && !force) return null
        val id = UUID.randomUUID().toString()
        viewModelScope.launch {
            chatRepository.saveConversation(
                ChatConversation(
                    id = id,
                    profileId = profileId,
                    title = state.messages.firstOrNull { it.role == "user" }?.text?.take(80) ?: "Chat",
                ),
            )
        }
        conversationId = id
        return id
    }

    private fun applyChunk(assistantId: String, chunk: ChatChunk) {
        _ui.update { s ->
            val messages = s.messages.map { m ->
                if (m.id == assistantId) {
                    m.copy(
                        text = m.text + chunk.delta,
                        reasoning = m.reasoning + chunk.reasoningDelta,
                    )
                } else {
                    m
                }
            }
            s.copy(messages = messages, streaming = true)
        }
    }

    private fun finalizeMessage(assistantId: String, model: String) {
        streamJob = null
        val assistant = _ui.value.messages.lastOrNull { it.id == assistantId }
        _ui.update { s ->
            s.copy(
                messages = s.messages.map { m ->
                    if (m.id == assistantId) m.copy(pending = false, model = model) else m
                },
                streaming = false,
                activeToolCallSummary = null,
            )
        }
        val conversation = conversationId
        if (conversation != null && assistant != null &&
            (assistant.text.isNotBlank() || assistant.reasoning.isNotBlank() ||
                assistant.images.isNotEmpty() || assistant.videos.isNotEmpty())
        ) {
            viewModelScope.launch {
                chatRepository.saveMessage(
                    SavedChatMessage(
                        conversationId = conversation,
                        role = "assistant",
                        content = assistant.text,
                        model = model,
                        reasoning = assistant.reasoning.takeIf { it.isNotBlank() },
                        attachments = serializeAttachments(assistant.images, assistant.videos),
                    ),
                )
            }
        }
    }

    private fun fail(message: String) {
        streamJob = null
        _ui.update { s ->
            s.copy(
                streaming = false,
                activeToolCallSummary = null,
                messages = s.messages.map { if (it.pending) it.copy(pending = false) else it },
                error = message,
            )
        }
    }

    private fun sessionBaseUrl(profileId: String): String =
        openAiSessionManager.getSessionsForProfile(profileId)
            .firstOrNull { it.status == OpenAiSessionManager.SessionState.Status.CONNECTED }
            ?.baseUrl.orEmpty()

    private fun serializeAttachments(
        images: List<ChatImage>,
        videos: List<ChatVideo> = emptyList(),
    ): String? {
        if (images.isEmpty() && videos.isEmpty()) return null
        return JSONArray().apply {
            images.forEach { img ->
                put(JSONObject().put("kind", "image").put("mimeType", img.mimeType).put("base64", img.base64))
            }
            videos.forEach { vid ->
                put(
                    JSONObject()
                        .put("kind", "video")
                        .put("mimeType", vid.mimeType)
                        .put("base64", vid.base64)
                        .apply { vid.uri?.let { put("uri", it) } },
                )
            }
        }.toString()
    }

    private fun deserializeAttachments(raw: String?): Pair<List<ChatImage>, List<ChatVideo>> {
        if (raw.isNullOrBlank()) return emptyList<ChatImage>() to emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val imgs = mutableListOf<ChatImage>()
            val vids = mutableListOf<ChatVideo>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val mime = obj.optString("mimeType").takeIf { it.isNotBlank() } ?: continue
                val b64 = obj.optString("base64").takeIf { it.isNotBlank() } ?: continue
                val kind = obj.optString("kind")
                if (kind == "video" || mime.startsWith("video/", ignoreCase = true)) {
                    vids += ChatVideo(mime, b64, obj.optString("uri").takeIf { it.isNotBlank() })
                } else {
                    imgs += ChatImage(mime, b64)
                }
            }
            imgs to vids
        }.getOrDefault(emptyList<ChatImage>() to emptyList())
    }

    override fun onCleared() {
        streamJob?.cancel()
        conversationsJob?.cancel()
        memoriesJob?.cancel()
        mcpServersJob?.cancel()
        havenMcpJob?.cancel()
        havenStatusJob?.cancel()
        pendingMemoryDecision?.complete(false)
        pendingMemoryDecision = null
        super.onCleared()
    }
}
