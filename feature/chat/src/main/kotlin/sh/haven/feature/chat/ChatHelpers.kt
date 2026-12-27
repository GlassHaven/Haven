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
