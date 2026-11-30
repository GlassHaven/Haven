package sh.haven.core.ssh

import java.math.BigInteger
import java.nio.ByteBuffer
import java.util.Base64

/** Risk classification for an SSH public key or host key. */
enum class KeyCryptoStatus(val wireName: String) {
    /** Ed25519, ECDSA (P-256/384/521), or FIDO2/SK keys. */
    STRONG("strong"),

    /** RSA with modulus >= 3072 bits. */
    RSA_STRONG("rsa_3072_plus"),

    /** RSA-2048: still unbroken today, recommended to migrate to Ed25519. */
    RSA_2048("rsa_2048"),

    /** RSA < 2048 bits or DSA: cryptographically weak, rotate immediately. */
    WEAK("weak"),

    /** Unrecognized or unparseable public key format. */
    UNKNOWN("unknown"),
}

data class KeyCryptoInfo(
    val algorithm: String,
    val bitLength: Int?,
    val status: KeyCryptoStatus,
) {
    val isRsa: Boolean
        get() = algorithm.lowercase().contains("rsa")

    val needsMigrationAttention: Boolean
        get() = status == KeyCryptoStatus.RSA_2048 || status == KeyCryptoStatus.WEAK
}

data class ServerCryptoReport(
    val hostKeys: List<KeyCryptoInfo>,
    val hasEd25519HostKey: Boolean,
    val hasRsaHostKey: Boolean,
    val weakestRsaBits: Int?,
    val kexAlgorithms: List<String>,
    val supportsPqKex: Boolean,
    val negotiated: SshNegotiatedCrypto?,
    val recommendations: List<String>,
    val remediationCommands: List<String>,
)

/**
 * Pure OpenSSH public-key / host-key cryptographic inspector and read-only
 * remote `sshd` crypto audit parser.
 */
object SshCryptoAudit {

    /**
     * Read-only command that reads only PUBLIC host keys (`/etc/ssh/ssh_host_*_key.pub`)
     * and effective `sshd -T` KEX / host-key lines (never private keys).
     */
    const val SERVER_AUDIT_COMMAND =
        "printf '===HOSTKEYS===\\n'; " +
            "for f in /etc/ssh/ssh_host_*_key.pub; do [ -r \"\$f\" ] && cat \"\$f\"; done; " +
            "printf '===SSHD===\\n'; " +
            "(sshd -T 2>/dev/null || /usr/sbin/sshd -T 2>/dev/null || true) | " +
            "grep -iE '^(kexalgorithms|hostkeyalgorithms|pubkeyacceptedalgorithms) ' || true"

    /**
     * Parses an OpenSSH public-key line (`<type> <base64> [comment]`) and
     * computes exact RSA modulus bit length from the wire blob.
     */
    fun inspectOpenSshPublicKey(publicKeyLine: String): KeyCryptoInfo {
        val parts = publicKeyLine.trim().split(Regex("\\s+"))
        if (parts.size < 2) {
            return KeyCryptoInfo(algorithm = parts.firstOrNull().orEmpty().ifBlank { "unknown" }, bitLength = null, status = KeyCryptoStatus.UNKNOWN)
        }
        val declaredType = parts[0]
        val blob = runCatching { Base64.getDecoder().decode(parts[1]) }.getOrNull()
            ?: return classifyByTypeOnly(declaredType)
        return inspectKeyBlob(declaredType, blob)
    }

    /**
     * Parses an OpenSSH wire-format public key blob (such as `KnownHostEntry.keyBlob`).
     */
    fun inspectKeyBlob(declaredType: String, keyBlob: ByteArray): KeyCryptoInfo {
        val buf = ByteBuffer.wrap(keyBlob)
        val wireType = readSshString(buf)?.toString(Charsets.UTF_8) ?: declaredType
        val effectiveType = wireType.ifBlank { declaredType }
        return when {
            effectiveType == "ssh-rsa" || effectiveType == "rsa-sha2-256" || effectiveType == "rsa-sha2-512" -> {
                // Wire format: string "ssh-rsa" || mpint e || mpint n
                val eBytes = readSshString(buf)
                val nBytes = readSshString(buf)
                val bits = if (eBytes != null && nBytes != null && nBytes.isNotEmpty()) {
                    BigInteger(1, nBytes).bitLength()
                } else {
                    null
                }
                KeyCryptoInfo(
                    algorithm = "ssh-rsa",
                    bitLength = bits,
                    status = classifyRsaBits(bits),
                )
            }
            effectiveType == "ssh-rsa-cert-v01@openssh.com" -> {
                // Cert wire format: string type || string nonce || mpint e || mpint n || ...
                val nonce = readSshString(buf)
                val eBytes = if (nonce != null) readSshString(buf) else null
                val nBytes = if (eBytes != null) readSshString(buf) else null
                val bits = if (nBytes != null && nBytes.isNotEmpty()) BigInteger(1, nBytes).bitLength() else null
                KeyCryptoInfo(
                    algorithm = effectiveType,
                    bitLength = bits,
                    status = classifyRsaBits(bits),
                )
            }
            else -> classifyByTypeOnly(effectiveType)
        }
    }

