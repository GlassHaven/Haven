package sh.haven.app.agent

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import sh.haven.core.data.agent.ConsentLevel
import sh.haven.core.data.preferences.TerminalScheme
import sh.haven.core.data.preferences.UserPreferencesRepository
import sh.haven.core.mcp.McpError

/**
 * MCP surface for terminal colour schemes: the same list, copy, edit and delete
 * the Settings editor offers. Choosing which scheme is in use stays with
 * `set_preference` (`terminal_color_scheme` and its light/dark variants).
 */
internal class TerminalSchemeToolProvider(
    private val preferencesRepository: UserPreferencesRepository,
) : ToolProvider {

    override fun tools(): Map<String, ToolHandler> = toolMapOf(
        "list_terminal_color_schemes" to ToolHandler(
            description = "List the terminal colour schemes: Haven's built-in ones and those the user made. Each: { key, name, custom, dynamic, background, foreground, ansi } with colours as #RRGGBB; ansi holds 16 entries, 0..7 normal then 8..15 bright, each in the order black, red, green, yellow, blue, magenta, cyan, white. background is the terminal's own background and is separate from ansi[0]. dynamic marks Material You, whose listed colours are fallbacks because the real ones follow the device theme. Also returns `active`: the key of the scheme set in terminal_color_scheme (a connection's own scheme, or terminal_auto_switch_scheme, can override it). Apply a scheme with set_preference.",
            inputSchema = emptyObjectSchema(),
            consentLevel = ConsentLevel.NEVER,
        ) { _ -> list() },

        "save_terminal_color_scheme" to ToolHandler(
            description = "Create or edit a colour scheme of the user's own. To edit, pass `scheme`; to create, omit it and pass `name`, with `base` as the scheme to copy (default: the one set in terminal_color_scheme). Material You cannot be the base, because its real colours exist only on screen. Colours you leave out keep the edited or copied scheme's values. Built-in schemes cannot be edited, only copied. Open terminals using an edited scheme are recoloured at once. Does not switch to a new scheme: call set_preference with terminal_color_scheme and the returned key. Returns the saved scheme in list_terminal_color_schemes' shape.",
            inputSchema = objectSchema {
                string("scheme", "Key or name of the user's scheme to edit. Omit to create one.")
                string("base", "When creating: key or name of the scheme to copy, e.g. NORD.")
                string("name", "Display name, up to ${TerminalScheme.MAX_LABEL_LENGTH} characters. Required when creating; renames when editing.")
                string("background", "Terminal background, #RRGGBB.")
                string("foreground", "Default text colour, #RRGGBB.")
                stringArray("ansi", "All 16 ANSI colours as #RRGGBB, in list_terminal_color_schemes' order.")
            },
            consentLevel = ConsentLevel.ONCE_PER_SESSION,
            summarise = { args ->
                val target = args.optString("scheme")
                if (target.isBlank()) "Create terminal colour scheme \"${args.optString("name")}\"?"
                else "Edit terminal colour scheme ${promptLabel(target)}?"
            },
        ) { args -> save(args) },

        "delete_terminal_color_scheme" to ToolHandler(
            description = "Delete a colour scheme the user made. Cannot be undone. Any setting or connection using it goes back to the default scheme. Built-in schemes cannot be deleted.",
            inputSchema = objectSchema {
                string("scheme", "Key or name of the user's scheme.", required = true)
            },
            consentLevel = ConsentLevel.EVERY_CALL,
            summarise = { args -> "Delete terminal colour scheme ${promptLabel(args.optString("scheme"))}?" },
        ) { args -> delete(args) },
    )

    private suspend fun list(): JSONObject = JSONObject()
        .put("active", preferencesRepository.terminalColorScheme.first().key)
        .put("schemes", JSONArray(TerminalScheme.all(custom()).map(::toJson)))

    private suspend fun save(args: JSONObject): JSONObject {
        val custom = custom()
        val target = args.optString("scheme").trim()
        val name = args.optString("name").trim()
        val base = args.optString("base").trim()
        val start = when {
            target.isNotEmpty() && base.isNotEmpty() ->
                throw McpError(-32602, "base is only for creating a colour scheme; omit it when passing scheme")
            target.isNotEmpty() -> findCustom(target, custom)
            name.isEmpty() -> throw McpError(-32602, "name is required to create a colour scheme")
            else -> {
                val source =
                    if (base.isEmpty()) preferencesRepository.terminalColorScheme.first()
                    else find(base, TerminalScheme.all(custom))
                if (source.isDynamic) {
                    throw McpError(-32602, "${source.label} follows the device theme and cannot be copied. Pass another base.")
                }
                source.copy(key = TerminalScheme.newCustomKey(), label = name)
            }
        }
        val saved = start.copy(
            label = name.ifEmpty { start.label },
            background = color(args, "background") ?: start.background,
            foreground = color(args, "foreground") ?: start.foreground,
            ansi = ansi(args) ?: start.ansi,
        )
        if (saved.label.length > TerminalScheme.MAX_LABEL_LENGTH) {
            throw McpError(-32602, "name is longer than ${TerminalScheme.MAX_LABEL_LENGTH} characters")
        }
        // Agents pick schemes by name, so a new or changed one must not be ambiguous.
        val renamed = target.isEmpty() || saved.label != start.label
        if (renamed && TerminalScheme.all(custom).any { it.key != saved.key && matches(it, saved.label) }) {
            throw McpError(-32602, "A colour scheme named \"${saved.label}\" already exists")
        }
        preferencesRepository.saveTerminalCustomScheme(saved)
        return toJson(saved)
    }

    private suspend fun delete(args: JSONObject): JSONObject {
        val scheme = findCustom(args.optString("scheme").trim(), custom())
        preferencesRepository.deleteTerminalCustomScheme(scheme.key)
        return JSONObject().put("deleted", scheme.key).put("name", scheme.label)
    }

    private suspend fun custom(): List<TerminalScheme> = preferencesRepository.terminalCustomSchemes.first()

    private fun matches(scheme: TerminalScheme, name: String): Boolean =
        scheme.key.equals(name, ignoreCase = true) || scheme.label.equals(name, ignoreCase = true)

    private fun find(name: String, schemes: List<TerminalScheme>): TerminalScheme =
        findOrNull(name, schemes) ?: throw McpError(
            -32602,
            "Unknown colour scheme \"$name\". Valid: ${schemes.joinToString(", ") { it.label }}",
        )

    /** By key, or else by name. The editor allows repeated names, so a shared one is refused, not guessed. */
    private fun findOrNull(name: String, schemes: List<TerminalScheme>): TerminalScheme? {
        schemes.find { it.key.equals(name, ignoreCase = true) }?.let { return it }
        val named = schemes.filter { it.label.equals(name, ignoreCase = true) }
        if (named.size > 1) {
            throw McpError(
                -32602,
                "More than one colour scheme is named \"$name\". Pass a key: ${named.joinToString(", ") { it.key }}",
            )
        }
        return named.singleOrNull()
    }

    /** One of the user's own schemes, even when a built-in one has the same name. */
    private fun findCustom(name: String, custom: List<TerminalScheme>): TerminalScheme {
        findOrNull(name, custom)?.let { return it }
        val builtIn = find(name, TerminalScheme.all(custom))
        throw McpError(
            -32602,
            "\"${builtIn.label}\" is built in and cannot be changed. Create a copy with save_terminal_color_scheme and base.",
        )
    }

    /** Names the scheme in a consent prompt, where an agent may have passed only its key. */
    private fun promptLabel(target: String): String {
        val label = runBlocking { custom() }.find { it.key.equals(target.trim(), ignoreCase = true) }?.label
        return if (label == null) "\"$target\"" else "\"$label\" ($target)"
    }

    private fun color(args: JSONObject, key: String): Long? {
        if (args.isNull(key)) return null
        return parse(args.optString(key), key)
    }

    private fun ansi(args: JSONObject): List<Long>? {
        if (args.isNull("ansi")) return null
        val array = args.optJSONArray("ansi")
        if (array == null || array.length() != TerminalScheme.ANSI_COLORS) {
            throw McpError(-32602, "ansi must be an array of ${TerminalScheme.ANSI_COLORS} #RRGGBB strings")
        }
        return List(array.length()) { parse(array.optString(it), "ansi[$it]") }
    }

    private fun parse(value: String, field: String): Long = TerminalScheme.parseHex(value)
        ?: throw McpError(-32602, "$field must be a #RRGGBB colour, got \"$value\"")

    private fun toJson(scheme: TerminalScheme): JSONObject = JSONObject()
        .put("key", scheme.key)
        .put("name", scheme.label)
        .put("custom", scheme.isCustom)
        .put("dynamic", scheme.isDynamic)
        .put("background", TerminalScheme.formatHex(scheme.background))
        .put("foreground", TerminalScheme.formatHex(scheme.foreground))
        .put("ansi", JSONArray(scheme.ansi.map(TerminalScheme::formatHex)))
}
