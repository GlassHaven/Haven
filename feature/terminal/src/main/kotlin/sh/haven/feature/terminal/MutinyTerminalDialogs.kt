package sh.haven.feature.terminal

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp

@Composable
internal fun MutinySessionsDialog(
    viewModel: TerminalViewModel,
    fallbackProfileId: String?,
    onDismiss: () -> Unit,
) {
    val peers by viewModel.pairedMutinyPeers.collectAsState()
    val tree by viewModel.mutinySessionTree.collectAsState()
    val loading by viewModel.mutinyTreeLoading.collectAsState()
    var selectedPeerId by remember(peers) { mutableStateOf(peers.firstOrNull()?.id.orEmpty()) }
    var peerMenuOpen by remember { mutableStateOf(false) }

    LaunchedEffect(selectedPeerId) {
        if (selectedPeerId.isNotEmpty()) {
            viewModel.loadMutinySessionTree(selectedPeerId, refresh = true)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(stringResource(R.string.terminal_mutiny_sessions_title))
                IconButton(onClick = { viewModel.loadMutinySessionTree(selectedPeerId, refresh = true) }) {
                    Icon(Icons.Filled.Refresh, contentDescription = null)
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (peers.size > 1) {
                    Box {
                        val activeLabel = peers.firstOrNull { it.id == selectedPeerId }?.label ?: ""
                        OutlinedButton(onClick = { peerMenuOpen = true }, modifier = Modifier.fillMaxWidth()) {
                            Text(activeLabel)
                        }
                        DropdownMenu(expanded = peerMenuOpen, onDismissRequest = { peerMenuOpen = false }) {
                            peers.forEach { p ->
                                DropdownMenuItem(
                                    text = { Text(p.label) },
                                    onClick = {
                                        selectedPeerId = p.id
                                        peerMenuOpen = false
                                    },
                                )
                            }
                        }
                    }
                }

                if (loading) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator()
                        Text(stringResource(R.string.terminal_mutiny_loading))
                    }
                }

                val currentTree = tree
                if (currentTree != null) {
                    if (currentTree.panes.isNotEmpty()) {
                        Text(
                            text = stringResource(R.string.terminal_mutiny_panes_heading),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        currentTree.panes.forEach { pane ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        viewModel.openMutinyRemotePane(
                                            currentTree.peer,
                                            pane.paneId,
                                            pane.title,
                                        )
                                        onDismiss()
                                    }
                                    .padding(vertical = 6.dp),
                            ) {
                                Text("#${pane.paneId} ${pane.title}", style = MaterialTheme.typography.bodyMedium)
                                pane.cwd?.let {
                                    Text(
                                        it,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }

                    if (currentTree.muxSessions.isNotEmpty()) {
                        if (currentTree.panes.isNotEmpty()) HorizontalDivider()
                        Text(
                            text = stringResource(R.string.terminal_mutiny_mux_heading),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        currentTree.muxSessions.forEach { mux ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        viewModel.attachMutinyMuxSession(currentTree.peer, mux, fallbackProfileId)
                                        onDismiss()
                                    }
                                    .padding(vertical = 6.dp),
                            ) {
                                Text("${mux.muxKind}:${mux.name}", style = MaterialTheme.typography.bodyMedium)
                                if (mux.subtitle.isNotBlank()) {
                                    Text(
                                        mux.subtitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_close))
            }
        },
    )
}

@Composable
internal fun MutinyRemotePaneDialog(
    state: TerminalViewModel.MutinyPaneDriverState,
    viewModel: TerminalViewModel,
) {
    var inputText by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = viewModel::closeMutinyRemotePane,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("${state.peer.label} #${state.paneId}: ${state.title}", style = MaterialTheme.typography.titleSmall)
                IconButton(onClick = viewModel::refreshMutinyRemotePane) {
                    Icon(Icons.Filled.Refresh, contentDescription = null)
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(260.dp)
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .padding(8.dp)
                        .verticalScroll(rememberScrollState())
                        .horizontalScroll(rememberScrollState()),
                ) {
                    Text(
                        text = state.screenText.ifBlank { if (state.loading) "…" else "" },
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                OutlinedTextField(
                    value = inputText,
                    onValueChange = { inputText = it },
                    placeholder = { Text(stringResource(R.string.terminal_mutiny_input_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        viewModel.sendMutinyRemotePaneInput(inputText.ifEmpty { null }, listOf("enter"))
                        inputText = ""
                    }) { Text(stringResource(R.string.terminal_mutiny_present_send)) }
                    OutlinedButton(onClick = {
                        viewModel.sendMutinyRemotePaneInput(null, listOf("ctrl-c"))
                    }) { Text("CTRL_C".replace('_', '+')) }
                    OutlinedButton(onClick = {
                        viewModel.sendMutinyRemotePaneInput(null, listOf("esc"))
                    }) { Text("ESC") }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = viewModel::closeMutinyRemotePane) {
                Text(stringResource(R.string.common_close))
            }
        },
    )
}

@Composable
internal fun PresentToMutinyDialog(
    viewModel: TerminalViewModel,
    initialText: String,
    onDismiss: () -> Unit,
) {
    val peers by viewModel.pairedMutinyPeers.collectAsState()
    var selectedPeerId by remember(peers) { mutableStateOf(peers.firstOrNull()?.id.orEmpty()) }
    var peerMenuOpen by remember { mutableStateOf(false) }
    var textOrUrl by remember { mutableStateOf(initialText) }
    var remoteImagePath by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.terminal_mutiny_present_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (peers.size > 1) {
                    Box {
                        val activeLabel = peers.firstOrNull { it.id == selectedPeerId }?.label.orEmpty()
                        OutlinedButton(onClick = { peerMenuOpen = true }, modifier = Modifier.fillMaxWidth()) {
                            Text(activeLabel)
                        }
                        DropdownMenu(expanded = peerMenuOpen, onDismissRequest = { peerMenuOpen = false }) {
                            peers.forEach { p ->
                                DropdownMenuItem(
                                    text = { Text(p.label) },
                                    onClick = {
                                        selectedPeerId = p.id
                                        peerMenuOpen = false
                                    },
                                )
                            }
                        }
                    }
                }
                OutlinedTextField(
                    value = textOrUrl,
                    onValueChange = { textOrUrl = it },
                    label = { Text(stringResource(R.string.terminal_mutiny_present_notice_label)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(4.dp))
                OutlinedTextField(
                    value = remoteImagePath,
                    onValueChange = { remoteImagePath = it },
                    label = { Text(stringResource(R.string.terminal_mutiny_present_media_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = textOrUrl.isNotBlank() || remoteImagePath.isNotBlank(),
                onClick = {
                    viewModel.presentToMutiny(
                        peerIdOrLabel = selectedPeerId,
                        messageOrUrl = textOrUrl.ifBlank { null },
                        remoteMediaPath = remoteImagePath.ifBlank { null },
                    )
                    onDismiss()
                },
            ) {
                Text(stringResource(R.string.terminal_mutiny_present_send))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        },
    )
}
