package sh.haven.feature.tunnel

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.VpnLock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.navigation.compose.hiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import sh.haven.core.data.db.entities.TunnelConfig
import sh.haven.core.data.db.entities.TunnelConfigType
import sh.haven.core.data.db.entities.typeEnum
import sh.haven.core.tunnel.AnyConnectConfigBlob
import sh.haven.core.tunnel.NetbirdConfigBlob
import sh.haven.core.tunnel.OpenVpnConfigBlob
import sh.haven.core.tunnel.StunnelConfigBlob
import sh.haven.core.tunnel.StunnelTrustMode
import sh.haven.core.tunnel.StunnelUpstreamMode
import sh.haven.core.tunnel.TailscaleConfigBlob
import sh.haven.core.tunnel.TailscaleExitNode
import sh.haven.core.tunnel.UnderlayNetworkPreference
import sh.haven.core.tunnel.WireguardUnderlayConfig
import sh.haven.core.tunnel.YggdrasilConfigBlob
import sh.haven.core.tunnel.ZeroTierConfigBlob
import sh.haven.core.tunnel.TunnelForwardProtocol
import sh.haven.core.tunnel.TunnelPortForwardRule
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lists tunnel configs the user has saved, with add + delete.
 * Referenced from [ConnectionsViewModel]'s profile edit flow via the
 * tunnel dropdown's "Manage tunnels..." link, and from Settings.
 *
 * WireGuard is the only backend wired at launch. Tailscale shares the
 * screen but its "Add" path is disabled until the tsnet bridge lands —
 * surfacing as a greyed option communicates the roadmap.
 */
@Composable
fun TunnelsScreen(
    viewModel: TunnelViewModel = hiltViewModel(),
    onBack: (() -> Unit)? = null,
    /**
     * If non-null, the Add Tunnel dialog auto-opens on first composition
     * with this type pre-selected in the dropdown. Used by the connection
     * edit dialog's quick-add affordances ("+ New Cloudflare Tunnel" /
     * "+ New WireGuard tunnel") so the user doesn't have to know which
     * type to pick after navigating in. Default null preserves the
     * existing entry-point behaviour (manual + button, type starts on
     * WireGuard).
     */
    initialAddType: TunnelConfigType? = null,
) {
    val tunnels by viewModel.tunnels.collectAsState()
    val connectedIds by viewModel.connectedIds.collectAsState()
    val connectingIds by viewModel.connectingIds.collectAsState()
    val socksPorts by viewModel.socksPorts.collectAsState()
    val portForwardRules by viewModel.portForwardRules.collectAsState()
    val boundForwardPorts by viewModel.boundForwardPorts.collectAsState()
    val forwardRuleErrors by viewModel.forwardRuleErrors.collectAsState()
    val autoProxyGuests by viewModel.autoProxyGuests.collectAsState()
    val stunnelProbeState by viewModel.stunnelProbeState.collectAsState()
    val tailscaleExitNodes by viewModel.tailscaleExitNodes.collectAsState()
    val error by viewModel.error.collectAsState()
    val message by viewModel.message.collectAsState()

    var showAddDialog by remember { mutableStateOf(false) }
    var pendingDeleteId by remember { mutableStateOf<String?>(null) }
    var forwardsTunnelId by remember { mutableStateOf<String?>(null) }
    // #666: edit affordance. Rows in the list flow carry the encrypted blob,
    // so the tap records the id and a LaunchedEffect fetches the decrypted
    // copy the dialog prefills from.
    var pendingEditId by remember { mutableStateOf<String?>(null) }
    var editTarget by remember { mutableStateOf<TunnelConfig?>(null) }
    LaunchedEffect(pendingEditId) {
        val id = pendingEditId ?: return@LaunchedEffect
        editTarget = viewModel.getDecryptedTunnel(id)
        // Row vanished between the list render and the fetch (concurrent
        // delete) — clear the pending key so a later tap on a fresh row
        // can retrigger this effect; the dialog simply never opens.
        if (editTarget == null) pendingEditId = null
    }

    // Auto-open the Add dialog if the caller pre-selected a type. The
    // key parameter scopes this to the first composition for a given
    // type — re-entering with the same type doesn't re-trigger.
    LaunchedEffect(initialAddType) {
        if (initialAddType != null) {
            showAddDialog = true
        }
    }

    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(error) {
        error?.let {
            snackbar.showSnackbar(it)
            viewModel.dismissError()
        }
    }
    LaunchedEffect(message) {
        message?.let {
            snackbar.showSnackbar(it)
            viewModel.dismissMessage()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = {
            FloatingActionButton(onClick = { showAddDialog = true }) {
                Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.tunnel_add))
            }
        },
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            if (tunnels.isEmpty()) {
                EmptyState(modifier = Modifier.align(Alignment.Center))
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(
                        vertical = 8.dp,
                    ),
                ) {
                    item(key = "guest-auto-proxy") {
                        ListItem(
                            headlineContent = {
                                Text(stringResource(R.string.tunnel_auto_proxy_title))
                            },
                            supportingContent = {
                                Text(
                                    stringResource(R.string.tunnel_auto_proxy_subtitle),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            trailingContent = {
                                Switch(
                                    checked = autoProxyGuests,
                                    onCheckedChange = viewModel::setAutoProxyGuests,
                                )
                            },
                        )
                        HorizontalDivider()
                    }
                    items(tunnels, key = { it.id }) { tunnel ->
                        val connected = tunnel.id in connectedIds
                        val connecting = tunnel.id in connectingIds
                        val socksPort = socksPorts[tunnel.id]
                        val forwardCount = portForwardRules.count { it.tunnelConfigId == tunnel.id }
                        val isStandaloneCapable = tunnel.typeEnum != TunnelConfigType.CLOUDFLARE_ACCESS
                        val underlayCarrierLabel = remember(tunnel.id, tunnel.configText, tunnels) {
                            val carrierId = when (tunnel.typeEnum) {
                                TunnelConfigType.NETBIRD ->
                                    NetbirdConfigBlob.parse(tunnel.configText)?.underlayTunnelId?.takeIf { it.isNotBlank() }
                                TunnelConfigType.YGGDRASIL ->
                                    YggdrasilConfigBlob.parse(tunnel.configText)?.underlayTunnelId?.takeIf { it.isNotBlank() }
                                TunnelConfigType.ANYCONNECT ->
                                    AnyConnectConfigBlob.parse(tunnel.configText)?.underlayTunnelId?.takeIf { it.isNotBlank() }
                                TunnelConfigType.STUNNEL ->
                                    StunnelConfigBlob.parse(tunnel.configText)?.underlayTunnelId?.takeIf { it.isNotBlank() }
                                else -> null
                            }
                            carrierId?.let { cid ->
                                tunnels.firstOrNull { it.id == cid }?.label ?: cid.take(8)
                            }
                        }
                        val underlayNetworkPref = remember(tunnel.id, tunnel.configText) {
                            when (tunnel.typeEnum) {
                                TunnelConfigType.WIREGUARD ->
                                    WireguardUnderlayConfig.extract(String(tunnel.configText, Charsets.UTF_8))
                                TunnelConfigType.ANYCONNECT -> {
                                    val blob = AnyConnectConfigBlob.parse(tunnel.configText)
                                    if (blob != null && blob.underlayTunnelId.isBlank()) {
                                        UnderlayNetworkPreference.fromStorage(blob.underlayNetwork)
                                    } else {
                                        UnderlayNetworkPreference.DEFAULT
                                    }
                                }
                                TunnelConfigType.STUNNEL -> {
                                    val blob = StunnelConfigBlob.parse(tunnel.configText)
                                    if (blob != null && blob.underlayTunnelId.isBlank()) {
                                        UnderlayNetworkPreference.fromStorage(blob.underlayNetwork)
                                    } else {
                                        UnderlayNetworkPreference.DEFAULT
                                    }
                                }
                                else -> UnderlayNetworkPreference.DEFAULT
                            }
                        }
                        TunnelRow(
                            tunnel = tunnel,
                            connected = connected,
                            connecting = connecting,
                            socksPort = socksPort,
                            forwardCount = forwardCount,
                            underlayCarrierLabel = underlayCarrierLabel,
                            underlayNetworkPref = underlayNetworkPref,
                            onConnect = if (!connected && isStandaloneCapable) {
                                { viewModel.connect(tunnel.id) }
                            } else {
                                null
                            },
                            onDisconnect = if (connected) {
                                { viewModel.disconnect(tunnel.id, signOut = false) }
                            } else {
                                null
                            },
                            // AnyConnect sessions persist (Stay connected, or
                            // resumable on the gateway); give the user a way
                            // to end one. Other backends close with their
                            // last connection, so they need no button.
                            onSignOut = if (connected && tunnel.typeEnum == TunnelConfigType.ANYCONNECT) {
                                { viewModel.disconnect(tunnel.id, signOut = true) }
                            } else {
                                null
                            },
                            onPortForwards = if (isStandaloneCapable) {
                                { forwardsTunnelId = tunnel.id }
                            } else {
                                null
                            },
                            // Legacy standalone Cloudflare rows (pre-#154) have
                            // no editor for their payload — delete/recreate is
                            // the only path for those; the type selector can't even
                            // represent the type (see AddTunnelDialog).
                            onEdit = if (tunnel.typeEnum == TunnelConfigType.CLOUDFLARE_ACCESS) {
                                null
                            } else {
                                { pendingEditId = tunnel.id }
                            },
                            onDelete = { pendingDeleteId = tunnel.id },
                        )
                    }
                }
            }
        }
    }

    // Cloudflare Tunnel is no longer a standalone type (GH #154 — it's
    // now an SSH-profile transport). Fall back to WireGuard if a caller
    // pre-selects the retired chip.
    val effectiveInitialType = initialAddType
        ?.takeIf { it != TunnelConfigType.CLOUDFLARE_ACCESS }
        ?: TunnelConfigType.WIREGUARD
    if (showAddDialog) {
        AddTunnelDialog(
            initialType = effectiveInitialType,
            carrierTunnels = tunnels.filter { it.typeEnum != TunnelConfigType.CLOUDFLARE_ACCESS },
            onDismiss = {
                viewModel.resetStunnelProbe()
                viewModel.resetTailscaleExitNodes()
                showAddDialog = false
            },
            stunnelProbeState = stunnelProbeState,
            onProbeStunnel = viewModel::probeStunnel,
            tailscaleExitNodes = tailscaleExitNodes,
            onFetchExitNodes = { key, url -> viewModel.fetchTailscaleExitNodes(key, url) },
            onResetExitNodes = viewModel::resetTailscaleExitNodes,
            onSubmitWireguard = { label, configText, underlayNetwork ->
                viewModel.addWireguardConfig(label, configText, underlayNetwork)
                showAddDialog = false
            },
            onSubmitTailscale = { label, authKey, controlUrl, exitNodeId ->
                viewModel.addTailscaleConfig(label, authKey, controlUrl, exitNodeId)
                showAddDialog = false
            },
            onSubmitNetbird = { label, setupKey, managementUrl, rosenpass, underlayTunnelId ->
                viewModel.addNetbirdConfig(label, setupKey, managementUrl, rosenpass, underlayTunnelId)
                showAddDialog = false
            },
            onSubmitYggdrasil = { label, peers, privateKey, listen, ifMTU, groupPassword, underlayTunnelId ->
                viewModel.addYggdrasilConfig(label, peers, privateKey, listen, ifMTU, groupPassword, underlayTunnelId)
                showAddDialog = false
            },
            onSubmitOpenVpn = { label, ovpnConfigText, username, password ->
                viewModel.addOpenVpnConfig(label, ovpnConfigText, username, password)
                showAddDialog = false
            },
            onSubmitAnyConnect = { label, form ->
                viewModel.addAnyConnectConfig(label, form)
                showAddDialog = false
            },
            onSubmitStunnel = { label, form ->
                viewModel.addStunnelConfig(label, form)
                viewModel.resetStunnelProbe()
                showAddDialog = false
            },
            onSubmitZeroTier = { label, networkId, planetBytes ->
                viewModel.addZeroTierConfig(label, networkId, planetBytes)
                showAddDialog = false
            },
        )
    } else {
        editTarget?.let { existing ->
            AddTunnelDialog(
                initialType = existing.typeEnum,
                existing = existing,
                carrierTunnels = tunnels.filter {
                    it.id != existing.id && it.typeEnum != TunnelConfigType.CLOUDFLARE_ACCESS
                },
                onDismiss = {
                    viewModel.resetStunnelProbe()
                    viewModel.resetTailscaleExitNodes()
                    editTarget = null
                    pendingEditId = null
                },
                stunnelProbeState = stunnelProbeState,
                onProbeStunnel = viewModel::probeStunnel,
                tailscaleExitNodes = tailscaleExitNodes,
                onFetchExitNodes = { key, url -> viewModel.fetchTailscaleExitNodes(key, url) },
                onResetExitNodes = viewModel::resetTailscaleExitNodes,
                onSubmitWireguard = { label, configText, underlayNetwork ->
                    viewModel.updateWireguardConfig(existing.id, label, configText, underlayNetwork)
                    editTarget = null; pendingEditId = null
                },
                onSubmitTailscale = { label, authKey, controlUrl, exitNodeId ->
                    viewModel.updateTailscaleConfig(existing.id, label, authKey, controlUrl, exitNodeId)
                    editTarget = null; pendingEditId = null
                },
                onSubmitNetbird = { label, setupKey, managementUrl, rosenpass, underlayTunnelId ->
                    viewModel.updateNetbirdConfig(existing.id, label, setupKey, managementUrl, rosenpass, underlayTunnelId)
                    editTarget = null; pendingEditId = null
                },
                onSubmitYggdrasil = { label, peers, privateKey, listen, ifMTU, groupPassword, underlayTunnelId ->
                    viewModel.updateYggdrasilConfig(existing.id, label, peers, privateKey, listen, ifMTU, groupPassword, underlayTunnelId)
                    editTarget = null; pendingEditId = null
                },
                onSubmitOpenVpn = { label, config, username, password ->
                    viewModel.updateOpenVpnConfig(existing.id, label, config, username, password)
                    editTarget = null; pendingEditId = null
                },
                onSubmitAnyConnect = { label, form ->
                    viewModel.updateAnyConnectConfig(existing.id, label, form)
                    editTarget = null; pendingEditId = null
                },
                onSubmitStunnel = { label, form ->
                    viewModel.updateStunnelConfig(existing.id, label, form)
                    viewModel.resetStunnelProbe()
                    editTarget = null; pendingEditId = null
                },
                onSubmitZeroTier = { label, networkId, planetBytes ->
                    viewModel.updateZeroTierConfig(existing.id, label, networkId, planetBytes)
                    editTarget = null; pendingEditId = null
                },
            )
        }
    }

    pendingDeleteId?.let { id ->
        val tunnel = tunnels.firstOrNull { it.id == id }
        AlertDialog(
            onDismissRequest = { pendingDeleteId = null },
            title = { Text(stringResource(R.string.tunnel_delete_title)) },
            text = {
                Text(stringResource(R.string.tunnel_delete_message, tunnel?.label ?: id))
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.delete(id)
                    pendingDeleteId = null
                }) { Text(stringResource(R.string.tunnel_delete_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteId = null }) { Text(stringResource(R.string.tunnel_cancel)) }
            },
        )
    }

    forwardsTunnelId?.let { tunnelId ->
        val tunnel = tunnels.firstOrNull { it.id == tunnelId }
        if (tunnel == null) {
            forwardsTunnelId = null
        } else {
            TunnelPortForwardsDialog(
                tunnel = tunnel,
                socksPort = socksPorts[tunnel.id],
                rules = portForwardRules.filter { it.tunnelConfigId == tunnel.id },
                boundPorts = boundForwardPorts,
                ruleErrors = forwardRuleErrors,
                onAddForward = { protocol, localPort, remoteHost, remotePort ->
                    viewModel.addPortForward(tunnel.id, protocol, localPort, remoteHost, remotePort)
                },
                onRemoveForward = viewModel::removePortForward,
                onDismiss = { forwardsTunnelId = null },
            )
        }
    }
}

