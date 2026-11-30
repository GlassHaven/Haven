package sh.haven.core.ssh

/**
 * Negotiated cryptographic parameters captured from an established SSH
 * transport (both JSch and sshlib engines).
 */
data class SshNegotiatedCrypto(
    val kexAlgorithm: String?,
    val hostKeyAlgorithm: String?,
    val cipherC2s: String?,
    val cipherS2c: String?,
    val macC2s: String?,
    val macS2c: String?,
    val strictKex: Boolean = false,
    val serverVersion: String? = null,
) {
    /** True when key exchange uses a post-quantum hybrid KEM (ML-KEM or sntrup761). */
    val isPostQuantumKex: Boolean
        get() = isPostQuantumKexName(kexAlgorithm)

    /** True when the negotiated server host-key signature algorithm uses RSA. */
    val isRsaHostKey: Boolean
        get() = hostKeyAlgorithm?.lowercase()?.contains("rsa") == true

    /** True when the server negotiated legacy SHA-1 `ssh-rsa` host keys. */
    val isLegacySha1RsaHostKey: Boolean
        get() = hostKeyAlgorithm.equals("ssh-rsa", ignoreCase = true)

    companion object {
        fun isPostQuantumKexName(alg: String?): Boolean {
            if (alg.isNullOrBlank()) return false
            val lower = alg.lowercase()
            return lower.startsWith("mlkem") || lower.startsWith("sntrup")
        }
    }
}
