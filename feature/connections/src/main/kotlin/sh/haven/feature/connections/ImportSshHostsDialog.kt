package sh.haven.feature.connections

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import sh.haven.core.data.db.ConnectionGroupDao
import sh.haven.core.data.db.entities.ConnectionGroup
import sh.haven.core.data.db.entities.ConnectionProfile
import sh.haven.core.data.repository.ConnectionRepository
import java.util.UUID

/**
 * Persist [selected] imported SSH hosts (#933), creating any missing
 * [ConnectionGroup]s and wiring intra-batch or saved-profile `jumpProfileId`
 * references in two passes.
 */
internal suspend fun executeSshHostImport(
    selected: List<ImportedSshHost>,
    skippedCount: Int,
    destination: ConnectionsViewModel.DestinationGroupChoice,
    connectionGroupDao: ConnectionGroupDao,
    repository: ConnectionRepository,
): ConnectionsViewModel.SshImportSummary {
    val existingGroups = connectionGroupDao.getAll().toMutableList()
    val existingProfiles = repository.getAll()
    var createdGroups = 0

    suspend fun resolveOrCreateGroup(rawLabel: String): String? {
        val clean = rawLabel.trim()
        if (clean.isEmpty()) return null
        existingGroups.firstOrNull { it.label.equals(clean, ignoreCase = true) }?.let { return it.id }
        val nextSort = (existingGroups.maxOfOrNull { it.sortOrder } ?: -1) + 1
        val created = ConnectionGroup(label = clean, sortOrder = nextSort)
        connectionGroupDao.upsert(created)
        existingGroups.add(created)
        createdGroups++
        return created.id
    }

    val fixedGroupId: String? = when (destination) {
        ConnectionsViewModel.DestinationGroupChoice.FromFile -> null
        ConnectionsViewModel.DestinationGroupChoice.None -> null
        is ConnectionsViewModel.DestinationGroupChoice.Existing -> destination.groupId
        is ConnectionsViewModel.DestinationGroupChoice.NewGroup -> resolveOrCreateGroup(destination.label)
    }

    var nextSortOrder = (existingProfiles.maxOfOrNull { it.sortOrder } ?: -1) + 1
    val staged = ArrayList<Pair<ImportedSshHost, ConnectionProfile>>(selected.size)
    val idBySourceId = HashMap<String, String>()
    val idByLabelLower = HashMap<String, String>()
    val idByHostLower = HashMap<String, String>()

    for (item in selected) {
        val groupId = when (destination) {
            ConnectionsViewModel.DestinationGroupChoice.FromFile ->
                item.groupName?.let { resolveOrCreateGroup(it) }
            ConnectionsViewModel.DestinationGroupChoice.None -> null
            is ConnectionsViewModel.DestinationGroupChoice.Existing,
            is ConnectionsViewModel.DestinationGroupChoice.NewGroup,
            -> fixedGroupId
        }
        val profile = ConnectionProfile(
            id = UUID.randomUUID().toString(),
            label = item.label.ifBlank { item.host },
            host = item.host,
            port = item.port,
            username = item.username,
            connectionType = "SSH",
            useMosh = item.useMosh,
            groupId = groupId,
            sortOrder = nextSortOrder++,
        )
        staged.add(item to profile)
        idBySourceId.putIfAbsent(item.sourceId, profile.id)
        idByLabelLower.putIfAbsent(profile.label.trim().lowercase(), profile.id)
        idByHostLower.putIfAbsent(profile.host.trim().lowercase(), profile.id)
    }

    val existingSsh = existingProfiles.filter { it.isSsh }
    for ((item, profile) in staged) {
        val jumpRef = item.jumpTargetRef?.trim()?.takeIf { it.isNotEmpty() }
        val jumpId = jumpRef?.let { ref ->
            val lower = ref.lowercase()
            idBySourceId[ref]
                ?: idByLabelLower[lower]
                ?: idByHostLower[lower]
                ?: existingSsh.firstOrNull {
                    it.id == ref ||
                        it.label.trim().equals(ref, ignoreCase = true) ||
                        it.host.trim().equals(ref, ignoreCase = true)
                }?.id
        }?.takeIf { it != profile.id }

        repository.save(if (jumpId != null) profile.copy(jumpProfileId = jumpId) else profile)
    }

    return ConnectionsViewModel.SshImportSummary(
        importedCount = staged.size,
        skippedCount = skippedCount,
        createdGroupsCount = createdGroups,
    )
}

