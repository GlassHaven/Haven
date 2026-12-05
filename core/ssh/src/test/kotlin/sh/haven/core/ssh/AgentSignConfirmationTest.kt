package sh.haven.core.ssh

import com.jcraft.jsch.Identity
import com.jcraft.jsch.IdentityRepository
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Vector

/** Ask-before-each-forwarded-sign: the wrapper must sign only on an explicit allow. */
class AgentSignConfirmationTest {

    private class FakeIdentity(private val keyName: String = "haven-agent-0-s24 key") : Identity {
        var signCalls = 0
        override fun getAlgName(): String = "ssh-ed25519"
        override fun getName(): String = keyName
        override fun getPublicKeyBlob(): ByteArray = byteArrayOf(1, 2, 3)
        override fun isEncrypted(): Boolean = false
        override fun setPassphrase(passphrase: ByteArray?): Boolean = true
        override fun decrypt(): Boolean = true
        override fun clear() {}
        override fun getSignature(data: ByteArray): ByteArray {
            signCalls++
            return byteArrayOf(7)
        }
        override fun getSignature(data: ByteArray, alg: String): ByteArray {
            signCalls++
            return byteArrayOf(8)
        }
    }

    private class FakeRepo(vararg ids: Identity) : IdentityRepository {
        val list = Vector(ids.toList())
        override fun getName(): String = "fake"
        override fun getStatus(): Int = IdentityRepository.RUNNING
        override fun getIdentities(): Vector<Identity> = Vector(list)
        override fun add(identity: ByteArray?): Boolean = false
        override fun remove(blob: ByteArray?): Boolean = false
        override fun removeAll() = list.clear()
    }

    @Test
    fun allowSigns() {
        val id = FakeIdentity()
        val w = ConfirmingIdentity(id, "ks1 (lou@host)") { AgentSignConfirmer { true } }
        assertArrayEquals(byteArrayOf(7), w.getSignature(byteArrayOf(0)))
        assertArrayEquals(byteArrayOf(8), w.getSignature(byteArrayOf(0), "rsa-sha2-256"))
        assertEquals(2, id.signCalls)
    }

    @Test
    fun denyReturnsNullAndNeverSigns() {
        val id = FakeIdentity()
        val w = ConfirmingIdentity(id, "ks1") { AgentSignConfirmer { false } }
        assertNull(w.getSignature(byteArrayOf(0)))
        assertNull(w.getSignature(byteArrayOf(0), "rsa-sha2-512"))
        assertEquals(0, id.signCalls)
    }

    @Test
    fun throwingConfirmerRefusesWithoutThrowing() {
        val id = FakeIdentity()
        val w = ConfirmingIdentity(id, "ks1") { AgentSignConfirmer { throw IllegalStateException("boom") } }
        assertNull(w.getSignature(byteArrayOf(0)))
        assertEquals(0, id.signCalls)
    }

    @Test
    fun noConfirmerKeepsUpstreamBehaviour() {
        val id = FakeIdentity()
        val w = ConfirmingIdentity(id, "ks1") { null }
        assertArrayEquals(byteArrayOf(7), w.getSignature(byteArrayOf(0)))
    }

    @Test
    fun requestCarriesSessionKeyAndFingerprint() {
        var seen: AgentSignRequest? = null
        val w = ConfirmingIdentity(FakeIdentity(), "ks1 (lou@10.100.0.5)") {
            AgentSignConfirmer { seen = it; true }
        }
        w.getSignature(byteArrayOf(0))
        assertEquals("ks1 (lou@10.100.0.5)", seen!!.sessionLabel)
        assertEquals("s24 key", seen!!.keyName)
        assertTrue(seen!!.fingerprint.startsWith("SHA256:"))
    }

    @Test
    fun waitingCounterCoversThePromptOnly() {
        val waiting = java.util.concurrent.atomic.AtomicInteger(0)
        var seenDuring = -1
        val repo = ConfirmingIdentityRepository(FakeRepo(FakeIdentity()), "ks1", waiting) {
            AgentSignConfirmer { seenDuring = waiting.get(); true }
        }
        repo.identities[0].getSignature(byteArrayOf(0))
        assertEquals(1, seenDuring)
        assertEquals(0, waiting.get())

        val throwing = ConfirmingIdentity(FakeIdentity(), "ks1", waiting) {
            AgentSignConfirmer { throw IllegalStateException("boom") }
        }
        assertNull(throwing.getSignature(byteArrayOf(0)))
        assertEquals(0, waiting.get())
    }

    private fun sshString(b: ByteArray): ByteArray =
        java.nio.ByteBuffer.allocate(4 + b.size).putInt(b.size).put(b).array()

    private fun sshString(s: String) = sshString(s.toByteArray(Charsets.UTF_8))

    private fun userauth(user: String, method: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(sshString(ByteArray(32) { 7 })) // session id
        out.write(50) // SSH_MSG_USERAUTH_REQUEST
        out.write(sshString(user))
        out.write(sshString("ssh-connection"))
        out.write(sshString(method))
        out.write(1) // has signature
        out.write(sshString("ssh-ed25519"))
        out.write(sshString(byteArrayOf(1, 2, 3)))
        if (method.startsWith("publickey-hostbound")) out.write(sshString(byteArrayOf(4, 5, 6)))
        return out.toByteArray()
    }

    @Test
    fun purposeLogin() {
        assertEquals(AgentSignPurpose.Login("git"), AgentSignPurpose.parse(userauth("git", "publickey")))
    }

    @Test
    fun purposeHostBoundLogin() {
        assertEquals(
            AgentSignPurpose.Login("lou"),
            AgentSignPurpose.parse(userauth("lou", "publickey-hostbound-v00@openssh.com")),
        )
    }

