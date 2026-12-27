package sh.haven.feature.chat

import sh.haven.core.data.preferences.ChatMcpServerConfig
import sh.haven.core.openai.AiProtocol
import sh.haven.core.openai.ChatToolSpec
import sh.haven.core.openai.ModelInfo
import java.net.URI

/**
 * Pure helpers for model search filtering and routing/flavour suffixes
 * (`:free`, `:online`, `:nitro`, `:floor`, `:extended`, `:batch`) used by
 * OpenRouter and OpenAI-compatible aggregators (#807).
 */
object ChatModelFlavours {

    val FLAVOUR_SUFFIXES: List<String> = listOf(
        ":free",
        ":online",
        ":nitro",
        ":floor",
        ":extended",
        ":batch",
    )

    /** Returns the active flavour suffix (from [FLAVOUR_SUFFIXES]) on [modelId], or null. */
    fun activeFlavour(modelId: String?): String? {
        if (modelId.isNullOrBlank()) return null
        val lower = modelId.lowercase()
        return FLAVOUR_SUFFIXES.firstOrNull { lower.endsWith(it) }
    }

    /**
     * Whether the UI should show the OpenRouter routing-flavour chip strip.
     *
     * True when:
     * - [selectedModel] already carries an active flavour suffix (e.g. set via
     *   `/model :online`, so the user can see and untoggle it), or
     * - [protocol] is [AiProtocol.OPENAI] and either [baseUrl]'s host is
     *   `openrouter.ai` (or a subdomain) or the endpoint's `/v1/models` list
     *   itself advertises at least one model with a routing flavour suffix
     *   (covering local OpenRouter gateways/proxies).
     *
     * Plain local servers (`basalt`, `llama-server`, `ollama`), direct provider
     * APIs, and non-OpenAI wire protocols hide the strip.
     */
    fun supportsFlavours(
        baseUrl: String,
        protocol: AiProtocol = AiProtocol.OPENAI,
        models: List<ModelInfo> = emptyList(),
        selectedModel: String? = null,
    ): Boolean {
        if (activeFlavour(selectedModel) != null) return true
        if (protocol != AiProtocol.OPENAI) return false
        val host = runCatching { URI(baseUrl.trim()).host?.lowercase() }.getOrNull()
            ?: baseUrl.trim().lowercase()
        if (host == "openrouter.ai" || host.endsWith(".openrouter.ai")) return true
        return models.any { activeFlavour(it.id) != null }
    }

    /**
     * Strips any known flavour suffix from [modelId] while preserving non-flavour
     * tags like `:7b` or `:latest` on local Ollama models.
     */
    fun stripFlavour(modelId: String): String {
        val active = activeFlavour(modelId) ?: return modelId
        return modelId.dropLast(active.length)
    }

    /**
     * Toggles [suffix] on [modelId]: if [modelId] already ends with [suffix],
     * strips it; otherwise replaces any active flavour suffix with [suffix].
     */
    fun toggleFlavour(modelId: String, suffix: String): String {
        val normalized = if (suffix.startsWith(":")) suffix.lowercase() else ":${suffix.lowercase()}"
        val base = stripFlavour(modelId)
        if (base.isBlank()) return modelId
        return if (activeFlavour(modelId) == normalized) {
            base
        } else {
            base + normalized
        }
    }

    /**
     * Filters [models] by case-insensitive substring match against [query] (or
     * against [stripFlavour] of [query], so searching `deepseek:free` still
     * surfaces `deepseek/deepseek-chat`).
     */
    fun filterModels(models: List<ModelInfo>, query: String): List<ModelInfo> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return models
        val baseQuery = stripFlavour(trimmed)
        return models.filter { model ->
            model.id.contains(trimmed, ignoreCase = true) ||
                (baseQuery.isNotEmpty() && model.id.contains(baseQuery, ignoreCase = true))
        }
    }
}

/**
 * Helpers for reasoning-effort tiers (`none`, `low`, `medium`, `high`, `xhigh`)
 * advertised by `/v1/models` (e.g. Basalt `museglimmer`) or chosen via `/effort`.
 */
object ChatReasoningEfforts {

