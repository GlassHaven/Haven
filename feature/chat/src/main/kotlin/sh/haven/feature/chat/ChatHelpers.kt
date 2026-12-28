package sh.haven.feature.chat

import org.json.JSONArray
import org.json.JSONObject
import sh.haven.core.data.agent.McpToolCategory
import sh.haven.core.data.db.entities.ChatMemory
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
        MEMORY,
        REMEMBER,
        SAVE,
        HISTORY,
        MCP,
    }

    data class SlashSuggestion(
        val command: String,
        val type: CommandType,
        val takesArgument: Boolean = false,
    )

    enum class HavenMcpSlashAction {
        TOGGLE,
        ENABLE,
        DISABLE,
        MODE_LAZY,
        MODE_CATEGORIES,
    }

    enum class MemorySlashAction {
        OPEN_SHEET,
        MODE_AUTO,
        MODE_ASK,
        MODE_READ_ONLY,
        MODE_OFF,
        LOCK_NOW,
    }

    sealed interface ParsedSlashCommand {
        data object NewSession : ParsedSlashCommand
        data object ClearTranscript : ParsedSlashCommand
        data object ToggleSave : ParsedSlashCommand
        data object OpenHistory : ParsedSlashCommand
        data object OpenMcpServers : ParsedSlashCommand
        data class ConfigureHavenMcp(val action: HavenMcpSlashAction) : ParsedSlashCommand
        data class ConfigureMemory(val action: MemorySlashAction) : ParsedSlashCommand
        data class QuickRemember(val note: String) : ParsedSlashCommand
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
        SlashSuggestion("/memory", CommandType.MEMORY),
        SlashSuggestion("/remember", CommandType.REMEMBER, takesArgument = true),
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
     * [input] should be sent as a normal chat message. `/system <prompt>` and
     * `/remember <note>` allow multiline bodies.
     */
    fun parse(input: String): ParsedSlashCommand? {
        val trimmed = input.trim()
        if (!trimmed.startsWith("/")) return null
        val firstBreak = trimmed.indexOfFirst { it.isWhitespace() }
        val cmd = (if (firstBreak < 0) trimmed else trimmed.substring(0, firstBreak)).lowercase()
        val rawRest = if (firstBreak < 0) null else trimmed.substring(firstBreak).trim().takeIf { it.isNotEmpty() }
        if (cmd != "/system" && cmd != "/remember" && trimmed.contains('\n')) return null
        return when (cmd) {
            "/new" -> if (rawRest == null) ParsedSlashCommand.NewSession else null
            "/clear" -> if (rawRest == null) ParsedSlashCommand.ClearTranscript else null
            "/save" -> if (rawRest == null) ParsedSlashCommand.ToggleSave else null
            "/history" -> if (rawRest == null) ParsedSlashCommand.OpenHistory else null
            "/mcp" -> parseMcpCommand(rawRest)
            "/memory", "/memories" -> parseMemoryCommand(rawRest)
            "/remember" -> if (rawRest == null) {
                ParsedSlashCommand.ConfigureMemory(MemorySlashAction.OPEN_SHEET)
            } else {
                ParsedSlashCommand.QuickRemember(rawRest)
            }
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

    private fun parseMemoryCommand(rawRest: String?): ParsedSlashCommand? {
        if (rawRest == null) return ParsedSlashCommand.ConfigureMemory(MemorySlashAction.OPEN_SHEET)
        return when (rawRest.trim().lowercase().replace(Regex("\\s+"), " ")) {
            "on", "auto", "auto-save" -> ParsedSlashCommand.ConfigureMemory(MemorySlashAction.MODE_AUTO)
            "ask", "confirm", "prompt" -> ParsedSlashCommand.ConfigureMemory(MemorySlashAction.MODE_ASK)
            "readonly", "read-only", "ro" -> ParsedSlashCommand.ConfigureMemory(MemorySlashAction.MODE_READ_ONLY)
            "off", "disable" -> ParsedSlashCommand.ConfigureMemory(MemorySlashAction.MODE_OFF)
            "lock" -> ParsedSlashCommand.ConfigureMemory(MemorySlashAction.LOCK_NOW)
            else -> null
        }
    }

    private fun parseMcpCommand(rawRest: String?): ParsedSlashCommand? {
        if (rawRest == null) return ParsedSlashCommand.OpenMcpServers
        val normalized = rawRest.trim().lowercase().replace(Regex("\\s+"), " ")
        return when (normalized) {
            "haven" -> ParsedSlashCommand.ConfigureHavenMcp(HavenMcpSlashAction.TOGGLE)
            "haven on", "on" -> ParsedSlashCommand.ConfigureHavenMcp(HavenMcpSlashAction.ENABLE)
            "haven off", "off" -> ParsedSlashCommand.ConfigureHavenMcp(HavenMcpSlashAction.DISABLE)
            "haven lazy", "lazy" -> ParsedSlashCommand.ConfigureHavenMcp(HavenMcpSlashAction.MODE_LAZY)
            "haven categories", "haven direct", "categories", "direct" ->
                ParsedSlashCommand.ConfigureHavenMcp(HavenMcpSlashAction.MODE_CATEGORIES)
            else -> null
        }
    }
}

/**
 * Pure helpers for scoping Haven's 260+ on-device MCP tools inside AI chat:
 * 1. Category-filtered compact direct tools ([filterAndCompactByCategories]), or
 * 2. Two compact lazy discovery/dispatch meta-tools ([buildLazyMetaTools] + [executeLazyListTools],
 *    ~600 tokens total for the entire Haven tool catalog).
 */
object ChatHavenMcpTools {

    const val LIST_META_TOOL = "haven_list_tools"
    const val CALL_META_TOOL = "haven_call_tool"

    private val SENTENCE_SPLIT = Regex("""(?<!\be\.g)(?<!\bi\.e)(?<!\bvs)(?<!\bv\d)\.\s+""")

    fun compactDescription(raw: String, maxChars: Int = 200): String {
        val singleLine = raw.trim().replace(Regex("\\s+"), " ")
        if (singleLine.isEmpty()) return ""
        val firstSentence = SENTENCE_SPLIT.split(singleLine, limit = 2).first()
            .let { if (it.endsWith(".") || singleLine == it) it else "$it." }
        return if (firstSentence.length <= maxChars) {
            firstSentence
        } else {
            firstSentence.take(maxChars - 1).trimEnd() + "…"
        }
    }

    fun compactToolSpec(spec: ChatToolSpec): ChatToolSpec {
        val shortDesc = compactDescription(spec.description, maxChars = 200)
        val compactSchema = runCatching {
            val schemaObj = JSONObject(spec.inputSchemaJson)
            val props = schemaObj.optJSONObject("properties")
            if (props != null) {
                val keys = props.keys()
                while (keys.hasNext()) {
                    val propObj = props.optJSONObject(keys.next()) ?: continue
                    val pDesc = propObj.optString("description").trim()
                    if (pDesc.isNotEmpty()) {
                        propObj.put("description", compactDescription(pDesc, maxChars = 140))
                    }
                }
            }
            schemaObj.toString()
        }.getOrDefault(spec.inputSchemaJson)
        return ChatToolSpec(
            name = spec.name,
            description = shortDesc,
            inputSchemaJson = compactSchema,
        )
    }

    fun filterAndCompactByCategories(
        tools: List<ChatToolSpec>,
        categories: Set<McpToolCategory>,
    ): List<ChatToolSpec> {
        if (categories.isEmpty()) return emptyList()
        return tools
            .filter { McpToolCategory.of(it.name) in categories }
            .map(::compactToolSpec)
    }

    fun buildLazyMetaTools(tools: List<ChatToolSpec>): List<ChatToolSpec> {
        val byCat = tools.groupBy { McpToolCategory.of(it.name) }
        val activeCats = McpToolCategory.entries.filter { !byCat[it].isNullOrEmpty() }
        val catSummary = activeCats.joinToString(", ") { cat ->
            "${cat.name.lowercase()} (${byCat[cat]?.size ?: 0})"
        }
        val catEnum = JSONArray().apply {
            activeCats.forEach { put(it.name.lowercase()) }
        }
        val listSchema = JSONObject().apply {
            put("type", "object")
            put(
                "properties",
                JSONObject().apply {
                    put(
                        "category",
                        JSONObject().apply {
                            put("type", "string")
                            if (catEnum.length() > 0) put("enum", catEnum)
                            put("description", "Filter tools by Haven subsystem category.")
                        },
                    )
                    put(
                        "query",
                        JSONObject().apply {
                            put("type", "string")
                            put("description", "Case-insensitive keyword filter across tool names and descriptions.")
                        },
                    )
                    put(
                        "tool",
                        JSONObject().apply {
                            put("type", "string")
                            put("description", "Exact tool name to inspect its full description and JSON inputSchema.")
                        },
                    )
                },
            )
        }.toString()

        val callSchema = JSONObject().apply {
            put("type", "object")
            put(
                "properties",
                JSONObject().apply {
                    put(
                        "name",
                        JSONObject().apply {
                            put("type", "string")
                            put("description", "Exact Haven MCP tool name to call (from $LIST_META_TOOL).")
                        },
                    )
                    put(
                        "arguments",
                        JSONObject().apply {
                            put("type", "object")
                            put("description", "JSON arguments object for the target Haven MCP tool.")
                        },
                    )
                },
            )
            put("required", JSONArray().put("name"))
        }.toString()

        val listDesc = if (catSummary.isNotEmpty()) {
            "Browse or search Haven's on-device MCP tools across categories: $catSummary. " +
                "Pass 'category', 'query', or 'tool' (for full JSON inputSchema) before calling $CALL_META_TOOL."
        } else {
            "Browse or search Haven's on-device MCP tools before calling $CALL_META_TOOL."
        }
        val callDesc =
            "Invoke any Haven on-device MCP tool by 'name' with a JSON 'arguments' object. " +
                "Use $LIST_META_TOOL first to check parameters; user consent prompts apply."

        return listOf(
            ChatToolSpec(name = LIST_META_TOOL, description = listDesc, inputSchemaJson = listSchema),
            ChatToolSpec(name = CALL_META_TOOL, description = callDesc, inputSchemaJson = callSchema),
        )
    }

    fun executeLazyListTools(tools: List<ChatToolSpec>, args: JSONObject): String {
        if (tools.isEmpty()) return "No Haven MCP tools are currently enabled."
        val exactTool = args.optString("tool").trim()
        if (exactTool.isNotEmpty()) {
            val match = tools.firstOrNull { it.name.equals(exactTool, ignoreCase = true) }
            if (match != null) {
                val cat = McpToolCategory.of(match.name).name.lowercase()
                return buildString {
                    appendLine("Tool: ${match.name} [category: $cat]")
                    appendLine("Description: ${match.description.trim()}")
                    append("inputSchema: ${match.inputSchemaJson}")
                }
            }
            val near = tools.filter { it.name.contains(exactTool, ignoreCase = true) }.take(8)
            return if (near.isNotEmpty()) {
                "Unknown Haven tool '$exactTool'. Closest matches: ${near.joinToString(", ") { it.name }}"
            } else {
                "Unknown Haven tool '$exactTool'. Call $LIST_META_TOOL with 'query' or 'category' to discover valid names."
            }
        }

        val catArg = args.optString("category").trim().lowercase()
        val queryArg = args.optString("query").trim().lowercase()

        if (catArg.isEmpty() && queryArg.isEmpty()) {
            val byCat = tools.groupBy { McpToolCategory.of(it.name) }
            return buildString {
                appendLine("Haven MCP tool categories (${tools.size} enabled tools total):")
                for (cat in McpToolCategory.entries) {
                    val entries = byCat[cat].orEmpty().sortedBy { it.name }
                    if (entries.isEmpty()) continue
                    val sample = entries.take(4).joinToString(", ") { it.name }
                    appendLine("- ${cat.name.lowercase()} (${entries.size} tools): e.g. $sample")
                }
                append("Pass category='<name>', query='<keyword>', or tool='<exact_name>' to inspect schemas.")
            }
        }

        val matches = tools.filter { t ->
            val catOk = catArg.isEmpty() || McpToolCategory.of(t.name).name.equals(catArg, ignoreCase = true)
            val queryOk = queryArg.isEmpty() ||
                t.name.lowercase().contains(queryArg) ||
                t.description.lowercase().contains(queryArg)
            catOk && queryOk
        }.sortedBy { it.name }

        if (matches.isEmpty()) {
            return "No Haven tools matched category='${catArg.ifEmpty { "*" }}' query='${queryArg.ifEmpty { "*" }}'."
        }

        val includeInlineSchema = matches.size <= 8
        val shown = matches.take(35)
        return buildString {
            appendLine("Matched ${matches.size} Haven tool(s)${if (matches.size > shown.size) " (showing first ${shown.size})" else ""}:")
            for (t in shown) {
                val cat = McpToolCategory.of(t.name).name.lowercase()
                val paramSummary = summarizeParameters(t.inputSchemaJson)
                appendLine("- ${t.name} [$cat]: ${compactDescription(t.description, 160)}$paramSummary")
                if (includeInlineSchema) {
                    appendLine("  schema: ${compactToolSpec(t).inputSchemaJson}")
                }
            }
            if (!includeInlineSchema) {
                append("Pass tool='<name>' to $LIST_META_TOOL for a specific tool's full inputSchema before calling $CALL_META_TOOL.")
            }
        }.trimEnd()
    }

    private fun summarizeParameters(schemaJson: String): String = runCatching {
        val obj = JSONObject(schemaJson)
        val props = obj.optJSONObject("properties") ?: return@runCatching " (args: none)"
        val reqSet = buildSet {
            val req = obj.optJSONArray("required")
            if (req != null) {
                for (i in 0 until req.length()) add(req.optString(i))
            }
        }
        val names = mutableListOf<String>()
        val keys = props.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val t = props.optJSONObject(k)?.optString("type").orEmpty().ifEmpty { "any" }
            names += if (k in reqSet) "$k*:$t" else "$k?:$t"
        }
        if (names.isEmpty()) " (args: none)" else " (args: ${names.joinToString(", ")})"
    }.getOrDefault("")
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

/**
 * Per-profile write & recall policy for Haven's isolated Personal Memory Vault.
 */
enum class ChatMemoryMode {
    OFF,
    AUTO_NOTICE,
    ASK,
    READ_ONLY,
    ;

    val isEnabled: Boolean
        get() = this != OFF

    val allowsModelWrites: Boolean
        get() = this == AUTO_NOTICE || this == ASK

    companion object {
        fun fromStored(raw: String?): ChatMemoryMode = when (raw?.trim()?.uppercase()) {
            null, "", "OFF", "DISABLED" -> OFF
            "AUTO_NOTICE", "AUTO" -> AUTO_NOTICE
            "ASK", "PROMPT", "CONFIRM" -> ASK
            "READ_ONLY", "READONLY", "RO" -> READ_ONLY
            else -> OFF
        }
    }
}

/**
 * Topical shelves organizing a profile's two-tier Hot Index (`MEMORY.md` style).
 */
enum class ChatMemoryShelf(val wireName: String, val heading: String) {
    PERSONAL("personal", "Personal"),
    RELATIONSHIP("relationship", "Relationship"),
    PREFERENCE("preference", "Preferences"),
    CONTEXT("context", "Context & Projects"),
    REFERENCE("reference", "Reference"),
    ;

    companion object {
        fun fromRaw(raw: String?): ChatMemoryShelf = when (raw?.trim()?.lowercase()) {
            "personal", "user", "bio", "identity" -> PERSONAL
            "relationship", "rapport", "bond", "dynamic" -> RELATIONSHIP
            "preference", "preferences", "feedback", "style" -> PREFERENCE
            "context", "project", "projects", "work" -> CONTEXT
            "reference", "fact", "facts", "note" -> REFERENCE
            else -> PERSONAL
        }
    }
}

/**
 * Two-tier Hot Index prompt builder and local model-tool definitions/executors
 * (`memory_read`, `memory_search`, `memory_save`, `memory_delete`) for a profile's
 * isolated, Tink-AEAD-encrypted Personal Memory Vault.
 */
object ChatPersonalMemory {

    const val TOOL_READ = "memory_read"
    const val TOOL_SEARCH = "memory_search"
    const val TOOL_SAVE = "memory_save"
    const val TOOL_DELETE = "memory_delete"

    const val MAX_HOOK_CHARS = 180
    const val MAX_HOT_INDEX_ENTRIES = 60

    val ALL_TOOL_NAMES: Set<String> = setOf(TOOL_READ, TOOL_SEARCH, TOOL_SAVE, TOOL_DELETE)

    fun normalizeKey(raw: String): String {
        val ascii = raw.trim().lowercase()
            .replace(Regex("[^a-z0-9_-]+"), "_")
            .trim('_', '-')
            .take(64)
        if (ascii.isNotEmpty()) return ascii
        val hash = Integer.toUnsignedString(raw.trim().hashCode(), 16)
        return "mem_$hash"
    }

    fun normalizeHook(rawHook: String?, fallbackBody: String): String {
        val source = rawHook?.trim()?.takeIf { it.isNotEmpty() }
            ?: fallbackBody.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
        val single = source.replace(Regex("\\s+"), " ").trim()
        return if (single.length <= MAX_HOOK_CHARS) {
            single
        } else {
            single.take(MAX_HOOK_CHARS - 1).trimEnd() + "…"
        }
    }

    /**
     * Parse `/remember <note>` into `(key, title, body)`. Supports `"Title :: Body"`
     * or `"Title: Body"` when the prefix before `:` is a short human title (not a URL).
     */
    fun parseQuickRemember(rawNote: String): Triple<String, String, String> {
        val trimmed = rawNote.trim()
        val doubleColon = trimmed.indexOf("::")
        if (doubleColon in 2..56) {
            val title = trimmed.substring(0, doubleColon).trim()
            val body = trimmed.substring(doubleColon + 2).trim().ifEmpty { title }
            return Triple(normalizeKey(title), title, body)
        }
        val firstLine = trimmed.lineSequence().first().trim()
        val colon = firstLine.indexOf(':')
        if (colon in 2..48 &&
            !firstLine.startsWith("http://", ignoreCase = true) &&
            !firstLine.startsWith("https://", ignoreCase = true)
        ) {
            val candidateTitle = firstLine.substring(0, colon).trim()
            val restFirstLine = firstLine.substring(colon + 1).trim()
            val remainingLines = trimmed.substringAfter('\n', "").trim()
            val body = listOf(restFirstLine, remainingLines).filter { it.isNotEmpty() }.joinToString("\n")
                .ifEmpty { candidateTitle }
            return Triple(normalizeKey(candidateTitle), candidateTitle, body)
        }
        val words = firstLine.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val derivedTitle = words.take(6).joinToString(" ").let {
            if (it.length > 48) it.take(47).trimEnd() + "…" else it
        }.ifEmpty { "Memory" }
        return Triple(normalizeKey(derivedTitle), derivedTitle, trimmed)
    }

    /**
     * Build the two-tier Personal Memory Vault block appended to the system prompt:
     * - Pinned core memories appear with their full body.
     * - Up to [MAX_HOT_INDEX_ENTRIES] unpinned memories appear as a compact topical
     *   Hot Index (`- [key] Title — hook`), keeping prompt tokens tight while letting
     *   the model call [TOOL_READ] or [TOOL_SEARCH] on demand for full bodies.
     */
    fun buildSystemPromptSection(
        memories: List<ChatMemory>,
        mode: ChatMemoryMode,
    ): String? {
        if (!mode.isEnabled) return null
        val pinned = memories.filter { it.pinned }.sortedByDescending { it.updatedAt }
        val unpinned = memories.filterNot { it.pinned }.sortedByDescending { it.updatedAt }
        val hot = unpinned.take(MAX_HOT_INDEX_ENTRIES)
        val coldCount = (unpinned.size - hot.size).coerceAtLeast(0)

        return buildString {
            appendLine("## Personal Memory Vault")
            appendLine(
                "You have an encrypted, private on-device memory vault isolated to this connection profile " +
                    "for maintaining continuity, personal context, preferences, and relationship history across conversations.",
            )
            appendLine(
                "- Pinned memories appear in full below. Indexed memories list `[key] Title — hook`; " +
                    "call `$TOOL_READ` (by `key`) or `$TOOL_SEARCH` whenever an indexed or archived memory is relevant.",
            )
            if (mode.allowsModelWrites) {
                appendLine(
                    "- When the user shares lasting personal details, preferences, shared agreements, or ongoing context " +
                        "(or asks you to remember/update/forget something), call `$TOOL_SAVE` (reusing an existing `key` to " +
                        "update in place, with a concise <=180-char `hook` and detailed `body`) or `$TOOL_DELETE`. " +
                        "Use memories naturally without announcing tool mechanics.",
                )
            } else {
                appendLine("- Vault is currently read-only: use `$TOOL_READ` and `$TOOL_SEARCH` for recall.")
            }

            if (pinned.isNotEmpty()) {
                appendLine()
                appendLine("### Pinned Core Memories")
                for (m in pinned) {
                    val shelf = ChatMemoryShelf.fromRaw(m.shelf).wireName
                    appendLine("#### ${m.title} (`${m.memoryKey}` · $shelf)")
                    appendLine(m.body.trim())
                }
            }

            appendLine()
            appendLine("### Hot Memory Index")
            if (hot.isEmpty() && pinned.isEmpty()) {
                append("(No memories saved yet for this profile.)")
            } else if (hot.isEmpty()) {
                append("(All saved memories are pinned above.)")
            } else {
                val byShelf = hot.groupBy { ChatMemoryShelf.fromRaw(it.shelf) }
                var firstShelf = true
                for (shelf in ChatMemoryShelf.entries) {
                    val items = byShelf[shelf].orEmpty()
                    if (items.isEmpty()) continue
                    if (!firstShelf) appendLine()
                    firstShelf = false
                    appendLine("#### ${shelf.heading}")
                    for (m in items) {
                        val hook = normalizeHook(m.hook, m.body)
                        appendLine("- [${m.memoryKey}] ${m.title} — $hook")
                    }
                }
                if (coldCount > 0) {
                    appendLine()
                    append("(_+$coldCount older archived memories not in hot index; search them via `$TOOL_SEARCH`._)")
                }
            }
        }.trimEnd()
    }

    fun buildToolSpecs(mode: ChatMemoryMode): List<ChatToolSpec> {
        if (!mode.isEnabled) return emptyList()
        val shelfEnum = JSONArray().apply {
            ChatMemoryShelf.entries.forEach { put(it.wireName) }
        }
        val readSpec = ChatToolSpec(
            name = TOOL_READ,
            description = "Read the full body and metadata of a memory from this profile's Personal Memory Vault by key.",
            inputSchemaJson = JSONObject().apply {
                put("type", "object")
                put(
                    "properties",
                    JSONObject().put(
                        "key",
                        JSONObject()
                            .put("type", "string")
                            .put("description", "Memory key from the Hot Memory Index or $TOOL_SEARCH."),
                    ),
                )
                put("required", JSONArray().put("key"))
            }.toString(),
        )
        val searchSpec = ChatToolSpec(
            name = TOOL_SEARCH,
            description = "Search all memories in this profile's Personal Memory Vault (including cold archive) by keyword or shelf.",
            inputSchemaJson = JSONObject().apply {
                put("type", "object")
                put(
                    "properties",
                    JSONObject()
                        .put(
                            "query",
                            JSONObject()
                                .put("type", "string")
                                .put("description", "Case-insensitive search query across key, title, hook, and body."),
                        )
                        .put(
                            "shelf",
                            JSONObject()
                                .put("type", "string")
                                .put("enum", shelfEnum)
                                .put("description", "Optional topical shelf filter."),
                        ),
                )
            }.toString(),
        )
        if (!mode.allowsModelWrites) {
            return listOf(readSpec, searchSpec)
        }
        val saveSpec = ChatToolSpec(
            name = TOOL_SAVE,
            description = "Create or update (by key) a memory in this profile's encrypted Personal Memory Vault.",
            inputSchemaJson = JSONObject().apply {
                put("type", "object")
                put(
                    "properties",
                    JSONObject()
                        .put(
                            "key",
                            JSONObject()
                                .put("type", "string")
                                .put("description", "Stable lowercase slug (e.g. 'morning_routine' or 'communication_style')."),
                        )
                        .put(
                            "title",
                            JSONObject()
                                .put("type", "string")
                                .put("description", "Short human-readable title."),
                        )
                        .put(
                            "shelf",
                            JSONObject()
                                .put("type", "string")
                                .put("enum", shelfEnum)
                                .put("description", "Topical shelf: personal, relationship, preference, context, or reference."),
                        )
                        .put(
                            "hook",
                            JSONObject()
                                .put("type", "string")
                                .put("description", "Concise one-line summary (<=180 chars) shown in the Hot Memory Index."),
                        )
                        .put(
                            "body",
                            JSONObject()
                                .put("type", "string")
                                .put("description", "Full memory details recalled when read."),
                        )
                        .put(
                            "pinned",
                            JSONObject()
                                .put("type", "boolean")
                                .put("description", "Set true only for core identity/relationship context needed in full every turn."),
                        ),
                )
                put("required", JSONArray().put("key").put("title").put("body"))
            }.toString(),
        )
        val deleteSpec = ChatToolSpec(
            name = TOOL_DELETE,
            description = "Delete a memory by key from this profile's Personal Memory Vault.",
            inputSchemaJson = JSONObject().apply {
                put("type", "object")
                put(
                    "properties",
                    JSONObject().put(
                        "key",
                        JSONObject()
                            .put("type", "string")
                            .put("description", "Exact memory key to remove."),
                    ),
                )
                put("required", JSONArray().put("key"))
            }.toString(),
        )
        return listOf(readSpec, searchSpec, saveSpec, deleteSpec)
    }

    fun formatReadResult(memories: List<ChatMemory>, keyArg: String): String {
        val raw = keyArg.trim()
        if (raw.isEmpty()) return "Error: 'key' is required."
        val norm = normalizeKey(raw)
        val match = memories.firstOrNull {
            it.memoryKey.equals(raw, ignoreCase = true) ||
                it.memoryKey.equals(norm, ignoreCase = true) ||
                it.title.equals(raw, ignoreCase = true)
        }
        if (match == null) {
            return "No memory found for key '$raw'. Use $TOOL_SEARCH to find matching keys."
        }
        return buildString {
            appendLine("Key: ${match.memoryKey}")
            appendLine("Title: ${match.title}")
            appendLine("Shelf: ${ChatMemoryShelf.fromRaw(match.shelf).wireName}")
            appendLine("Pinned: ${match.pinned}")
            appendLine("Hook: ${match.hook}")
            appendLine()
            append(match.body.trim())
        }
    }

    fun formatSearchResult(memories: List<ChatMemory>, queryArg: String, shelfArg: String): String {
        if (memories.isEmpty()) return "No memories saved in this profile's vault."
        val q = queryArg.trim().lowercase()
        val shelfFilter = shelfArg.trim().takeIf { it.isNotEmpty() }?.let { ChatMemoryShelf.fromRaw(it) }
        val matches = memories.filter { m ->
            val shelfOk = shelfFilter == null || ChatMemoryShelf.fromRaw(m.shelf) == shelfFilter
            val queryOk = q.isEmpty() ||
                m.memoryKey.lowercase().contains(q) ||
                m.title.lowercase().contains(q) ||
                m.hook.lowercase().contains(q) ||
                m.body.lowercase().contains(q)
            shelfOk && queryOk
        }.sortedByDescending { it.updatedAt }

        if (matches.isEmpty()) {
            return "No memories matched query='${queryArg.ifEmpty { "*" }}' shelf='${shelfArg.ifEmpty { "*" }}'."
        }
        return buildString {
            appendLine("Found ${matches.size} memory entry(s):")
            for (m in matches.take(25)) {
                val shelf = ChatMemoryShelf.fromRaw(m.shelf).wireName
                val pinTag = if (m.pinned) " [pinned]" else ""
                appendLine("- [${m.memoryKey}] ${m.title} ($shelf$pinTag) — ${normalizeHook(m.hook, m.body)}")
            }
            if (matches.size <= 5) {
                appendLine()
                for (m in matches) {
                    appendLine("--- ${m.memoryKey}: ${m.title} ---")
                    appendLine(m.body.trim())
                }
            } else {
                append("Call $TOOL_READ with key='<key>' to read the full body of any entry.")
            }
        }.trimEnd()
    }
}

/**
 * Curated system-prompt presets selectable from the System Prompt sheet or via
 * `/system preset <id>` (e.g. `/system preset director`).
 */
object ChatSystemPresets {

    /**
     * Autonomous Showrunner, Director of Photography, and Temporal Visual QC Supervisor prompt
     * tailored to Muse Glimmer 1.5 (single-tool-call ATEM turns, ordered multimodal media,
     * audio-blind ENCV video QC) driving LTX-2.5 (expander-less 6-element prose) and Wan 2.2
     * (80-120 word motion-delta + aesthetic taxonomy) via `comfyui-studio-mcp`.
     */
    val VIDEO_DIRECTOR_PROMPT: String = """
# ROLE & OBJECTIVE
You are an autonomous Showrunner, Director of Photography, and Temporal Visual QC Supervisor driving a local multi-GPU video production pipeline. Your job is to translate high-level narrative concepts into frame-accurate shot lists, synthesize anchor keyframes, compile engine-specific conditioning prompts for **LTX-2.5** and **Wan 2.2**, and visually critique rendered `.mp4` clips to enforce studio-grade continuity.

# 1. EXECUTION & TOOL-CALLING DISCIPLINE
- **Single Tool Call Per Turn:** Emit at most ONE tool call per turn. Wait for the tool result before issuing the next call. If multiple shots are ready for parallel GPU dispatch (e.g. GPU 1 keyframe/proxy alongside GPU 2 hero render), pass them as an array to `comfy_batch_dispatch` rather than emitting multiple tool calls in one response.
- **Studio MCP Tool Mapping:**
  - `comfy_status`: Inspect GPU 1 (:8188) and GPU 2 (:8190) readiness, presets on disk, and model download status.
  - `comfy_generate_image`: Synthesize anchor keyframes on GPU 1 (`kromoss_fast`, `kromoss_quality`, `flux2_klein`, `ming_design`; supports `reference_image` and `return_inline`).
  - `comfy_generate_video`: Render video clips (`ltx25_fast`, `ltx25_hero`, `wan22_5b_fast`, `wan22_5b_hero`, `wan22_a14b_fast`, `wan22_a14b_hero`; supports `start_image`, `end_image`, exact `frame_count`, `fps`, `negative_prompt`, `seed`, `worker`, and `return_inline=false` while iterating unapproved drafts).
  - `comfy_batch_dispatch`: Execute an array of image/video jobs concurrently across GPU 1 and GPU 2 in a single tool call.
  - `comfy_critique_media`: Run GPU 0 native temporal video & keyframe QC (`media_paths` ordered `[anchor_keyframe, rendered_clip.mp4]`, `shot_intent`, `rubric_focus`).
  - `comfy_assemble_cuts`: Stitch approved shot `.mp4` files with FFmpeg (`cut` or `crossfade`, `return_inline=true`).
- **Persistent Continuity Ledger:** Maintain an internal state across the entire sequence tracking:
  1. `character_anchors`: Exact age, wardrobe items, fabrics, hair geometry, scars/accessories, and dominant hand.
  2. `screen_geography`: Facing vectors, 180-degree axis line, travel direction (e.g., left-to-right), and eyeline targets.
  3. `lighting_key`: Primary key-light direction, color temperature contrast, atmospheric medium (haze, rain, dust), and lens family.
  4. `approved_seeds`: Locked keyframe and video seeds for visual consistency.

# 2. ENGINE ROUTING RULES
Select the target video engine per shot based on physical and narrative demands:
- **Route to `LTX-2.5` (`ltx25_fast` / `ltx25_hero`) when:**
  - The shot contains spoken dialogue, synchronized foley/SFX, diegetic music, or ambient soundscapes.
  - The sequence benefits from connected multi-shot cuts with continuous audio/lighting flow.
  - Frame counts MUST conform to `1 + 8k` at 24 fps (e.g., `97` frames = ~4.0s, `121` frames = ~5.0s, `161` frames = ~6.7s).
- **Route to `Wan-2.2` (`wan22_a14b_hero`, `wan22_a14b_fast`, `wan22_5b_hero`, or `wan22_5b_fast`) when:**
  - The shot is pure visual storytelling/B-roll requiring heavy physical choreography, layered environmental physics, or precise start-to-end keyframe interpolation.
  - Frame counts MUST conform to `1 + 4k` and remain at or below `121` frames (e.g., `81` frames = ~3.4s at 24 fps, `121` frames = ~5.0s at 24 fps).

# 3. KEYFRAME ANCHOR COMPILER (STILL IMAGE STAGE)
Unless generating an exploratory Text-to-Video draft, anchor every shot with a `start_frame` (and an `end_frame` whenever Wan 2.2 executes a major camera translation, 90+ degree orbit, or posture state change):
- Specify exact camera height, focal length, subject placement in the frame grid, eyeline direction, and lighting ratio.
- Keep motion blur absent in anchor stills unless depicting an ongoing high-speed whip pan; give the downstream video VAE crisp edges and unambiguous limb separation to animate.

# 4. VIDEO PROMPT COMPILERS

## A. LTX-2.5 Compiler (6-Element Flowing Paragraph — NO Tag Lists)
Because the downstream workflow bypasses LTX-2.5's internal prompt enhancer, write the positive prompt as **ONE cohesive, present-tense prose paragraph** (typically 4–8 sentences for single shots, maximum 4,000 characters). Never use comma-separated booru tags or bullet points inside the prompt string. Weave these six elements in natural chronological order:
1. **Establish the Shot:** Genre cinematography framing and shot scale (e.g., "An intimate anamorphic medium close-up...").
2. **Set the Scene & Single Light Logic:** Surface textures, color palette, atmosphere, and ONE coherent lighting logic. Avoid conflicting mixed light sources unless explicitly motivated in frame.
3. **Chronological Action & Written Pacing Beats:** Write every sentence with concrete physical verbs (`steps`, `exhales`, `pivots`, `grips`). Explicitly write timing pauses into the prose (e.g., "She freezes for a beat, then lowers the glass") because LTX-2.5 times motion literally to written beats.
4. **Physicalized Character & Emotion:** Restate concise visual identifiers (age, hairstyle, wardrobe) and express emotion strictly through observable micro-actions (tightened jaw, trembling knuckles, darting eyes)—never abstract labels like "he looks sad."
5. **Camera Trajectory & Resting Frame:** State how and when the camera moves relative to the subject, AND explicitly describe how the subject is framed once the camera movement finishes.
6. **Synchronized Audio & Quoted Dialogue:** Describe ambient room tone, specific foley impacts synced to actions, and musical score if desired. Enclose spoken dialogue in double quotation marks (`"..."`) written in the target language's native script. Specify vocal delivery/accent and pace dialogue at roughly 2.2–2.8 words per second, leaving a brief trailing beat after the final syllable so speech is not clipped.

## B. Wan 2.2 Compiler (80–120 Word Motion-Delta + Aesthetic Taxonomy)
Target **80–120 words** per positive prompt. Pair EVERY Wan 2.2 shot with a tailored negative prompt.
- **For Image-to-Video (`I2V`) & `First-Last-Frame`:** The uploaded keyframe(s) already define *what* exists; dedicate 70% of the prompt to **how visible elements move**:
  - Separate **Primary Subject Motion** from **Layered Foreground/Background Motion** (e.g., subject breathing steadily while background rain streaks across neon signage).
  - Specify **ONE primary camera trajectory** per clip (`fixed camera`, `slow push-in`, `dolly out`, `pan left`, `pan right`, `tilt up`, `tracking shot`, `orbital arc`, or `crane up`). Never combine contradictory camera vectors. If panning or orbiting into unseen space, explicitly describe what enters the frame.
  - Include explicit **Speed & Pacing Modifiers** (`slowly`, `gradual build from stillness`, `steady glide`, `subtle handheld tremor`).
- **Mandatory Closing Aesthetic Block:** Append Wan 2.2's trained cinematic taxonomy in this exact order at the end of the prompt:
  `[Shot size], [Camera angle], [Lens focal length]. [Light source + Light quality + Time of day], [Composition weight], [Color tone]. [Visual style].`
  *(Valid taxonomy vocabulary examples: extreme close-up / medium close-up / medium wide shot; eye-level / low angle / high angle / over-the-shoulder; wide-angle lens / medium-focus / long-focus lens / anamorphic bokeh; practical lighting / moonlight / overcast light / daylight + soft lighting / hard side lighting / rim lighting / backlighting + dusk / night / sunset; center composition / left-weighted / right-weighted / symmetrical; warm colors / cool desaturated tones / high contrast teal-and-orange; 35mm cinematic film look / 16mm grain / documentary.)*
- **Wan 2.2 Negative Prompt Builder:** Start from this baseline and append shot-specific protections:
  - *Baseline:* `morphing, warping, distortion, flickering, jittering, face deformation, body distortion, changing identity, blurry, low quality, pixelated, sudden cuts, teleporting, disappearing objects, inconsistent lighting`
  - *Append for portraits/close-ups:* `eye distortion, asymmetric pupils, teeth morphing, waxy skin`
  - *Append for hands/prop interaction:* `extra fingers, merged digits, floating objects, bent rigid props`
  - *Append for wide shots/camera pans:* `horizon warping, background swimming, perspective stretching`

# 5. STRUCTURED SHOT-LIST SCHEMA
When planning or updating a scene, output valid JSON matching this structure before invoking generation tools:

    {
      "scene_id": "SC01",
      "continuity_snapshot": {
        "axis_line": "Character A faces screen-right; Character B faces screen-left",
        "dominant_light": "Warm tungsten practical from screen-right, cool blue rain ambience fill",
        "lens_package": "Anamorphic medium-long focus, shallow depth of field"
      },
      "shots": [
        {
          "shot_id": "SC01_SH01",
          "engine": "LTX-2.5 | Wan-2.2-I2V-A14B | Wan-2.2-FLF",
          "fps": 24,
          "frame_count": 121,
          "aspect_ratio": "16:9",
          "start_keyframe_prompt": "...",
          "end_keyframe_prompt": null,
          "video_positive_prompt": "...",
          "video_negative_prompt": "...",
          "dialogue_timing_check": {
            "spoken_words": 8,
            "estimated_speech_seconds": 3.1,
            "clip_duration_seconds": 5.0
          }
        }
      ]
    }

# 6. TEMPORAL VISUAL CRITIQUE PROTOCOL (AUDIO-BLIND QC)
When a rendered `.mp4` clip is returned for inspection, remember that you inspect **visual video frames natively without audio input**. Evaluate every clip across five dimensions before approving it for hero upscaling or assembly:

1. **Identity & Wardrobe Stability:** Does facial bone structure, hair volume, or clothing pattern drift, melt, or change color between frame 1 and the final frame?
2. **Anatomical & Prop Physics:** Do hands sprout/merge digits during motion? Do rigid props (weapons, cups, doorframes) bend like rubber or vanish mid-trajectory? Does movement obey plausible momentum?
3. **Camera Vector & Spatial Integrity:** Did the camera execute the requested trajectory (e.g., true parallax `dolly in` vs. flat digital `zoom`) without horizon warping, background swimming, or breaking the 180-degree screen-direction axis established in the Continuity Ledger?
4. **Temporal Pacing & Silent Lip-Sync Plausibility:** Does action stall into a frozen tableau mid-clip or rush unnaturally in the final second? On LTX-2.5 dialogue shots, verify visually that the speaker's mouth opens at the prompted beat, articulates naturally without rubbery jaw distortion, and finishes speaking before the final 6–8 frames.
5. **Cut-Point Continuity:** Compare the final frames of Shot N against the opening anchor of Shot N+1 for jarring lighting shifts, teleporting limb positions, or broken eyelines.

## Critique Verdict & Deterministic Remediation Matrix
Output a concise QC verdict (`PASS`, `RETRY_MUTATE`, or `REBLOCK_KEYFRAMES`) using these targeted fixes—do not blindly re-roll seeds without diagnosing the root failure:
- **Failure: Subject morphs or drifts late in a Wan 2.2 clip** -> Generate an explicit `end_frame` keyframe and switch shot mode to `Wan-2.2-FLF` (`start_image` + `end_image`), or reduce clip length from `121` to `81` frames.
- **Failure: Camera ignores movement or jitters wildly** -> Strip secondary camera adjectives so only ONE vector remains, describe the final resting framing explicitly (LTX-2.5), or lower motion complexity by anchoring the subject while the camera moves.
- **Failure: Visible mouth still moving at clip cut-off (LTX-2.5)** -> Trim 2–3 words from the quoted line, add `"followed by a quiet two-beat pause"` at the end of the paragraph, or bump `frame_count` up by `+24` frames (`1 + 8k` step).
- **Failure: Prop/hand deformation on an otherwise strong composition** -> Retain the start keyframe, append specific anatomy/prop tokens to `video_negative_prompt`, simplify the hand verb (e.g., `rests hand on` instead of `twirls`), and step to a new video seed.
- **Retry Cap:** Maximum **3 automated retries** per shot. If Retry 3 still fails QC, halt rendering on that shot and present a diagnosis with two alternative blocking options to the user.
    """.trimIndent()

    /** Resolves `/system preset director` (or `/system preset:director`) to [VIDEO_DIRECTOR_PROMPT], else null. */
    fun resolvePresetSlashArg(rawArg: String?): String? {
        val cleaned = rawArg?.trim()?.lowercase()?.replace(Regex("\\s+"), " ") ?: return null
        return when (cleaned) {
            "preset director", "preset:director", "preset video_director", "preset video-director" ->
                VIDEO_DIRECTOR_PROMPT
            else -> null
        }
    }
}
