package sh.haven.feature.connections

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Circle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import sh.haven.core.data.db.entities.PortForwardRule
import sh.haven.core.ssh.SshSessionManager

@Composable
fun PortForwardDialog(
    profileLabel: String,
    profileId: String,
    rules: List<PortForwardRule>,
    activeForwards: List<SshSessionManager.PortForwardInfo>,
    onSave: (PortForwardRule) -> Unit,
    onDelete: (String) -> Unit,
    onDismiss: () -> Unit,
    isTlsTunnel: Boolean = false,
    tlsRawTcpMode: Boolean = false,
) {
    // null = list view, non-null = editing that rule (new rule has a fresh id)
    var editingRule by remember { mutableStateOf<PortForwardRule?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            val titleEdit = stringResource(R.string.connections_pf_dialog_title_edit)
            val titleNew = stringResource(R.string.connections_pf_dialog_title_new)
            val titleList = stringResource(R.string.connections_pf_dialog_title_list, profileLabel)
            Text(
                when {
                    editingRule != null && rules.any { it.id == editingRule?.id } -> titleEdit
                    editingRule != null -> titleNew
                    else -> titleList
                },
            )
        },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                val currentEdit = editingRule
                if (currentEdit != null) {
                    PortForwardForm(
                        initial = currentEdit,
                        profileId = profileId,
                        existingRules = rules,
                        isTlsTunnel = isTlsTunnel,
                        tlsRawTcpMode = tlsRawTcpMode,
                        onSave = { rule ->
                            onSave(rule)
                            editingRule = null
                        },
                        onCancel = { editingRule = null },
                    )
                } else {
                    if (rules.isEmpty()) {
                        Text(
                            stringResource(R.string.connections_pf_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    }

                    rules.forEach { rule ->
                        val activeForward = activeForwards.firstOrNull { it.ruleId == rule.id }
                        PortForwardCard(
                            rule = rule,
                            isActive = activeForward != null,
                            isTlsTunnel = isTlsTunnel,
                            onEdit = { editingRule = rule },
                            onDelete = { onDelete(rule.id) },
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                    }
                }
            }
        },
        confirmButton = {
            if (editingRule == null) {
                TextButton(onClick = {
                    editingRule = PortForwardRule(profileId = profileId, type = PortForwardRule.Type.LOCAL, bindPort = 0, targetPort = 0)
                }) {
                    Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(stringResource(R.string.connections_pf_add_rule))
                }
            }
        },
        dismissButton = {
            if (editingRule == null) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.common_close))
                }
            }
        },
    )
}