    val STANDARD_EFFORTS: List<String> = listOf("none", "low", "medium", "high", "xhigh")

    /**
     * Normalizes a user-entered effort token:
     * - `"default"` / `"auto"` / blank -> `null` (defer to server default)
     * - `"off"` / `"minimal"` -> `"none"`
     * - `"max"` -> `"xhigh"`
     * - `"none"` / `"low"` / `"medium"` / `"high"` / `"xhigh"` -> lowercase
     * Returns `Pair(valid, normalized)` so `/effort bogus` can be ignored or rejected cleanly.
     */
    fun parseEffortArg(raw: String?): Pair<Boolean, String?> {
        if (raw.isNullOrBlank()) return true to null
        return when (val token = raw.trim().lowercase()) {
            "default", "auto", "reset" -> true to null
            "off", "minimal", "none" -> true to "none"
            "low" -> true to "low"
            "medium", "med" -> true to "medium"
            "high" -> true to "high"
            "xhigh", "max" -> true to "xhigh"
            else -> false to null
        }
    }

    private fun resolveModel(models: List<ModelInfo>, selectedModel: String?): ModelInfo? {
        if (selectedModel.isNullOrBlank()) return null
        val stripped = ChatModelFlavours.stripFlavour(selectedModel)
        return models.firstOrNull { it.id.equals(selectedModel, ignoreCase = true) }
            ?: models.firstOrNull { it.id.equals(stripped, ignoreCase = true) }
    }

    /** Supported effort tiers ordered low-to-high (`none` .. `xhigh`), or empty if unadvertised. */
    fun availableEfforts(models: List<ModelInfo>, selectedModel: String?): List<String> {
        val raw = resolveModel(models, selectedModel)?.supportedReasoningEfforts.orEmpty()
        if (raw.isEmpty()) return emptyList()
        val lowerSet = raw.map { it.lowercase() }.toSet()
        val canonical = STANDARD_EFFORTS.filter { it in lowerSet }
        val extras = raw.map { it.lowercase() }.filter { it !in STANDARD_EFFORTS }.distinct()
        return canonical + extras
    }

    fun defaultEffortFor(models: List<ModelInfo>, selectedModel: String?): String? =
        resolveModel(models, selectedModel)?.defaultReasoningEffort
}

/**
 * Pure parser and autocomplete matcher for inline composer slash commands (#807).
 */
object ChatSlashCommands {

    enum class CommandType {
        NEW,
        CLEAR,
        MODEL,
        SYSTEM,
        EFFORT,
        SAVE,
        HISTORY,
        MCP,
    }

    data class SlashSuggestion(
        val command: String,
        val type: CommandType,
        val takesArgument: Boolean = false,
    )

    sealed interface ParsedSlashCommand {
        data object NewSession : ParsedSlashCommand
        data object ClearTranscript : ParsedSlashCommand
        data object ToggleSave : ParsedSlashCommand
        data object OpenHistory : ParsedSlashCommand
        data object OpenMcpServers : ParsedSlashCommand
        data class SelectModel(val modelOrFlavour: String?) : ParsedSlashCommand
        data class SystemPrompt(val argument: String?) : ParsedSlashCommand
        data class SetEffort(val effort: String?) : ParsedSlashCommand
    }

    val COMMANDS: List<SlashSuggestion> = listOf(
        SlashSuggestion("/new", CommandType.NEW),
        SlashSuggestion("/clear", CommandType.CLEAR),
        SlashSuggestion("/model", CommandType.MODEL, takesArgument = true),
        SlashSuggestion("/system", CommandType.SYSTEM, takesArgument = true),
        SlashSuggestion("/effort", CommandType.EFFORT, takesArgument = true),
        SlashSuggestion("/save", CommandType.SAVE),
        SlashSuggestion("/history", CommandType.HISTORY),
        SlashSuggestion("/mcp", CommandType.MCP),
    )

    /**
     * Returns matching slash command suggestions while the user is typing a
     * single-line command starting with `/`.
     */
    fun suggestionsFor(input: String): List<SlashSuggestion> {
        val trimmed = input.trimStart()
        if (!trimmed.startsWith("/") || trimmed.contains('\n')) return emptyList()
        val token = trimmed.substringBefore(' ').lowercase()
        return COMMANDS.filter { it.command.startsWith(token) }
    }