private sealed class SshImportUiState {
    data object Idle : SshImportUiState()
    data class Failed(val message: String) : SshImportUiState()
    data class Preview(
        val parsed: SshImportParseResult,
        val duplicateIndices: Set<Int>,
    ) : SshImportUiState()
    data object Importing : SshImportUiState()
    data class Done(val summary: ConnectionsViewModel.SshImportSummary) : SshImportUiState()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ImportSshHostsDialog(
    existingProfiles: List<ConnectionProfile>,
    groups: List<ConnectionGroup>,
    onImport: (
        selected: List<ImportedSshHost>,
        skippedCount: Int,
        destination: ConnectionsViewModel.DestinationGroupChoice,
        onComplete: (ConnectionsViewModel.SshImportSummary) -> Unit,
        onError: (String) -> Unit,
    ) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var uiState by remember { mutableStateOf<SshImportUiState>(SshImportUiState.Idle) }
    var pasted by remember { mutableStateOf("") }

    val cancelledMsg = stringResource(R.string.ssh_import_picker_cancelled)
    val unavailableMsg = stringResource(R.string.ssh_import_picker_unavailable)
    val emptyMsg = stringResource(R.string.ssh_import_empty)
    val readFailedFmt = stringResource(R.string.ssh_import_read_failed, "%s")

    fun parseInput(raw: String) {
        val result = runCatching { SshHostImportParser.parse(raw) }.getOrElse { e ->
            uiState = SshImportUiState.Failed(e.message ?: emptyMsg)
            return
        }
        if (result.hosts.isEmpty()) {
            uiState = SshImportUiState.Failed(emptyMsg)
            return
        }
        val dups = SshHostImportParser.findDuplicateIndices(result.hosts, existingProfiles)
        uiState = SshImportUiState.Preview(result, dups)
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) {
            uiState = SshImportUiState.Failed(cancelledMsg)
        } else {
            val text = runCatching {
                context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            }.getOrElse { e ->
                uiState = SshImportUiState.Failed(readFailedFmt.replace("%s", e.message ?: ""))
                null
            }
            when {
                text == null -> Unit
                text.isBlank() -> uiState = SshImportUiState.Failed(emptyMsg)
                else -> {
                    pasted = text
                    parseInput(text)
                }
            }
        }
    }

