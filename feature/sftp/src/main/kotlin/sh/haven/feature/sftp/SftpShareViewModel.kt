package sh.haven.feature.sftp

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import sh.haven.core.data.db.entities.ConnectionProfile
import sh.haven.core.data.db.entities.SshKey
import sh.haven.core.data.repository.SshKeyRepository
import sh.haven.core.ssh.server.SftpAuthorizedClientKey
import sh.haven.core.ssh.server.SftpShareManager
import sh.haven.core.ssh.server.SftpShareSource
import sh.haven.core.ssh.server.SftpShareState
import java.io.File
import javax.inject.Inject

data class SftpShareDialogUiState(
    val visible: Boolean = false,
    val selectedSource: SftpShareSource? = null,
    val portText: String = SftpShareManager.DEFAULT_PORT.toString(),
    val username: String = SftpShareManager.DEFAULT_USERNAME,
    val readOnly: Boolean = true,
    val durationMinutes: Int? = null,
    val authorizedKeys: List<SftpAuthorizedClientKey> = emptyList(),
    val pastedPublicKey: String = "",
    val newKeyAllowWrite: Boolean = true,
    val wifiAddressPreview: String = "",
    val hostKeyFingerprintSha256: String = "",
    val hostKeyPublicKeyOpenSsh: String = "",
    val errorMessage: String? = null,
)