    /**
     * Parses [input] if it is a recognized slash command, or returns null when
     * [input] should be sent as a normal chat message. `/system <prompt>` allows
     * multiline prompt bodies.
     */
    fun parse(input: String): ParsedSlashCommand? {
        val trimmed = input.trim()
        if (!trimmed.startsWith("/")) return null
        val firstBreak = trimmed.indexOfFirst { it.isWhitespace() }
        val cmd = (if (firstBreak < 0) trimmed else trimmed.substring(0, firstBreak)).lowercase()
        val rawRest = if (firstBreak < 0) null else trimmed.substring(firstBreak).trim().takeIf { it.isNotEmpty() }
        if (cmd != "/system" && trimmed.contains('\n')) return null
        return when (cmd) {
            "/new" -> if (rawRest == null) ParsedSlashCommand.NewSession else null
            "/clear" -> if (rawRest == null) ParsedSlashCommand.ClearTranscript else null
            "/save" -> if (rawRest == null) ParsedSlashCommand.ToggleSave else null
            "/history" -> if (rawRest == null) ParsedSlashCommand.OpenHistory else null
            "/mcp" -> if (rawRest == null) ParsedSlashCommand.OpenMcpServers else null
            "/model" -> ParsedSlashCommand.SelectModel(rawRest)
            "/system" -> ParsedSlashCommand.SystemPrompt(rawRest)
            "/effort" -> {
                if (rawRest == null) {
                    ParsedSlashCommand.SetEffort(null)
                } else {
                    val (valid, norm) = ChatReasoningEfforts.parseEffortArg(rawRest)
                    if (!valid) null else ParsedSlashCommand.SetEffort(norm ?: "default")
                }
            }
            else -> null
        }
    }
}

/**
 * Pure router mapping tools discovered across multiple external MCP servers
 * into unique, API-valid (`^[a-zA-Z0-9_-]{1,64}$`) function specs (#807).
 */
object ChatMcpToolRouter {

    data class BoundMcpTool(
        val wireName: String,
        val server: ChatMcpServerConfig,
        val remoteToolName: String,
        val spec: ChatToolSpec,
    )

    fun bindTools(
        discovered: List<Pair<ChatMcpServerConfig, List<ChatToolSpec>>>,
    ): Map<String, BoundMcpTool> {
        val flat = discovered.flatMap { (server, tools) ->
            tools.map { tool -> server to tool }
        }
        if (flat.isEmpty()) return emptyMap()

        val slugCounts = flat.groupingBy { (_, tool) -> sanitizeIdentifier(tool.name) }.eachCount()
        val result = LinkedHashMap<String, BoundMcpTool>(flat.size)

        for ((server, tool) in flat) {
            val cleanTool = sanitizeIdentifier(tool.name)
            val baseWire = if ((slugCounts[cleanTool] ?: 0) > 1) {
                val serverSlug = sanitizeIdentifier(server.name.lowercase()).take(24).trimEnd('_')
                    .ifEmpty { "mcp" }
                "${serverSlug}__${cleanTool}".take(64)
            } else {
                cleanTool.take(64)
            }
            var candidate = baseWire
            var suffix = 2
            while (result.containsKey(candidate)) {
                val tail = "_$suffix"
                candidate = baseWire.take(64 - tail.length) + tail
                suffix++
            }
            val desc = if (tool.description.isNotBlank()) {
                "[${server.name}] ${tool.description}"
            } else {
                "[${server.name}] ${tool.name}"
            }
            result[candidate] = BoundMcpTool(
                wireName = candidate,
                server = server,
                remoteToolName = tool.name,
                spec = ChatToolSpec(
                    name = candidate,
                    description = desc,
                    inputSchemaJson = tool.inputSchemaJson,
                ),
            )
        }
        return result
    }

    private fun sanitizeIdentifier(raw: String): String =
        raw.replace(Regex("[^a-zA-Z0-9_-]+"), "_").trim('_').ifEmpty { "tool" }
}