    fun launchPicker() {
        runCatching { picker.launch(arrayOf("*/*")) }.onFailure {
            uiState = SshImportUiState.Failed(unavailableMsg)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ssh_import_title)) },
        text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                when (val s = uiState) {
                    SshImportUiState.Idle -> {
                        Text(
                            stringResource(R.string.ssh_import_intro),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Spacer(Modifier.height(8.dp))
                        SshImportPickOrPaste(
                            pasted = pasted,
                            onPastedChange = { pasted = it },
                            onPick = ::launchPicker,
                        )
                    }
                    is SshImportUiState.Failed -> {
                        Text(s.message, color = MaterialTheme.colorScheme.error)
                        Spacer(Modifier.height(12.dp))
                        SshImportPickOrPaste(
                            pasted = pasted,
                            onPastedChange = { pasted = it },
                            onPick = ::launchPicker,
                        )
                    }
                    is SshImportUiState.Preview -> {
                        SshImportPreviewPane(
                            preview = s,
                            groups = groups,
                            onCommit = { selected, skipped, dest ->
                                uiState = SshImportUiState.Importing
                                onImport(
                                    selected,
                                    skipped,
                                    dest,
                                    { summary -> uiState = SshImportUiState.Done(summary) },
                                    { err -> uiState = SshImportUiState.Failed(err) },
                                )
                            },
                        )
                    }
                    SshImportUiState.Importing -> {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.height(20.dp))
                            Spacer(Modifier.fillMaxWidth(0.05f))
                            Text(stringResource(R.string.ssh_import_title))
                        }
                    }
                    is SshImportUiState.Done -> {
                        val msg = if (s.summary.createdGroupsCount > 0) {
                            stringResource(
                                R.string.ssh_import_done_with_groups,
                                s.summary.importedCount,
                                s.summary.createdGroupsCount,
                                s.summary.skippedCount,
                            )
                        } else {
                            stringResource(
                                R.string.ssh_import_done,
                                s.summary.importedCount,
                                s.summary.skippedCount,
                            )
                        }
                        Text(msg)
                    }
                }
            }
        },
        confirmButton = {
            when (uiState) {
                SshImportUiState.Idle,
                is SshImportUiState.Failed,
                -> TextButton(
                    onClick = { parseInput(pasted) },
                    enabled = pasted.isNotBlank(),
                ) { Text(stringResource(R.string.ssh_import_parse)) }
                is SshImportUiState.Done ->
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_done)) }
                else -> {}
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_close)) }
        },
    )
}