@Composable
private fun EmptyState(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            Icons.Filled.VpnLock,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            stringResource(R.string.tunnel_empty_title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            stringResource(R.string.tunnel_empty_subtitle),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun TunnelRow(
    tunnel: TunnelConfig,
    connected: Boolean = false,
    connecting: Boolean = false,
    socksPort: Int? = null,
    forwardCount: Int = 0,
    underlayCarrierLabel: String? = null,
    underlayNetworkPref: UnderlayNetworkPreference = UnderlayNetworkPreference.DEFAULT,
    onConnect: (() -> Unit)? = null,
    onDisconnect: (() -> Unit)? = null,
    onSignOut: (() -> Unit)? = null,
    onPortForwards: (() -> Unit)? = null,
    onEdit: (() -> Unit)?,
    onDelete: () -> Unit,
) {
    val formatter = remember { SimpleDateFormat(android.text.format.DateFormat.getBestDateTimePattern(Locale.getDefault(), "yMd"), Locale.getDefault()) }
    // For Cloudflare Access rows, decode the blob to surface a stale-JWT
    // hint inline; for other types this is skipped entirely.
    val cfExpired = remember(tunnel.id, tunnel.configText) {
        runCatching {
            if (tunnel.typeEnum == sh.haven.core.data.db.entities.TunnelConfigType.CLOUDFLARE_ACCESS) {
                sh.haven.core.tunnel.CloudflareAccessConfigBlob.parse(tunnel.configText)
                    .isJwtExpired()
            } else false
        }.getOrDefault(false)
    }
    ListItem(
        headlineContent = {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    tunnel.label,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (connected) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = MaterialTheme.shapes.small,
                    ) {
                        Text(
                            stringResource(R.string.tunnel_status_connected),
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                } else if (connecting) {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = MaterialTheme.shapes.small,
                    ) {
                        Text(
                            stringResource(R.string.tunnel_status_connecting),
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                }
                if (cfExpired) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = MaterialTheme.shapes.small,
                    ) {
                        Text(
                            stringResource(R.string.tunnel_cf_sign_in_again),
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
            }
        },
        supportingContent = {
            val unknown = stringResource(R.string.tunnel_type_unknown)
            val kind = runCatching { tunnelTypeLabel(tunnel.typeEnum) }.getOrDefault(unknown)
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    stringResource(R.string.tunnel_row_subtitle, kind, formatter.format(Date(tunnel.createdAt))),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val viaText = underlayCarrierLabel?.let { stringResource(R.string.tunnel_underlay_via, it) }
                val onNetText = when (underlayNetworkPref) {
                    UnderlayNetworkPreference.DEFAULT -> null
                    UnderlayNetworkPreference.WIFI ->
                        stringResource(R.string.tunnel_underlay_on_network, stringResource(R.string.tunnel_underlay_network_wifi))
                    UnderlayNetworkPreference.CELLULAR ->
                        stringResource(R.string.tunnel_underlay_on_network, stringResource(R.string.tunnel_underlay_network_cellular))
                    UnderlayNetworkPreference.ETHERNET ->
                        stringResource(R.string.tunnel_underlay_on_network, stringResource(R.string.tunnel_underlay_network_ethernet))
                }
                val extras = buildList {
                    if (viaText != null) {
                        add(viaText)
                    } else if (onNetText != null) {
                        add(onNetText)
                    }
                    if (socksPort != null) {
                        val protoTag = if (tunnel.typeEnum == TunnelConfigType.STUNNEL) "SOCKS5 / HTTP" else "SOCKS5"
                        add("$protoTag 127.0.0.1:$socksPort · QEMU 10.0.2.2:$socksPort")
                    } else if (connected && tunnel.typeEnum == TunnelConfigType.STUNNEL) {
                        val rawLocalPort = StunnelConfigBlob.parse(tunnel.configText)?.localPort ?: 0
                        if (rawLocalPort > 0) {
                            add("TCP 127.0.0.1:$rawLocalPort")
                        }
                    }
                    if (forwardCount > 0) {
                        add("$forwardCount forward${if (forwardCount == 1) "" else "s"}")
                    }
                }
                if (extras.isNotEmpty()) {
                    Text(
                        extras.joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        },
        leadingContent = {
            Icon(Icons.Filled.VpnLock, contentDescription = null)
        },
        trailingContent = {
            Row {
                if (onConnect != null) {
                    IconButton(onClick = onConnect, enabled = !connecting) {
                        Icon(
                            Icons.Filled.PlayArrow,
                            contentDescription = stringResource(R.string.tunnel_connect),
                        )
                    }
                }
                if (onDisconnect != null) {
                    IconButton(onClick = onDisconnect) {
                        Icon(
                            Icons.Filled.Stop,
                            contentDescription = stringResource(R.string.tunnel_disconnect),
                        )
                    }
                }
                if (onSignOut != null) {
                    IconButton(onClick = onSignOut) {
                        Icon(
                            Icons.AutoMirrored.Filled.Logout,
                            contentDescription = stringResource(R.string.tunnel_sign_out),
                        )
                    }
                }
                if (onPortForwards != null) {
                    IconButton(onClick = onPortForwards) {
                        Icon(
                            Icons.Filled.SwapHoriz,
                            contentDescription = stringResource(R.string.tunnel_port_forwards),
                        )
                    }
                }
                if (onEdit != null) {
                    IconButton(onClick = onEdit) {
                        Icon(
                            Icons.Filled.Edit,
                            contentDescription = stringResource(R.string.tunnel_edit),
                        )
                    }
                }
                IconButton(onClick = onDelete) {
                    Icon(
                        Icons.Filled.Delete,
                        contentDescription = stringResource(R.string.tunnel_delete_content_desc),
                        tint = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
    )
}

@Composable
private fun TunnelPortForwardsDialog(
    tunnel: TunnelConfig,
    socksPort: Int?,
    rules: List<TunnelPortForwardRule>,
    boundPorts: Map<String, Int>,
    ruleErrors: Map<String, String>,
    onAddForward: (protocol: TunnelForwardProtocol, localPort: String, remoteHost: String, remotePort: String) -> Unit,
    onRemoveForward: (ruleId: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var protocol by remember { mutableStateOf(TunnelForwardProtocol.TCP) }
    var localPort by remember { mutableStateOf("") }
    var remoteHost by remember { mutableStateOf("") }
    var remotePort by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.tunnel_port_forwards_title, tunnel.label)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    stringResource(R.string.tunnel_port_forwards_help),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (socksPort != null) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "SOCKS5 (PRoot): 127.0.0.1:$socksPort\n" +
                                "SOCKS5 (QEMU):  10.0.2.2:$socksPort\n" +
                                "PRoot CLI:      with-tunnel curl http://…",
                            modifier = Modifier.padding(8.dp),
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        )
                    }
                }
                if (rules.isEmpty()) {
                    Text(
                        stringResource(R.string.tunnel_port_forward_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    for (rule in rules) {
                        val actualLocal = boundPorts[rule.id] ?: rule.localPort
                        val err = ruleErrors[rule.id]
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    "${rule.protocol.name} 127.0.0.1:$actualLocal → ${rule.remoteHost}:${rule.remotePort}",
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                )
                                if (err != null) {
                                    Text(
                                        err,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                            IconButton(onClick = { onRemoveForward(rule.id) }) {
                                Icon(
                                    Icons.Filled.Delete,
                                    contentDescription = stringResource(R.string.tunnel_delete_confirm),
                                    tint = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }
                HorizontalDivider()
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (p in TunnelForwardProtocol.entries) {
                        FilterChip(
                            selected = protocol == p,
                            onClick = { protocol = p },
                            label = { Text(p.name) },
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = localPort,
                        onValueChange = { localPort = it.filter(Char::isDigit) },
                        label = { Text(stringResource(R.string.tunnel_port_forward_local_port)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = remotePort,
                        onValueChange = { remotePort = it.filter(Char::isDigit) },
                        label = { Text(stringResource(R.string.tunnel_port_forward_remote_port)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                OutlinedTextField(
                    value = remoteHost,
                    onValueChange = { remoteHost = it },
                    label = { Text(stringResource(R.string.tunnel_port_forward_remote_host)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = {
                        onAddForward(protocol, localPort, remoteHost, remotePort)
                        localPort = ""
                        remoteHost = ""
                        remotePort = ""
                    },
                    modifier = Modifier.align(Alignment.End),
                ) {
                    Text(stringResource(R.string.tunnel_port_forward_add))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.tunnel_close))
            }
        },
    )
}

/**
 * Add-or-edit dialog (#666). With [existing] null it creates a new config;
 * with it set the type is locked (legacy standalone Cloudflare rows can't
 * be represented by the type selector and are never routed here — the list gives
 * them delete only) and each field prefills from the decrypted row.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AddTunnelDialog(
    initialType: TunnelConfigType,
    existing: TunnelConfig? = null,
    carrierTunnels: List<TunnelConfig> = emptyList(),
    onDismiss: () -> Unit,
    stunnelProbeState: TunnelViewModel.StunnelProbeUiState = TunnelViewModel.StunnelProbeUiState.Idle,
    onProbeStunnel: (form: StunnelForm, verifyTrust: Boolean, onPinFetched: ((String) -> Unit)?) -> Unit = { _, _, _ -> },
    tailscaleExitNodes: TailscaleExitNodeList = TailscaleExitNodeList(),
    onFetchExitNodes: (authKey: String, controlUrl: String) -> Unit = { _, _ -> },
    onResetExitNodes: () -> Unit = {},
    onSubmitWireguard: (label: String, configText: String, underlayNetwork: String) -> Unit,
    onSubmitTailscale: (label: String, authKey: String, controlUrl: String, exitNodeId: String) -> Unit,
    onSubmitNetbird: (label: String, setupKey: String, managementUrl: String, rosenpass: Boolean, underlayTunnelId: String) -> Unit,
    onSubmitYggdrasil: (label: String, peers: String, privateKey: String, listen: String, ifMTU: Int, groupPassword: String, underlayTunnelId: String) -> Unit,
    onSubmitOpenVpn: (label: String, ovpnConfigText: String, username: String, password: String) -> Unit,
    onSubmitAnyConnect: (label: String, form: AnyConnectForm) -> Unit,
    onSubmitStunnel: (label: String, form: StunnelForm) -> Unit = { _, _ -> },
    onSubmitZeroTier: (label: String, networkId: String, planetBytes: ByteArray) -> Unit,
) {
    var type by remember { mutableStateOf(initialType) }
    var typeExpanded by remember { mutableStateOf(false) }
    var label by remember { mutableStateOf(existing?.label ?: "") }
    // Prefill decodes the saved blob per type. A blob that no longer parses
    // (hand-edited, format drift) leaves the field blank rather than
    // crashing the dialog — the user retypes it.
    val existingWireguardRaw = remember(existing?.id, existing?.configText) {
        existing?.takeIf { it.typeEnum == TunnelConfigType.WIREGUARD }
            ?.let { String(it.configText, Charsets.UTF_8) }
    }
    var configText by remember(existing?.id) {
        mutableStateOf(existingWireguardRaw?.let(WireguardUnderlayConfig::stripDirective).orEmpty())
    }
    var wgUnderlayNetwork by remember(existing?.id) {
        mutableStateOf(
            existingWireguardRaw?.let(WireguardUnderlayConfig::extract)?.storageValue.orEmpty(),
        )
    }
    var authKey by remember {
        mutableStateOf(
            existing?.takeIf { it.typeEnum == TunnelConfigType.TAILSCALE }
                ?.let { runCatching { TailscaleConfigBlob.parse(it.configText) }.getOrNull()?.authKey }
                .orEmpty(),
        )
    }
    var controlUrl by remember {
        mutableStateOf(
            existing?.takeIf { it.typeEnum == TunnelConfigType.TAILSCALE }
                ?.let { runCatching { TailscaleConfigBlob.parse(it.configText) }.getOrNull()?.controlURL }
                .orEmpty(),
        )
    }
    var exitNodeId by remember {
        mutableStateOf(
            existing?.takeIf { it.typeEnum == TunnelConfigType.TAILSCALE }
                ?.let { runCatching { TailscaleConfigBlob.parse(it.configText) }.getOrNull()?.exitNodeID }
                .orEmpty(),
        )
    }
    // The fetched list reflects one tailnet; the dialog authkey / control
    // URL may pick a different one. Drop the list whenever the inputs
    // change so a stale tailnet node cannot linger in the dropdown.
    LaunchedEffect(authKey, controlUrl) { onResetExitNodes() }
    var setupKey by remember {
        mutableStateOf(
            existing?.takeIf { it.typeEnum == TunnelConfigType.NETBIRD }
                ?.let { NetbirdConfigBlob.parse(it.configText)?.setupKey }
                .orEmpty(),
        )
    }
    var managementUrl by remember {
        mutableStateOf(
            existing?.takeIf { it.typeEnum == TunnelConfigType.NETBIRD }
                ?.let { NetbirdConfigBlob.parse(it.configText)?.managementURL }
                .orEmpty(),
        )
    }
    var rosenpass by remember {
        mutableStateOf(
            existing?.takeIf { it.typeEnum == TunnelConfigType.NETBIRD }
                ?.let { NetbirdConfigBlob.parse(it.configText)?.rosenpass }
                ?: false,
        )
    }
    var netbirdUnderlayTunnelId by remember(existing?.id) {
        mutableStateOf(
            existing?.takeIf { it.typeEnum == TunnelConfigType.NETBIRD }
                ?.let { NetbirdConfigBlob.parse(it.configText)?.underlayTunnelId }
                .orEmpty(),
        )
    }
    val existingYggdrasil = remember(existing?.id, existing?.configText) {
        existing?.takeIf { it.typeEnum == TunnelConfigType.YGGDRASIL }
            ?.let { YggdrasilConfigBlob.parse(it.configText) }
    }
    var yggPeers by remember(existing?.id) {
        mutableStateOf(existingYggdrasil?.peers?.joinToString(" ").orEmpty())
    }
    var yggPrivateKey by remember(existing?.id) {
        mutableStateOf(existingYggdrasil?.privateKey.orEmpty())
    }
    var yggListen by remember(existing?.id) {
        mutableStateOf(existingYggdrasil?.listen?.joinToString(" ").orEmpty())
    }
    var yggIfMTU by remember(existing?.id) {
        mutableStateOf(existingYggdrasil?.ifMTU?.takeIf { it > 0 }?.toString().orEmpty())
    }
    var yggGroupPassword by remember(existing?.id) {
        mutableStateOf(existingYggdrasil?.groupPassword.orEmpty())
    }
    var yggUnderlayTunnelId by remember(existing?.id) {
        mutableStateOf(existingYggdrasil?.underlayTunnelId.orEmpty())
    }
    val existingOpenVpn = remember(existing?.id, existing?.configText) {
        existing?.takeIf { it.typeEnum == TunnelConfigType.OPENVPN }
            ?.let { OpenVpnConfigBlob.parse(it.configText) }
    }
    var ovpnConfigText by remember(existing?.id) {
        mutableStateOf(existingOpenVpn?.ovpnConfigText.orEmpty())
    }
    var ovpnUsername by remember(existing?.id) {
        mutableStateOf(existingOpenVpn?.username.orEmpty())
    }
    var ovpnPassword by remember(existing?.id) {
        mutableStateOf(existingOpenVpn?.password.orEmpty())
    }
    var anyConnect by remember {
        mutableStateOf(
            AnyConnectForm.from(
                existing?.takeIf { it.typeEnum == TunnelConfigType.ANYCONNECT }
                    ?.let { AnyConnectConfigBlob.parse(it.configText) },
            ),
        )
    }
    var stunnel by remember(existing?.id) {
        mutableStateOf(
            StunnelForm.from(
                existing?.takeIf { it.typeEnum == TunnelConfigType.STUNNEL }
                    ?.let { StunnelConfigBlob.parse(it.configText) },
            ),
        )
    }
    val existingZeroTier = remember(existing?.id, existing?.configText) {
        existing?.takeIf { it.typeEnum == TunnelConfigType.ZEROTIER }?.let { ZeroTierConfigBlob.parse(it.configText) }
    }
    var zeroTierNetworkId by remember(existing?.id) { mutableStateOf(existingZeroTier?.networkId.orEmpty()) }
    var zeroTierPlanetBytes by remember(existing?.id) { mutableStateOf(existingZeroTier?.planetBytes ?: ByteArray(0)) }
    var zeroTierPlanetName by remember(existing?.id) { mutableStateOf("planet") }
    var planetLoading by remember { mutableStateOf(false) }
    var planetError by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val zeroTierPlanetLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        planetLoading = true
        planetError = false
        // Clear the old selection before reading, so a failed replacement can never
        // silently save the previous Planet with a newly entered network ID.
        zeroTierPlanetBytes = ByteArray(0)
        scope.launch {
            val bytes = withContext(Dispatchers.IO) {
                try {
                    context.contentResolver.openInputStream(uri)?.use { ZeroTierConfigBlob.readPlanet(it) }
                } catch (_: java.io.IOException) {
                    null
                } catch (_: SecurityException) {
                    null
                }
            }
            planetLoading = false
            planetError = bytes == null
            if (bytes != null) {
                zeroTierPlanetBytes = bytes
                zeroTierPlanetName = uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { "planet" } ?: "planet"
            }
        }
    }

    val stunnelCaFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            val text = context.contentResolver.openInputStream(uri)?.use {
                it.readBytes().toString(Charsets.UTF_8)
            } ?: return@rememberLauncherForActivityResult
            stunnel = stunnel.copy(caPem = text)
        }
    }

    // Use OpenDocument (SAF) rather than GetContent so the user can pick
    // the file from any provider — Drive, NextCloud, Files app, etc.
    // Filtering to text/* and */* because .conf/.ovpn files often show up
    // as application/octet-stream depending on the provider. Shared
    // between WireGuard's .conf and OpenVPN's .ovpn — writes into whichever
    // field matches the currently selected [type].
    val fileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        try {
            val text = context.contentResolver.openInputStream(uri)?.use {
                it.readBytes().toString(Charsets.UTF_8)
            } ?: return@rememberLauncherForActivityResult
            if (type == TunnelConfigType.OPENVPN) ovpnConfigText = text else configText = text
            if (label.isBlank()) {
                // Best-effort label from filename. DocumentsContract gives us
                // a _display_name via query; for simplicity, extract from the
                // URI's last path segment and strip the .conf/.ovpn suffix.
                val last = uri.lastPathSegment?.substringAfterLast('/').orEmpty()
                val guessed = last.substringAfterLast(':').removeSuffix(".conf").removeSuffix(".ovpn")
                if (guessed.isNotBlank()) label = guessed
            }
        } catch (_: Throwable) {
            // Surface via snackbar? For MVP, keep the dialog open and let
            // the user notice nothing populated.
        }
    }

    // Use a full-size Dialog rather than AlertDialog so the config editor
    // gets real screen width instead of the AlertDialog's narrow column.
    // Wrap in Surface so the dialog has an opaque background — without it
    // the full-size Dialog draws against whatever's behind it, making the
    // whole sheet look semi-transparent (#105).
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
            Text(
                stringResource(if (existing == null) R.string.tunnel_add else R.string.tunnel_edit),
                style = MaterialTheme.typography.headlineSmall,
            )

            // A full-width dropdown keeps every backend accessible on narrow
            // screens. Changing type preserves the label and per-type fields.
            // Cloudflare Tunnel is omitted here on purpose: it lives as
            // an SSH-profile transport (GH #154), not a standalone tunnel.
            // In edit mode the row's type IS its identity (the payload
            // blob and key fields are typed) — the selector stays locked.
            ExposedDropdownMenuBox(
                expanded = typeExpanded,
                onExpandedChange = { typeExpanded = it && existing == null },
                modifier = Modifier.fillMaxWidth(),
            ) {
                OutlinedTextField(
                    value = tunnelTypeLabel(type),
                    onValueChange = {},
                    readOnly = true,
                    enabled = existing == null,
                    label = { Text(stringResource(R.string.tunnel_type_label)) },
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(typeExpanded) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .menuAnchor(
                            ExposedDropdownMenuAnchorType.PrimaryNotEditable,
                            enabled = existing == null,
                        ),
                )
                ExposedDropdownMenu(
                    expanded = typeExpanded,
                    onDismissRequest = { typeExpanded = false },
                ) {
                    TunnelConfigType.entries
                        .filter { it != TunnelConfigType.CLOUDFLARE_ACCESS }
                        .forEach { t ->
                            DropdownMenuItem(
                                text = { Text(tunnelTypeLabel(t)) },
                                onClick = {
                                    type = t
                                    typeExpanded = false
                                },
                            )
                        }
                }
            }

            OutlinedTextField(
                value = label,
                onValueChange = { label = it },
                label = { Text(stringResource(R.string.tunnel_label)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            when (type) {
                TunnelConfigType.WIREGUARD -> {
                    Text(
                        stringResource(R.string.tunnel_wireguard_help),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    UnderlayNetworkDropdown(
                        selectedNetwork = wgUnderlayNetwork,
                        onSelect = { wgUnderlayNetwork = it },
                    )
                    OutlinedButton(
                        onClick = { fileLauncher.launch(arrayOf("*/*")) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Filled.FileOpen, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.tunnel_load_from_file))
                    }
                    val wireGuardFieldModifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                    sh.haven.core.ui.PrivateKeyboard {
                        OutlinedTextField(
                            value = configText,
                            onValueChange = { configText = it },
                            label = { Text(stringResource(R.string.tunnel_wireguard_config)) },
                            placeholder = {
                                Text(
                                    "[Interface]\nPrivateKey = …\nAddress = 10.0.0.2/32\n\n[Peer]\nPublicKey = …\nEndpoint = vpn.example.com:51820\nAllowedIPs = 0.0.0.0/0",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                )
                            },
                            singleLine = false,
                            minLines = 6,
                            keyboardOptions = KeyboardOptions(
                                capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.None,
                                autoCorrectEnabled = false,
                            ),
                            modifier = wireGuardFieldModifier,
                            textStyle = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                            ),
                        )
                    }
                }
                TunnelConfigType.TAILSCALE -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            stringResource(R.string.tunnel_tailscale_help),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        sh.haven.core.ui.PasswordField(
                            value = authKey,
                            onValueChange = { authKey = it },
                            label = stringResource(R.string.tunnel_tailscale_authkey_label),
                            modifier = Modifier.fillMaxWidth(),
                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                fontFamily = FontFamily.Monospace,
                            ),
                        )
                        OutlinedTextField(
                            value = controlUrl,
                            onValueChange = { controlUrl = it },
                            label = { Text(stringResource(R.string.tunnel_tailscale_control_url_label)) },
                            placeholder = {
                                Text(
                                    "https://headscale.example.com",
                                    fontFamily = FontFamily.Monospace,
                                )
                            },
                            supportingText = {
                                Text(
                                    stringResource(R.string.tunnel_tailscale_control_url_help),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                fontFamily = FontFamily.Monospace,
                            ),
                        )
                        TailscaleExitNodeDropdown(
                            selectedId = exitNodeId,
                            state = tailscaleExitNodes,
                            onSelect = { exitNodeId = it },
                            onFetch = { onFetchExitNodes(authKey, controlUrl) },
                        )
                    }
                }
                TunnelConfigType.NETBIRD -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            stringResource(R.string.tunnel_netbird_help),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        sh.haven.core.ui.PasswordField(
                            value = setupKey,
                            onValueChange = { setupKey = it },
                            label = stringResource(R.string.tunnel_netbird_setup_key_label),
                            modifier = Modifier.fillMaxWidth(),
                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                fontFamily = FontFamily.Monospace,
                            ),
                        )
                        OutlinedTextField(
                            value = managementUrl,
                            onValueChange = { managementUrl = it },
                            label = { Text(stringResource(R.string.tunnel_netbird_management_url_label)) },
                            placeholder = {
                                Text(
                                    "https://netbird.example.com",
                                    fontFamily = FontFamily.Monospace,
                                )
                            },
                            supportingText = {
                                Text(
                                    stringResource(R.string.tunnel_netbird_management_url_help),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                fontFamily = FontFamily.Monospace,
                            ),
                        )
                        UnderlayCarrierDropdown(
                            selectedTunnelId = netbirdUnderlayTunnelId,
                            carrierTunnels = carrierTunnels,
                            onSelect = { netbirdUnderlayTunnelId = it },
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    stringResource(R.string.tunnel_netbird_rosenpass_label),
                                    style = MaterialTheme.typography.bodyLarge,
                                )
                                Text(
                                    stringResource(R.string.tunnel_netbird_rosenpass_help),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = rosenpass,
                                onCheckedChange = { rosenpass = it },
                            )
                        }
                    }
                }
                TunnelConfigType.YGGDRASIL -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            stringResource(R.string.tunnel_yggdrasil_help),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedTextField(
                            value = yggPeers,
                            onValueChange = { yggPeers = it },
                            label = { Text(stringResource(R.string.tunnel_yggdrasil_peers_label)) },
                            placeholder = {
                                Text("tls://192.168.0.180:9001", fontFamily = FontFamily.Monospace)
                            },
                            supportingText = {
                                Text(
                                    stringResource(R.string.tunnel_yggdrasil_peers_help),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            },
                            singleLine = false,
                            minLines = 2,
                            modifier = Modifier.fillMaxWidth(),
                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                fontFamily = FontFamily.Monospace,
                            ),
                        )
                        UnderlayCarrierDropdown(
                            selectedTunnelId = yggUnderlayTunnelId,
                            carrierTunnels = carrierTunnels,
                            onSelect = { yggUnderlayTunnelId = it },
                        )
                        sh.haven.core.ui.PasswordField(
                            value = yggPrivateKey,
                            onValueChange = { yggPrivateKey = it },
                            label = stringResource(R.string.tunnel_yggdrasil_private_key_label),
                            supportingText = stringResource(R.string.tunnel_yggdrasil_private_key_help),
                            modifier = Modifier.fillMaxWidth(),
                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                fontFamily = FontFamily.Monospace,
                            ),
                        )
                        OutlinedTextField(
                            value = yggListen,
                            onValueChange = { yggListen = it },
                            label = { Text(stringResource(R.string.tunnel_yggdrasil_listen_label)) },
                            placeholder = {
                                Text("tls://0.0.0.0:0", fontFamily = FontFamily.Monospace)
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                fontFamily = FontFamily.Monospace,
                            ),
                        )
                        OutlinedTextField(
                            value = yggIfMTU,
                            onValueChange = { yggIfMTU = it.filter { c -> c.isDigit() } },
                            label = { Text(stringResource(R.string.tunnel_yggdrasil_mtu_label)) },
                            placeholder = {
                                Text("65535", fontFamily = FontFamily.Monospace)
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                fontFamily = FontFamily.Monospace,
                            ),
                        )
                        sh.haven.core.ui.PasswordField(
                            value = yggGroupPassword,
                            onValueChange = { yggGroupPassword = it },
                            label = stringResource(R.string.tunnel_yggdrasil_group_password_label),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                TunnelConfigType.OPENVPN -> {
                    Text(
                        stringResource(R.string.tunnel_openvpn_help),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(
                        onClick = { fileLauncher.launch(arrayOf("*/*")) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Filled.FileOpen, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.tunnel_load_from_file))
                    }
                    val openVpnFieldModifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                    sh.haven.core.ui.PrivateKeyboard {
                        OutlinedTextField(
                            value = ovpnConfigText,
                            onValueChange = { ovpnConfigText = it },
                            label = { Text(stringResource(R.string.tunnel_openvpn_config_label)) },
                            placeholder = {
                                Text(
                                    "client\ndev tun\nproto udp\nremote vpn.example.com 1194\n<ca>\n…\n</ca>",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                )
                            },
                            singleLine = false,
                            minLines = 8,
                            keyboardOptions = KeyboardOptions(
                                capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.None,
                                autoCorrectEnabled = false,
                            ),
                            modifier = openVpnFieldModifier,
                            textStyle = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                            ),
                        )
                    }
                    // Heuristic only — OpenVPN3 Core is the real authority on
                    // whether the profile actually needs credentials. Shown
                    // whenever the pasted text mentions auth-user-pass so
                    // users aren't hunting for fields a cert-only profile
                    // never needs.
                    if (ovpnConfigText.contains("auth-user-pass")) {
                        OutlinedTextField(
                            value = ovpnUsername,
                            onValueChange = { ovpnUsername = it },
                            label = { Text(stringResource(R.string.tunnel_openvpn_username_label)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        sh.haven.core.ui.PasswordField(
                            value = ovpnPassword,
                            onValueChange = { ovpnPassword = it },
                            label = stringResource(R.string.tunnel_openvpn_password_label),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                TunnelConfigType.ANYCONNECT -> {
                    AnyConnectFields(
                        form = anyConnect,
                        carrierTunnels = carrierTunnels,
                        onChange = { anyConnect = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    )
                }
                TunnelConfigType.STUNNEL -> {
                    StunnelFields(
                        form = stunnel,
                        carrierTunnels = carrierTunnels,
                        probeState = stunnelProbeState,
                        onLoadCaFile = { stunnelCaFileLauncher.launch(arrayOf("*/*")) },
                        onProbe = { verifyTrust ->
                            onProbeStunnel(stunnel, verifyTrust) { fetchedPin ->
                                stunnel = stunnel.copy(
                                    trustMode = if (stunnel.trustMode == StunnelTrustMode.SYSTEM_CA) {
                                        StunnelTrustMode.PINNED_CERT
                                    } else {
                                        stunnel.trustMode
                                    },
                                    pinnedSha256 = fetchedPin,
                                )
                            }
                        },
                        onChange = { stunnel = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    )
                }
                TunnelConfigType.ZEROTIER -> {
                    Column(
                        Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            stringResource(R.string.tunnel_zerotier_help),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedTextField(
                            value = zeroTierNetworkId,
                            onValueChange = { zeroTierNetworkId = it.trim() },
                            isError = zeroTierNetworkId.isNotEmpty() && !ZeroTierConfigBlob.validNetworkId(zeroTierNetworkId),
                            label = { Text(stringResource(R.string.tunnel_zerotier_network_id_label)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedButton(
                            onClick = { zeroTierPlanetLauncher.launch(arrayOf("*/*")) },
                            enabled = !planetLoading,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Filled.FileOpen, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.tunnel_zerotier_planet_pick))
                        }
                        if (planetError) {
                            Text(stringResource(R.string.tunnel_zerotier_planet_error), color = MaterialTheme.colorScheme.error)
                        } else if (zeroTierPlanetBytes.isNotEmpty()) {
                            Text(
                                stringResource(R.string.tunnel_zerotier_planet_selected, zeroTierPlanetName, zeroTierPlanetBytes.size),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
                TunnelConfigType.CLOUDFLARE_ACCESS -> {
                    // Retired from this dialog (GH #154). Filtered out of
                    // the type dropdown above, so this branch is unreachable in
                    // practice; it exists only because the enum still
                    // includes the value for legacy standalone rows in
                    // the list.
                    Unit
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.tunnel_cancel)) }
                val canSubmit = label.isNotBlank() && when (type) {
                    TunnelConfigType.WIREGUARD -> configText.isNotBlank()
                    TunnelConfigType.TAILSCALE -> authKey.isNotBlank()
                    TunnelConfigType.NETBIRD -> setupKey.isNotBlank()
                    TunnelConfigType.YGGDRASIL -> yggPeers.isNotBlank()
                    TunnelConfigType.OPENVPN -> ovpnConfigText.isNotBlank()
                    TunnelConfigType.ANYCONNECT ->
                        anyConnect.server.isNotBlank() && anyConnect.username.isNotBlank()
                    TunnelConfigType.STUNNEL ->
                        stunnel.server.isNotBlank() &&
                            (stunnel.trustMode != StunnelTrustMode.CUSTOM_CA || stunnel.caPem.isNotBlank()) &&
                            (stunnel.trustMode != StunnelTrustMode.PINNED_CERT || stunnel.pinnedSha256.isNotBlank()) &&
                            (stunnel.clientAuthMode != sh.haven.core.tunnel.StunnelClientAuthMode.KEYCHAIN || stunnel.clientKeyChainAlias.isNotBlank()) &&
                            (stunnel.clientAuthMode != sh.haven.core.tunnel.StunnelClientAuthMode.PKCS12 || stunnel.clientP12Base64.isNotBlank())
                    TunnelConfigType.ZEROTIER -> ZeroTierConfigBlob.validNetworkId(zeroTierNetworkId) && zeroTierPlanetBytes.isNotEmpty()
                    TunnelConfigType.CLOUDFLARE_ACCESS -> false
                }
                Button(
                    onClick = {
                        when (type) {
                            TunnelConfigType.WIREGUARD ->
                                onSubmitWireguard(label, configText, wgUnderlayNetwork)
                            TunnelConfigType.TAILSCALE ->
                                onSubmitTailscale(label, authKey, controlUrl, exitNodeId)
                            TunnelConfigType.NETBIRD ->
                                onSubmitNetbird(label, setupKey, managementUrl, rosenpass, netbirdUnderlayTunnelId)
                            TunnelConfigType.YGGDRASIL ->
                                onSubmitYggdrasil(label, yggPeers, yggPrivateKey, yggListen, yggIfMTU.toIntOrNull() ?: 0, yggGroupPassword, yggUnderlayTunnelId)
                            TunnelConfigType.OPENVPN ->
                                onSubmitOpenVpn(label, ovpnConfigText, ovpnUsername, ovpnPassword)
                            TunnelConfigType.ANYCONNECT ->
                                onSubmitAnyConnect(label, anyConnect)
                            TunnelConfigType.STUNNEL ->
                                onSubmitStunnel(label, stunnel)
                            TunnelConfigType.ZEROTIER -> onSubmitZeroTier(label, zeroTierNetworkId, zeroTierPlanetBytes)
                            TunnelConfigType.CLOUDFLARE_ACCESS -> Unit
                        }
                    },
                    enabled = canSubmit,
                ) { Text(stringResource(R.string.tunnel_save)) }
            }
            }
        }
    }
}

private fun tunnelTypeLabel(t: TunnelConfigType): String =
    when (t) {
        TunnelConfigType.WIREGUARD -> "WireGuard"
        TunnelConfigType.TAILSCALE -> "Tailscale"
        TunnelConfigType.NETBIRD -> "NetBird"
        TunnelConfigType.YGGDRASIL -> "Yggdrasil"
        TunnelConfigType.OPENVPN -> "OpenVPN"
        TunnelConfigType.ANYCONNECT -> "AnyConnect"
        TunnelConfigType.STUNNEL -> "stunnel (TLS)"
        TunnelConfigType.ZEROTIER -> "ZeroTier"
        TunnelConfigType.CLOUDFLARE_ACCESS -> "Cloudflare Tunnel"
    }

/**
 * Exit-node picker for the Tailscale form (#985). Shows the fetched
 * tailnet exit nodes, but also keeps the saved selection visible (as
 * "Current: <id>") before any fetch so edit-mode prefill survives.
 * Fetching is an explicit tap — the listing joins the tailnet as an
 * ephemeral node, so it must not happen automatically.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TailscaleExitNodeDropdown(
    selectedId: String,
    state: TailscaleExitNodeList,
    onSelect: (String) -> Unit,
    onFetch: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val noneLabel = stringResource(R.string.tunnel_tailscale_exit_node_none)
    val selectedNode = state.nodes.firstOrNull { it.id == selectedId }
    val selectedLabel = when {
        selectedId.isBlank() -> noneLabel
        selectedNode != null -> tailscaleExitNodeLabel(selectedNode)
        else -> stringResource(R.string.tunnel_tailscale_exit_node_current, selectedId)
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ExposedDropdownMenuBox(
            expanded = expanded,
            onExpandedChange = { expanded = it },
            modifier = Modifier.fillMaxWidth(),
        ) {
            OutlinedTextField(
                value = selectedLabel,
                onValueChange = {},
                readOnly = true,
                label = { Text(stringResource(R.string.tunnel_tailscale_exit_node_label)) },
                supportingText = {
                    Text(
                        stringResource(R.string.tunnel_tailscale_exit_node_help),
                        style = MaterialTheme.typography.bodySmall,
                    )
                },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
            )
            ExposedDropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
            ) {
                DropdownMenuItem(
                    text = { Text(noneLabel) },
                    onClick = {
                        onSelect("")
                        expanded = false
                    },
                )
                state.nodes.forEach { node ->
                    DropdownMenuItem(
                        text = { Text(tailscaleExitNodeLabel(node)) },
                        onClick = {
                            onSelect(node.id)
                            expanded = false
                        },
                    )
                }
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            TextButton(onClick = onFetch, enabled = !state.loading) {
                Text(stringResource(R.string.tunnel_tailscale_exit_node_fetch))
            }
            if (state.loading) {
                Text(
                    stringResource(R.string.tunnel_tailscale_exit_node_loading),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        state.error?.let { err ->
            Text(
                err,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

/** Dropdown row label: hostname, MagicDNS name when it differs, offline marker. */
@Composable
private fun tailscaleExitNodeLabel(node: TailscaleExitNode): String = buildString {
    append(node.hostName.ifBlank { node.dnsName.ifBlank { node.id } })
    if (node.dnsName.isNotBlank() && node.dnsName != node.hostName) {
        append(" (").append(node.dnsName).append(")")
    }
    if (!node.online) {
        append(" · ").append(stringResource(R.string.tunnel_tailscale_exit_node_offline))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun UnderlayNetworkDropdown(
    selectedNetwork: String,
    onSelect: (String) -> Unit,
    enabled: Boolean = true,
) {
    var expanded by remember { mutableStateOf(false) }
    val selectedPref = UnderlayNetworkPreference.fromStorage(selectedNetwork)
    val defaultLabel = stringResource(R.string.tunnel_underlay_network_default)
    val wifiLabel = stringResource(R.string.tunnel_underlay_network_wifi)
    val cellularLabel = stringResource(R.string.tunnel_underlay_network_cellular)
    val ethernetLabel = stringResource(R.string.tunnel_underlay_network_ethernet)
    val currentLabel = when (selectedPref) {
        UnderlayNetworkPreference.DEFAULT -> defaultLabel
        UnderlayNetworkPreference.WIFI -> wifiLabel
        UnderlayNetworkPreference.CELLULAR -> cellularLabel
        UnderlayNetworkPreference.ETHERNET -> ethernetLabel
    }
    ExposedDropdownMenuBox(
        expanded = expanded && enabled,
        onExpandedChange = { if (enabled) expanded = it },
        modifier = Modifier.fillMaxWidth(),
    ) {
        OutlinedTextField(
            value = currentLabel,
            onValueChange = {},
            readOnly = true,
            enabled = enabled,
            label = { Text(stringResource(R.string.tunnel_underlay_network_label)) },
            supportingText = {
                Text(
                    stringResource(R.string.tunnel_underlay_network_help),
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded && enabled) },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable, enabled = enabled),
        )
        ExposedDropdownMenu(
            expanded = expanded && enabled,
            onDismissRequest = { expanded = false },
        ) {
            listOf(
                UnderlayNetworkPreference.DEFAULT to defaultLabel,
                UnderlayNetworkPreference.WIFI to wifiLabel,
                UnderlayNetworkPreference.CELLULAR to cellularLabel,
                UnderlayNetworkPreference.ETHERNET to ethernetLabel,
            ).forEach { (pref, text) ->
                DropdownMenuItem(
                    text = { Text(text) },
                    onClick = {
                        onSelect(pref.storageValue)
                        expanded = false
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun UnderlayCarrierDropdown(
    selectedTunnelId: String,
    carrierTunnels: List<TunnelConfig>,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val directLabel = stringResource(R.string.tunnel_underlay_carrier_direct)
    val selectedCarrierLabel = carrierTunnels
        .firstOrNull { it.id == selectedTunnelId }
        ?.label
        ?: if (selectedTunnelId.isBlank()) directLabel else selectedTunnelId.take(8)
    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = it },
        modifier = Modifier.fillMaxWidth(),
    ) {
        OutlinedTextField(
            value = selectedCarrierLabel,
            onValueChange = {},
            readOnly = true,
            label = { Text(stringResource(R.string.tunnel_underlay_carrier_label)) },
            supportingText = {
                Text(
                    stringResource(R.string.tunnel_underlay_carrier_help),
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
        )
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            DropdownMenuItem(
                text = { Text(directLabel) },
                onClick = {
                    onSelect("")
                    expanded = false
                },
            )
            carrierTunnels.forEach { candidate ->
                DropdownMenuItem(
                    text = { Text("${candidate.label} (${tunnelTypeLabel(candidate.typeEnum)})") },
                    onClick = {
                        onSelect(candidate.id)
                        expanded = false
                    },
                )
            }
        }
    }
}

/**
 * The AnyConnect form. Scrolls on its own because, unlike the other
 * backends' one or two fields, it has seven and the dialog column doesn't.
 * Secrets use password masking; the OTP secret too, since it is
 * equivalent to the authenticator itself.
 */
@Composable
private fun AnyConnectFields(
    form: AnyConnectForm,
    carrierTunnels: List<TunnelConfig> = emptyList(),
    onChange: (AnyConnectForm) -> Unit,
    modifier: Modifier = Modifier,
) {
    val mono = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            stringResource(R.string.tunnel_anyconnect_help),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
            value = form.server,
            onValueChange = { onChange(form.copy(server = it)) },
            label = { Text(stringResource(R.string.tunnel_anyconnect_server_label)) },
            placeholder = { Text("vpn.example.com/group", fontFamily = FontFamily.Monospace) },
            supportingText = { Text(stringResource(R.string.tunnel_anyconnect_server_help)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth(),
            textStyle = mono,
        )
        UnderlayCarrierDropdown(
            selectedTunnelId = form.underlayTunnelId,
            carrierTunnels = carrierTunnels,
            onSelect = { onChange(form.copy(underlayTunnelId = it)) },
        )
        UnderlayNetworkDropdown(
            selectedNetwork = form.underlayNetwork,
            onSelect = { onChange(form.copy(underlayNetwork = it)) },
            enabled = form.underlayTunnelId.isBlank(),
        )
        OutlinedTextField(
            value = form.username,
            onValueChange = { onChange(form.copy(username = it)) },
            label = { Text(stringResource(R.string.tunnel_anyconnect_username_label)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        sh.haven.core.ui.PasswordField(
            value = form.password,
            onValueChange = { onChange(form.copy(password = it)) },
            label = stringResource(R.string.tunnel_anyconnect_password_label),
            supportingText = stringResource(R.string.tunnel_anyconnect_password_help),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = form.authGroup,
            onValueChange = { onChange(form.copy(authGroup = it)) },
            label = { Text(stringResource(R.string.tunnel_anyconnect_group_label)) },
            supportingText = { Text(stringResource(R.string.tunnel_anyconnect_group_help)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        sh.haven.core.ui.PasswordField(
            value = form.otpSecret,
            onValueChange = { onChange(form.copy(otpSecret = it)) },
            label = stringResource(R.string.tunnel_anyconnect_otp_label),
            supportingText = stringResource(R.string.tunnel_anyconnect_otp_help),
            modifier = Modifier.fillMaxWidth(),
            textStyle = mono,
        )
        sh.haven.core.ui.PasswordField(
            value = form.secondaryPassword,
            onValueChange = { onChange(form.copy(secondaryPassword = it)) },
            label = stringResource(R.string.tunnel_anyconnect_secondary_label),
            supportingText = stringResource(R.string.tunnel_anyconnect_secondary_help),
            enabled = form.otpSecret.isBlank(),
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            stringResource(R.string.tunnel_anyconnect_prompt_help),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.tunnel_anyconnect_stay_connected_label),
                    style = MaterialTheme.typography.bodyLarge,
                )
                Text(
                    stringResource(R.string.tunnel_anyconnect_stay_connected_help),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = form.stayConnected,
                onCheckedChange = { onChange(form.copy(stayConnected = it)) },
            )
        }
        OutlinedTextField(
            value = form.serverCert,
            onValueChange = { onChange(form.copy(serverCert = it)) },
            label = { Text(stringResource(R.string.tunnel_anyconnect_cert_label)) },
            placeholder = { Text("pin-sha256:…", fontFamily = FontFamily.Monospace) },
            supportingText = { Text(stringResource(R.string.tunnel_anyconnect_cert_help)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            textStyle = mono,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StunnelFields(
    form: StunnelForm,
    carrierTunnels: List<TunnelConfig> = emptyList(),
    probeState: TunnelViewModel.StunnelProbeUiState = TunnelViewModel.StunnelProbeUiState.Idle,
    onLoadCaFile: () -> Unit,
    onProbe: (verifyTrust: Boolean) -> Unit,
    onChange: (StunnelForm) -> Unit,
    modifier: Modifier = Modifier,
    scrollable: Boolean = true,
    showLocalPortField: Boolean = true,
) {
    val mono = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
    val context = LocalContext.current
    var upstreamExpanded by remember { mutableStateOf(false) }
    var trustExpanded by remember { mutableStateOf(false) }
    var clientAuthExpanded by remember { mutableStateOf(false) }
    var p12ImportError by remember { mutableStateOf<String?>(null) }

    val p12TooLargeMsg = stringResource(R.string.tunnel_stunnel_client_p12_too_large)
    val p12PickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        try {
            context.contentResolver.openInputStream(uri)?.use { ins ->
                val bytes = ins.readBytes()
                if (bytes.size > sh.haven.core.tunnel.StunnelTunnel.MAX_PKCS12_BYTES) {
                    p12ImportError = p12TooLargeMsg
                } else if (bytes.isNotEmpty()) {
                    p12ImportError = null
                    val b64 = java.util.Base64.getEncoder().encodeToString(bytes)
                    onChange(form.copy(clientP12Base64 = b64))
                }
            }
        } catch (_: Exception) {
            // Unreadable document URI; keep current form state.
        }
    }

    val clientAuthNoneLabel = stringResource(R.string.tunnel_stunnel_client_auth_none)
    val clientAuthKeyChainLabel = stringResource(R.string.tunnel_stunnel_client_auth_keychain)
    val clientAuthPkcs12Label = stringResource(R.string.tunnel_stunnel_client_auth_pkcs12)
    val currentClientAuthLabel = when (form.clientAuthMode) {
        sh.haven.core.tunnel.StunnelClientAuthMode.NONE -> clientAuthNoneLabel
        sh.haven.core.tunnel.StunnelClientAuthMode.KEYCHAIN -> clientAuthKeyChainLabel
        sh.haven.core.tunnel.StunnelClientAuthMode.PKCS12 -> clientAuthPkcs12Label
    }

    val socksLabel = stringResource(R.string.tunnel_stunnel_upstream_socks5)
    val httpLabel = stringResource(R.string.tunnel_stunnel_upstream_http)
    val rawLabel = stringResource(R.string.tunnel_stunnel_upstream_raw)
    val currentUpstreamLabel = when (form.upstreamMode) {
        StunnelUpstreamMode.SOCKS5 -> socksLabel
        StunnelUpstreamMode.HTTP_PROXY -> httpLabel
        StunnelUpstreamMode.RAW_TCP -> rawLabel
    }

    val trustSystemLabel = stringResource(R.string.tunnel_stunnel_trust_system)
    val trustCustomCaLabel = stringResource(R.string.tunnel_stunnel_trust_custom_ca)
    val trustPinnedLabel = stringResource(R.string.tunnel_stunnel_trust_pinned)
    val currentTrustLabel = when (form.trustMode) {
        StunnelTrustMode.SYSTEM_CA -> trustSystemLabel
        StunnelTrustMode.CUSTOM_CA -> trustCustomCaLabel
        StunnelTrustMode.PINNED_CERT -> trustPinnedLabel
    }

    Column(
        modifier = if (scrollable) modifier.verticalScroll(rememberScrollState()) else modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            stringResource(R.string.tunnel_stunnel_help),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
            value = form.server,
            onValueChange = { onChange(form.copy(server = it)) },
            label = { Text(stringResource(R.string.tunnel_stunnel_server_label)) },
            placeholder = { Text("proxy.example.com:443", fontFamily = FontFamily.Monospace) },
            supportingText = { Text(stringResource(R.string.tunnel_stunnel_server_help)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth(),
            textStyle = mono,
        )
        OutlinedTextField(
            value = form.sni,
            onValueChange = { onChange(form.copy(sni = it)) },
            label = { Text(stringResource(R.string.tunnel_stunnel_sni_label)) },
            placeholder = { Text("cdn.example.com", fontFamily = FontFamily.Monospace) },
            supportingText = { Text(stringResource(R.string.tunnel_stunnel_sni_help)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth(),
            textStyle = mono,
        )
        OutlinedTextField(
            value = form.verifyHost,
            onValueChange = { onChange(form.copy(verifyHost = it)) },
            label = { Text(stringResource(R.string.tunnel_stunnel_check_host_label)) },
            placeholder = { Text("server.example.com", fontFamily = FontFamily.Monospace) },
            supportingText = { Text(stringResource(R.string.tunnel_stunnel_check_host_help)) },
            singleLine = true,
            enabled = form.trustMode == StunnelTrustMode.SYSTEM_CA ||
                (form.trustMode == StunnelTrustMode.CUSTOM_CA && form.verifyHostname),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth(),
            textStyle = mono,
        )
        ExposedDropdownMenuBox(
            expanded = upstreamExpanded,
            onExpandedChange = { upstreamExpanded = it },
            modifier = Modifier.fillMaxWidth(),
        ) {
            OutlinedTextField(
                value = currentUpstreamLabel,
                onValueChange = {},
                readOnly = true,
                label = { Text(stringResource(R.string.tunnel_stunnel_upstream_label)) },
                supportingText = { Text(stringResource(R.string.tunnel_stunnel_upstream_help)) },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(upstreamExpanded) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
            )
            ExposedDropdownMenu(
                expanded = upstreamExpanded,
                onDismissRequest = { upstreamExpanded = false },
            ) {
                listOf(
                    StunnelUpstreamMode.SOCKS5 to socksLabel,
                    StunnelUpstreamMode.HTTP_PROXY to httpLabel,
                    StunnelUpstreamMode.RAW_TCP to rawLabel,
                ).forEach { (mode, modeLabel) ->
                    DropdownMenuItem(
                        text = { Text(modeLabel) },
                        onClick = {
                            onChange(form.copy(upstreamMode = mode))
                            upstreamExpanded = false
                        },
                    )
                }
            }
        }
        if (showLocalPortField) {
            OutlinedTextField(
                value = form.localPort,
                onValueChange = { onChange(form.copy(localPort = it.filter(Char::isDigit))) },
                label = { Text(stringResource(R.string.tunnel_stunnel_local_port_label)) },
                placeholder = { Text("1080", fontFamily = FontFamily.Monospace) },
                supportingText = { Text(stringResource(R.string.tunnel_stunnel_local_port_help)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
                textStyle = mono,
            )
        }
        ExposedDropdownMenuBox(
            expanded = trustExpanded,
            onExpandedChange = { trustExpanded = it },
            modifier = Modifier.fillMaxWidth(),
        ) {
            OutlinedTextField(
                value = currentTrustLabel,
                onValueChange = {},
                readOnly = true,
                label = { Text(stringResource(R.string.tunnel_stunnel_trust_label)) },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(trustExpanded) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
            )
            ExposedDropdownMenu(
                expanded = trustExpanded,
                onDismissRequest = { trustExpanded = false },
            ) {
                listOf(
                    StunnelTrustMode.SYSTEM_CA to trustSystemLabel,
                    StunnelTrustMode.CUSTOM_CA to trustCustomCaLabel,
                    StunnelTrustMode.PINNED_CERT to trustPinnedLabel,
                ).forEach { (mode, modeLabel) ->
                    DropdownMenuItem(
                        text = { Text(modeLabel) },
                        onClick = {
                            onChange(form.copy(trustMode = mode))
                            trustExpanded = false
                        },
                    )
                }
            }
        }
        if (form.trustMode == StunnelTrustMode.CUSTOM_CA) {
            OutlinedButton(
                onClick = onLoadCaFile,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Filled.FileOpen, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.tunnel_stunnel_load_ca_file))
            }
            sh.haven.core.ui.PrivateKeyboard {
                OutlinedTextField(
                    value = form.caPem,
                    onValueChange = { onChange(form.copy(caPem = it)) },
                    label = { Text(stringResource(R.string.tunnel_stunnel_ca_pem_label)) },
                    placeholder = {
                        Text(
                            "-----BEGIN CERTIFICATE-----\n…\n-----END CERTIFICATE-----",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                        )
                    },
                    singleLine = false,
                    minLines = 5,
                    keyboardOptions = KeyboardOptions(
                        capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                    ),
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        stringResource(R.string.tunnel_stunnel_verify_host_label),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Text(
                        stringResource(R.string.tunnel_stunnel_verify_host_help),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = form.verifyHostname,
                    onCheckedChange = { onChange(form.copy(verifyHostname = it)) },
                )
            }
        }
        OutlinedTextField(
            value = form.pinnedSha256,
            onValueChange = { onChange(form.copy(pinnedSha256 = it)) },
            label = {
                Text(
                    stringResource(
                        if (form.trustMode == StunnelTrustMode.PINNED_CERT) {
                            R.string.tunnel_stunnel_pin_label
                        } else {
                            R.string.tunnel_stunnel_pin_optional_label
                        },
                    ),
                )
            },
            placeholder = { Text("sha256:…", fontFamily = FontFamily.Monospace) },
            supportingText = { Text(stringResource(R.string.tunnel_stunnel_pin_help)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            textStyle = mono,
        )
        ExposedDropdownMenuBox(
            expanded = clientAuthExpanded,
            onExpandedChange = { clientAuthExpanded = it },
            modifier = Modifier.fillMaxWidth(),
        ) {
            OutlinedTextField(
                value = currentClientAuthLabel,
                onValueChange = {},
                readOnly = true,
                label = { Text(stringResource(R.string.tunnel_stunnel_client_auth_label)) },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(clientAuthExpanded) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
            )
            ExposedDropdownMenu(
                expanded = clientAuthExpanded,
                onDismissRequest = { clientAuthExpanded = false },
            ) {
                listOf(
                    sh.haven.core.tunnel.StunnelClientAuthMode.NONE to clientAuthNoneLabel,
                    sh.haven.core.tunnel.StunnelClientAuthMode.KEYCHAIN to clientAuthKeyChainLabel,
                    sh.haven.core.tunnel.StunnelClientAuthMode.PKCS12 to clientAuthPkcs12Label,
                ).forEach { (mode, modeLabel) ->
                    DropdownMenuItem(
                        text = { Text(modeLabel) },
                        onClick = {
                            p12ImportError = null
                            onChange(form.copy(clientAuthMode = mode))
                            clientAuthExpanded = false
                        },
                    )
                }
            }
        }
        when (form.clientAuthMode) {
            sh.haven.core.tunnel.StunnelClientAuthMode.KEYCHAIN -> {
                OutlinedButton(
                    onClick = {
                        val activity = generateSequence(context) {
                            (it as? android.content.ContextWrapper)?.baseContext
                        }.filterIsInstance<android.app.Activity>().firstOrNull()
                        if (activity != null) {
                            val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
                            android.security.KeyChain.choosePrivateKeyAlias(
                                activity,
                                { alias ->
                                    if (!alias.isNullOrBlank()) {
                                        mainHandler.post {
                                            onChange(form.copy(clientKeyChainAlias = alias))
                                        }
                                    }
                                },
                                null,
                                null,
                                null,
                                -1,
                                form.clientKeyChainAlias.ifBlank { null },
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Filled.FileOpen, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.tunnel_stunnel_client_keychain_pick))
                }
                Text(
                    text = if (form.clientKeyChainAlias.isNotBlank()) {
                        stringResource(
                            R.string.tunnel_stunnel_client_keychain_selected,
                            form.clientKeyChainAlias,
                        )
                    } else {
                        stringResource(R.string.tunnel_stunnel_client_keychain_none)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            sh.haven.core.tunnel.StunnelClientAuthMode.PKCS12 -> {
                OutlinedButton(
                    onClick = {
                        p12PickerLauncher.launch(
                            arrayOf("application/x-pkcs12", "application/pkcs12", "*/*"),
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Filled.FileOpen, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.tunnel_stunnel_client_p12_import))
                }
                val p12Subject = remember(form.clientP12Base64, form.clientP12Password) {
                    if (form.clientP12Base64.isBlank()) {
                        null
                    } else {
                        runCatching {
                            sh.haven.core.tunnel.StunnelTunnel.validatePkcs12(
                                form.clientP12Base64,
                                form.clientP12Password,
                            )
                        }.getOrNull()
                    }
                }
                val p12StatusText = when {
                    p12ImportError != null -> p12ImportError!!
                    form.clientP12Base64.isBlank() -> stringResource(R.string.tunnel_stunnel_client_p12_none)
                    p12Subject != null -> stringResource(R.string.tunnel_stunnel_client_p12_loaded, p12Subject)
                    else -> stringResource(R.string.tunnel_stunnel_client_p12_locked)
                }
                Text(
                    text = p12StatusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (p12ImportError != null) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                sh.haven.core.ui.PasswordField(
                    value = form.clientP12Password,
                    onValueChange = { onChange(form.copy(clientP12Password = it)) },
                    label = stringResource(R.string.tunnel_stunnel_client_p12_pass_label),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            sh.haven.core.tunnel.StunnelClientAuthMode.NONE -> Unit
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            val probeRunning = probeState is TunnelViewModel.StunnelProbeUiState.Running
            OutlinedButton(
                onClick = { onProbe(false) },
                enabled = form.server.isNotBlank() && !probeRunning,
                modifier = Modifier.weight(1f),
            ) {
                Text(stringResource(R.string.tunnel_stunnel_fetch_pin))
            }
            OutlinedButton(
                onClick = { onProbe(true) },
                enabled = form.server.isNotBlank() && !probeRunning,
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    stringResource(
                        if (probeRunning) R.string.tunnel_stunnel_testing else R.string.tunnel_stunnel_test,
                    ),
                )
            }
        }
        when (probeState) {
            is TunnelViewModel.StunnelProbeUiState.Success -> {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = probeState.message,
                        modifier = Modifier.padding(10.dp),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
            is TunnelViewModel.StunnelProbeUiState.Failure -> {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = probeState.message,
                        modifier = Modifier.padding(10.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }
            else -> Unit
        }
        if (form.upstreamMode != StunnelUpstreamMode.RAW_TCP) {
            OutlinedTextField(
                value = form.proxyUsername,
                onValueChange = { onChange(form.copy(proxyUsername = it)) },
                label = { Text(stringResource(R.string.tunnel_stunnel_proxy_user_label)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            sh.haven.core.ui.PasswordField(
                value = form.proxyPassword,
                onValueChange = { onChange(form.copy(proxyPassword = it)) },
                label = stringResource(R.string.tunnel_stunnel_proxy_pass_label),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        UnderlayCarrierDropdown(
            selectedTunnelId = form.underlayTunnelId,
            carrierTunnels = carrierTunnels,
            onSelect = { onChange(form.copy(underlayTunnelId = it)) },
        )
        UnderlayNetworkDropdown(
            selectedNetwork = form.underlayNetwork,
            onSelect = { onChange(form.copy(underlayNetwork = it)) },
            enabled = form.underlayTunnelId.isBlank(),
        )
    }
}


