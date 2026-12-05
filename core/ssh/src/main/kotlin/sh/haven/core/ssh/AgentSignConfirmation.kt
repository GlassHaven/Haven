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
 * @property purpose what the data to be signed is for, read from that data
 *   itself (see [AgentSignPurpose.parse]).
 */
data class AgentSignRequest(
    val sessionLabel: String,
    val keyName: String,
    val fingerprint: String,
    val purpose: AgentSignPurpose = AgentSignPurpose.Unknown,
)

/**
 * What a forwarded signature is for, parsed from the data the agent is asked
 * to sign. The remote chooses that data, but it cannot lie here without
 * making the signature useless: an SSH server checks the user name inside
 * the signed login request, and an SSHSIG verifier checks the namespace.
 */
sealed class AgentSignPurpose {
    /** SSH public-key login (RFC 4252 section 7, or OpenSSH host-bound) as [user]. */
    data class Login(val user: String) : AgentSignPurpose()

    /** `ssh-keygen -Y sign` / git commit signing (OpenSSH PROTOCOL.sshsig), label [namespace]. */
    data class SshSig(val namespace: String) : AgentSignPurpose()

    /** Anything else. */
    data object Unknown : AgentSignPurpose()

    companion object {
        private const val SSH_MSG_USERAUTH_REQUEST = 50
        private const val MAX_FIELD = 64 * 1024
        private const val MAX_SHOWN = 64
        private val SSHSIG_MAGIC = "SSHSIG".toByteArray(Charsets.US_ASCII)

        private const val HOSTBOUND = "publickey-hostbound-v00@openssh.com"

        /**
         * Reads the whole structure; anything truncated, with trailing bytes,
         * or with an empty shown field is [Unknown]. Never throws.
         */
        fun parse(data: ByteArray): AgentSignPurpose = try {
            if (data.size >= 6 && data.copyOfRange(0, 6).contentEquals(SSHSIG_MAGIC)) {
                parseSshSig(Reader(data, 6))
            } else {
                parseLogin(Reader(data, 0))
            }
        } catch (_: Exception) {
            Unknown
        }

        /** PROTOCOL.sshsig: namespace, reserved, hash_algorithm, H(message). */
        private fun parseSshSig(r: Reader): AgentSignPurpose {
            val namespace = clean(r.string())
            r.string() // reserved
            r.string() // hash_algorithm
            r.string() // H(message)
            return if (r.atEnd() && namespace.isNotBlank()) SshSig(namespace) else Unknown
        }

        /**
         * RFC 4252 section 7 (and OpenSSH publickey-hostbound-v00): session id,
         * 50, user, service, method, TRUE, algorithm, public key [, host key].
         */
        private fun parseLogin(r: Reader): AgentSignPurpose {
            r.string() // session identifier
            if (r.byte() != SSH_MSG_USERAUTH_REQUEST) return Unknown
            val user = clean(r.string())
            r.string() // service, "ssh-connection"
            val method = String(r.string(), Charsets.US_ASCII)
            if (method != "publickey" && method != HOSTBOUND) return Unknown
            if (r.byte() != 1) return Unknown // a signed request has TRUE here
            r.string() // public key algorithm
            r.string() // public key blob
            if (method == HOSTBOUND) r.string() // server host key
            return if (r.atEnd() && user.isNotBlank()) Login(user) else Unknown
        }

        /**
         * Text for display only: UTF-8 without control, format (invisible and
         * direction-changing), line/paragraph separator and private-use
         * characters, which could disguise the text or break it into lines;
         * at most [MAX_SHOWN] characters.
         */
        internal fun clean(raw: ByteArray): String {
            val text = String(raw, Charsets.UTF_8)
            val out = StringBuilder()
            var shown = 0
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                i += Character.charCount(cp)
                when (Character.getType(cp)) {
                    Character.CONTROL.toInt(), Character.FORMAT.toInt(),
                    Character.LINE_SEPARATOR.toInt(), Character.PARAGRAPH_SEPARATOR.toInt(),
                    Character.PRIVATE_USE.toInt(), Character.SURROGATE.toInt(),
                    Character.UNASSIGNED.toInt() -> continue
                }
                if (shown == MAX_SHOWN) {
                    out.append('\u2026')
                    break
                }
                out.appendCodePoint(cp)
                shown++
            }
            return out.toString()
        }
    }

    /** Minimal SSH wire reader with bounds checks; any overrun throws. */
    private class Reader(private val b: ByteArray, private var p: Int) {
        fun atEnd(): Boolean = p == b.size

        fun byte(): Int {
            if (p >= b.size) throw IndexOutOfBoundsException()
            return b[p++].toInt() and 0xff
        }

        fun string(): ByteArray {
            if (p + 4 > b.size) throw IndexOutOfBoundsException()
            val len = ((b[p].toInt() and 0xff) shl 24) or ((b[p + 1].toInt() and 0xff) shl 16) or
                ((b[p + 2].toInt() and 0xff) shl 8) or (b[p + 3].toInt() and 0xff)
            p += 4
            if (len < 0 || len > MAX_FIELD || p + len > b.size) throw IndexOutOfBoundsException()
            return b.copyOfRange(p, p + len).also { p += len }
        }
    }
}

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

    private fun allowed(data: ByteArray): Boolean {
        val c = confirmer() ?: return true
        val request = AgentSignRequest(
            sessionLabel = sessionLabel,
            keyName = displayName(delegate.name),
            fingerprint = AgentSignConfirmation.fingerprint(delegate.publicKeyBlob),
            purpose = AgentSignPurpose.parse(data),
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
        if (!allowed(data)) {
            Log.i(TAG, "Forwarded sign refused for '${delegate.name}' on $sessionLabel")
            return null
        }
        return delegate.getSignature(data)
    }

    override fun getSignature(data: ByteArray, alg: String): ByteArray? {
        if (!allowed(data)) {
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
