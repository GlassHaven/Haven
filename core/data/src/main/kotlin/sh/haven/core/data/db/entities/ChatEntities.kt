package sh.haven.core.data.db.entities

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import java.util.UUID

/**
 * A chat conversation bound to an OPENAI connection profile. Ephemeral
 * conversations (the default) never touch this table; a conversation only
 * exists here after the user opts in to saving it from the chat screen.
 *
 * Message bodies are encrypted at rest (`ENC:`+Base64 via
 * `CredentialEncryption`) — the encrypt/decrypt boundary is
 * `ChatRepository`, mirroring how `sshPassword` is handled on profiles.
 */
@Entity(tableName = "chat_conversations")
data class ChatConversation(
    @PrimaryKey
    val id: String = UUID.randomUUID().toString(),
    val profileId: String,
    /** Display title; derived from the first user message until renamed. */
    val title: String,
    val createdAt: Long = System.currentTimeMillis(),
    /** When the user opted in to saving (0 = created unsaved — see below). */
    val savedAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

/**
 * One message in a saved [ChatConversation]. [content] is encrypted at rest.
 */
@Entity(tableName = "chat_messages", indices = [Index("conversationId")])
data class ChatMessage(
    @PrimaryKey
    val id: String = UUID.randomUUID().toString(),
    val conversationId: String,
    /** "user" / "assistant" / "system". */
    val role: String,
    /** Plaintext in memory; `ENC:`-encrypted in the row. */
    val content: String,
    /** Model that produced an assistant message; null for user/system. */
    val model: String? = null,
    /**
     * Assistant reasoning / thinking trace (`reasoning_content` / `thinking`).
     * Plaintext in memory; `ENC:`-encrypted in the row, same boundary as [content].
     */
    val reasoning: String? = null,
    /**
     * Attached images (vision) as a JSON array of `{mimeType, base64}` —
     * plaintext in memory; the whole serialized string is `ENC:`-encrypted in
     * the row, same boundary as [content]. Null for plain text turns.
     */
    val attachments: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
)

/**
 * One entry in a connection profile's isolated, encrypted Personal Memory Vault.
 *
 * Scoped strictly to [profileId] so personal/relationship context built with a
 * private local model is never sent to external cloud profiles. [title], [hook]
 * (concise <=180-char hot-index summary), and [body] (full memory note recalled
 * on demand or pinned) are `ENC:`-encrypted at rest via `CredentialEncryption`
 * across `ChatRepository`, matching saved [ChatMessage] bodies.
 */
@Entity(
    tableName = "chat_memories",
    indices = [
        Index(value = ["profileId", "memoryKey"], unique = true),
        Index(value = ["profileId"]),
    ],
)
data class ChatMemory(
    @PrimaryKey
    val id: String = UUID.randomUUID().toString(),
    val profileId: String,
    /** Stable lowercase slug (`a-z0-9_-`), unique per [profileId] for clean upserts. */
    val memoryKey: String,
    /** Topical shelf: `"personal"`, `"relationship"`, `"preference"`, `"context"`, or `"reference"`. */
    val shelf: String = "personal",
    /** Human title; plaintext in memory, `ENC:`-encrypted in SQLite. */
    val title: String,
    /** Concise <=180-char hot-index hook; plaintext in memory, `ENC:`-encrypted in SQLite. */
    val hook: String,
    /** Full memory body; plaintext in memory, `ENC:`-encrypted in SQLite. */
    val body: String,
    /** When true, full [body] is always injected alongside the hot index on every turn. */
    val pinned: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)
