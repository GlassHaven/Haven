package sh.haven.feature.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddLink
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.FilterAlt
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import sh.haven.core.data.preferences.UserPreferencesRepository
import sh.haven.core.ui.PasswordField

@Composable
internal fun McpTunnelCarrierDetailsSection(
    viewModel: SettingsViewModel,
) {
    val context = LocalContext.current
    val mcpTunnelUrl by viewModel.mcpTunnelEndpointUrl.collectAsState()
    val inboundTunnels by viewModel.inboundCapableTunnels.collectAsState()
    val selectedCarrierId by viewModel.mcpWireguardTunnelConfigId.collectAsState()
    val tlsMode by viewModel.mcpTunnelTlsMode.collectAsState()
    val allowedPeers by viewModel.mcpTunnelAllowedPeers.collectAsState()
    val copiedMsg = stringResource(R.string.settings_mcp_url_copied_toast)

    var carrierExpanded by remember { mutableStateOf(false) }
    var tlsExpanded by remember { mutableStateOf(false) }
    var showAllowlistDialog by remember { mutableStateOf(false) }

    if (!mcpTunnelUrl.isNullOrBlank()) {
        SettingsItem(
            icon = Icons.Filled.ContentCopy,
            title = stringResource(R.string.settings_mcp_tunnel_url_title),
            subtitle = mcpTunnelUrl ?: "",
            onClick = {
                val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cb?.setPrimaryClip(ClipData.newPlainText("Haven MCP tunnel endpoint", mcpTunnelUrl))
                Toast.makeText(context, copiedMsg, Toast.LENGTH_SHORT).show()
            },
        )
    }

    val selectedCarrierLabel = inboundTunnels.firstOrNull { it.id == selectedCarrierId }?.label
        ?: stringResource(R.string.settings_mcp_tunnel_carrier_auto)
    androidx.compose.foundation.layout.Box {
        SettingsItem(
            icon = Icons.Filled.Hub,
            title = stringResource(R.string.settings_mcp_tunnel_carrier_title),
            subtitle = selectedCarrierLabel,
            onClick = { carrierExpanded = true },
        )
        DropdownMenu(
            expanded = carrierExpanded,
            onDismissRequest = { carrierExpanded = false },
        ) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.settings_mcp_tunnel_carrier_auto)) },
                onClick = {
                    viewModel.setMcpWireguardTunnelConfigId(null)
                    carrierExpanded = false
                },
            )
            inboundTunnels.forEach { option ->
                DropdownMenuItem(
                    text = { Text(option.label) },
                    onClick = {
                        viewModel.setMcpWireguardTunnelConfigId(option.id)
                        carrierExpanded = false
                    },
                )
            }
        }
    }

    val tlsSubtitle = when (tlsMode) {
        UserPreferencesRepository.McpTunnelTlsMode.AUTO ->
            stringResource(R.string.settings_mcp_tunnel_tls_auto)
        UserPreferencesRepository.McpTunnelTlsMode.ALWAYS_TLS ->
            stringResource(R.string.settings_mcp_tunnel_tls_always)
    }
    androidx.compose.foundation.layout.Box {
        SettingsItem(
            icon = Icons.Filled.Security,
            title = stringResource(R.string.settings_mcp_tunnel_tls_title),
            subtitle = tlsSubtitle,
            onClick = { tlsExpanded = true },
        )
        DropdownMenu(
            expanded = tlsExpanded,
            onDismissRequest = { tlsExpanded = false },
        ) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.settings_mcp_tunnel_tls_auto)) },
                onClick = {
                    viewModel.setMcpTunnelTlsMode(UserPreferencesRepository.McpTunnelTlsMode.AUTO)
                    tlsExpanded = false
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.settings_mcp_tunnel_tls_always)) },
                onClick = {
                    viewModel.setMcpTunnelTlsMode(UserPreferencesRepository.McpTunnelTlsMode.ALWAYS_TLS)
                    tlsExpanded = false
                },
            )
        }
    }

    SettingsItem(
        icon = Icons.Filled.FilterAlt,
        title = stringResource(R.string.settings_mcp_tunnel_allowlist_title),
        subtitle = if (allowedPeers.isBlank()) {
            stringResource(R.string.settings_mcp_tunnel_allowlist_any)
        } else {
            allowedPeers
        },
        onClick = { showAllowlistDialog = true },
    )

    if (showAllowlistDialog) {
        var draft by remember(allowedPeers) { mutableStateOf(allowedPeers) }
        AlertDialog(
            onDismissRequest = { showAllowlistDialog = false },
            title = { Text(stringResource(R.string.settings_mcp_tunnel_allowlist_title)) },
            text = {
                Column {
                    Text(
                        text = stringResource(R.string.settings_mcp_tunnel_allowlist_hint),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        placeholder = { Text("100.64.0.0/10, 200::/7") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.setMcpTunnelAllowedPeers(draft)
                    showAllowlistDialog = false
                }) {
                    Text(stringResource(R.string.common_save))
                }
            },
            dismissButton = {
                TextButton(onClick = { showAllowlistDialog = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
}

@Composable
internal fun McpPairingLockAndMutinyPeersSection(
    viewModel: SettingsViewModel,
) {
    val context = LocalContext.current
    val allowNewPairings by viewModel.mcpAllowNewPairings.collectAsState()
    val pairedMutinyPeers by viewModel.pairedMutinyPeers.collectAsState()
    val pairingInProgress by viewModel.mutinyPairingInProgress.collectAsState()
    val inboundTunnels by viewModel.inboundCapableTunnels.collectAsState()
    val sshProfiles by viewModel.sshProfiles.collectAsState()

    var showPairDialog by remember { mutableStateOf(false) }

    SettingsToggleItem(
        icon = Icons.Filled.Lock,
        title = stringResource(R.string.settings_mcp_allow_pairings_title),
        subtitle = if (allowNewPairings) {
            stringResource(R.string.settings_mcp_allow_pairings_on)
        } else {
            stringResource(R.string.settings_mcp_allow_pairings_off)
        },
        checked = allowNewPairings,
        onCheckedChange = viewModel::setMcpAllowNewPairings,
    )

    SettingsItem(
        icon = Icons.Filled.AddLink,
        title = stringResource(R.string.settings_mutiny_pair_title),
        subtitle = if (pairingInProgress) {
            stringResource(R.string.settings_mutiny_pairing_wait)
        } else {
            stringResource(R.string.settings_mutiny_pair_subtitle)
        },
        onClick = { if (!pairingInProgress) showPairDialog = true },
    )

    pairedMutinyPeers.forEach { peer ->
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Icon(
                Icons.Filled.Devices,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(end = 12.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                val ver = peer.remoteVersion?.let { " v$it" }.orEmpty()
                Text(
                    text = "${peer.label}$ver",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = peer.url,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = { viewModel.revokeMutinyPeer(peer.id) }) {
                Icon(
                    Icons.Filled.Delete,
                    contentDescription = stringResource(R.string.settings_mutiny_revoke),
                )
            }
        }
    }

    if (showPairDialog) {
        var label by remember { mutableStateOf("Workstation") }
        var url by remember { mutableStateOf("http://100.64.0.10:8730/mcp") }
        var selectedTunnelId by remember { mutableStateOf<String?>(inboundTunnels.firstOrNull()?.id) }
        var selectedSshId by remember { mutableStateOf<String?>(sshProfiles.firstOrNull()?.id) }
        var token by remember { mutableStateOf("") }
        var tunnelMenuOpen by remember { mutableStateOf(false) }
        var sshMenuOpen by remember { mutableStateOf(false) }
        val pairedOkFmt = stringResource(R.string.settings_mutiny_paired_toast)

        AlertDialog(
            onDismissRequest = { showPairDialog = false },
            title = { Text(stringResource(R.string.settings_mutiny_pair_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = label,
                        onValueChange = { label = it },
                        label = { Text(stringResource(R.string.settings_mutiny_field_label)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = url,
                        onValueChange = { url = it },
                        label = { Text(stringResource(R.string.settings_mutiny_field_url)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    androidx.compose.foundation.layout.Box {
                        val tLabel = inboundTunnels.firstOrNull { it.id == selectedTunnelId }?.label
                            ?: stringResource(R.string.settings_mutiny_direct_loopback)
                        OutlinedButton(
                            onClick = { tunnelMenuOpen = true },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(tLabel)
                        }
                        DropdownMenu(
                            expanded = tunnelMenuOpen,
                            onDismissRequest = { tunnelMenuOpen = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.settings_mutiny_direct_loopback)) },
                                onClick = {
                                    selectedTunnelId = null
                                    tunnelMenuOpen = false
                                },
                            )
                            inboundTunnels.forEach { t ->
                                DropdownMenuItem(
                                    text = { Text(t.label) },
                                    onClick = {
                                        selectedTunnelId = t.id
                                        tunnelMenuOpen = false
                                    },
                                )
                            }
                        }
                    }
                    if (sshProfiles.isNotEmpty()) {
                        androidx.compose.foundation.layout.Box {
                            val sLabel = sshProfiles.firstOrNull { it.id == selectedSshId }?.label
                                ?: stringResource(R.string.settings_reverse_tunnel_none)
                            OutlinedButton(
                                onClick = { sshMenuOpen = true },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("SSH: ${sLabel}")
                            }
                            DropdownMenu(
                                expanded = sshMenuOpen,
                                onDismissRequest = { sshMenuOpen = false },
                            ) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.settings_reverse_tunnel_none)) },
                                    onClick = {
                                        selectedSshId = null
                                        sshMenuOpen = false
                                    },
                                )
                                sshProfiles.forEach { s ->
                                    DropdownMenuItem(
                                        text = { Text(s.label) },
                                        onClick = {
                                            selectedSshId = s.id
                                            sshMenuOpen = false
                                        },
                                    )
                                }
                            }
                        }
                    }
                    PasswordField(
                        value = token,
                        onValueChange = { token = it },
                        label = stringResource(R.string.settings_mutiny_field_token),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = label.isNotBlank() && url.isNotBlank(),
                    onClick = {
                        showPairDialog = false
                        viewModel.pairMutinyPeer(
                            label = label,
                            url = url,
                            tunnelConfigId = selectedTunnelId,
                            defaultSshProfileId = selectedSshId,
                            preSharedToken = token.ifBlank { null },
                        ) { res ->
                            res.fold(
                                onSuccess = { p ->
                                    Toast.makeText(
                                        context,
                                        String.format(pairedOkFmt, p.label),
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                },
                                onFailure = { err ->
                                    Toast.makeText(
                                        context,
                                        err.message ?: "Mutiny pairing failed",
                                        Toast.LENGTH_LONG,
                                    ).show()
                                },
                            )
                        }
                    },
                ) {
                    Text(stringResource(R.string.settings_mutiny_pair_action))
                }
            },
            dismissButton = {
                TextButton(onClick = { showPairDialog = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
}
