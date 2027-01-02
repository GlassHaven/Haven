package sh.haven.feature.sftp

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import sh.haven.core.data.db.entities.SshKey
import sh.haven.core.ssh.server.SftpShareState

@Composable
fun SftpShareDialog(
    uiState: SftpShareDialogUiState,
    shareState: SftpShareState,
    savedSshKeys: List<SshKey>,
    onPickSafFolder: (android.net.Uri) -> Unit,
    onPortChange: (String) -> Unit,
    onUsernameChange: (String) -> Unit,
    onReadOnlyChange: (Boolean) -> Unit,
    onDurationChange: (Int?) -> Unit,
    onPastedKeyChange: (String) -> Unit,
    onNewKeyAllowWriteChange: (Boolean) -> Unit,
    onAddPastedKey: () -> Unit,
    onAddSavedKey: (SshKey) -> Unit,
    onRevokeKey: (String) -> Unit,
    onDisconnectClient: (String) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val folderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) onPickSafFolder(uri)
    }

    fun copyToClipboard(label: String, value: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, value))
    }

    val displayedKeys = if (shareState.running) shareState.authorizedKeys else uiState.authorizedKeys
    val hostFingerprint = shareState.hostKeyFingerprintSha256.ifEmpty { uiState.hostKeyFingerprintSha256 }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.sftp_share_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Live connection banner when running
                if (shareState.running) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = if (shareState.readOnly) {
                                    stringResource(R.string.sftp_share_status_active_ro, shareState.folderLabel)
                                } else {
                                    stringResource(R.string.sftp_share_status_active_rw, shareState.folderLabel)
                                },
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = shareState.connectionUri,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.weight(1f),
                                )
                                IconButton(onClick = {
                                    copyToClipboard("SFTP URI", shareState.connectionUri)
                                }) {
                                    Icon(
                                        Icons.Filled.ContentCopy,
                                        contentDescription = stringResource(R.string.sftp_share_copy_uri),
                                    )
                                }
                            }
                        }
                    }
                } else if (!shareState.lastStopReason.isNullOrBlank()) {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = shareState.lastStopReason!!,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }

                if (!uiState.errorMessage.isNullOrBlank()) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = uiState.errorMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }

                // Folder selection
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.sftp_share_folder_label),
                            style = MaterialTheme.typography.labelMedium,
                        )
                        Text(
                            text = if (shareState.running) {
                                shareState.folderLabel
                            } else {
                                uiState.selectedSource?.label ?: stringResource(R.string.sftp_share_no_folder)
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (!shareState.running) {
                        OutlinedButton(onClick = { folderPicker.launch(null) }) {
                            Icon(Icons.Filled.FolderOpen, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.sftp_share_pick_folder))
                        }
                    }
                }

                // Read-only toggle (defaults to true)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.sftp_share_read_only_label),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = stringResource(R.string.sftp_share_read_only_help),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = if (shareState.running) shareState.readOnly else uiState.readOnly,
                        onCheckedChange = onReadOnlyChange,
                        enabled = !shareState.running,
                    )
                }

                // Username + TCP Port
                if (!shareState.running) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        OutlinedTextField(
                            value = uiState.username,
                            onValueChange = onUsernameChange,
                            label = { Text(stringResource(R.string.sftp_share_username_label)) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = uiState.portText,
                            onValueChange = onPortChange,
                            label = { Text(stringResource(R.string.sftp_share_port_label)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                    }

                    // Duration chips
                    Text(
                        text = stringResource(R.string.sftp_share_duration_label),
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                    ) {
                        val options = listOf(
                            null to stringResource(R.string.sftp_share_duration_manual),
                            30 to stringResource(R.string.sftp_share_duration_minutes, 30),
                            60 to stringResource(R.string.sftp_share_duration_minutes, 60),
                            240 to stringResource(R.string.sftp_share_duration_minutes, 240),
                        )
                        for ((mins, label) in options) {
                            FilterChip(
                                selected = uiState.durationMinutes == mins,
                                onClick = { onDurationChange(mins) },
                                label = { Text(label) },
                            )
                        }
                    }
                }

                // Stable Host Key Fingerprint
                if (hostFingerprint.isNotEmpty()) {
                    HorizontalDivider()
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.sftp_share_host_key_label),
                                style = MaterialTheme.typography.labelMedium,
                            )
                            Text(
                                text = hostFingerprint,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                        IconButton(onClick = {
                            val copyText = if (shareState.running) {
                                shareState.knownHostsLine
                            } else {
                                uiState.hostKeyPublicKeyOpenSsh.ifEmpty { hostFingerprint }
                            }
                            copyToClipboard("SSH Host Key", copyText)
                        }) {
                            Icon(
                                Icons.Filled.ContentCopy,
                                contentDescription = stringResource(R.string.sftp_share_copy_host_key),
                            )
                        }
                    }
                }

                // Authorized Client Public Keys
                HorizontalDivider()
                Text(
                    text = stringResource(R.string.sftp_share_clients_keys_heading),
                    style = MaterialTheme.typography.labelMedium,
                )
                if (savedSshKeys.isNotEmpty()) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                    ) {
                        for (saved in savedSshKeys) {
                            val alreadyAdded = displayedKeys.any { it.fingerprintSha256 == saved.fingerprintSha256 }
                            FilterChip(
                                selected = alreadyAdded,
                                onClick = {
                                    if (!alreadyAdded) onAddSavedKey(saved)
                                },
                                label = { Text(saved.label) },
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = uiState.pastedPublicKey,
                    onValueChange = onPastedKeyChange,
                    label = { Text(stringResource(R.string.sftp_share_paste_key_label)) },
                    placeholder = { Text(stringResource(R.string.sftp_share_paste_key_hint)) },
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                val folderIsWritable = if (shareState.running) !shareState.readOnly else !uiState.readOnly
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (folderIsWritable) {
                        Checkbox(
                            checked = uiState.newKeyAllowWrite,
                            onCheckedChange = onNewKeyAllowWriteChange,
                        )
                        Text(
                            text = stringResource(R.string.sftp_share_key_allow_write),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    OutlinedButton(
                        onClick = onAddPastedKey,
                        enabled = uiState.pastedPublicKey.isNotBlank(),
                    ) {
                        Text(stringResource(R.string.sftp_share_add_key))
                    }
                }

                for (key in displayedKeys) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = key.comment.ifBlank { key.keyType },
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                Text(
                                    text = key.fingerprintSha256,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            IconButton(onClick = { onRevokeKey(key.fingerprintSha256) }) {
                                Icon(
                                    Icons.Filled.Delete,
                                    contentDescription = stringResource(R.string.sftp_share_revoke_key),
                                )
                            }
                        }
                    }
                }

                // Active Connected Clients (live revocation / disconnect)
                if (shareState.running) {
                    HorizontalDivider()
                    Text(
                        text = stringResource(R.string.sftp_share_active_clients_heading, shareState.activeClients.size),
                        style = MaterialTheme.typography.labelMedium,
                    )
                    if (shareState.activeClients.isEmpty()) {
                        Text(
                            text = stringResource(R.string.sftp_share_no_active_clients),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        for (client in shareState.activeClients) {
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                shape = MaterialTheme.shapes.small,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "${client.username}@${client.remoteAddress}",
                                            style = MaterialTheme.typography.bodySmall,
                                            fontFamily = FontFamily.Monospace,
                                        )
                                        Text(
                                            text = client.keyComment.ifBlank { client.keyFingerprintSha256 },
                                            style = MaterialTheme.typography.labelSmall,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    IconButton(onClick = { onDisconnectClient(client.sessionId) }) {
                                        Icon(
                                            Icons.Filled.LinkOff,
                                            contentDescription = stringResource(R.string.sftp_share_disconnect_client),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (shareState.running) {
                Button(
                    onClick = onStop,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Text(stringResource(R.string.sftp_share_stop_button))
                }
            } else {
                Button(onClick = onStart) {
                    Text(stringResource(R.string.sftp_share_start_button))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(sh.haven.core.ui.R.string.common_close))
            }
        },
    )
}
