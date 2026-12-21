package sh.haven.core.ssh.sshlib

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.connectbot.sshlib.AgentIdentity
import org.connectbot.sshlib.AgentProvider
import org.connectbot.sshlib.AgentResult
import org.connectbot.sshlib.AgentSignatureFlags
import org.connectbot.sshlib.AgentSigningContext
import org.connectbot.sshlib.SshKeys
import org.connectbot.sshlib.SshSigning
import sh.haven.core.redact.LogRedact
import sh.haven.core.ssh.AgentSignConfirmation
import sh.haven.core.ssh.AgentSignConfirmer
import sh.haven.core.ssh.AgentSignPurpose
import sh.haven.core.ssh.AgentSignRequest
import sh.haven.core.ssh.ConnectionConfig
import java.nio.ByteBuffer
import java.security.KeyPair

private const val TAG = "SshlibAgentProvider"

/**
 * Exposes Haven's explicitly configured software agent identities over an
 * sshlib connection (discussion #988).
 *
 * Wired onto [org.connectbot.sshlib.SshClient.enableAgentForwarding] only
 * after `dialAndAuth` completes so forwarded keys are never offered during
 * login authentication and cannot leak primary-auth keys over the forwarded
 * socket.
 *
 * Scope: software keys decoded by [SshKeys.decodePemPrivateKey] (including
 * `ssh-ed25519`, ECDSA, RSA with [AgentSignatureFlags] SHA-2 selection, and
 * `ssh-mldsa*`). FIDO2/SK handles, Android Keystore hardware keys, and OpenSSH
 * certificates are skipped with a diagnostic log until those signing paths are
 * wired on the sshlib engine.
 */
internal class SshlibAgentProvider(
    initialEntries: List<Entry>,
    private val sessionLabel: String,
    private val confirmer: () -> AgentSignConfirmer? = { AgentSignConfirmation.confirmer },
) : AgentProvider {

    internal data class Entry(
        val label: String,
        val keyType: String,
        val keyPair: KeyPair,
        val publicKeyBlob: ByteArray,
    )

    @Volatile
    private var entries: List<Entry> = initialEntries.toList()

    override suspend fun getIdentities(): AgentResult<List<AgentIdentity>> =
        AgentResult.Success(
            entries.map { entry ->
                AgentIdentity(
                    publicKeyBlob = entry.publicKeyBlob.copyOf(),
                    comment = entry.label,
                )
            },
        )

    override suspend fun signData(context: AgentSigningContext): AgentResult<ByteArray?> {
        val entry = entries.firstOrNull { it.publicKeyBlob.contentEquals(context.publicKeyBlob) }
            ?: return AgentResult.Failure("Identity not found")

        val algorithm = selectSignatureAlgorithm(entry.keyType, context.flags)
        val activeConfirmer = confirmer()
        if (activeConfirmer != null) {
            val request = AgentSignRequest(
                sessionLabel = sessionLabel,
                keyName = entry.label,
                fingerprint = AgentSignConfirmation.fingerprint(entry.publicKeyBlob),
                purpose = AgentSignPurpose.parse(context.dataToSign),
            )
            val allowed = withContext(Dispatchers.IO) {
                try {
                    activeConfirmer.confirm(request)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.w(TAG, "Confirmation failed, refusing: ${t.javaClass.simpleName}: ${t.message}")
                    false
                }
            }
            if (!allowed) {
                Log.i(TAG, "Forwarded sign refused for '${LogRedact.of(entry.label)}' on ${LogRedact.of(sessionLabel)}")
                return AgentResult.Failure("Forwarded sign refused")
            }
        }

        return try {
            val signature = SshSigning.signWithKeyPair(algorithm, entry.keyPair, context.dataToSign)
            AgentResult.Success(signature)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "Forwarded sign failed for '${LogRedact.of(entry.label)}': ${t.javaClass.simpleName}: ${t.message}")
            AgentResult.Failure("Signing failed: ${t.message}", t)
        }
    }

    /** Drop references to loaded signing keys on disconnect. */
    fun clear() {
        entries = emptyList()
    }

    companion object {
        fun from(
            identities: List<ConnectionConfig.AgentIdentity>,
            sessionLabel: String,
            diag: (String) -> Unit = { Log.i(TAG, it) },
            confirmer: () -> AgentSignConfirmer? = { AgentSignConfirmation.confirmer },
        ): SshlibAgentProvider {
            val loaded = mutableListOf<Entry>()
            var skipped = 0
            identities.forEachIndexed { index, identity ->
                when {
                    identity.skKeyData != null -> {
                        skipped++
                        diag("Skipped agent identity #$index '${LogRedact.of(identity.label)}': FIDO2/SK keys are not supported on sshlib yet")
                    }
                    identity.hardwareAlias != null -> {
                        skipped++
                        diag("Skipped agent identity #$index '${LogRedact.of(identity.label)}': security-chip keys are not supported on sshlib yet")
                    }
                    identity.certBytes != null -> {
                        skipped++
                        diag("Skipped agent identity #$index '${LogRedact.of(identity.label)}': OpenSSH certificates are not supported on sshlib yet")
                    }
                    else -> try {
                        val passphrase = identity.passphrase?.let { String(it, Charsets.UTF_8) }
                        val keyPair = SshKeys.decodePemPrivateKey(
                            identity.keyBytes.decodeToString(),
                            passphrase,
                        )
                        val publicBlob = SshSigning.encodePublicKeyBlob(keyPair.public)
                        loaded += Entry(
                            label = identity.label,
                            keyType = readKeyType(publicBlob),
                            keyPair = keyPair,
                            publicKeyBlob = publicBlob,
                        )
                    } catch (e: Exception) {
                        skipped++
                        diag(
                            "Skipped agent identity #$index '${LogRedact.of(identity.label)}': " +
                                "${e.javaClass.simpleName}: ${e.message}",
                        )
                    }
                }
            }
            diag("sshlib agent identities: ${loaded.size} loaded, $skipped skipped, ${identities.size} requested")
            return SshlibAgentProvider(loaded, sessionLabel, confirmer)
        }

        private fun readKeyType(publicKeyBlob: ByteArray): String {
            require(publicKeyBlob.size >= 4) { "public key blob too short" }
            val len = ByteBuffer.wrap(publicKeyBlob, 0, 4).int
            require(len in 1..(publicKeyBlob.size - 4)) { "invalid key type length: $len" }
            return String(publicKeyBlob, 4, len, Charsets.US_ASCII)
        }

        internal fun selectSignatureAlgorithm(keyType: String, flags: Int): String =
            if (keyType == "ssh-rsa") {
                when {
                    (flags and AgentSignatureFlags.RSA_SHA2_512) != 0 -> "rsa-sha2-512"
                    (flags and AgentSignatureFlags.RSA_SHA2_256) != 0 -> "rsa-sha2-256"
                    else -> "ssh-rsa"
                }
            } else {
                keyType
            }

        internal fun sessionLabel(config: ConnectionConfig): String {
            val target = "${config.username}@${config.host}" + if (config.port != 22) ":${config.port}" else ""
            val name = config.displayName?.trim()
            return if (name.isNullOrEmpty() || name == target) target else "$name ($target)"
        }
    }
}
