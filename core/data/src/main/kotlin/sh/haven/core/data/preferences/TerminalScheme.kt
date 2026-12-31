package sh.haven.core.data.preferences

import org.json.JSONArray
import org.json.JSONObject
import sh.haven.core.data.preferences.UserPreferencesRepository.TerminalColorScheme
import java.util.Locale
import java.util.UUID

/**
 * A terminal colour scheme as the rest of the app sees it: one of the built-in
 * [TerminalColorScheme] entries, or one the user made themselves.
 *
 * [key] is what gets persisted, in preferences and on connection profiles: the
 * enum name for a built-in scheme, or [CUSTOM_KEY_PREFIX] plus a random id for a
 * user's own, so renaming a scheme never breaks the places that use it.
 */
data class TerminalScheme(
    val key: String,
    val label: String,
    val background: Long,
    val foreground: Long,
    /** 16 entries, in the order documented on [TerminalColorScheme.ansi]. */
    val ansi: List<Long>,
) {
    init {
        require(ansi.size == ANSI_COLORS) { "$key has ${ansi.size} ANSI colours, expected $ANSI_COLORS" }
    }

    /** True for a scheme the user made. Its palette always applies: they chose those colours. */
    val isCustom: Boolean get() = key.startsWith(CUSTOM_KEY_PREFIX)

    /** See [TerminalColorScheme.isDynamic]. */
    val isDynamic: Boolean get() = key == TerminalColorScheme.MATERIAL_YOU.name

    /** [ansi] as a 16-entry ARGB IntArray, ready for `applyColorScheme`. */
    fun ansiPaletteArgb(): IntArray = IntArray(ANSI_COLORS) { ansi[it].toInt() }

    companion object {
        const val ANSI_COLORS = 16
        const val CUSTOM_KEY_PREFIX = "custom:"
        const val MAX_LABEL_LENGTH = 40

        private val HEX = Regex("#?([0-9a-fA-F]{6})")

        fun newCustomKey(): String = CUSTOM_KEY_PREFIX + UUID.randomUUID().toString().take(8)

        /** The scheme stored as [key], or null when it is unknown, for instance because it was deleted. */
        fun resolve(key: String?, custom: List<TerminalScheme>): TerminalScheme? =
            custom.find { it.key == key } ?: TerminalColorScheme.entries.find { it.name == key }?.scheme

        /** Every scheme: the built-in ones, then the user's [custom] ones. */
        fun all(custom: List<TerminalScheme>): List<TerminalScheme> =
            TerminalColorScheme.entries.map { it.scheme } + custom

        /** The scheme whose key, or else whose name, is [name], ignoring case. */
        fun find(name: String, custom: List<TerminalScheme>): TerminalScheme? {
            val all = all(custom)
            return all.find { it.key.equals(name, ignoreCase = true) }
                ?: all.find { it.label.equals(name, ignoreCase = true) }
        }

        /** Parses `#RRGGBB` or `RRGGBB` to an opaque ARGB long, or null when it is neither. */
        fun parseHex(value: String?): Long? =
            value?.trim()?.let(HEX::matchEntire)?.let { 0xFF000000L or it.groupValues[1].toLong(16) }

        fun formatHex(color: Long): String = "#%06X".format(Locale.ROOT, color and 0xFFFFFF)

        fun encodeList(schemes: List<TerminalScheme>): String = JSONArray().apply {
            schemes.forEach { scheme ->
                put(
                    JSONObject()
                        .put("key", scheme.key)
                        .put("name", scheme.label)
                        .put("background", formatHex(scheme.background))
                        .put("foreground", formatHex(scheme.foreground))
                        .put("ansi", JSONArray(scheme.ansi.map(::formatHex))),
                )
            }
        }.toString()

        /** Reads [encodeList]'s output. An entry that is not a complete custom scheme is skipped. */
        fun decodeList(json: String?): List<TerminalScheme> {
            val array = json?.let { runCatching { JSONArray(it) }.getOrNull() } ?: return emptyList()
            return (0 until array.length())
                .mapNotNull { index -> array.optJSONObject(index)?.let(::decode) }
                .distinctBy { it.key }
        }

        private fun decode(entry: JSONObject): TerminalScheme? {
            val key = entry.optString("key").takeIf { it.startsWith(CUSTOM_KEY_PREFIX) } ?: return null
            val ansi = entry.optJSONArray("ansi") ?: return null
            val colors = (0 until ansi.length()).mapNotNull { parseHex(ansi.optString(it)) }
            if (ansi.length() != ANSI_COLORS || colors.size != ANSI_COLORS) return null
            return TerminalScheme(
                key = key,
                label = entry.optString("name").ifBlank { return null },
                background = parseHex(entry.optString("background")) ?: return null,
                foreground = parseHex(entry.optString("foreground")) ?: return null,
                ansi = colors,
            )
        }
    }
}