    fun parseServerCryptoAudit(
        stdout: String,
        negotiated: SshNegotiatedCrypto? = null,
    ): ServerCryptoReport {
        val hostKeys = mutableListOf<KeyCryptoInfo>()
        val kexAlgs = mutableListOf<String>()
        var section = ""
        for (rawLine in stdout.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            when (line) {
                "===HOSTKEYS===" -> { section = "HOSTKEYS"; continue }
                "===SSHD===" -> { section = "SSHD"; continue }
            }
            when (section) {
                "HOSTKEYS" -> {
                    val info = inspectOpenSshPublicKey(line)
                    if (info.status != KeyCryptoStatus.UNKNOWN) {
                        hostKeys.add(info)
                    }
                }
                "SSHD" -> {
                    val lower = line.lowercase()
                    if (lower.startsWith("kexalgorithms ")) {
                        val list = line.substringAfter(' ').trim()
                        kexAlgs.addAll(list.split(',').map { it.trim() }.filter { it.isNotEmpty() })
                    }
                }
            }
        }

        val hasEd25519 = hostKeys.any { it.algorithm.contains("ed25519", ignoreCase = true) } ||
            negotiated?.hostKeyAlgorithm?.contains("ed25519", ignoreCase = true) == true
        val rsaKeys = hostKeys.filter { it.isRsa }
        val hasRsa = rsaKeys.isNotEmpty() || negotiated?.isRsaHostKey == true
        val weakestRsa = rsaKeys.mapNotNull { it.bitLength }.minOrNull()
        val supportsPq = kexAlgs.any { SshNegotiatedCrypto.isPostQuantumKexName(it) } ||
            negotiated?.isPostQuantumKex == true

        val recommendations = mutableListOf<String>()
        val commands = mutableListOf<String>()
        if (!hasEd25519) {
            recommendations.add("Server does not advertise an Ed25519 host key.")
            commands.add("sudo ssh-keygen -t ed25519 -f /etc/ssh/ssh_host_ed25519_key -N '' && sudo systemctl reload sshd")
        }
        if (weakestRsa != null && weakestRsa <= 2048) {
            recommendations.add("Server still exposes an RSA-$weakestRsa host key; prefer Ed25519 host keys.")
        } else if (negotiated?.isRsaHostKey == true) {
            recommendations.add("Current session negotiated an RSA host key (${negotiated.hostKeyAlgorithm}).")
        }
        if (!supportsPq) {
            recommendations.add("Server does not advertise post-quantum hybrid KEX (mlkem768x25519-sha256 or sntrup761x25519-sha512@openssh.com); upgrade to OpenSSH 9.9+ or 10.0+.")
            commands.add("sshd -V # OpenSSH 9.9+ supports mlkem768x25519-sha256; 9.0+ supports sntrup761x25519-sha512@openssh.com")
        }

        return ServerCryptoReport(
            hostKeys = hostKeys,
            hasEd25519HostKey = hasEd25519,
            hasRsaHostKey = hasRsa,
            weakestRsaBits = weakestRsa,
            kexAlgorithms = kexAlgs.distinct(),
            supportsPqKex = supportsPq,
            negotiated = negotiated,
            recommendations = recommendations,
            remediationCommands = commands,
        )
    }

    private fun classifyRsaBits(bits: Int?): KeyCryptoStatus = when {
        bits == null -> KeyCryptoStatus.RSA_2048
        bits < 2048 -> KeyCryptoStatus.WEAK
        bits <= 2048 -> KeyCryptoStatus.RSA_2048
        else -> KeyCryptoStatus.RSA_STRONG
    }

    private fun classifyByTypeOnly(type: String): KeyCryptoInfo {
        val lower = type.lowercase()
        return when {
            lower.contains("ed25519") -> KeyCryptoInfo(type, 256, KeyCryptoStatus.STRONG)
            lower.contains("nistp256") -> KeyCryptoInfo(type, 256, KeyCryptoStatus.STRONG)
            lower.contains("nistp384") -> KeyCryptoInfo(type, 384, KeyCryptoStatus.STRONG)
            lower.contains("nistp521") -> KeyCryptoInfo(type, 521, KeyCryptoStatus.STRONG)
            lower.contains("ecdsa") -> KeyCryptoInfo(type, null, KeyCryptoStatus.STRONG)
            lower.contains("mldsa") -> KeyCryptoInfo(type, null, KeyCryptoStatus.STRONG)
            lower == "ssh-dss" || lower.contains("dsa") -> KeyCryptoInfo(type, 1024, KeyCryptoStatus.WEAK)
            lower.contains("rsa") -> KeyCryptoInfo(type, null, KeyCryptoStatus.RSA_2048)
            else -> KeyCryptoInfo(type.ifBlank { "unknown" }, null, KeyCryptoStatus.UNKNOWN)
        }
    }

    private fun readSshString(buf: ByteBuffer): ByteArray? {
        if (buf.remaining() < 4) return null
        val len = buf.int
        if (len < 0 || len > buf.remaining()) return null
        val out = ByteArray(len)
        buf.get(out)
        return out
    }
}