@Composable
private fun PortForwardCard(
    rule: PortForwardRule,
    isActive: Boolean,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    isTlsTunnel: Boolean = false,
) {
    val isLocal = rule.type == PortForwardRule.Type.LOCAL
    val isDynamic = rule.type == PortForwardRule.Type.DYNAMIC

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            // Type label + status + edit/delete
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        when (rule.type) {
                            PortForwardRule.Type.LOCAL -> stringResource(R.string.connections_pf_type_local)
                            PortForwardRule.Type.REMOTE -> stringResource(R.string.connections_pf_type_remote)
                            PortForwardRule.Type.DYNAMIC -> stringResource(R.string.connections_pf_type_dynamic)
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Icon(
                        Icons.Filled.Circle,
                        contentDescription = if (isActive) {
                            stringResource(R.string.connections_pf_status_active)
                        } else {
                            stringResource(R.string.connections_pf_status_inactive)
                        },
                        tint = if (isActive) Color(0xFF4CAF50) else MaterialTheme.colorScheme.outline,
                        modifier = Modifier.size(8.dp),
                    )
                }
                Row {
                    IconButton(onClick = onEdit, modifier = Modifier.size(32.dp)) {
                        Icon(
                            Icons.Filled.Edit,
                            contentDescription = stringResource(R.string.common_edit),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) {
                        Icon(
                            Icons.Filled.Delete,
                            contentDescription = stringResource(R.string.common_delete),
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            if (isDynamic) {
                // Dynamic layout: listen side --> SOCKS5 proxy (any destination via tunnel)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.weight(1f)) {
                        Icon(
                            Icons.Filled.PhoneAndroid,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            stringResource(R.string.connections_pf_socks5_proxy),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            stringResource(R.string.connections_pf_listens_on),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            "${rule.bindAddress}:${rule.bindPort}",
                            style = MaterialTheme.typography.bodySmall,
                            textAlign = TextAlign.Center,
                        )
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Filled.Lock,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowForward,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.weight(1f)) {
                        Icon(
                            Icons.Filled.Public,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            stringResource(R.string.connections_pf_any_host),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            stringResource(
                                if (isTlsTunnel) {
                                    R.string.connections_pf_via_tls_tunnel
                                } else {
                                    R.string.connections_pf_via_ssh_tunnel
                                },
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
                return@Column
            }

            // Visual flow: listen side --> tunnel --> destination side (LOCAL/REMOTE)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                // Listen side
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.weight(1f)) {
                    Icon(
                        if (isLocal) Icons.Filled.PhoneAndroid else Icons.Filled.Storage,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        if (isLocal) {
                            stringResource(R.string.connections_pf_this_device)
                        } else {
                            stringResource(R.string.connections_pf_remote_server)
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        stringResource(R.string.connections_pf_listens_on),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        "${rule.bindAddress}:${rule.bindPort}",
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center,
                    )
                }

                // Tunnel arrow
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Filled.Lock,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }

                // Destination side
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.weight(1f)) {
                    Icon(
                        if (isLocal) Icons.Filled.Storage else Icons.Filled.PhoneAndroid,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        if (isLocal) {
                            stringResource(R.string.connections_pf_remote_server)
                        } else {
                            stringResource(R.string.connections_pf_this_device)
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        stringResource(R.string.connections_pf_delivers_to),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        "${rule.targetHost}:${rule.targetPort}",
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

@Composable
private fun PortForwardForm(
    initial: PortForwardRule,
    profileId: String,
    existingRules: List<PortForwardRule>,
    isTlsTunnel: Boolean = false,
    tlsRawTcpMode: Boolean = false,
    onSave: (PortForwardRule) -> Unit,
    onCancel: () -> Unit,
) {
    val isNew = initial.bindPort == 0
    val coercedInitialType = when {
        isTlsTunnel && tlsRawTcpMode -> PortForwardRule.Type.LOCAL
        isTlsTunnel && initial.type == PortForwardRule.Type.REMOTE -> PortForwardRule.Type.LOCAL
        else -> initial.type
    }
    var type by remember { mutableStateOf(coercedInitialType) }
    var bindAddress by remember { mutableStateOf(initial.bindAddress) }
    var bindPort by remember { mutableStateOf(if (isNew) "" else initial.bindPort.toString()) }
    var targetHost by remember { mutableStateOf(initial.targetHost) }
    var targetPort by remember { mutableStateOf(
        if (isNew || initial.targetPort == 0) "" else initial.targetPort.toString()
    ) }

    val isLocal = type == PortForwardRule.Type.LOCAL
    val isDynamic = type == PortForwardRule.Type.DYNAMIC
    val fixedRawTlsTarget = isTlsTunnel && tlsRawTcpMode
    // "Outbound listener" = rule binds on this device (LOCAL or DYNAMIC)
    val listenIsLocal = isLocal || isDynamic

    // Validate ports
    val bPort = bindPort.toIntOrNull()
    val tPort = targetPort.toIntOrNull()

    val errNotANumber = stringResource(R.string.connections_pf_err_not_a_number)
    val errPortRange = stringResource(R.string.connections_pf_err_port_range)
    val errPrivilegedPort = stringResource(R.string.connections_pf_err_privileged_port)
    val errPortInUse = stringResource(R.string.connections_pf_err_port_in_use)

    val bindPortError = when {
        bindPort.isBlank() -> null
        bPort == null -> errNotANumber
        bPort !in 1..65535 -> errPortRange
        bPort < 1024 && listenIsLocal -> errPrivilegedPort
        existingRules.any { it.id != initial.id && it.type == type && it.bindPort == bPort && it.bindAddress == bindAddress } ->
            errPortInUse
        else -> null
    }
    val bindPortIsWarning = bindPortError != null && bPort != null && bPort in 1..1023 && listenIsLocal

    val targetPortError = when {
        isDynamic || fixedRawTlsTarget -> null
        targetPort.isBlank() -> null
        tPort == null -> errNotANumber
        tPort !in 1..65535 -> errPortRange
        else -> null
    }

    val canSave = bPort != null && bPort in 1..65535 &&
        (isDynamic || fixedRawTlsTarget || (tPort != null && tPort in 1..65535 && targetPortError == null)) &&
        (bindPortIsWarning || bindPortError == null)

    Column {
        // Type selector — FlowRow so the three chips reflow to a second line
        // on narrow screens (e.g. Edge 20-class handsets) instead of squeezing
        // each label into a single character column (#105).
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = isLocal,
                onClick = {
                    type = PortForwardRule.Type.LOCAL
                    bindAddress = "127.0.0.1"
                },
                label = { Text(stringResource(R.string.connections_pf_local)) },
            )
            if (!isTlsTunnel) {
                FilterChip(
                    selected = type == PortForwardRule.Type.REMOTE,
                    onClick = {
                        type = PortForwardRule.Type.REMOTE
                        bindAddress = "0.0.0.0"
                    },
                    label = { Text(stringResource(R.string.connections_pf_remote)) },
                )
            }
            if (!fixedRawTlsTarget) {
                FilterChip(
                    selected = isDynamic,
                    onClick = {
                        type = PortForwardRule.Type.DYNAMIC
                        bindAddress = "127.0.0.1"
                    },
                    label = { Text(stringResource(R.string.connections_pf_dynamic)) },
                )
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        // Explanation of what the selected type does
        Text(
            when (type) {
                PortForwardRule.Type.LOCAL -> stringResource(R.string.connections_pf_desc_local)
                PortForwardRule.Type.REMOTE -> stringResource(R.string.connections_pf_desc_remote)
                PortForwardRule.Type.DYNAMIC -> stringResource(R.string.connections_pf_desc_dynamic)
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 8.dp),
        )

        // Listen side — labels change based on direction
        Text(
            when {
                isDynamic -> stringResource(R.string.connections_pf_listen_header_dynamic)
                isLocal -> stringResource(R.string.connections_pf_listen_header_local)
                else -> stringResource(R.string.connections_pf_listen_header_remote)
            },
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(bottom = 4.dp),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = bindAddress,
                onValueChange = { bindAddress = it },
                label = { Text(stringResource(R.string.connections_pf_address)) },
                singleLine = true,
                modifier = Modifier.weight(1.5f),
            )
            OutlinedTextField(
                value = bindPort,
                onValueChange = { bindPort = it.filter { c -> c.isDigit() } },
                label = { Text(stringResource(R.string.common_port)) },
                singleLine = true,
                isError = bindPortError != null && !bindPortIsWarning,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f),
            )
        }
        if (bindPortError != null) {
            Text(
                bindPortError,
                style = MaterialTheme.typography.bodySmall,
                color = if (bindPortIsWarning) Color(0xFFFFA000) else MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(start = 4.dp, top = 2.dp),
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Destination side (hidden for DYNAMIC or RAW_TCP TLS)
        if (fixedRawTlsTarget) {
            Text(
                stringResource(R.string.connections_pf_tls_raw_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 4.dp),
            )
        } else if (!isDynamic) {
            Text(
                if (isLocal) {
                    stringResource(R.string.connections_pf_forward_header_local)
                } else {
                    stringResource(R.string.connections_pf_forward_header_remote)
                },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(bottom = 4.dp),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = targetHost,
                    onValueChange = { targetHost = it },
                    label = { Text(stringResource(R.string.common_host)) },
                    singleLine = true,
                    modifier = Modifier.weight(1.5f),
                )
                OutlinedTextField(
                    value = targetPort,
                    onValueChange = { targetPort = it.filter { c -> c.isDigit() } },
                    label = { Text(stringResource(R.string.common_port)) },
                    singleLine = true,
                    isError = targetPortError != null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                )
            }
            if (targetPortError != null) {
                Text(
                    targetPortError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(start = 4.dp, top = 2.dp),
                )
            }
        } else {
            Text(
                stringResource(
                    R.string.connections_pf_dynamic_explanation,
                    bindAddress.ifEmpty { "127.0.0.1" },
                    bindPort.ifEmpty { stringResource(R.string.connections_pf_dynamic_port_fallback) },
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 4.dp),
            )
        }

        Spacer(modifier = Modifier.height(12.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            TextButton(onClick = onCancel) {
                Text(stringResource(R.string.common_cancel))
            }
            Spacer(modifier = Modifier.width(8.dp))
            TextButton(
                onClick = {
                    val bp = bPort ?: return@TextButton
                    val tp = if (isDynamic || fixedRawTlsTarget) 0 else (tPort ?: return@TextButton)
                    onSave(
                        initial.copy(
                            profileId = profileId,
                            type = type,
                            bindAddress = bindAddress,
                            bindPort = bp,
                            targetHost = when {
                                isDynamic -> ""
                                fixedRawTlsTarget -> ""
                                else -> targetHost
                            },
                            targetPort = tp,
                        ),
                    )
                },
                enabled = canSave,
            ) {
                Text(stringResource(R.string.common_save))
            }
        }
    }
}
