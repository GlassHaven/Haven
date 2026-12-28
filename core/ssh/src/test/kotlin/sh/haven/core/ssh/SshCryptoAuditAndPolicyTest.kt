package sh.haven.core.ssh

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.haven.core.data.preferences.UserPreferencesRepository
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.util.Base64

class SshCryptoAuditAndPolicyTest {

    private fun openSshRsaPublicKey(bits: Int): String {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(bits)
        val pub = kpg.generateKeyPair().public as RSAPublicKey
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        fun writeStr(b: ByteArray) {
            dos.writeInt(b.size)
            dos.write(b)
        }
        writeStr("ssh-rsa".toByteArray(Charsets.UTF_8))
        writeStr(pub.publicExponent.toByteArray())
        writeStr(pub.modulus.toByteArray())
        return "ssh-rsa ${Base64.getEncoder().encodeToString(baos.toByteArray())} test@haven"
    }

    @Test
    fun `inspectOpenSshPublicKey detects exact RSA bit lengths and Ed25519`() {
        val rsa2048 = SshCryptoAudit.inspectOpenSshPublicKey(openSshRsaPublicKey(2048))
        assertEquals("ssh-rsa", rsa2048.algorithm)
        assertEquals(2048, rsa2048.bitLength)
        assertEquals(KeyCryptoStatus.RSA_2048, rsa2048.status)
        assertTrue(rsa2048.needsMigrationAttention)

        val rsa4096 = SshCryptoAudit.inspectOpenSshPublicKey(openSshRsaPublicKey(4096))
        assertEquals(4096, rsa4096.bitLength)
        assertEquals(KeyCryptoStatus.RSA_STRONG, rsa4096.status)
        assertFalse(rsa4096.needsMigrationAttention)

        val rsa1024 = SshCryptoAudit.inspectOpenSshPublicKey(openSshRsaPublicKey(1024))
        assertEquals(1024, rsa1024.bitLength)
        assertEquals(KeyCryptoStatus.WEAK, rsa1024.status)
        assertTrue(rsa1024.needsMigrationAttention)

        val ed25519 = SshCryptoAudit.inspectOpenSshPublicKey("ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIExampleFakeKeyBytesForUnitTest user@host")
        assertEquals("ssh-ed25519", ed25519.algorithm)
        assertEquals(256, ed25519.bitLength)
        assertEquals(KeyCryptoStatus.STRONG, ed25519.status)
        assertFalse(ed25519.needsMigrationAttention)
    }

    @Test
    fun `SshCryptoPolicy strips RSA algorithms and restricts KEX to PQ hybrids`() {
        val cfg = mutableMapOf(
            "kex" to "mlkem768x25519-sha256,curve25519-sha256,diffie-hellman-group14-sha256",
            "server_host_key" to "ssh-ed25519,rsa-sha2-512,rsa-sha2-256,ssh-rsa",
            "PubkeyAcceptedAlgorithms" to "ssh-ed25519,rsa-sha2-512,rsa-sha2-256",
            "CASignatureAlgorithms" to "ssh-ed25519,rsa-sha2-512",
        )
        val target = object : SshOptionsApplier.Target {
            override fun getConfig(key: String): String? = cfg[key]
            override fun setConfig(key: String, value: String) { cfg[key] = value }
            override fun setServerAliveInterval(intervalMs: Int) {}
            override fun setServerAliveCountMax(count: Int) {}
        }

        val opts = ConnectionConfig.parseSshOptions("HavenRefuseRsa yes\nHavenRequirePqKex yes")
        SshOptionsApplier.apply(target, opts)

        assertEquals("mlkem768x25519-sha256", cfg["kex"])
        assertEquals("ssh-ed25519", cfg["server_host_key"])
        assertEquals("ssh-ed25519", cfg["PubkeyAcceptedAlgorithms"])
        assertEquals("ssh-ed25519", cfg["CASignatureAlgorithms"])
        assertFalse("HavenRefuseRsa must also disable legacy SHA-1 ssh-rsa fallback", LegacyHostKeyFallback.isEnabled(opts))
    }

    @Test
    fun `SshCryptoPolicy global defaults defer to explicit per-profile overrides`() {
        val explicitNo = ConnectionConfig.parseSshOptions("HavenRefuseRsa no\nHavenRequirePqKex no")
        val mergedExplicit = SshCryptoPolicy.withGlobalDefaults(explicitNo, globalRefuseRsa = true, globalRequirePqKex = true)
        assertFalse(SshCryptoPolicy.isRefuseRsa(mergedExplicit))
        assertFalse(SshCryptoPolicy.isRequirePqKex(mergedExplicit))

        val inherited = SshCryptoPolicy.withGlobalDefaults(emptyMap(), globalRefuseRsa = true, globalRequirePqKex = true)
        assertTrue(SshCryptoPolicy.isRefuseRsa(inherited))
        assertTrue(SshCryptoPolicy.isRequirePqKex(inherited))

        val rewritten = SshCryptoPolicy.setRefuseRsaInOptions("ServerAliveInterval 15", true)
        assertTrue(SshCryptoPolicy.isRefuseRsaFromText(rewritten))
        val cleared = SshCryptoPolicy.setRefuseRsaInOptions(rewritten, false)
        assertFalse(SshCryptoPolicy.isRefuseRsaFromText(cleared))
        assertEquals("ServerAliveInterval 15", cleared)
    }

