package sh.haven.app.agent

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.haven.core.data.db.KnownHostDao
import sh.haven.core.data.db.entities.KnownHost
import sh.haven.core.data.db.entities.SshKey
import sh.haven.core.data.repository.SshKeyRepository
import sh.haven.core.ssh.SshConnection
import sh.haven.core.ssh.SshNegotiatedCrypto
import sh.haven.core.ssh.SshSessionManager
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.util.Base64

class SshCryptoAuditToolTest {

    private fun rsaOpenSshBlobBase64(bits: Int): String {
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
        return Base64.getEncoder().encodeToString(baos.toByteArray())
    }

    @Test
    fun `list_ssh_keys and list_known_hosts expose exact RSA bitLength and cryptoStatus`() = runBlocking {
        val rsa2048B64 = rsaOpenSshBlobBase64(2048)
        val keyRepo = mockk<SshKeyRepository>()
        coEvery { keyRepo.getAll() } returns listOf(
            SshKey(
                id = "k-rsa",
                label = "Old RSA",
                keyType = "ssh-rsa",
                privateKeyBytes = ByteArray(0),
                publicKeyOpenSsh = "ssh-rsa $rsa2048B64 old@host",
                fingerprintSha256 = "SHA256:rsa",
            ),
            SshKey(
                id = "k-ed",
                label = "Modern Ed25519",
                keyType = "ssh-ed25519",
                privateKeyBytes = ByteArray(0),
                publicKeyOpenSsh = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIMockKeyData12345678901234567890123456789012 modern@host",
                fingerprintSha256 = "SHA256:ed",
            ),
        )
        val hostDao = mockk<KnownHostDao>()
        coEvery { hostDao.getAll() } returns listOf(
            KnownHost(
                id = 1,
                hostname = "legacy.example",
                port = 22,
                keyType = "ssh-rsa",
                publicKeyBase64 = rsa2048B64,
                fingerprint = "SHA256:hostrsa",
            ),
        )

        val keyProvider = SshKeyToolProvider(keyRepo, hostDao, null)
        val listedKeys = keyProvider.tools().getValue("list_ssh_keys").handle(JSONObject()).structured
        assertEquals(2, listedKeys.getInt("count"))
        val rsaObj = listedKeys.getJSONArray("keys").getJSONObject(0)
        assertEquals(2048, rsaObj.getInt("bitLength"))
        assertEquals("rsa_2048", rsaObj.getString("cryptoStatus"))
        val edObj = listedKeys.getJSONArray("keys").getJSONObject(1)
        assertEquals(256, edObj.getInt("bitLength"))
        assertEquals("strong", edObj.getString("cryptoStatus"))

        val hostProvider = HostKeyToolProvider(hostDao)
        val listedHosts = hostProvider.tools().getValue("list_known_hosts").handle(JSONObject()).structured
        val hostObj = listedHosts.getJSONArray("hosts").getJSONObject(0)
        assertEquals(2048, hostObj.getInt("bitLength"))
        assertEquals("rsa_2048", hostObj.getString("cryptoStatus"))
    }

    @Test
    fun `audit_ssh_crypto aggregates local posture and runs read-only server audit when sessionId given`() = runBlocking {
        val rsa2048B64 = rsaOpenSshBlobBase64(2048)
        val keyRepo = mockk<SshKeyRepository>()
        coEvery { keyRepo.getAll() } returns listOf(
            SshKey(
                id = "k-rsa",
                label = "Old RSA",
                keyType = "ssh-rsa",
                privateKeyBytes = ByteArray(0),
                publicKeyOpenSsh = "ssh-rsa $rsa2048B64 old@host",
                fingerprintSha256 = "SHA256:rsa",
            ),
        )
        val hostDao = mockk<KnownHostDao>()
        coEvery { hostDao.getAll() } returns listOf(
            KnownHost(
                id = 1,
                hostname = "prod.example",
                port = 22,
                keyType = "ssh-rsa",
                publicKeyBase64 = rsa2048B64,
                fingerprint = "SHA256:hostrsa",
            ),
        )
        val mockClient = mockk<SshConnection>(relaxed = true) {
            every { negotiatedCrypto } returns SshNegotiatedCrypto(
                kexAlgorithm = "mlkem768x25519-sha256",
                hostKeyAlgorithm = "ssh-ed25519",
                cipherC2s = "aes256-gcm@openssh.com",
                cipherS2c = "aes256-gcm@openssh.com",
                macC2s = "",
                macS2c = "",
                strictKex = true,
                serverVersion = "SSH-2.0-OpenSSH_10.0",
            )
        }
        val sessionState = SshSessionManager.SessionState(
            sessionId = "sess-1",
            profileId = "prof-1",
            label = "prod",
            status = SshSessionManager.SessionState.Status.CONNECTED,
            client = mockClient,
        )
        val sshMgr = mockk<SshSessionManager>(relaxed = true) {
            every { sessions } returns MutableStateFlow(mapOf("sess-1" to sessionState))
            every { getSession("sess-1") } returns sessionState
            coEvery { execCommandOnSession("sess-1", any(), any()) } returns """
                ===HOSTKEYS===
                ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIMockKeyData12345678901234567890123456789012 root@prod
                ssh-rsa $rsa2048B64 root@prod
                ===SSHD===
                kexalgorithms mlkem768x25519-sha256,sntrup761x25519-sha512@openssh.com,curve25519-sha256
            """.trimIndent()
        }

        val provider = SshKeyToolProvider(keyRepo, hostDao, sshMgr)
        val res = provider.tools().getValue("audit_ssh_crypto").handle(
            JSONObject().put("sessionId", "sess-1"),
        ).structured

        assertEquals(1, res.getJSONObject("sshKeys").getInt("rsa2048OrWeakerCount"))
        assertEquals(1, res.getJSONObject("knownHosts").getInt("rsa2048OrWeakerCount"))
        assertEquals(1, res.getJSONArray("activeSessions").length())

        val serverAudit = res.getJSONObject("serverAudit")
        assertTrue(serverAudit.getBoolean("probeSucceeded"))
        assertTrue(serverAudit.getBoolean("hasEd25519HostKey"))
        assertTrue(serverAudit.getBoolean("supportsPqKex"))
        assertEquals(2048, serverAudit.getInt("weakestRsaBits"))
        assertTrue(serverAudit.getJSONObject("negotiatedCrypto").getBoolean("isPostQuantumKex"))
        assertFalse(serverAudit.getJSONObject("negotiatedCrypto").getBoolean("isRsaHostKey"))
    }
}