    @Test
    fun purposeSshSig() {
        val out = java.io.ByteArrayOutputStream()
        out.write("SSHSIG".toByteArray(Charsets.US_ASCII))
        out.write(sshString("git"))
        out.write(sshString(""))
        out.write(sshString("sha512"))
        out.write(sshString(ByteArray(64)))
        assertEquals(AgentSignPurpose.SshSig("git"), AgentSignPurpose.parse(out.toByteArray()))
    }

    @Test
    fun purposeUnknownForGarbageAndOtherMethods() {
        assertEquals(AgentSignPurpose.Unknown, AgentSignPurpose.parse(byteArrayOf()))
        assertEquals(AgentSignPurpose.Unknown, AgentSignPurpose.parse(byteArrayOf(0, 0, 0, 99, 1)))
        assertEquals(AgentSignPurpose.Unknown, AgentSignPurpose.parse(userauth("git", "password")))
        // Truncated login request: must not throw.
        val full = userauth("git", "publickey")
        assertEquals(AgentSignPurpose.Unknown, AgentSignPurpose.parse(full.copyOf(40)))
    }

    @Test
    fun purposeTextIsCleaned() {
        // Direction override, bell, line/paragraph separators, Arabic letter
        // mark, word joiner, BOM and a private-use character are all dropped.
        val tricky = "ro\u202Eot\u0007\u2028\u2029\u061C\u2060\uFEFF\uE000" + "x".repeat(100)
        val p = AgentSignPurpose.parse(userauth(tricky, "publickey")) as AgentSignPurpose.Login
        assertTrue(p.user.startsWith("rootx"))
        assertEquals(65, p.user.length)
        assertTrue(p.user.endsWith("\u2026"))
    }

    @Test
    fun cleanDoesNotSplitSurrogatePairs() {
        val s = AgentSignPurpose.clean(("x".repeat(63) + "\uD83D\uDE00\uD83D\uDE00").toByteArray(Charsets.UTF_8))
        assertEquals("x".repeat(63) + "\uD83D\uDE00\u2026", s)
    }

    @Test
    fun loginWithTrailingBytesOrWrongFlagIsUnknown() {
        val full = userauth("git", "publickey")
        assertEquals(AgentSignPurpose.Unknown, AgentSignPurpose.parse(full + byteArrayOf(0)))
        val hb = userauth("git", "publickey-hostbound-v00@openssh.com")
        assertEquals(AgentSignPurpose.Unknown, AgentSignPurpose.parse(hb.copyOf(hb.size - 1)))
        // The "has signature" byte must be TRUE.
        val flag = full.indexOfFlag()
        val noSig = full.copyOf().also { it[flag] = 0 }
        assertEquals(AgentSignPurpose.Unknown, AgentSignPurpose.parse(noSig))
    }

    @Test
    fun blankShownFieldsAreUnknown() {
        assertEquals(AgentSignPurpose.Unknown, AgentSignPurpose.parse(userauth("", "publickey")))
        assertEquals(AgentSignPurpose.Unknown, AgentSignPurpose.parse(userauth("\u202E ", "publickey")))
        assertEquals(AgentSignPurpose.Unknown, AgentSignPurpose.parse(sshsig("")))
        assertEquals(AgentSignPurpose.Unknown, AgentSignPurpose.parse(sshsig("\u200B")))
    }

    @Test
    fun sshSigTruncatedOrWithTrailingBytesIsUnknown() {
        val ok = sshsig("git")
        assertEquals(AgentSignPurpose.SshSig("git"), AgentSignPurpose.parse(ok))
        assertEquals(AgentSignPurpose.Unknown, AgentSignPurpose.parse(ok.copyOf(ok.size - 1)))
        assertEquals(AgentSignPurpose.Unknown, AgentSignPurpose.parse(ok + byteArrayOf(0)))
        // Namespace only, the rest missing.
        val head = java.io.ByteArrayOutputStream()
        head.write("SSHSIG".toByteArray(Charsets.US_ASCII))
        head.write(sshString("git"))
        assertEquals(AgentSignPurpose.Unknown, AgentSignPurpose.parse(head.toByteArray()))
    }

    private fun sshsig(namespace: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write("SSHSIG".toByteArray(Charsets.US_ASCII))
        out.write(sshString(namespace))
        out.write(sshString(""))
        out.write(sshString("sha512"))
        out.write(sshString(ByteArray(64)))
        return out.toByteArray()
    }

    /** Offset of the "has signature" byte in a [userauth] "publickey" request for user "git". */
    private fun ByteArray.indexOfFlag(): Int {
        // session id, 50, user, service, method: each string is 4 + length.
        var p = 4 + 32 + 1
        p += 4 + "git".length
        p += 4 + "ssh-connection".length
        p += 4 + "publickey".length
        return p
    }

    @Test
    fun requestCarriesPurpose() {
        var seen: AgentSignRequest? = null
        val w = ConfirmingIdentity(FakeIdentity(), "ks1") { AgentSignConfirmer { seen = it; true } }
        w.getSignature(userauth("git", "publickey"))
        assertEquals(AgentSignPurpose.Login("git"), seen!!.purpose)
    }

    @Test
    fun repositoryWrapsSoftwareKeysButNotChipKeys() {
        val soft = FakeIdentity()
        val chip = AgentSafeIdentity(FakeIdentity("chip"))
        val repo = ConfirmingIdentityRepository(FakeRepo(soft, chip), "ks1") { AgentSignConfirmer { false } }
        val ids = repo.identities
        assertEquals(2, ids.size)
        assertTrue(ids[0] is ConfirmingIdentity)
        assertSame(chip, ids[1])
        assertNull(ids[0].getSignature(byteArrayOf(0)))
        assertEquals(0, soft.signCalls)
    }
}
