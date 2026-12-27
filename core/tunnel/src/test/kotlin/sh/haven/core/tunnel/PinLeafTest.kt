package sh.haven.core.tunnel

import org.bouncycastle.cert.X509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.util.Date
import java.security.cert.X509Certificate

/**
 * Pins the GHSA-v2m2-52p4-c224 regression: a pin must match the leaf
 * (chain[0]) only. TLS proves the server holds the private key of the
 * first certificate; any later chain entry is plain data an attacker can
 * append a copy of the pinned certificate to.
 */
class PinLeafTest {

    private fun selfSignedCert(cn: String): X509Certificate {
        val kpg = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val kp = kpg.generateKeyPair()
        val dn = org.bouncycastle.asn1.x500.X500Name("CN=$cn")
        val holder = X509v3CertificateBuilder(dn, BigInteger.valueOf(cn.hashCode().toLong() xor 0xC0FFEE), Date(Date().time - 60_000), Date(Date().time + 86_400_000), dn, org.bouncycastle.asn1.x509.SubjectPublicKeyInfo.getInstance(kp.public.encoded))
            .build(JcaContentSignerBuilder("SHA256WithRSA").build(kp.private))
        return java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(
            java.io.ByteArrayInputStream(holder.encoded),
        ) as X509Certificate
    }

    private fun pinOf(cert: X509Certificate) =
        StunnelTunnel.sha256Hex(cert.encoded)

    @Test
    fun `leaf pin matches when leaf is the pinned certificate`() {
        val leaf = selfSignedCert("leaf")
        assertTrue(StunnelTunnel.pinMatchesLeaf(arrayOf(leaf), pinOf(leaf)))
    }

    @Test
    fun `pinned certificate appended after attacker leaf does not match`() {
        val attacker = selfSignedCert("attacker")
        val real = selfSignedCert("real")
        // The reporter's PoC: attacker cert first (TLS proof), real pin second.
        assertFalse(StunnelTunnel.pinMatchesLeaf(arrayOf(attacker, real), pinOf(real)))
    }

    @Test
    fun `attacker leaf with pinned second cert fails`() {
        val attacker = selfSignedCert("attacker2")
        val real = selfSignedCert("real2")
        assertFalse(StunnelTunnel.pinMatchesLeaf(arrayOf(attacker, real), pinOf(real)))
    }

    @Test
    fun `spki pin matches only when leaf spki matches`() {
        val leaf = selfSignedCert("leaf-spki")
        val other = selfSignedCert("other-spki")
        val pin = StunnelTunnel.spkiPinOf(leaf)
        assertTrue(StunnelTunnel.pinMatchesLeaf(arrayOf(leaf), pin))
        assertFalse(StunnelTunnel.pinMatchesLeaf(arrayOf(other, leaf), pin))
    }
}