@Composable
private fun SshImportPickOrPaste(
    pasted: String,
    onPastedChange: (String) -> Unit,
    onPick: () -> Unit,
) {
    OutlinedButton(onClick = onPick, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.ssh_import_pick_file))
    }
    Spacer(Modifier.height(8.dp))
    OutlinedTextField(
        value = pasted,
        onValueChange = onPastedChange,
        label = { Text(stringResource(R.string.ssh_import_paste_label)) },
        minLines = 6,
        maxLines = 12,
        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        modifier = Modifier.fillMaxWidth(),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SshImportPreviewPane(
    preview: SshImportUiState.Preview,
    groups: List<ConnectionGroup>,
    onCommit: (
        selected: List<ImportedSshHost>,
        skippedCount: Int,
        destination: ConnectionsViewModel.DestinationGroupChoice,
    ) -> Unit,
) {
    val hosts = preview.parsed.hosts
    val hasFileGroups = remember(preview) { hosts.any { !it.groupName.isNullOrBlank() } }
    var skipDuplicates by remember(preview) { mutableStateOf(true) }
    val checked = remember(preview) {
        mutableStateMapOf<Int, Boolean>().apply {
            hosts.indices.forEach { idx -> put(idx, idx !in preview.duplicateIndices) }
        }
    }

    // Destination group mode: "FILE" (when file carries groups), "NONE", "NEW", or "GROUP:<id>".
    var groupMode by remember(preview, hasFileGroups) {
        mutableStateOf(if (hasFileGroups) "FILE" else "NONE")
    }
    var newGroupName by remember(preview) { mutableStateOf("") }
    var groupExpanded by remember { mutableStateOf(false) }

    val fromFileLabel = stringResource(R.string.ssh_import_group_from_file)
    val noneLabel = stringResource(R.string.ssh_import_group_none)
    val newGroupLabel = stringResource(R.string.ssh_import_group_new)

    val selectedGroupDisplay = when {
        groupMode == "FILE" -> fromFileLabel
        groupMode == "NONE" -> noneLabel
        groupMode == "NEW" -> newGroupLabel
        groupMode.startsWith("GROUP:") -> {
            val id = groupMode.removePrefix("GROUP:")
            groups.firstOrNull { it.id == id }?.label ?: noneLabel
        }
        else -> noneLabel
    }

    Column {
        ExposedDropdownMenuBox(
            expanded = groupExpanded,
            onExpandedChange = { groupExpanded = it },
        ) {
            OutlinedTextField(
                value = selectedGroupDisplay,
                onValueChange = {},
                readOnly = true,
                label = { Text(stringResource(R.string.ssh_import_dest_group)) },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(groupExpanded) },
                modifier = Modifier
                    .fillMaxWidth()
                    .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
            )
            ExposedDropdownMenu(
                expanded = groupExpanded,
                onDismissRequest = { groupExpanded = false },
            ) {
                if (hasFileGroups) {
                    DropdownMenuItem(
                        text = { Text(fromFileLabel) },
                        onClick = {
                            groupMode = "FILE"
                            groupExpanded = false
                        },
                    )
                }
                DropdownMenuItem(
                    text = { Text(noneLabel) },
                    onClick = {
                        groupMode = "NONE"
                        groupExpanded = false
                    },
                )
                groups.forEach { g ->
                    DropdownMenuItem(
                        text = { Text(g.label) },
                        onClick = {
                            groupMode = "GROUP:${g.id}"
                            groupExpanded = false
                        },
                    )
                }
                DropdownMenuItem(
                    text = { Text(newGroupLabel) },
                    onClick = {
                        groupMode = "NEW"
                        groupExpanded = false
                    },
                )
            }
        }

        if (groupMode == "NEW") {
            Spacer(Modifier.height(6.dp))
            OutlinedTextField(
                value = newGroupName,
                onValueChange = { newGroupName = it },
                label = { Text(stringResource(R.string.connections_group_name)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (preview.duplicateIndices.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    stringResource(R.string.ssh_import_skip_duplicates, preview.duplicateIndices.size),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Switch(
                    checked = skipDuplicates,
                    onCheckedChange = { skip ->
                        skipDuplicates = skip
                        preview.duplicateIndices.forEach { idx -> checked[idx] = !skip }
                    },
                )
            }
        }

        if (preview.parsed.skippedUnsupported > 0) {
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(R.string.ssh_import_skipped_unsupported, preview.parsed.skippedUnsupported),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(Modifier.height(8.dp))
        val alreadySavedLabel = stringResource(R.string.ssh_import_already_saved)
        hosts.forEachIndexed { idx, item ->
            val isDup = idx in preview.duplicateIndices
            val endpoint = buildString {
                if (item.username.isNotBlank()) {
                    append(item.username)
                    append('@')
                }
                append(item.host)
                if (item.port != 22) {
                    append(':')
                    append(item.port)
                }
            }
            val meta = buildList {
                add(endpoint)
                if (item.useMosh) add("Mosh")
                if (!item.groupName.isNullOrBlank() && groupMode == "FILE") add(item.groupName)
                if (isDup) add(alreadySavedLabel)
            }.joinToString(" · ")

            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Checkbox(
                    checked = checked[idx] == true,
                    onCheckedChange = { v -> checked[idx] = v },
                )
                Column(Modifier.padding(start = 4.dp)) {
                    Text(item.label, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        meta,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        val selected = hosts.filterIndexed { idx, _ -> checked[idx] == true }
        val skipped = (hosts.size - selected.size) + preview.parsed.skippedUnsupported
        val validNewGroup = groupMode != "NEW" || newGroupName.trim().isNotEmpty()
        val destination = when {
            groupMode == "FILE" -> ConnectionsViewModel.DestinationGroupChoice.FromFile
            groupMode == "NEW" -> ConnectionsViewModel.DestinationGroupChoice.NewGroup(newGroupName.trim())
            groupMode.startsWith("GROUP:") ->
                ConnectionsViewModel.DestinationGroupChoice.Existing(groupMode.removePrefix("GROUP:"))
            else -> ConnectionsViewModel.DestinationGroupChoice.None
        }

        Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
            TextButton(
                onClick = { onCommit(selected, skipped, destination) },
                enabled = selected.isNotEmpty() && validNewGroup,
            ) {
                Text(stringResource(R.string.ssh_import_select_count, selected.size))
            }
        }
    }
}
