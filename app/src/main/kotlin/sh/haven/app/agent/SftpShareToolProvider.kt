package sh.haven.app.agent

import android.content.Context
import android.net.Uri
import android.os.Environment
import org.json.JSONArray
import org.json.JSONObject
import sh.haven.core.data.agent.ConsentLevel
import sh.haven.core.data.repository.ConnectionRepository
import sh.haven.core.data.repository.SshKeyRepository
import sh.haven.core.mcp.McpError
import sh.haven.core.ssh.server.SftpAuthorizedClientKey
import sh.haven.core.ssh.server.SftpShareManager
import sh.haven.core.ssh.server.SftpShareSource
import sh.haven.core.ssh.server.SftpShareState
import java.io.File

/**
 * MCP tools for Haven's built-in SFTP server (`Files -> Share via SFTP`, #1014):
 * - `get_sftp_share_status` (`NEVER`)
 * - `start_sftp_share` (`EVERY_CALL`)
 * - `stop_sftp_share` (`NEVER`)
 * - `revoke_sftp_share_client` (`NEVER`)
 */
internal class SftpShareToolProvider(
    private val context: Context,
    private val shareManager: SftpShareManager,
    private val connectionRepository: ConnectionRepository,
    private val sshKeyRepository: SshKeyRepository,
) : ToolProvider {

    override fun tools(): Map<String, ToolHandler> = toolMapOf(
        "get_sftp_share_status" to ToolHandler(
            description = "Return the live status of Haven's built-in SFTP server (#1014), including whether a share is running, connection URI (`sftp://user@host:port`), CLI command, bound Wi-Fi/loopback IP, port, shared folder label, read-only mode, stable `ssh-ed25519` host key fingerprint (`SHA256:...`) and `known_hosts` public key, detected device Wi-Fi addresses, authorized client public keys, active connected SFTP clients, optional expiry timestamp, and last stop reason. Read-only.",
            inputSchema = emptyObjectSchema(),
            consentLevel = ConsentLevel.NEVER,
        ) { _ ->
            stateToJson(shareManager.state.value)
        },

        "start_sftp_share" to ToolHandler(
            description = "Start Haven's built-in SFTP-only SSHv2 server (#1014) to expose a selected folder (a saved SAF folder profile `safProfileId`, a persisted SAF `treeUri`, or an app-accessible local `path`) over active Wi-Fi (or `loopbackOnly=true` on `127.0.0.1`). Authenticates clients exclusively via `publickey` (`authorizedPublicKeys` lines and/or saved Haven `sshKeyIds`), defaults to `readOnly=true` on port `8022`, rejects shell/exec/port-forwarding channels, and tears down active sessions immediately if Wi-Fi drops or folder permission is revoked.",
            inputSchema = objectSchema {
                string("safProfileId", "Optional ID of a saved SAF folder location from `list_connections` (`connectionType == 'SAF'`).")
                string("treeUri", "Optional persisted Android SAF `content://` tree URI to share.")
                string("path", "Optional local directory path accessible to Haven (defaults to Haven's app Downloads directory when `safProfileId` and `treeUri` are omitted).")
                string("label", "Optional human-readable label for the shared folder.")
                stringArray("authorizedPublicKeys", "OpenSSH client public key lines (`ssh-ed25519 ...`, `ecdsa-sha2-...`, `ssh-rsa ...`) allowed to connect.")
                stringArray("sshKeyIds", "IDs of saved SSH keys from `list_ssh_keys` whose public keys should be authorized.")
                integer("port", "Unprivileged TCP port to listen on (1024..65535). Default 8022.")
                string("username", "Required SSH username for clients. Default 'haven'.")
                boolean("readOnly", "Serve the folder read-only (recommended for backups). Default true.")
                boolean("loopbackOnly", "Bind to 127.0.0.1 instead of the active Wi-Fi interface. Default false.")
                integer("durationMinutes", "Optional auto-stop timer in minutes (1..10080). Omit for manual stop.")
            },
            consentLevel = ConsentLevel.EVERY_CALL,
            summarise = { args ->
                val target = args.optString("label").ifBlank {
                    args.optString("path").ifBlank {
                        args.optString("safProfileId").ifBlank {
                            args.optString("treeUri").ifBlank { "Downloads" }
                        }
                    }
                }
                val port = args.optInt("port", SftpShareManager.DEFAULT_PORT)
                val ro = if (args.optBoolean("readOnly", true)) "read-only" else "read-write"
                val net = if (args.optBoolean("loopbackOnly", false)) "127.0.0.1" else "Wi-Fi"
                "Share '$target' over SFTP on $net:$port ($ro)?"
            },
        ) { args ->
            startShare(args)
        },

        "stop_sftp_share" to ToolHandler(
            description = "Stop Haven's built-in SFTP server (#1014) immediately and disconnect all active SFTP client sessions.",
            inputSchema = emptyObjectSchema(),
            consentLevel = ConsentLevel.NEVER,
        ) { _ ->
            shareManager.stopShare(reason = null)
            stateToJson(shareManager.state.value)
        },

        "revoke_sftp_share_client" to ToolHandler(
            description = "Revoke an authorized client public key by `fingerprintSha256` (removing it and immediately disconnecting any active SFTP sessions using it) and/or disconnect a single active SFTP client session by `sessionId` (#1014).",
            inputSchema = objectSchema {
                string("fingerprintSha256", "Optional client key SHA-256 fingerprint (`SHA256:...`) from `get_sftp_share_status` to revoke.")
                string("sessionId", "Optional active client `sessionId` from `get_sftp_share_status` to disconnect.")
            },
            consentLevel = ConsentLevel.NEVER,
        ) { args ->
            val fp = args.optString("fingerprintSha256").trim()
            val sid = args.optString("sessionId").trim()
            if (fp.isEmpty() && sid.isEmpty()) {
                throw McpError(-32602, "Provide at least one of 'fingerprintSha256' or 'sessionId'")
            }
            var disconnected = 0
            if (fp.isNotEmpty()) {
                disconnected += shareManager.revokeClientKey(fp)
            }
            if (sid.isNotEmpty() && shareManager.disconnectClient(sid)) {
                disconnected += 1
            }
            stateToJson(shareManager.state.value).put("disconnectedSessions", disconnected)
        },
    )

    private suspend fun startShare(args: JSONObject): JSONObject {
        val safProfileId = args.optString("safProfileId").trim()
        val treeUriStr = args.optString("treeUri").trim()
        val pathStr = args.optString("path").trim()
        val customLabel = args.optString("label").trim()
        val readOnly = args.optBoolean("readOnly", true)
        val loopbackOnly = args.optBoolean("loopbackOnly", false)
        val port = if (args.has("port")) args.optInt("port", SftpShareManager.DEFAULT_PORT) else SftpShareManager.DEFAULT_PORT
        val username = args.optString("username").trim().ifEmpty { SftpShareManager.DEFAULT_USERNAME }
        val durationMinutes = if (args.has("durationMinutes") && !args.isNull("durationMinutes")) {
            args.optInt("durationMinutes")
        } else {
            null
        }

        val source: SftpShareSource = when {
            safProfileId.isNotEmpty() -> {
                val profile = connectionRepository.getById(safProfileId)
                    ?: throw McpError(-32602, "SAF profile not found: $safProfileId")
                val uri = profile.safTreeUri?.takeIf { it.isNotBlank() }
                    ?: throw McpError(-32602, "Profile '$safProfileId' does not carry a SAF tree URI")
                SftpShareSource.SafTree(Uri.parse(uri), customLabel.ifEmpty { profile.label })
            }
            treeUriStr.isNotEmpty() -> {
                val uri = Uri.parse(treeUriStr)
                val defaultLabel = uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { "SAF Folder" } ?: "SAF Folder"
                SftpShareSource.SafTree(uri, customLabel.ifEmpty { defaultLabel })
            }
            pathStr.isNotEmpty() -> {
                val dir = File(pathStr)
                if (!dir.exists() || !dir.isDirectory) {
                    throw McpError(-32602, "Directory does not exist or is not accessible: $pathStr")
                }
                SftpShareSource.LocalDirectory(dir, customLabel.ifEmpty { dir.name.ifEmpty { dir.absolutePath } })
            }
            else -> {
                val downloads = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                    ?: File(context.filesDir, "shared").apply { mkdirs() }
                SftpShareSource.LocalDirectory(downloads, customLabel.ifEmpty { downloads.name.ifEmpty { "Downloads" } })
            }
        }

        val keysByFp = linkedMapOf<String, SftpAuthorizedClientKey>()
        args.optJSONArray("authorizedPublicKeys")?.let { arr ->
            for (i in 0 until arr.length()) {
                val line = arr.optString(i).trim()
                if (line.isNotEmpty()) {
                    val parsed = try {
                        SftpAuthorizedClientKey.parse(line, allowWrite = !readOnly)
                    } catch (e: IllegalArgumentException) {
                        throw McpError(-32602, "Invalid SSH public key at authorizedPublicKeys[$i]: ${e.message}")
                    }
                    keysByFp[parsed.fingerprintSha256] = parsed
                }
            }
        }
        args.optJSONArray("sshKeyIds")?.let { arr ->
            for (i in 0 until arr.length()) {
                val keyId = arr.optString(i).trim()
                if (keyId.isEmpty()) continue
                val saved = sshKeyRepository.getById(keyId)
                    ?: throw McpError(-32602, "Saved SSH key not found: $keyId")
                val line = "${saved.publicKeyOpenSsh.trim()} ${saved.label.trim()}".trim()
                val parsed = try {
                    SftpAuthorizedClientKey.parse(line, allowWrite = !readOnly)
                } catch (e: IllegalArgumentException) {
                    throw McpError(-32602, "Saved SSH key '$keyId' is not supported for SFTP server auth: ${e.message}")
                }
                keysByFp[parsed.fingerprintSha256] = parsed
            }
        }
        if (keysByFp.isEmpty()) {
            throw McpError(-32602, "Provide at least one key in 'authorizedPublicKeys' or 'sshKeyIds'")
        }

        val started = try {
            shareManager.startShare(
                source = source,
                authorizedKeys = keysByFp.values.toList(),
                port = port,
                username = username,
                readOnly = readOnly,
                loopbackOnly = loopbackOnly,
                durationMinutes = durationMinutes,
            )
        } catch (e: Exception) {
            throw McpError(-32000, e.message ?: "Failed to start SFTP share")
        }
        return stateToJson(started)
    }

    private fun stateToJson(st: SftpShareState): JSONObject {
        val hostKey = runCatching { shareManager.hostKeyInfo() }.getOrNull()
        val fp = st.hostKeyFingerprintSha256.ifEmpty { hostKey?.fingerprintSha256.orEmpty() }
        val pub = st.hostKeyPublicKeyOpenSsh.ifEmpty { hostKey?.publicKeyOpenSsh.orEmpty() }
        val wifiIps = JSONArray().apply {
            for (addr in shareManager.currentWifiAddresses()) {
                put(addr.hostAddress.orEmpty().substringBefore('%'))
            }
        }
        val keysArr = JSONArray().apply {
            for (k in st.authorizedKeys) {
                put(
                    JSONObject()
                        .put("keyType", k.keyType)
                        .put("fingerprintSha256", k.fingerprintSha256)
                        .put("comment", k.comment)
                        .put("allowWrite", k.allowWrite),
                )
            }
        }
        val clientsArr = JSONArray().apply {
            for (c in st.activeClients) {
                put(
                    JSONObject()
                        .put("sessionId", c.sessionId)
                        .put("remoteAddress", c.remoteAddress)
                        .put("username", c.username)
                        .put("clientBanner", c.clientBanner)
                        .put("keyFingerprintSha256", c.keyFingerprintSha256)
                        .put("keyComment", c.keyComment)
                        .put("writable", c.writable)
                        .put("connectedAtEpochMs", c.connectedAtEpochMs)
                        .put("bytesRead", c.bytesRead)
                        .put("bytesWritten", c.bytesWritten),
                )
            }
        }
        return JSONObject()
            .put("running", st.running)
            .put("folderLabel", st.folderLabel)
            .put("folderTarget", st.folderTarget)
            .put("bindAddress", st.bindAddress)
            .put("port", st.port)
            .put("username", st.username)
            .put("readOnly", st.readOnly)
            .put("loopbackOnly", st.loopbackOnly)
            .put("connectionUri", st.connectionUri)
            .put("sftpCommand", st.sftpCliCommand)
            .put("hostKeyFingerprintSha256", fp)
            .put("hostKeyPublicKeyOpenSsh", pub)
            .put("knownHostsLine", st.knownHostsLine.ifEmpty { pub })
            .put("wifiAddresses", wifiIps)
            .put("authorizedKeys", keysArr)
            .put("activeClients", clientsArr)
            .put("startedAtEpochMs", st.startedAtEpochMs ?: JSONObject.NULL)
            .put("expiresAtEpochMs", st.expiresAtEpochMs ?: JSONObject.NULL)
            .put("lastStopReason", st.lastStopReason ?: JSONObject.NULL)
    }
}
