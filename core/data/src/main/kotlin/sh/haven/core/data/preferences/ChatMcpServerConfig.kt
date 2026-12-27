package sh.haven.core.data.preferences

import org.json.JSONArray
import org.json.JSONObject
import sh.haven.core.data.agent.McpToolCategory

/**
 * How Haven's built-in on-device MCP tools are exposed to AI chat turns:
 * - [CATEGORIES]: directly expose compact schemas for the selected [McpToolCategory] groups.
 * - [LAZY]: expose two compact discovery/dispatch meta-tools (`haven_list_tools` and
 *   `haven_call_tool`, ~600 tokens total) covering all enabled Haven MCP tools.
 */
enum class ChatHavenMcpMode {
    CATEGORIES,
    LAZY,
    ;

    companion object {
        fun fromStored(raw: String?): ChatHavenMcpMode =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: CATEGORIES
    }
}

/**
 * Built-in Haven MCP integration state for AI chat.
 *
 * Enabling this starts Haven's loopback MCP server if off, pairs the in-app
 * [CLIENT_NAME] client with a dedicated device-local Bearer token (stored encrypted
 * under [TOKEN_PREF_KEY_NAME]), and dials `127.0.0.1` directly without routing over
 * any remote profile tunnel. Per-tool consent prompts continue to apply as configured.
 */
data class ChatHavenMcpConfig(
    val enabled: Boolean = false,
    val mode: ChatHavenMcpMode = ChatHavenMcpMode.CATEGORIES,
    val categories: Set<McpToolCategory> = DEFAULT_CATEGORIES,
    val bearerToken: String? = null,
) {
    companion object {
        const val CLIENT_NAME = "haven-chat"
        const val BUILTIN_SERVER_ID = "__haven_builtin__"
        const val BUILTIN_SERVER_NAME = "Haven"
        const val DEFAULT_LOCAL_URL = "http://127.0.0.1:8730/mcp"
        const val TOKEN_PREF_KEY_NAME = "chat_haven_mcp_token"

        val SELECTABLE_CATEGORIES: List<McpToolCategory> = listOf(
            McpToolCategory.CONNECTIONS,
            McpToolCategory.TERMINAL,
            McpToolCategory.FILES,
            McpToolCategory.DESKTOP,
            McpToolCategory.GUEST,
            McpToolCategory.USB,
            McpToolCategory.KEYS,
            McpToolCategory.MAIL,
            McpToolCategory.RCLONE,
            McpToolCategory.SENSES,
            McpToolCategory.AGENT,
        )

        val DEFAULT_CATEGORIES: Set<McpToolCategory> = linkedSetOf(
            McpToolCategory.CONNECTIONS,
            McpToolCategory.TERMINAL,
            McpToolCategory.FILES,
        )
    }
}

/**
 * External streamable-HTTP MCP server configured for AI chat tool execution (#807).
 *
 * When stored in DataStore (`chat_mcp_servers`), [bearerToken] is wrapped with
 * `CredentialEncryption` (`ENC:...`). When exported by `BackupService`,
 * [bearerToken] is decrypted into the PBKDF2-AES-GCM backup envelope and
 * re-encrypted with the target device's Keystore on import.
 */
data class ChatMcpServerConfig(
    val id: String,
    val name: String,
    val url: String,
    val bearerToken: String? = null,
    val enabled: Boolean = true,
) {
    companion object {
        const val PREF_KEY_NAME = "chat_mcp_servers"

        fun encodeList(
            servers: List<ChatMcpServerConfig>,
            encryptToken: (String) -> String,
        ): String = JSONArray().apply {
            servers.forEach { s ->
                val cleanUrl = s.url.trim()
                if (cleanUrl.isEmpty()) return@forEach
                val cleanName = s.name.trim().ifEmpty { cleanUrl }
                val cleanToken = s.bearerToken?.trim()?.takeIf { it.isNotEmpty() }
                put(
                    JSONObject().apply {
                        put("id", s.id)
                        put("name", cleanName)
                        put("url", cleanUrl)
                        put("bearerToken", cleanToken?.let(encryptToken) ?: JSONObject.NULL)
                        put("enabled", s.enabled)
                    },
                )
            }
        }.toString()

        fun decodeList(
            raw: String?,
            decryptToken: (String) -> String?,
        ): List<ChatMcpServerConfig> {
            if (raw.isNullOrBlank()) return emptyList()
            return runCatching {
                val arr = JSONArray(raw)
                buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val id = obj.optString("id").trim()
                        val url = obj.optString("url").trim()
                        if (id.isEmpty() || url.isEmpty()) continue
                        val name = obj.optString("name").trim().ifEmpty { url }
                        val rawToken = if (obj.isNull("bearerToken")) null else obj.optString("bearerToken").trim()
                        val token = rawToken?.takeIf { it.isNotEmpty() }?.let(decryptToken)
                        val enabled = obj.optBoolean("enabled", true)
                        add(
                            ChatMcpServerConfig(
                                id = id,
                                name = name,
                                url = url,
                                bearerToken = token,
                                enabled = enabled,
                            ),
                        )
                    }
                }
            }.getOrDefault(emptyList())
        }
    }
}