@HiltViewModel
class SftpShareViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val shareManager: SftpShareManager,
    sshKeyRepository: SshKeyRepository,
) : ViewModel() {

    val shareState: StateFlow<SftpShareState> = shareManager.state

    val savedSshKeys: StateFlow<List<SshKey>> = sshKeyRepository.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _uiState = MutableStateFlow(SftpShareDialogUiState())
    val uiState: StateFlow<SftpShareDialogUiState> = _uiState.asStateFlow()

    fun openDialog(activeSafProfile: ConnectionProfile?) {
        val hostKey = runCatching { shareManager.hostKeyInfo() }.getOrNull()
        val wifiIp = shareManager.currentWifiAddresses().firstOrNull()?.hostAddress.orEmpty().substringBefore('%')
        val live = shareManager.state.value
        val defaultSource = _uiState.value.selectedSource
            ?: activeSafProfile?.safTreeUri?.takeIf { it.isNotBlank() }?.let { uriStr ->
                SftpShareSource.SafTree(Uri.parse(uriStr), activeSafProfile.label)
            }
            ?: defaultLocalDirectory()

        val initialKeys = if (live.running) {
            live.authorizedKeys
        } else {
            _uiState.value.authorizedKeys
        }

        _uiState.value = _uiState.value.copy(
            visible = true,
            selectedSource = defaultSource,
            portText = if (live.running) live.port.toString() else _uiState.value.portText,
            username = if (live.running) live.username else _uiState.value.username,
            readOnly = if (live.running) live.readOnly else _uiState.value.readOnly,
            authorizedKeys = initialKeys,
            wifiAddressPreview = wifiIp,
            hostKeyFingerprintSha256 = hostKey?.fingerprintSha256.orEmpty(),
            hostKeyPublicKeyOpenSsh = hostKey?.publicKeyOpenSsh.orEmpty(),
            errorMessage = null,
        )
    }

    fun dismissDialog() {
        _uiState.value = _uiState.value.copy(visible = false, errorMessage = null)
    }

    fun onSafFolderPicked(treeUri: Uri) {
        try {
            appContext.contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        } catch (_: SecurityException) {
            try {
                appContext.contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            } catch (_: SecurityException) {
                // Non-persistable provider grant; valid for current session
            }
        }
        val label = DocumentFile.fromTreeUri(appContext, treeUri)?.name
            ?: treeUri.lastPathSegment?.substringAfterLast('/')
            ?: "Folder"
        _uiState.value = _uiState.value.copy(
            selectedSource = SftpShareSource.SafTree(treeUri, label),
            errorMessage = null,
        )
    }

    fun updatePortText(value: String) {
        _uiState.value = _uiState.value.copy(
            portText = value.filter { it.isDigit() }.take(5),
            errorMessage = null,
        )
    }

    fun updateUsername(value: String) {
        _uiState.value = _uiState.value.copy(username = value, errorMessage = null)
    }

    fun updateReadOnly(readOnly: Boolean) {
        _uiState.value = _uiState.value.copy(readOnly = readOnly, errorMessage = null)
    }

    fun updateDurationMinutes(minutes: Int?) {
        _uiState.value = _uiState.value.copy(durationMinutes = minutes, errorMessage = null)
    }

    fun updatePastedPublicKey(value: String) {
        _uiState.value = _uiState.value.copy(pastedPublicKey = value, errorMessage = null)
    }

    fun updateNewKeyAllowWrite(allowWrite: Boolean) {
        _uiState.value = _uiState.value.copy(newKeyAllowWrite = allowWrite)
    }

    fun addPastedClientKey() {
        val raw = _uiState.value.pastedPublicKey.trim()
        if (raw.isEmpty()) return
        val allowWrite = !_uiState.value.readOnly && _uiState.value.newKeyAllowWrite
        runCatching {
            val parsed = SftpAuthorizedClientKey.parse(raw, allowWrite = allowWrite)
            if (shareManager.isRunning) {
                shareManager.authorizeClientKey(raw, allowWrite = allowWrite)
                _uiState.value = _uiState.value.copy(
                    authorizedKeys = shareManager.state.value.authorizedKeys,
                    pastedPublicKey = "",
                    errorMessage = null,
                )
            } else {
                val updated = _uiState.value.authorizedKeys
                    .filterNot { it.fingerprintSha256 == parsed.fingerprintSha256 } + parsed
                _uiState.value = _uiState.value.copy(
                    authorizedKeys = updated,
                    pastedPublicKey = "",
                    errorMessage = null,
                )
            }
        }.onFailure { err ->
            _uiState.value = _uiState.value.copy(errorMessage = err.message)
        }
    }

    fun addSavedSshKey(key: SshKey) {
        val line = "${key.publicKeyOpenSsh.trim()} ${key.label.trim()}".trim()
        val allowWrite = !_uiState.value.readOnly && _uiState.value.newKeyAllowWrite
        runCatching {
            val parsed = SftpAuthorizedClientKey.parse(line, allowWrite = allowWrite)
            if (shareManager.isRunning) {
                shareManager.authorizeClientKey(line, allowWrite = allowWrite)
                _uiState.value = _uiState.value.copy(
                    authorizedKeys = shareManager.state.value.authorizedKeys,
                    errorMessage = null,
                )
            } else {
                val updated = _uiState.value.authorizedKeys
                    .filterNot { it.fingerprintSha256 == parsed.fingerprintSha256 } + parsed
                _uiState.value = _uiState.value.copy(
                    authorizedKeys = updated,
                    errorMessage = null,
                )
            }
        }.onFailure { err ->
            _uiState.value = _uiState.value.copy(errorMessage = err.message)
        }
    }

    fun revokeAuthorizedKey(fingerprintSha256: String) {
        if (shareManager.isRunning) {
            shareManager.revokeClientKey(fingerprintSha256)
            _uiState.value = _uiState.value.copy(
                authorizedKeys = shareManager.state.value.authorizedKeys,
                errorMessage = null,
            )
        } else {
            _uiState.value = _uiState.value.copy(
                authorizedKeys = _uiState.value.authorizedKeys.filterNot { it.fingerprintSha256 == fingerprintSha256 },
                errorMessage = null,
            )
        }
    }

    fun disconnectClient(sessionId: String) {
        shareManager.disconnectClient(sessionId)
    }

    fun startSharing() {
        val draft = _uiState.value
        val source = draft.selectedSource ?: run {
            _uiState.value = draft.copy(errorMessage = appContext.getString(R.string.sftp_share_err_no_folder))
            return
        }
        val port = draft.portText.toIntOrNull()
        if (port == null || port !in SftpShareManager.MIN_UNPRIVILEGED_PORT..SftpShareManager.MAX_PORT) {
            _uiState.value = draft.copy(errorMessage = appContext.getString(R.string.sftp_share_err_bad_port))
            return
        }
        // Auto-add any un-submitted key sitting in the paste field so one-tap Start works cleanly
        var keys = draft.authorizedKeys
        if (draft.pastedPublicKey.isNotBlank()) {
            val parsed = runCatching {
                SftpAuthorizedClientKey.parse(
                    draft.pastedPublicKey.trim(),
                    allowWrite = !draft.readOnly && draft.newKeyAllowWrite,
                )
            }.getOrElse { err ->
                _uiState.value = draft.copy(errorMessage = err.message)
                return
            }
            keys = keys.filterNot { it.fingerprintSha256 == parsed.fingerprintSha256 } + parsed
        }
        if (keys.isEmpty()) {
            _uiState.value = draft.copy(errorMessage = appContext.getString(R.string.sftp_share_err_no_keys))
            return
        }
        runCatching {
            val started = shareManager.startShare(
                source = source,
                authorizedKeys = keys,
                port = port,
                username = draft.username,
                readOnly = draft.readOnly,
                loopbackOnly = false,
                durationMinutes = draft.durationMinutes,
            )
            _uiState.value = draft.copy(
                authorizedKeys = started.authorizedKeys,
                pastedPublicKey = "",
                wifiAddressPreview = started.bindAddress,
                errorMessage = null,
            )
        }.onFailure { err ->
            _uiState.value = draft.copy(errorMessage = err.message)
        }
    }

    fun stopSharing() {
        shareManager.stopShare(reason = null)
        val wifiIp = shareManager.currentWifiAddresses().firstOrNull()?.hostAddress.orEmpty().substringBefore('%')
        _uiState.value = _uiState.value.copy(
            wifiAddressPreview = wifiIp,
            errorMessage = null,
        )
    }

    private fun defaultLocalDirectory(): SftpShareSource.LocalDirectory {
        val downloads = appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: File(appContext.filesDir, "shared").apply { mkdirs() }
        return SftpShareSource.LocalDirectory(downloads, downloads.name.ifEmpty { "Downloads" })
    }
}