    @Test
    fun `SshCryptoPolicy effectiveOptions merges UserPreferencesRepository defaults and tolerates null or empty flows`() = runBlocking {
        assertEquals(
            mapOf("ServerAliveInterval" to "15"),
            SshCryptoPolicy.effectiveOptions("ServerAliveInterval 15", preferencesRepository = null),
        )

        val relaxedPrefs = mockk<UserPreferencesRepository>(relaxed = true)
        assertEquals(
            mapOf("ServerAliveInterval" to "15"),
            SshCryptoPolicy.effectiveOptions("ServerAliveInterval 15", relaxedPrefs),
        )

        val strictPrefs = mockk<UserPreferencesRepository>(relaxed = true) {
            every { sshRefuseRsa } returns flowOf(true)
            every { sshRequirePqKex } returns flowOf(true)
        }
        val mergedBlank = SshCryptoPolicy.effectiveOptions("", strictPrefs)
        assertEquals("yes", mergedBlank[SshCryptoPolicy.DIRECTIVE_REFUSE_RSA])
        assertEquals("yes", mergedBlank[SshCryptoPolicy.DIRECTIVE_REQUIRE_PQ_KEX])

        val mergedOverride = SshCryptoPolicy.effectiveOptions(
            "HavenRequirePqKex no\nServerAliveInterval 20",
            strictPrefs,
        )
        assertEquals("no", mergedOverride[SshCryptoPolicy.DIRECTIVE_REQUIRE_PQ_KEX])
        assertEquals("yes", mergedOverride[SshCryptoPolicy.DIRECTIVE_REFUSE_RSA])
        assertEquals("20", mergedOverride["ServerAliveInterval"])
    }

    @Test
    fun `parseServerCryptoAudit flags missing Ed25519 host key and classical-only KEX`() {
        val rsaLine = openSshRsaPublicKey(2048)
        val stdout = """
            ===HOSTKEYS===
            $rsaLine
            ===SSHD===
            kexalgorithms curve25519-sha256,diffie-hellman-group14-sha256
        """.trimIndent()
        val report = SshCryptoAudit.parseServerCryptoAudit(
            stdout,
            SshNegotiatedCrypto(
                kexAlgorithm = "curve25519-sha256",
                hostKeyAlgorithm = "rsa-sha2-512",
                cipherC2s = "chacha20-poly1305@openssh.com",
                cipherS2c = "chacha20-poly1305@openssh.com",
                macC2s = "implicit",
                macS2c = "implicit",
                strictKex = true,
            ),
        )
        assertFalse(report.hasEd25519HostKey)
        assertTrue(report.hasRsaHostKey)
        assertEquals(2048, report.weakestRsaBits)
        assertFalse(report.supportsPqKex)
        assertTrue(report.recommendations.any { it.contains("Ed25519") })
        assertTrue(report.recommendations.any { it.contains("post-quantum", ignoreCase = true) })
        assertTrue(report.remediationCommands.any { it.contains("ssh-keygen -t ed25519") })
    }

    @Test
    fun `parseServerCryptoAudit reports clean PQ + Ed25519 server`() {
        val stdout = """
            ===HOSTKEYS===
            ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIExampleFakeKeyBytesForUnitTest root@modern
            ===SSHD===
            kexalgorithms mlkem768x25519-sha256,sntrup761x25519-sha512@openssh.com,curve25519-sha256
        """.trimIndent()
        val negotiated = SshNegotiatedCrypto(
            kexAlgorithm = "mlkem768x25519-sha256",
            hostKeyAlgorithm = "ssh-ed25519",
            cipherC2s = "chacha20-poly1305@openssh.com",
            cipherS2c = "chacha20-poly1305@openssh.com",
            macC2s = "implicit",
            macS2c = "implicit",
            strictKex = true,
        )
        val report = SshCryptoAudit.parseServerCryptoAudit(stdout, negotiated)
        assertTrue(report.hasEd25519HostKey)
        assertFalse(report.hasRsaHostKey)
        assertNull(report.weakestRsaBits)
        assertTrue(report.supportsPqKex)
        assertTrue(negotiated.isPostQuantumKex)
        assertTrue(report.recommendations.isEmpty())
    }
}
