package sh.haven.core.data.agent

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import sh.haven.core.security.CredentialEncryption
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * A paired desktop Mutiny terminal peer (`--http-bind`), reachable either over
 * a Haven userspace tunnel ([tunnelConfigId], zero Android `VpnService` needed)
 * or via an SSH local forward (`127.0.0.1:<port>`).
 *
 * [bearerToken] (`mty_...`) is Tink AEAD-encrypted on disk via
 * [PairedMutinyPeerRepository.StringProtector] and excluded from [toRedactedJson].
 */
data class PairedMutinyPeer(
    val id: String,
    val label: String,
    val url: String,
    val bearerToken: String,
    val tunnelConfigId: String? = null,
    val defaultSshProfileId: String? = null,
    val remoteVersion: String? = null,
    val pairedAtMs: Long = System.currentTimeMillis(),
    val lastSeenAtMs: Long? = null,
    val remotePeerId: String? = null,
) {
    fun toRedactedJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("label", label)
        put("url", url)
        put("tunnelConfigId", tunnelConfigId ?: JSONObject.NULL)
        put("defaultSshProfileId", defaultSshProfileId ?: JSONObject.NULL)
        put("remoteVersion", remoteVersion ?: JSONObject.NULL)
        put("remotePeerId", remotePeerId ?: JSONObject.NULL)
        put("pairedAtMs", pairedAtMs)
        put("lastSeenAtMs", lastSeenAtMs ?: JSONObject.NULL)
    }

    override fun toString(): String =
        "PairedMutinyPeer(id=$id, label=$label, url=$url, tunnelConfigId=$tunnelConfigId, bearerToken=<redacted>)"
}

@Singleton
class PairedMutinyPeerRepository(
    private val storageFileProvider: () -> File,
    private val protector: StringProtector,
) {
    interface StringProtector {
        fun encrypt(plaintext: String): String
        fun decrypt(ciphertext: String): String?
    }

    @Inject
    constructor(
        @ApplicationContext context: Context,
    ) : this(
        storageFileProvider = { File(context.filesDir, "mutiny-peers.json") },
        protector = object : StringProtector {
            override fun encrypt(plaintext: String): String =
                CredentialEncryption.encrypt(context, plaintext)

            override fun decrypt(ciphertext: String): String? =
                CredentialEncryption.decryptOrNull(context, ciphertext)
        },
    )

    private val mutex = Mutex()
    private val storageFile: File by lazy(storageFileProvider)

    private val _peers = MutableStateFlow<List<PairedMutinyPeer>>(loadFromDiskSafe())
    val peers: StateFlow<List<PairedMutinyPeer>> = _peers.asStateFlow()

    suspend fun getAll(): List<PairedMutinyPeer> = mutex.withLock {
        _peers.value
    }

    suspend fun getByIdOrLabel(idOrLabel: String): PairedMutinyPeer? = mutex.withLock {
        val needle = idOrLabel.trim()
        if (needle.isEmpty()) return@withLock _peers.value.singleOrNull()
        _peers.value.firstOrNull { it.id == needle }
            ?: _peers.value.firstOrNull { it.label.equals(needle, ignoreCase = true) }
    }

    suspend fun upsert(peer: PairedMutinyPeer) {
        mutex.withLock {
            val updated = _peers.value
                .filterNot { it.id == peer.id || it.label.equals(peer.label, ignoreCase = true) } + peer
            saveToDisk(updated)
            _peers.value = updated
        }
    }

    suspend fun remove(idOrLabel: String): Boolean = mutex.withLock {
        val needle = idOrLabel.trim()
        if (needle.isEmpty()) return@withLock false
        val before = _peers.value
        val after = before.filterNot {
            it.id == needle || it.label.equals(needle, ignoreCase = true)
        }
        if (after.size == before.size) return@withLock false
        saveToDisk(after)
        _peers.value = after
        true
    }

    suspend fun markSeen(id: String, remoteVersion: String? = null, nowMs: Long = System.currentTimeMillis()) {
        mutex.withLock {
            val current = _peers.value
            var changed = false
            val updated = current.map { p ->
                if (p.id == id) {
                    changed = true
                    p.copy(
                        remoteVersion = remoteVersion ?: p.remoteVersion,
                        lastSeenAtMs = nowMs,
                    )
                } else {
                    p
                }
            }
            if (changed) {
                saveToDisk(updated)
                _peers.value = updated
            }
        }
    }

    private fun loadFromDiskSafe(): List<PairedMutinyPeer> {
        val f = runCatching { storageFile }.getOrNull() ?: return emptyList()
        if (!f.isFile) return emptyList()
        return runCatching {
            val root = JSONObject(f.readText(Charsets.UTF_8))
            val arr = root.optJSONArray("peers") ?: return emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val encTok = obj.optString("encryptedBearerToken", "")
                    if (encTok.isBlank()) continue
                    val tok = protector.decrypt(encTok)?.takeIf { it.isNotBlank() } ?: continue
                    val id = obj.optString("id", "").takeIf { it.isNotBlank() } ?: continue
                    val label = obj.optString("label", "").takeIf { it.isNotBlank() } ?: continue
                    val url = obj.optString("url", "").takeIf { it.isNotBlank() } ?: continue
                    add(
                        PairedMutinyPeer(
                            id = id,
                            label = label,
                            url = url,
                            bearerToken = tok,
                            tunnelConfigId = obj.optString("tunnelConfigId", "").ifBlank { null },
                            defaultSshProfileId = obj.optString("defaultSshProfileId", "").ifBlank { null },
                            remoteVersion = obj.optString("remoteVersion", "").ifBlank { null },
                            remotePeerId = obj.optString("remotePeerId", "").ifBlank { null },
                            pairedAtMs = obj.optLong("pairedAtMs", 0L),
                            lastSeenAtMs = if (obj.has("lastSeenAtMs") && !obj.isNull("lastSeenAtMs")) {
                                obj.optLong("lastSeenAtMs")
                            } else null,
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private suspend fun saveToDisk(list: List<PairedMutinyPeer>) = withContext(Dispatchers.IO) {
        val f = storageFile
        f.parentFile?.mkdirs()
        val arr = JSONArray()
        for (p in list) {
            arr.put(
                JSONObject().apply {
                    put("id", p.id)
                    put("label", p.label)
                    put("url", p.url)
                    put("encryptedBearerToken", protector.encrypt(p.bearerToken))
                    if (p.tunnelConfigId != null) put("tunnelConfigId", p.tunnelConfigId)
                    if (p.defaultSshProfileId != null) put("defaultSshProfileId", p.defaultSshProfileId)
                    if (p.remoteVersion != null) put("remoteVersion", p.remoteVersion)
                    if (p.remotePeerId != null) put("remotePeerId", p.remotePeerId)
                    put("pairedAtMs", p.pairedAtMs)
                    if (p.lastSeenAtMs != null) put("lastSeenAtMs", p.lastSeenAtMs)
                },
            )
        }
        val root = JSONObject().put("version", 1).put("peers", arr)
        val tmp = File(f.parentFile, "${f.name}.tmp")
        tmp.writeText(root.toString(2), Charsets.UTF_8)
        if (!tmp.renameTo(f)) {
            f.writeText(root.toString(2), Charsets.UTF_8)
            tmp.delete()
        }
    }
}
