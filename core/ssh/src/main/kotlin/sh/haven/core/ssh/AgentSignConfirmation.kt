package sh.haven.core.ssh

import android.util.Log
import com.jcraft.jsch.Identity
import com.jcraft.jsch.IdentityRepository
import java.security.MessageDigest
import java.util.Base64
import java.util.Vector
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "AgentSignConfirmation"

/**
 * One forwarded-agent signature request, as shown to the user.
 *
 * @property sessionLabel which SSH connection the request came through
 *   ("ks1 (lou@10.100.0.5)"): the remote that asks is the far end of this
 *   connection, or something that reached its forwarded agent socket.
 * @property keyName the key's name in Haven.
 * @property fingerprint `SHA256:...` of the key's public blob.
 */
data class AgentSignRequest(
    val sessionLabel: String,
    val keyName: String,
    val fingerprint: String,
)

/**
 * Asks the user whether a forwarded agent key may sign. Implementations
 * block until the user answers (or a timeout passes) and return true only
 * on an explicit allow. Called on the JSch session thread, so the
 * connection's other channels pause while it waits.
 */
fun interface AgentSignConfirmer {
    fun confirm(request: AgentSignRequest): Boolean
}

/**
 * Process-wide hook the app sets once at startup. Every [SshClient] reads
 * it at sign time, so all construction sites (connections, reconnects,
 * MCP tunnels, headless exec) are covered without per-site wiring.
 * Null = no confirmation (upstream behaviour; unit tests).
 */
object AgentSignConfirmation {
    @Volatile
    var confirmer: AgentSignConfirmer? = null

    fun fingerprint(publicKeyBlob: ByteArray?): String {
        if (publicKeyBlob == null) return "unknown"
        val digest = MessageDigest.getInstance("SHA-256").digest(publicKeyBlob)
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
    }
}

/**
 * Wraps a forwardable identity so each signature asks [confirmer] first.
 * A refusal, timeout or error returns null, which JSch's
 * ChannelAgentForwarding answers with SSH_AGENT_FAILURE; nothing throws
 * out of here, since an exception would kill the whole session.
 */
class ConfirmingIdentity(
    private val delegate: Identity,
    private val sessionLabel: String,
    /**
     * Counts prompts in progress for this session. While it is above zero the
     * session thread is blocked on purpose, so SshClient.isAlive must not
     * read the missing reply as a dead socket and reconnect.
     */
    private val waiting: AtomicInteger? = null,
    private val confirmer: () -> AgentSignConfirmer? = { AgentSignConfirmation.confirmer },
) : Identity {

    override fun getAlgName(): String = delegate.algName

    override fun getName(): String = delegate.name

    override fun getPublicKeyBlob(): ByteArray? = delegate.publicKeyBlob

    override fun isEncrypted(): Boolean = delegate.isEncrypted

    override fun setPassphrase(passphrase: ByteArray?): Boolean = delegate.setPassphrase(passphrase)

    override fun decrypt(): Boolean = delegate.decrypt()

    override fun clear() = delegate.clear()

    private fun allowed(): Boolean {
        val c = confirmer() ?: return true
        val request = AgentSignRequest(
            sessionLabel = sessionLabel,
            keyName = displayName(delegate.name),
            fingerprint = AgentSignConfirmation.fingerprint(delegate.publicKeyBlob),
        )
        waiting?.incrementAndGet()
        return try {
            c.confirm(request)
        } catch (e: Throwable) {
            Log.w(TAG, "Confirmation failed, refusing: ${e.javaClass.simpleName}: ${e.message}")
            false
        } finally {
            waiting?.decrementAndGet()
        }
    }

    override fun getSignature(data: ByteArray): ByteArray? {
        if (!allowed()) {
            Log.i(TAG, "Forwarded sign refused for '${delegate.name}' on $sessionLabel")
            return null
        }
        return delegate.getSignature(data)
    }

    override fun getSignature(data: ByteArray, alg: String): ByteArray? {
        if (!allowed()) {
            Log.i(TAG, "Forwarded sign ($alg) refused for '${delegate.name}' on $sessionLabel")
            return null
        }
        return delegate.getSignature(data, alg)
    }

    companion object {
        /** "haven-agent-0-My key" (SshClient's add name) -> "My key". */
        fun displayName(name: String?): String {
            if (name == null) return "key"
            val m = Regex("^haven-agent-\\d+-(.*)$").find(name)
            return m?.groupValues?.get(1)?.ifBlank { null } ?: name
        }
    }
}

/**
 * The identity list the forwarded agent channel sees for one session.
 * Software keys are wrapped in [ConfirmingIdentity]; [AgentSafeIdentity]
 * entries (security-chip and FIDO2 keys) already prompt on every sign and
 * are passed through unchanged. Everything else delegates.
 */
class ConfirmingIdentityRepository(
    private val delegate: IdentityRepository,
    private val sessionLabel: String,
    private val waiting: AtomicInteger? = null,
    private val confirmer: () -> AgentSignConfirmer? = { AgentSignConfirmation.confirmer },
) : IdentityRepository {

    override fun getName(): String = delegate.name

    override fun getStatus(): Int = delegate.status

    override fun getIdentities(): Vector<Identity> {
        val out = Vector<Identity>()
        for (id in delegate.identities) {
            out.add(if (id is AgentSafeIdentity) id else ConfirmingIdentity(id, sessionLabel, waiting, confirmer))
        }
        return out
    }

    override fun add(identity: ByteArray?): Boolean = delegate.add(identity)

    override fun remove(blob: ByteArray?): Boolean = delegate.remove(blob)

    override fun removeAll() = delegate.removeAll()
}
