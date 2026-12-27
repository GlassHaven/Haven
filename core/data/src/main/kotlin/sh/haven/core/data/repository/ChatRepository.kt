package sh.haven.core.data.repository

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import sh.haven.core.data.db.ChatConversationDao
import sh.haven.core.data.db.ChatMemoryDao
import sh.haven.core.data.db.ChatMessageDao
import sh.haven.core.data.db.entities.ChatConversation
import sh.haven.core.data.db.entities.ChatMemory
import sh.haven.core.data.db.entities.ChatMessage
import sh.haven.core.security.CredentialEncryption
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Persistence for opt-in-saved chat conversations and per-profile Personal
 * Memory Vaults. Everything crossing the DAO boundary (`title`, `content`,
 * `reasoning`, `attachments`, and memory `title`/`hook`/`body`) is
 * `ENC:`-encrypted per string via [CredentialEncryption] (Tink AEAD) — same
 * boundary ConnectionRepository holds for profile credentials, so rows dumped
 * from SQLite without Haven's Keystore master key are unreadable.
 */
@Singleton
class ChatRepository private constructor(
    private val conversationDao: ChatConversationDao,
    private val messageDao: ChatMessageDao,
    private val memoryDao: ChatMemoryDao?,
    private val context: Context,
    unusedMarker: Boolean,
) {
    @Inject
    constructor(
        conversationDao: ChatConversationDao,
        messageDao: ChatMessageDao,
        memoryDao: ChatMemoryDao,
        @ApplicationContext context: Context,
    ) : this(conversationDao, messageDao, memoryDao, context, true)

    /** Legacy 3-arg constructor retained for unit tests focusing on conversations only. */
    constructor(
        conversationDao: ChatConversationDao,
        messageDao: ChatMessageDao,
        context: Context,
    ) : this(conversationDao, messageDao, null, context, false)

    fun observeAll(): Flow<List<ChatConversation>> =
        conversationDao.observeAll().map { list -> list.map { decryptConversation(it) } }

    suspend fun getAllConversations(): List<ChatConversation> =
        conversationDao.getAll().map { decryptConversation(it) }

    fun observeMessages(conversationId: String): Flow<List<ChatMessage>> =
        messageDao.observeMessages(conversationId).map { messages -> messages.map { decryptMessage(it) } }

    suspend fun getConversation(id: String): ChatConversation? =
        conversationDao.getById(id)?.let { decryptConversation(it) }

    suspend fun getMessages(conversationId: String): List<ChatMessage> =
        messageDao.getMessages(conversationId).map { decryptMessage(it) }

    suspend fun saveConversation(conversation: ChatConversation) =
        conversationDao.upsert(encryptConversation(conversation))

    suspend fun rename(id: String, title: String, updatedAt: Long = System.currentTimeMillis()) {
        conversationDao.rename(
            id,
            CredentialEncryption.encrypt(context, title),
            updatedAt,
        )
    }

    suspend fun saveMessage(message: ChatMessage) =
        messageDao.upsert(encryptMessage(message))

    suspend fun deleteConversation(id: String) {
        messageDao.deleteByConversationId(id)
        conversationDao.deleteById(id)
    }

    // ---- Per-profile encrypted Personal Memory Vault ----

    fun observeMemories(profileId: String): Flow<List<ChatMemory>> =
        memoryDao?.observeByProfile(profileId)?.map { list -> list.map(::decryptMemory) }
            ?: flowOf(emptyList())

    /** Emits on any insert/update/delete in `chat_memories` so [BackupAutoSyncScheduler] pushes changes. */
    fun observeAllMemoriesChanges(): Flow<Unit> =
        memoryDao?.observeAll()?.map { } ?: flowOf()

    suspend fun getMemories(profileId: String): List<ChatMemory> =
        memoryDao?.getByProfile(profileId)?.map(::decryptMemory).orEmpty()

    suspend fun getAllMemories(): List<ChatMemory> =
        memoryDao?.getAll()?.map(::decryptMemory).orEmpty()

    suspend fun getMemoryByKey(profileId: String, memoryKey: String): ChatMemory? =
        memoryDao?.getByKey(profileId, memoryKey)?.let(::decryptMemory)

    /**
     * Upsert [memory] keyed by `(profileId, memoryKey)`, preserving any existing
     * row's `id` and `createdAt` on key match. Returns `(savedPlaintext, wasUpdate)`.
     */
    suspend fun upsertMemory(memory: ChatMemory): Pair<ChatMemory, Boolean> {
        val dao = memoryDao ?: return memory to false
        val existing = dao.getByKey(memory.profileId, memory.memoryKey)
        val now = System.currentTimeMillis()
        val normalizedHook = memory.hook.replace(Regex("\\s+"), " ").trim().take(180)
        val resolved = if (existing != null) {
            memory.copy(
                id = existing.id,
                hook = normalizedHook,
                createdAt = existing.createdAt,
                updatedAt = if (memory.updatedAt > existing.updatedAt) memory.updatedAt else now,
            )
        } else {
            memory.copy(
                hook = normalizedHook,
                updatedAt = memory.updatedAt.takeIf { it > 0L } ?: now,
            )
        }
        dao.upsert(encryptMemory(resolved))
        return resolved to (existing != null)
    }

    /** Direct row write used during backup import (preserving exported timestamps and id). */
    suspend fun restoreMemory(memory: ChatMemory) {
        val dao = memoryDao ?: return
        val normalizedHook = memory.hook.replace(Regex("\\s+"), " ").trim().take(180)
        dao.upsert(encryptMemory(memory.copy(hook = normalizedHook)))
    }

    suspend fun deleteMemoryById(id: String) {
        memoryDao?.deleteById(id)
    }

    suspend fun deleteMemoryByKey(profileId: String, memoryKey: String): Boolean {
        val deleted = memoryDao?.deleteByKey(profileId, memoryKey) ?: 0
        return deleted > 0
    }

    suspend fun deleteMemoriesByProfileId(profileId: String) {
        memoryDao?.deleteByProfileId(profileId)
    }

    suspend fun deleteByProfileId(profileId: String) {
        // Messages first: once the conversation rows are gone their ids are
        // unreachable, so a conversation-first order would orphan them.
        messageDao.deleteMessagesByProfileId(profileId)
        conversationDao.deleteByProfileId(profileId)
        memoryDao?.deleteByProfileId(profileId)
    }

    /** Encrypt a chat-scoped secret (e.g. an external MCP server bearer token, #807). */
    fun encryptSecret(plain: String): String = CredentialEncryption.encrypt(context, plain)

    /** Decrypt a chat-scoped secret, returning null if unreadable on this device (#807). */
    fun decryptSecretOrNull(cipher: String): String? = CredentialEncryption.decryptOrNull(context, cipher)

    private fun encryptConversation(conversation: ChatConversation) = conversation.copy(
        title = CredentialEncryption.encrypt(context, conversation.title),
    )

    private fun decryptConversation(conversation: ChatConversation) = conversation.copy(
        title = CredentialEncryption.decryptOrNull(context, conversation.title) ?: "",
    )

    private fun encryptMessage(message: ChatMessage) = message.copy(
        content = CredentialEncryption.encrypt(context, message.content),
        reasoning = message.reasoning?.takeIf { it.isNotEmpty() }?.let { CredentialEncryption.encrypt(context, it) },
        attachments = message.attachments?.let { CredentialEncryption.encrypt(context, it) },
    )

    private fun decryptMessage(message: ChatMessage) = message.copy(
        content = CredentialEncryption.decryptOrNull(context, message.content) ?: "",
        reasoning = message.reasoning?.let { CredentialEncryption.decryptOrNull(context, it) },
        attachments = message.attachments?.let { CredentialEncryption.decryptOrNull(context, it) },
    )

    private fun encryptMemory(memory: ChatMemory) = memory.copy(
        title = CredentialEncryption.encrypt(context, memory.title),
        hook = CredentialEncryption.encrypt(context, memory.hook),
        body = CredentialEncryption.encrypt(context, memory.body),
    )

    private fun decryptMemory(memory: ChatMemory) = memory.copy(
        title = CredentialEncryption.decryptOrNull(context, memory.title) ?: "",
        hook = CredentialEncryption.decryptOrNull(context, memory.hook) ?: "",
        body = CredentialEncryption.decryptOrNull(context, memory.body) ?: "",
    )
}
