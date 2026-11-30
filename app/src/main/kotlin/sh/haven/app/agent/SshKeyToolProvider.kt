package sh.haven.app.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import sh.haven.core.data.agent.ConsentLevel
import sh.haven.core.data.db.KnownHostDao
import sh.haven.core.data.repository.SshKeyRepository
import sh.haven.core.ssh.SshCryptoAudit
import sh.haven.core.ssh.SshNegotiatedCrypto
import sh.haven.core.ssh.SshSessionManager

/**
 * The SSH-key MCP tools (#mcp-backbone Stage 5, Layer E): import / list /
 * delete saved SSH keys and toggle their per-key auth options (enabledForAuth,
 * and the FIDO2/SK verify-required PIN flag). A self-contained domain over
 * [SshKeyRepository] with no shared McpTools helpers. Private key bytes never
 * cross the wire — only public metadata (label, type, OpenSSH public line,
 * SHA-256 fingerprint, flags) is returned; FIDO2/SK keys can't be imported as
 * pasteable text and are directed to the on-device Discover flow.
 */
internal class SshKeyToolProvider(
    private val sshKeyRepository: SshKeyRepository,
    private val knownHostDao: KnownHostDao? = null,
    private val sshSessionManager: SshSessionManager? = null,
) : ToolProvider {

    override fun tools(): Map<String, ToolHandler> = toolMapOf(
        "list_ssh_keys" to ToolHandler(
            description = "List saved SSH keys available for SSH / Mosh / SFTP profiles. Returns id, label, keyType (e.g. ed25519, rsa, sk-ssh-ed25519@openssh.com), bitLength (RSA/curve bit length when known), cryptoStatus (strong / rsa_3072_plus / rsa_2048 / weak / unknown), publicKeyOpenSsh, fingerprintSha256, isEncrypted (passphrase-protected), biometricProtected, hardwareBacked (true when the private half lives in the device's secure chip — such keys can't be exported or backed up, and every sign-in requires a fresh biometric confirmation on the phone), enabledForAuth (whether it's offered in 'any saved key' auto-auth), verifyRequired (FIDO2/SK keys only: requires its PIN at sign-in), and createdAt. Set enabledForAuth / verifyRequired via set_ssh_key_option. Private key bytes are NEVER returned — they stay encrypted at rest.",
            inputSchema = emptyObjectSchema(),
        ) { _ -> listSshKeys() },

        "audit_ssh_crypto" to ToolHandler(
            description = "Audit SSH cryptographic posture across saved SSH keys (bit length and RSA-2048/weak detection), pinned known_hosts, and active SSH sessions (negotiated KEX, PQ-hybrid status, host-key algorithm). Optionally pass `sessionId` of an active SSH session to also run a read-only server check (`sshd -T` and `/etc/ssh/ssh_host_*_key.pub`) reporting Ed25519 host-key and post-quantum KEX support plus remediation commands. Never returns private keys.",
            inputSchema = objectSchema {
                string("sessionId", "Optional active SSH session id (from list_sessions) to also inspect the remote server's public host keys and sshd KEX support.")
            },
        ) { args -> auditSshCrypto(args) },

        "import_ssh_key" to ToolHandler(
            description = "Import an OpenSSH / PEM / PKCS#8 / PuTTY PPK private key into the Haven key store. Pass `privateKey` (the text body, e.g. starting with `-----BEGIN OPENSSH PRIVATE KEY-----`), `label` (user-facing name), and optional `passphrase` (only if the key is encrypted). Returns the new key id, keyType, publicKeyOpenSsh (suitable for an `authorized_keys` line), and fingerprintSha256.",
            inputSchema = objectSchema {
                string("privateKey", "Private key body in OpenSSH / PEM / PKCS#8 / PuTTY format. Pass the file's text contents verbatim, including BEGIN/END lines.", required = true)
                string("label", "User-facing label shown on the Keys screen and in profile pickers.", required = true)
                string("passphrase", "Optional. Only required if the private key is encrypted at rest. Stored only briefly to decrypt the key for parsing; the saved entity keeps the original (still-encrypted) bytes.")
            },
            consentLevel = ConsentLevel.EVERY_CALL,
            summarise = { args ->
                val label = args.optString("label", "(unnamed)")
                "Import SSH key \"$label\" into the Haven key store?"
            },
        ) { args -> importSshKey(args) },

        "delete_ssh_key" to ToolHandler(
            description = "Delete a saved SSH key by id. Profiles that referenced it via sshKeyId will fall through to password auth (or fail) on next connect — no cascade rewrite. Irreversible: the encrypted private key bytes are removed.",
            inputSchema = objectSchema {
                string("sshKeyId", "SSH key id from list_ssh_keys.", required = true)
            },
            consentLevel = ConsentLevel.EVERY_CALL,
            summarise = { args ->
                val id = args.optString("sshKeyId")
                val label = runBlocking { sshKeyRepository.getById(id)?.label } ?: id.take(8) + "…"
                "Delete SSH key \"$label\"? Cannot be undone."
            },
        ) { args -> deleteSshKey(args) },

        "set_ssh_key_option" to ToolHandler(
            description = "Set per-key options on a saved SSH key (the toggles on the Keys screen). " +
                "`keyId` (from list_ssh_keys) is required; pass either or both of: " +
                "`enabledForAuth` (bool) — whether the key takes part in 'any saved key' auto-auth (off = only used when a profile pins it); " +
                "`verifyRequired` (bool) — FIDO2/SK keys only — whether the key requires its PIN at every sign-in (true) or is touch-only (false); flips the SK flag in place without re-registering; " +
                "`storedPassphrase` (string) — encrypted keys only — store the key's passphrase on-device (encrypted at rest) so connects don't prompt and the key can be exposed over SSH agent forwarding (#377); empty string clears a stored passphrase. " +
                "Returns the key's resulting enabledForAuth and verifyRequired. Biometric-protected SK keys can't have verifyRequired changed over MCP (no prompt available).",
            inputSchema = objectSchema {
                string("keyId", "SSH key id from list_ssh_keys.", required = true)
                boolean("enabledForAuth", "Include this key in 'any saved key' auto-auth.")
                boolean("verifyRequired", "FIDO2/SK only: require the key's PIN at every sign-in.")
                string("storedPassphrase", "Encrypted keys only: passphrase to store on-device (empty string clears).")
            },
            consentLevel = ConsentLevel.ONCE_PER_SESSION,
            summarise = { args ->
                val id = args.optString("keyId")
                val label = runBlocking { sshKeyRepository.getById(id)?.label } ?: id.take(8) + "…"
                "Change auth options for SSH key \"$label\"?"
            },
        ) { args -> setSshKeyOption(args) },
    )

    private suspend fun listSshKeys(): JSONObject {
        val keys = sshKeyRepository.getAll()
        val arr = JSONArray()
        for (k in keys) {
            val crypto = SshCryptoAudit.inspectOpenSshPublicKey(k.publicKeyOpenSsh)
            arr.put(JSONObject().apply {
                put("id", k.id)
                put("label", k.label)
                put("keyType", k.keyType)
                put("bitLength", crypto.bitLength ?: JSONObject.NULL)
                put("cryptoStatus", crypto.status.wireName)
                put("publicKeyOpenSsh", k.publicKeyOpenSsh)
                put("fingerprintSha256", k.fingerprintSha256)
                put("isEncrypted", k.isEncrypted)
                put("biometricProtected", k.biometricProtected)
                put("hardwareBacked", k.hardwareAlias != null)
                put("enabledForAuth", k.enabledForAuth)
                // verify-required (PIN) lives in the SK blob's flags; decrypt
                // non-biometric SK keys to surface it (null for non-SK or when
                // unreadable). Biometric keys are skipped to avoid a prompt.
                if (k.keyType.startsWith("sk-")) {
                    val vr = if (!k.biometricProtected) {
                        runCatching {
                            sshKeyRepository.getDecryptedKeyBytes(k.id)?.let {
                                sh.haven.core.fido.SkKeyData.deserialize(it).flags.toInt() and 0x04 != 0
                            }
                        }.getOrNull()
                    } else null
                    put("verifyRequired", vr ?: JSONObject.NULL)
                }
                put("hasCertificate", k.certificateBytes != null)
                put("caConfigId", k.caConfigId ?: JSONObject.NULL)
                put("certIssuedAt", k.certIssuedAt ?: JSONObject.NULL)
                put("createdAt", k.createdAt)
            })
        }
        return JSONObject().apply {
            put("count", keys.size)
            put("keys", arr)
        }
    }

    private suspend fun setSshKeyOption(args: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val keyId = args.optString("keyId").ifBlank { throw IllegalArgumentException("keyId required") }
        val key = sshKeyRepository.getById(keyId)
            ?: throw IllegalArgumentException("SSH key not found: $keyId")
        val changed = JSONArray()

        if (args.has("enabledForAuth")) {
            sshKeyRepository.setEnabledForAuth(keyId, args.getBoolean("enabledForAuth"))
            changed.put("enabledForAuth=${args.getBoolean("enabledForAuth")}")
        }
        if (args.has("verifyRequired")) {
            if (!key.keyType.startsWith("sk-")) {
                throw IllegalArgumentException("verifyRequired only applies to FIDO2/SK keys")
            }
            val required = args.getBoolean("verifyRequired")
            val plain = sshKeyRepository.getDecryptedKeyBytes(keyId)
                ?: throw IllegalArgumentException(
                    "Couldn't read the key (biometric-protected keys can't be changed over MCP)",
                )
            val sk = sh.haven.core.fido.SkKeyData.deserialize(plain)
            val newFlags: Byte = if (required) 0x05 else 0x01
            if (sk.flags != newFlags) {
                sshKeyRepository.save(
                    key.copy(
                        privateKeyBytes =
                            sh.haven.core.fido.SkKeyData.serialize(sk.copy(flags = newFlags)),
                    ),
                )
            }
            changed.put("verifyRequired=$required")
        }
        if (args.has("storedPassphrase")) {
            if (!key.isEncrypted) {
                throw IllegalArgumentException("storedPassphrase only applies to passphrase-protected keys")
            }
            val value = args.getString("storedPassphrase")
            sshKeyRepository.setStoredPassphrase(keyId, value.takeIf { it.isNotEmpty() })
            changed.put(if (value.isEmpty()) "storedPassphrase=cleared" else "storedPassphrase=set")
        }

        val updated = sshKeyRepository.getById(keyId)!!
        val vr = if (updated.keyType.startsWith("sk-") && !updated.biometricProtected) {
            runCatching {
                sshKeyRepository.getDecryptedKeyBytes(keyId)?.let {
                    sh.haven.core.fido.SkKeyData.deserialize(it).flags.toInt() and 0x04 != 0
                }
            }.getOrNull()
        } else {
            null
        }
        JSONObject().apply {
            put("id", keyId)
            put("label", updated.label)
            put("keyType", updated.keyType)
            put("enabledForAuth", updated.enabledForAuth)
            put("verifyRequired", vr ?: JSONObject.NULL)
            put("changed", changed)
        }
    }

    private suspend fun importSshKey(args: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val privateKey = args.optString("privateKey").ifBlank {
            throw IllegalArgumentException("privateKey required")
        }
        val label = args.optString("label").ifBlank {
            throw IllegalArgumentException("label required")
        }
        val passphrase = args.optString("passphrase").takeIf { it.isNotEmpty() }

        val fileBytes = privateKey.toByteArray(Charsets.UTF_8)
        val imported = try {
            sh.haven.core.ssh.SshKeyImporter.import(fileBytes, passphrase)
        } catch (e: sh.haven.core.ssh.SshKeyImporter.EncryptedKeyException) {
            throw IllegalArgumentException(
                "Key is passphrase-encrypted — pass `passphrase` to import.",
            )
        } catch (e: sh.haven.core.ssh.SshKeyImporter.SkKeyDetectedException) {
            throw IllegalArgumentException(
                "FIDO2 SK keys must be imported via the Keys → Discover from security key " +
                    "flow on-device — they aren't pasteable text.",
            )
        }

        val entity = sh.haven.core.data.db.entities.SshKey(
            label = label,
            keyType = imported.keyType,
            privateKeyBytes = imported.privateKeyBytes,
            publicKeyOpenSsh = imported.publicKeyOpenSsh,
            fingerprintSha256 = imported.fingerprintSha256,
            isEncrypted = imported.isEncrypted,
        )
        sshKeyRepository.save(entity)

        JSONObject().apply {
            put("id", entity.id)
            put("label", entity.label)
            put("keyType", entity.keyType)
            put("publicKeyOpenSsh", entity.publicKeyOpenSsh)
            put("fingerprintSha256", entity.fingerprintSha256)
            put("isEncrypted", entity.isEncrypted)
        }
    }

    private suspend fun deleteSshKey(args: JSONObject): JSONObject {
        val id = args.optString("sshKeyId").ifBlank {
            throw IllegalArgumentException("sshKeyId required")
        }
        val existing = sshKeyRepository.getById(id)
            ?: throw IllegalArgumentException("No SSH key with id $id")
        sshKeyRepository.delete(id)
        return JSONObject().apply {
            put("deleted", true)
            put("id", id)
            put("label", existing.label)
        }
    }

    private suspend fun auditSshCrypto(args: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val keys = sshKeyRepository.getAll()
        var keyRsaCount = 0
        var keyAttentionCount = 0
        val keysArr = JSONArray()
        for (k in keys) {
            val crypto = SshCryptoAudit.inspectOpenSshPublicKey(k.publicKeyOpenSsh)
            if (crypto.isRsa) keyRsaCount++
            if (crypto.needsMigrationAttention) keyAttentionCount++
            keysArr.put(JSONObject().apply {
                put("id", k.id)
                put("label", k.label)
                put("keyType", k.keyType)
                put("bitLength", crypto.bitLength ?: JSONObject.NULL)
                put("cryptoStatus", crypto.status.wireName)
                put("needsMigration", crypto.needsMigrationAttention)
                put("enabledForAuth", k.enabledForAuth)
            })
        }

        val hosts = knownHostDao?.getAll().orEmpty()
        var hostRsaCount = 0
        var hostAttentionCount = 0
        val hostsArr = JSONArray()
        for (h in hosts) {
            val crypto = SshCryptoAudit.inspectOpenSshPublicKey("${h.keyType} ${h.publicKeyBase64}")
            if (crypto.isRsa) hostRsaCount++
            if (crypto.needsMigrationAttention) hostAttentionCount++
            hostsArr.put(JSONObject().apply {
                put("hostname", h.hostname)
                put("port", h.port)
                put("keyType", h.keyType)
                put("bitLength", crypto.bitLength ?: JSONObject.NULL)
                put("cryptoStatus", crypto.status.wireName)
                put("needsMigration", crypto.needsMigrationAttention)
            })
        }

        val sessionsArr = JSONArray()
        val liveSessions = sshSessionManager?.sessions?.value.orEmpty()
        for (session in liveSessions.values) {
            val neg = session.client.negotiatedCrypto
            sessionsArr.put(JSONObject().apply {
                put("sessionId", session.sessionId)
                put("label", session.label)
                put("negotiatedCrypto", neg?.toJson() ?: JSONObject.NULL)
            })
        }

        val result = JSONObject().apply {
            put("sshKeys", JSONObject().apply {
                put("total", keys.size)
                put("rsaCount", keyRsaCount)
                put("rsa2048OrWeakerCount", keyAttentionCount)
                put("keys", keysArr)
            })
            put("knownHosts", JSONObject().apply {
                put("total", hosts.size)
                put("rsaCount", hostRsaCount)
                put("rsa2048OrWeakerCount", hostAttentionCount)
                put("hosts", hostsArr)
            })
            put("activeSessions", sessionsArr)
        }

        val sessionId = args.optString("sessionId").trim()
        if (sessionId.isNotEmpty()) {
            val mgr = sshSessionManager
                ?: throw IllegalStateException("SSH session manager unavailable")
            val session = mgr.getSession(sessionId)
                ?: throw IllegalArgumentException("SSH session not found: $sessionId")
            val neg = session.client.negotiatedCrypto
            val stdout = mgr.execCommandOnSession(
                sessionId = sessionId,
                command = SshCryptoAudit.SERVER_AUDIT_COMMAND,
                timeoutMs = 10_000L,
            )
            val report = if (stdout != null) {
                SshCryptoAudit.parseServerCryptoAudit(stdout, neg)
            } else {
                SshCryptoAudit.parseServerCryptoAudit("", neg)
            }
            result.put("serverAudit", JSONObject().apply {
                put("sessionId", sessionId)
                put("label", session.label)
                put("probeSucceeded", stdout != null)
                put("negotiatedCrypto", neg?.toJson() ?: JSONObject.NULL)
                put("hasEd25519HostKey", report.hasEd25519HostKey)
                put("hasRsaHostKey", report.hasRsaHostKey)
                put("weakestRsaBits", report.weakestRsaBits ?: JSONObject.NULL)
                put("supportsPqKex", report.supportsPqKex)
                put("hostKeys", JSONArray().apply {
                    report.hostKeys.forEach { hk ->
                        put(JSONObject().apply {
                            put("algorithm", hk.algorithm)
                            put("bitLength", hk.bitLength ?: JSONObject.NULL)
                            put("cryptoStatus", hk.status.wireName)
                        })
                    }
                })
                put("kexAlgorithms", JSONArray(report.kexAlgorithms))
                put("recommendations", JSONArray(report.recommendations))
                put("remediationCommands", JSONArray(report.remediationCommands))
            })
        }

        result
    }
}

internal fun SshNegotiatedCrypto.toJson(): JSONObject = JSONObject().apply {
    put("kexAlgorithm", kexAlgorithm ?: JSONObject.NULL)
    put("isPostQuantumKex", isPostQuantumKex)
    put("hostKeyAlgorithm", hostKeyAlgorithm ?: JSONObject.NULL)
    put("isRsaHostKey", isRsaHostKey)
    put("isLegacySha1RsaHostKey", isLegacySha1RsaHostKey)
    put("cipherC2s", cipherC2s ?: JSONObject.NULL)
    put("cipherS2c", cipherS2c ?: JSONObject.NULL)
    put("macC2s", macC2s ?: JSONObject.NULL)
    put("macS2c", macS2c ?: JSONObject.NULL)
    put("strictKex", strictKex)
    put("serverVersion", serverVersion ?: JSONObject.NULL)
}
