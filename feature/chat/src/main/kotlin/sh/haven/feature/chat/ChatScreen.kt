package sh.haven.feature.chat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.widget.MediaController
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Cable
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Photo
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.File
import kotlinx.coroutines.launch
import sh.haven.core.data.agent.McpToolCategory
import sh.haven.core.data.db.entities.ChatMemory
import sh.haven.core.data.images.ChatImagePrep
import sh.haven.core.data.preferences.ChatHavenMcpConfig
import sh.haven.core.data.preferences.ChatHavenMcpMode
import sh.haven.core.openai.ChatVideo

/**
 * The chat surface for a CONNECTED OPENAI profile (Layer D). Reached by
 * tapping a CONNECTED OPENAI profile card; ephemeral by default, with an
 * opt-in save toggle in the top bar.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    pendingProfileId: String?,
    modifier: Modifier = Modifier,
    /** Switch to the Files tab — the FILES attach option arms the pick and jumps. */
    onOpenFilesTab: () -> Unit = {},
    viewModel: ChatViewModel = hiltViewModel(),
) {
    LaunchedEffect(pendingProfileId) {
        pendingProfileId?.let { viewModel.attach(it) }
    }
    val ui by viewModel.ui.collectAsState()
    val context = LocalContext.current

    // Attach key → bottom sheet → gallery picker / camera capture. Same
    // launcher shape as the terminal attach flow: TakePicture writes into a
    // FileProvider cache URI we control; PickVisualMedia returns a transient
    // picker URI consumed immediately by stageImage.
    var attachSheetVisible by remember { mutableStateOf(false) }
    var modelSheetVisible by remember { mutableStateOf(false) }
    var systemSheetVisible by remember { mutableStateOf(false) }
    var memoriesSheetVisible by remember { mutableStateOf(false) }
    var editingMemory by remember { mutableStateOf<ChatMemory?>(null) }
    var creatingNewMemory by remember { mutableStateOf(false) }
    var effortMenuExpanded by remember { mutableStateOf(false) }
    var historySheetVisible by remember { mutableStateOf(false) }
    var mcpSheetVisible by remember { mutableStateOf(false) }
    val memorySavedToast = stringResource(R.string.chat_memory_saved_toast)
    var cameraOutputUri by remember { mutableStateOf<Uri?>(null) }
    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicture(),
    ) { success ->
        val uri = cameraOutputUri
        cameraOutputUri = null
        if (success && uri != null) viewModel.stageImage(uri)
    }
    fun launchCameraCaptureNow() {
        val dir = File(context.cacheDir, "chat")
        dir.mkdirs()
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            File(dir, "chat_${System.currentTimeMillis()}.jpg"),
        )
        cameraOutputUri = uri
        try {
            cameraLauncher.launch(uri)
        } catch (_: android.content.ActivityNotFoundException) {
            cameraOutputUri = null
        } catch (_: SecurityException) {
            cameraOutputUri = null
        }
    }
    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) launchCameraCaptureNow()
    }
    val galleryLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null) viewModel.stageImage(uri)
    }
    fun launchAttach(option: ChatAttachOption) {
        when (option) {
            ChatAttachOption.GALLERY -> galleryLauncher.launch(
                androidx.activity.result.PickVisualMediaRequest(
                    ActivityResultContracts.PickVisualMedia.ImageOnly,
                ),
            )
            ChatAttachOption.CAMERA -> {
                val hasCameraPermission = androidx.core.content.ContextCompat.checkSelfPermission(
                    context,
                    android.Manifest.permission.CAMERA,
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                if (hasCameraPermission) {
                    launchCameraCaptureNow()
                } else {
                    cameraPermissionLauncher.launch(android.Manifest.permission.CAMERA)
                }
            }
            ChatAttachOption.FILES -> {
                // Arms the broker pick (stageRemoteImage) and jumps to the
                // Files tab; the pick banner there routes the file tap back.
                viewModel.stageRemoteImage()
                onOpenFilesTab()
            }
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            androidx.compose.material3.TopAppBar(
                title = { Text(ui.label.ifBlank { stringResource(R.string.chat_title) }) },
                actions = {
                    IconButton(
                        onClick = { viewModel.newConversation() },
                        enabled = ui.profileId != null,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Add,
                            contentDescription = stringResource(R.string.chat_new_session),
                        )
                    }
                    IconButton(
                        onClick = { systemSheetVisible = true },
                        enabled = ui.profileId != null,
                    ) {
                        val hasSystemPrompt = !ui.effectiveSystemPrompt.isNullOrBlank()
                        Icon(
                            imageVector = Icons.Filled.Tune,
                            contentDescription = stringResource(R.string.chat_system_prompt_title),
                            tint = if (hasSystemPrompt) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                        )
                    }
                    IconButton(
                        onClick = { memoriesSheetVisible = true },
                        enabled = ui.profileId != null,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Psychology,
                            contentDescription = stringResource(R.string.chat_memory_title),
                            tint = if (ui.memoryMode.isEnabled) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                        )
                    }
                    IconButton(
                        onClick = { mcpSheetVisible = true },
                        enabled = ui.profileId != null,
                    ) {
                        val hasEnabledMcp = ui.havenMcp.enabled || ui.mcpServers.any { it.enabled }
                        Icon(
                            imageVector = Icons.Filled.Cable,
                            contentDescription = stringResource(R.string.chat_mcp_title),
                            tint = if (hasEnabledMcp) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                        )
                    }
                    IconButton(
                        onClick = { historySheetVisible = true },
                        enabled = ui.profileId != null,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.History,
                            contentDescription = stringResource(R.string.chat_history_title),
                        )
                    }
                    IconButton(
                        onClick = { viewModel.toggleSave() },
                        enabled = ui.profileId != null,
                    ) {
                        Icon(
                            imageVector = if (ui.saveEnabled) Icons.Filled.Bookmark else Icons.Filled.BookmarkBorder,
                            contentDescription = stringResource(
                                if (ui.saveEnabled) R.string.chat_stop_saving else R.string.chat_save_conversation,
                            ),
                        )
                    }
                },
            )
        },
    ) { padding ->
        if (ui.profileId == null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center,
            ) {
                Text(stringResource(R.string.chat_no_connection))
            }
            return@Scaffold
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            ModelSelector(
                selected = ui.selectedModel,
                showFlavours = ui.showFlavours,
                showEffortSelector = ui.showEffortSelector,
                supportedEfforts = ui.supportedReasoningEfforts.ifEmpty { ChatReasoningEfforts.STANDARD_EFFORTS },
                defaultEffort = ui.defaultReasoningEffort,
                selectedEffort = ui.reasoningEffort,
                effortMenuExpanded = effortMenuExpanded,
                onEffortMenuExpandedChange = { effortMenuExpanded = it },
                onSelectEffort = { eff ->
                    viewModel.setReasoningEffort(eff)
                    effortMenuExpanded = false
                },
                onOpenPicker = { modelSheetVisible = true },
                onToggleFlavour = viewModel::toggleModelFlavour,
            )
            ui.error?.let { error ->
                TextButton(
                    onClick = { viewModel.clearError() },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
                ) {
                    Text(
                        stringResource(R.string.chat_error_dismiss, error),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            MessageList(
                messages = ui.messages,
                onOpenMemories = { memoriesSheetVisible = true },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            )
            ui.activeToolCallSummary?.let { toolSummary ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    Text(
                        text = stringResource(R.string.chat_mcp_calling_tool, toolSummary),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Composer(
                streaming = ui.streaming,
                staged = ui.staged,
                onStage = { attachSheetVisible = true },
                onPasteImage = viewModel::stageImage,
                onRemoveStaged = viewModel::removeStaged,
                onSend = viewModel::send,
                onStop = viewModel::stopStreaming,
                onSlashCommand = { cmd ->
                    when (cmd) {
                        ChatSlashCommands.ParsedSlashCommand.NewSession,
                        ChatSlashCommands.ParsedSlashCommand.ClearTranscript,
                        -> viewModel.newConversation()
                        ChatSlashCommands.ParsedSlashCommand.ToggleSave -> viewModel.toggleSave()
                        ChatSlashCommands.ParsedSlashCommand.OpenHistory -> historySheetVisible = true
                        ChatSlashCommands.ParsedSlashCommand.OpenMcpServers -> mcpSheetVisible = true
                        is ChatSlashCommands.ParsedSlashCommand.ConfigureHavenMcp ->
                            viewModel.handleHavenMcpSlash(cmd.action)
                        is ChatSlashCommands.ParsedSlashCommand.ConfigureMemory -> {
                            when (cmd.action) {
                                ChatSlashCommands.MemorySlashAction.OPEN_SHEET -> memoriesSheetVisible = true
                                ChatSlashCommands.MemorySlashAction.MODE_AUTO ->
                                    viewModel.setMemoryMode(ChatMemoryMode.AUTO_NOTICE)
                                ChatSlashCommands.MemorySlashAction.MODE_ASK ->
                                    viewModel.setMemoryMode(ChatMemoryMode.ASK)
                                ChatSlashCommands.MemorySlashAction.MODE_READ_ONLY ->
                                    viewModel.setMemoryMode(ChatMemoryMode.READ_ONLY)
                                ChatSlashCommands.MemorySlashAction.MODE_OFF ->
                                    viewModel.setMemoryMode(ChatMemoryMode.OFF)
                                ChatSlashCommands.MemorySlashAction.LOCK_NOW ->
                                    viewModel.lockMemoryVaultNow()
                            }
                        }
                        is ChatSlashCommands.ParsedSlashCommand.QuickRemember -> {
                            viewModel.quickRemember(cmd.note)
                            Toast.makeText(context, memorySavedToast, Toast.LENGTH_SHORT).show()
                        }
                        is ChatSlashCommands.ParsedSlashCommand.SelectModel -> {
                            val arg = cmd.modelOrFlavour
                            when {
                                arg.isNullOrBlank() -> modelSheetVisible = true
                                arg.startsWith(":") -> viewModel.toggleModelFlavour(arg)
                                else -> viewModel.selectModel(arg)
                            }
                        }
                        is ChatSlashCommands.ParsedSlashCommand.SystemPrompt -> {
                            val arg = cmd.argument
                            val preset = ChatSystemPresets.resolvePresetSlashArg(arg)
                            when {
                                arg == null -> systemSheetVisible = true
                                preset != null -> viewModel.setSessionSystemPrompt(preset)
                                arg.equals("clear", ignoreCase = true) ||
                                    arg.equals("off", ignoreCase = true) ||
                                    arg.equals("none", ignoreCase = true) -> viewModel.setSessionSystemPrompt("")
                                arg.equals("reset", ignoreCase = true) ||
                                    arg.equals("default", ignoreCase = true) -> viewModel.resetSessionSystemPrompt()
                                else -> viewModel.setSessionSystemPrompt(arg)
                            }
                        }
                        is ChatSlashCommands.ParsedSlashCommand.SetEffort -> {
                            val eff = cmd.effort
                            if (eff == null) {
                                effortMenuExpanded = true
                            } else {
                                viewModel.setReasoningEffort(eff)
                            }
                        }
                    }
                },
            )
        }
    }

    if (attachSheetVisible) {
        ChatAttachSheet(
            onDismiss = { attachSheetVisible = false },
            onSelect = { option ->
                attachSheetVisible = false
                launchAttach(option)
            },
        )
    }

    if (modelSheetVisible) {
        ModelPickerSheet(
            models = ui.models,
            selected = ui.selectedModel,
            showFlavours = ui.showFlavours,
            onDismiss = { modelSheetVisible = false },
            onSelect = { modelId ->
                viewModel.selectModel(modelId)
                modelSheetVisible = false
            },
            onToggleFlavour = viewModel::toggleModelFlavour,
        )
    }

    if (historySheetVisible) {
        ChatHistorySheet(
            conversations = ui.savedConversations,
            activeConversationId = ui.activeConversationId,
            onDismiss = { historySheetVisible = false },
            onSelectConversation = { id ->
                viewModel.loadConversation(id)
                historySheetVisible = false
            },
            onDeleteConversation = viewModel::deleteSavedConversation,
            onNewConversation = {
                viewModel.newConversation()
                historySheetVisible = false
            },
        )
    }

    if (mcpSheetVisible) {
        McpServersSheet(
            havenMcp = ui.havenMcp,
            havenMcpEndpointUrl = ui.havenMcpEndpointUrl,
            havenMcpRunning = ui.havenMcpRunning,
            onToggleHavenMcp = viewModel::setHavenMcpEnabled,
            onSelectHavenMcpMode = { mode -> viewModel.setHavenMcpMode(mode) },
            onToggleHavenMcpCategory = viewModel::toggleHavenMcpCategory,
            servers = ui.mcpServers,
            onDismiss = { mcpSheetVisible = false },
            onAddServer = viewModel::addMcpServer,
            onToggleServer = viewModel::toggleMcpServer,
            onRemoveServer = viewModel::removeMcpServer,
        )
    }

    if (systemSheetVisible) {
        SystemPromptSheet(
            initialText = ui.effectiveSystemPrompt.orEmpty(),
            hasSessionOverride = ui.hasSessionSystemOverride,
            hasProfileDefault = !ui.profileSystemPrompt.isNullOrBlank(),
            onDismiss = { systemSheetVisible = false },
            onApplySession = { text ->
                viewModel.setSessionSystemPrompt(text)
                systemSheetVisible = false
            },
            onSaveProfileDefault = { text ->
                viewModel.saveProfileSystemPrompt(text)
                systemSheetVisible = false
            },
            onResetDefault = {
                viewModel.resetSessionSystemPrompt()
                systemSheetVisible = false
            },
        )
    }

    if (memoriesSheetVisible) {
        ChatMemoriesSheet(
            profileLabel = ui.label,
            memoryMode = ui.memoryMode,
            biometricLock = ui.memoryBiometricLock,
            unlocked = ui.memoryUnlocked,
            memories = ui.memories,
            onDismiss = { memoriesSheetVisible = false },
            onSelectMode = viewModel::setMemoryMode,
            onToggleBiometricLock = viewModel::setMemoryBiometricLock,
            onUnlock = viewModel::unlockMemoryVault,
            onLockNow = viewModel::lockMemoryVaultNow,
            onNewMemory = {
                editingMemory = null
                creatingNewMemory = true
            },
            onEditMemory = { mem ->
                editingMemory = mem
                creatingNewMemory = false
            },
            onTogglePin = viewModel::toggleMemoryPinned,
            onDeleteMemory = viewModel::deleteUserMemory,
        )
    }

    if (creatingNewMemory || editingMemory != null) {
        MemoryEditDialog(
            initial = editingMemory,
            onDismiss = {
                creatingNewMemory = false
                editingMemory = null
            },
            onSave = { existingId, title, shelf, hook, body, pinned ->
                viewModel.saveUserMemory(
                    existingId = existingId,
                    title = title,
                    shelf = shelf,
                    hook = hook,
                    body = body,
                    pinned = pinned,
                )
                creatingNewMemory = false
                editingMemory = null
            },
        )
    }

    ui.pendingMemoryApproval?.let { approval ->
        MemoryApprovalDialog(
            approval = approval,
            onApprove = { viewModel.resolvePendingMemoryApproval(true) },
            onDeny = { viewModel.resolvePendingMemoryApproval(false) },
        )
    }
}

@Composable
private fun ModelSelector(
    selected: String?,
    showFlavours: Boolean,
    showEffortSelector: Boolean,
    supportedEfforts: List<String>,
    defaultEffort: String?,
    selectedEffort: String?,
    effortMenuExpanded: Boolean,
    onEffortMenuExpandedChange: (Boolean) -> Unit,
    onSelectEffort: (String?) -> Unit,
    onOpenPicker: () -> Unit,
    onToggleFlavour: (String) -> Unit,
) {
    val activeFlavour = ChatModelFlavours.activeFlavour(selected)
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp),
        ) {
            TextButton(onClick = onOpenPicker) {
                Text(selected ?: stringResource(R.string.chat_no_model))
                Icon(Icons.Filled.ArrowDropDown, contentDescription = null)
            }
            if (showEffortSelector && !selected.isNullOrBlank()) {
                Box {
                    val displayedEffort = selectedEffort ?: defaultEffort ?: stringResource(R.string.chat_effort_default)
                    FilterChip(
                        selected = selectedEffort != null,
                        onClick = { onEffortMenuExpandedChange(true) },
                        label = { Text(stringResource(R.string.chat_effort_label, displayedEffort)) },
                        trailingIcon = { Icon(Icons.Filled.ArrowDropDown, contentDescription = null) },
                    )
                    DropdownMenu(
                        expanded = effortMenuExpanded,
                        onDismissRequest = { onEffortMenuExpandedChange(false) },
                    ) {
                        val defaultText = if (!defaultEffort.isNullOrBlank()) {
                            stringResource(R.string.chat_effort_default_named, defaultEffort)
                        } else {
                            stringResource(R.string.chat_effort_default)
                        }
                        DropdownMenuItem(
                            text = { Text(defaultText) },
                            onClick = { onSelectEffort(null) },
                        )
                        supportedEfforts.forEach { eff ->
                            DropdownMenuItem(
                                text = { Text(eff) },
                                onClick = { onSelectEffort(eff) },
                            )
                        }
                    }
                }
            }
            if (showFlavours && !selected.isNullOrBlank()) {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    items(ChatModelFlavours.FLAVOUR_SUFFIXES) { suffix ->
                        FilterChip(
                            selected = activeFlavour == suffix,
                            onClick = { onToggleFlavour(suffix) },
                            label = { Text(suffix) },
                        )
                    }
                }
            }
        }
    }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun ModelPickerSheet(
    models: List<sh.haven.core.openai.ModelInfo>,
    selected: String?,
    showFlavours: Boolean,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit,
    onToggleFlavour: (String) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val filtered = remember(models, query) { ChatModelFlavours.filterModels(models, query) }
    val activeFlavour = ChatModelFlavours.activeFlavour(selected)
    val trimmedQuery = query.trim()
    val exactMatch = remember(models, trimmedQuery) {
        trimmedQuery.isNotEmpty() && models.any { it.id.equals(trimmedQuery, ignoreCase = true) }
    }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text(stringResource(R.string.chat_search_models)) },
                singleLine = true,
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }) {
                            Icon(Icons.Filled.Close, contentDescription = null)
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            if (showFlavours) {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(ChatModelFlavours.FLAVOUR_SUFFIXES) { suffix ->
                        FilterChip(
                            selected = activeFlavour == suffix,
                            onClick = { onToggleFlavour(suffix) },
                            label = { Text(suffix) },
                        )
                    }
                }
            }
            if (trimmedQuery.isNotEmpty() && !exactMatch) {
                ListItem(
                    headlineContent = {
                        Text(stringResource(R.string.chat_use_custom_model, trimmedQuery))
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSelect(trimmedQuery) },
                )
                HorizontalDivider()
            }
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp),
            ) {
                items(filtered, key = { it.id }) { model ->
                    val candidateId = if (activeFlavour != null && ChatModelFlavours.activeFlavour(model.id) == null) {
                        model.id + activeFlavour
                    } else {
                        model.id
                    }
                    ListItem(
                        headlineContent = { Text(model.id) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(candidateId) },
                    )
                }
            }
        }
    }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun ChatHistorySheet(
    conversations: List<sh.haven.core.data.db.entities.ChatConversation>,
    activeConversationId: String?,
    onDismiss: () -> Unit,
    onSelectConversation: (String) -> Unit,
    onDeleteConversation: (String) -> Unit,
    onNewConversation: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.chat_history_title),
                    style = MaterialTheme.typography.titleMedium,
                )
                TextButton(onClick = onNewConversation) {
                    Icon(Icons.Filled.Add, contentDescription = null)
                    Text(stringResource(R.string.chat_new_session))
                }
            }
            if (conversations.isEmpty()) {
                Text(
                    text = stringResource(R.string.chat_history_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 16.dp),
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp),
                ) {
                    items(conversations, key = { it.id }) { conv ->
                        val isCurrent = conv.id == activeConversationId
                        ListItem(
                            headlineContent = {
                                Text(
                                    text = conv.title.ifBlank { stringResource(R.string.chat_title) },
                                    color = if (isCurrent) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                )
                            },
                            trailingContent = {
                                IconButton(onClick = { onDeleteConversation(conv.id) }) {
                                    Icon(
                                        Icons.Filled.Delete,
                                        contentDescription = stringResource(R.string.chat_delete_conversation),
                                    )
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelectConversation(conv.id) },
                        )
                    }
                }
            }
        }
    }
}

@OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    ExperimentalLayoutApi::class,
)
@Composable
private fun McpServersSheet(
    havenMcp: ChatHavenMcpConfig,
    havenMcpEndpointUrl: String?,
    havenMcpRunning: Boolean,
    onToggleHavenMcp: (Boolean) -> Unit,
    onSelectHavenMcpMode: (ChatHavenMcpMode) -> Unit,
    onToggleHavenMcpCategory: (McpToolCategory) -> Unit,
    servers: List<sh.haven.core.data.preferences.ChatMcpServerConfig>,
    onDismiss: () -> Unit,
    onAddServer: (name: String, url: String, bearerToken: String?) -> Unit,
    onToggleServer: (id: String, enabled: Boolean) -> Unit,
    onRemoveServer: (id: String) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.chat_mcp_title),
                style = MaterialTheme.typography.titleMedium,
            )

            // Built-in one-tap Haven MCP card (auto-starts local MCP endpoint + pairs haven-chat).
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Switch(
                        checked = havenMcp.enabled,
                        onCheckedChange = onToggleHavenMcp,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.chat_mcp_haven_title),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        val activeUrl = havenMcpEndpointUrl?.takeIf { it.isNotBlank() }
                            ?: ChatHavenMcpConfig.DEFAULT_LOCAL_URL
                        Text(
                            text = if (havenMcp.enabled || havenMcpRunning) {
                                stringResource(R.string.chat_mcp_haven_subtitle_active, activeUrl)
                            } else {
                                stringResource(R.string.chat_mcp_haven_subtitle_off)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                if (havenMcp.enabled) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        FilterChip(
                            selected = havenMcp.mode == ChatHavenMcpMode.CATEGORIES,
                            onClick = { onSelectHavenMcpMode(ChatHavenMcpMode.CATEGORIES) },
                            label = { Text(stringResource(R.string.chat_mcp_haven_mode_categories)) },
                        )
                        FilterChip(
                            selected = havenMcp.mode == ChatHavenMcpMode.LAZY,
                            onClick = { onSelectHavenMcpMode(ChatHavenMcpMode.LAZY) },
                            label = { Text(stringResource(R.string.chat_mcp_haven_mode_lazy)) },
                        )
                    }

                    if (havenMcp.mode == ChatHavenMcpMode.CATEGORIES) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            ChatHavenMcpConfig.SELECTABLE_CATEGORIES.forEach { cat ->
                                FilterChip(
                                    selected = cat in havenMcp.categories,
                                    onClick = { onToggleHavenMcpCategory(cat) },
                                    label = { Text(stringResource(havenCategoryLabelRes(cat))) },
                                )
                            }
                        }
                        Text(
                            text = stringResource(R.string.chat_mcp_haven_hint_categories),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Text(
                            text = stringResource(R.string.chat_mcp_haven_hint_lazy),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            HorizontalDivider()

            Text(
                text = stringResource(R.string.chat_mcp_external_title),
                style = MaterialTheme.typography.titleSmall,
            )
            if (servers.isEmpty()) {
                Text(
                    text = stringResource(R.string.chat_mcp_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            } else {
                Column(modifier = Modifier.fillMaxWidth()) {
                    servers.forEach { srv ->
                        ListItem(
                            headlineContent = { Text(srv.name) },
                            supportingContent = { Text(srv.url) },
                            leadingContent = {
                                Switch(
                                    checked = srv.enabled,
                                    onCheckedChange = { checked -> onToggleServer(srv.id, checked) },
                                )
                            },
                            trailingContent = {
                                IconButton(onClick = { onRemoveServer(srv.id) }) {
                                    Icon(
                                        Icons.Filled.Delete,
                                        contentDescription = stringResource(R.string.chat_mcp_remove),
                                    )
                                }
                            },
                        )
                    }
                }
            }
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                placeholder = { Text(stringResource(R.string.chat_mcp_name_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                placeholder = { Text(stringResource(R.string.chat_mcp_url_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            sh.haven.core.ui.PasswordField(
                value = token,
                onValueChange = { token = it },
                placeholder = stringResource(R.string.chat_mcp_token_hint),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(
                    onClick = {
                        onAddServer(name, url, token)
                        name = ""
                        url = ""
                        token = ""
                    },
                    enabled = url.isNotBlank(),
                ) {
                    Icon(Icons.Filled.Add, contentDescription = null)
                    Text(stringResource(R.string.chat_mcp_add))
                }
            }
        }
    }
}

private fun havenCategoryLabelRes(category: McpToolCategory): Int = when (category) {
    McpToolCategory.TERMINAL -> R.string.chat_mcp_cat_terminal
    McpToolCategory.CONNECTIONS -> R.string.chat_mcp_cat_connections
    McpToolCategory.FILES -> R.string.chat_mcp_cat_files
    McpToolCategory.DESKTOP -> R.string.chat_mcp_cat_desktop
    McpToolCategory.GUEST -> R.string.chat_mcp_cat_guest
    McpToolCategory.USB -> R.string.chat_mcp_cat_usb
    McpToolCategory.KEYS -> R.string.chat_mcp_cat_keys
    McpToolCategory.MAIL -> R.string.chat_mcp_cat_mail
    McpToolCategory.RCLONE -> R.string.chat_mcp_cat_rclone
    McpToolCategory.SENSES -> R.string.chat_mcp_cat_senses
    McpToolCategory.AGENT -> R.string.chat_mcp_cat_agent
    McpToolCategory.OTHER -> R.string.chat_mcp_cat_other
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun SystemPromptSheet(
    initialText: String,
    hasSessionOverride: Boolean,
    hasProfileDefault: Boolean,
    onDismiss: () -> Unit,
    onApplySession: (String) -> Unit,
    onSaveProfileDefault: (String) -> Unit,
    onResetDefault: () -> Unit,
) {
    var draft by remember(initialText) { mutableStateOf(initialText) }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.chat_system_prompt_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AssistChip(
                    onClick = { draft = ChatSystemPresets.VIDEO_DIRECTOR_PROMPT },
                    label = { Text(stringResource(R.string.chat_system_preset_video_director)) },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Filled.Movie,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                )
            }
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                placeholder = { Text(stringResource(R.string.chat_system_prompt_hint)) },
                minLines = 3,
                maxLines = 8,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (draft.isNotEmpty()) {
                        TextButton(onClick = { draft = "" }) {
                            Text(stringResource(R.string.chat_system_prompt_clear))
                        }
                    }
                    if (hasSessionOverride && hasProfileDefault) {
                        TextButton(onClick = onResetDefault) {
                            Text(stringResource(R.string.chat_system_prompt_reset_default))
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { onSaveProfileDefault(draft) }) {
                        Text(stringResource(R.string.chat_system_prompt_save_default))
                    }
                    TextButton(onClick = { onApplySession(draft) }) {
                        Text(stringResource(R.string.chat_system_prompt_apply_session))
                    }
                }
            }
        }
    }
}

@OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    ExperimentalLayoutApi::class,
)
@Composable
private fun ChatMemoriesSheet(
    profileLabel: String,
    memoryMode: ChatMemoryMode,
    biometricLock: Boolean,
    unlocked: Boolean,
    memories: List<ChatMemory>,
    onDismiss: () -> Unit,
    onSelectMode: (ChatMemoryMode) -> Unit,
    onToggleBiometricLock: (Boolean) -> Unit,
    onUnlock: () -> Unit,
    onLockNow: () -> Unit,
    onNewMemory: () -> Unit,
    onEditMemory: (ChatMemory) -> Unit,
    onTogglePin: (ChatMemory) -> Unit,
    onDeleteMemory: (String) -> Unit,
) {
    var selectedShelf by remember { mutableStateOf<ChatMemoryShelf?>(null) }
    var searchQuery by remember { mutableStateOf("") }

    val filtered = remember(memories, selectedShelf, searchQuery) {
        val q = searchQuery.trim().lowercase()
        memories.filter { m ->
            val shelfOk = selectedShelf == null || ChatMemoryShelf.fromRaw(m.shelf) == selectedShelf
            val queryOk = q.isEmpty() ||
                m.title.lowercase().contains(q) ||
                m.hook.lowercase().contains(q) ||
                m.body.lowercase().contains(q) ||
                m.memoryKey.lowercase().contains(q)
            shelfOk && queryOk
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.chat_memory_title),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = stringResource(
                            R.string.chat_memory_vault_subtitle,
                            profileLabel.ifBlank { stringResource(R.string.chat_title) },
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (unlocked) {
                    TextButton(onClick = onNewMemory) {
                        Icon(Icons.Filled.Add, contentDescription = null)
                        Text(stringResource(R.string.chat_memory_add))
                    }
                }
            }

            // Write/recall policy selector
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                listOf(
                    ChatMemoryMode.OFF to R.string.chat_memory_mode_off,
                    ChatMemoryMode.AUTO_NOTICE to R.string.chat_memory_mode_auto,
                    ChatMemoryMode.ASK to R.string.chat_memory_mode_ask,
                    ChatMemoryMode.READ_ONLY to R.string.chat_memory_mode_readonly,
                ).forEach { (mode, labelRes) ->
                    FilterChip(
                        selected = memoryMode == mode,
                        onClick = { onSelectMode(mode) },
                        label = { Text(stringResource(labelRes)) },
                    )
                }
            }

            // Biometric lock row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Switch(
                    checked = biometricLock,
                    onCheckedChange = onToggleBiometricLock,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.chat_memory_biometric_title),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = stringResource(R.string.chat_memory_biometric_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (biometricLock && unlocked) {
                    IconButton(onClick = onLockNow) {
                        Icon(
                            Icons.Filled.Lock,
                            contentDescription = stringResource(R.string.chat_memory_lock_now),
                        )
                    }
                }
            }

            HorizontalDivider()

            if (biometricLock && !unlocked) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        Icons.Filled.Lock,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(32.dp),
                    )
                    Text(
                        text = stringResource(R.string.chat_memory_locked_body),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(onClick = onUnlock) {
                        Icon(Icons.Filled.LockOpen, contentDescription = null)
                        Text(stringResource(R.string.chat_memory_unlock))
                    }
                }
            } else {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    item {
                        FilterChip(
                            selected = selectedShelf == null,
                            onClick = { selectedShelf = null },
                            label = { Text(stringResource(R.string.chat_memory_shelf_all)) },
                        )
                    }
                    items(ChatMemoryShelf.entries) { shelf ->
                        FilterChip(
                            selected = selectedShelf == shelf,
                            onClick = { selectedShelf = if (selectedShelf == shelf) null else shelf },
                            label = { Text(stringResource(memoryShelfLabelRes(shelf))) },
                        )
                    }
                }

                if (memories.size > 3) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = { Text(stringResource(R.string.chat_memory_search_hint)) },
                        singleLine = true,
                        trailingIcon = {
                            if (searchQuery.isNotEmpty()) {
                                IconButton(onClick = { searchQuery = "" }) {
                                    Icon(Icons.Filled.Close, contentDescription = null)
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (filtered.isEmpty()) {
                    Text(
                        text = stringResource(R.string.chat_memory_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 12.dp),
                    )
                } else {
                    filtered.forEach { mem ->
                        val shelf = ChatMemoryShelf.fromRaw(mem.shelf)
                        ListItem(
                            headlineContent = {
                                Text(mem.title)
                            },
                            overlineContent = {
                                Text(stringResource(memoryShelfLabelRes(shelf)))
                            },
                            supportingContent = {
                                Text(mem.hook.ifBlank { mem.body.take(140) })
                            },
                            trailingContent = {
                                Row {
                                    IconButton(onClick = { onTogglePin(mem) }) {
                                        Icon(
                                            imageVector = Icons.Filled.PushPin,
                                            contentDescription = stringResource(
                                                if (mem.pinned) R.string.chat_memory_unpin else R.string.chat_memory_pin,
                                            ),
                                            tint = if (mem.pinned) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                                            },
                                        )
                                    }
                                    IconButton(onClick = { onDeleteMemory(mem.id) }) {
                                        Icon(
                                            imageVector = Icons.Filled.Delete,
                                            contentDescription = stringResource(R.string.chat_memory_delete),
                                        )
                                    }
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { onEditMemory(mem) },
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MemoryEditDialog(
    initial: ChatMemory?,
    onDismiss: () -> Unit,
    onSave: (
        existingId: String?,
        title: String,
        shelf: ChatMemoryShelf,
        hook: String,
        body: String,
        pinned: Boolean,
    ) -> Unit,
) {
    var title by remember(initial?.id) { mutableStateOf(initial?.title.orEmpty()) }
    var shelf by remember(initial?.id) {
        mutableStateOf(initial?.shelf?.let(ChatMemoryShelf::fromRaw) ?: ChatMemoryShelf.PERSONAL)
    }
    var hook by remember(initial?.id) { mutableStateOf(initial?.hook.orEmpty()) }
    var body by remember(initial?.id) { mutableStateOf(initial?.body.orEmpty()) }
    var pinned by remember(initial?.id) { mutableStateOf(initial?.pinned ?: false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    if (initial == null) R.string.chat_memory_add else R.string.chat_memory_edit,
                ),
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    placeholder = { Text(stringResource(R.string.chat_memory_title_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    ChatMemoryShelf.entries.forEach { s ->
                        FilterChip(
                            selected = shelf == s,
                            onClick = { shelf = s },
                            label = { Text(stringResource(memoryShelfLabelRes(s))) },
                        )
                    }
                }
                OutlinedTextField(
                    value = hook,
                    onValueChange = { hook = it.take(ChatPersonalMemory.MAX_HOOK_CHARS) },
                    placeholder = { Text(stringResource(R.string.chat_memory_hook_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = body,
                    onValueChange = { body = it },
                    placeholder = { Text(stringResource(R.string.chat_memory_body_hint)) },
                    minLines = 3,
                    maxLines = 7,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Switch(checked = pinned, onCheckedChange = { pinned = it })
                    Text(
                        text = stringResource(R.string.chat_memory_pin_always),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(initial?.id, title, shelf, hook, body, pinned) },
                enabled = title.isNotBlank(),
            ) {
                Text(stringResource(R.string.chat_memory_save_action))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.chat_memory_cancel_action))
            }
        },
    )
}

@Composable
private fun MemoryApprovalDialog(
    approval: PendingMemoryApproval,
    onApprove: () -> Unit,
    onDeny: () -> Unit,
) {
    val headingRes = when {
        approval.isDelete -> R.string.chat_memory_approve_delete_title
        approval.isUpdate -> R.string.chat_memory_approve_update_title
        else -> R.string.chat_memory_approve_save_title
    }
    AlertDialog(
        onDismissRequest = onDeny,
        title = { Text(stringResource(headingRes)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = approval.title,
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    text = "${approval.memoryKey} · ${stringResource(memoryShelfLabelRes(approval.shelf))}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (approval.hook.isNotBlank()) {
                    Text(
                        text = approval.hook,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (approval.body.isNotBlank()) {
                    HorizontalDivider()
                    Text(
                        text = approval.body,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onApprove) {
                Text(stringResource(R.string.chat_memory_approve_allow))
            }
        },
        dismissButton = {
            TextButton(onClick = onDeny) {
                Text(stringResource(R.string.chat_memory_approve_deny))
            }
        },
    )
}

private fun memoryShelfLabelRes(shelf: ChatMemoryShelf): Int = when (shelf) {
    ChatMemoryShelf.PERSONAL -> R.string.chat_memory_shelf_personal
    ChatMemoryShelf.RELATIONSHIP -> R.string.chat_memory_shelf_relationship
    ChatMemoryShelf.PREFERENCE -> R.string.chat_memory_shelf_preference
    ChatMemoryShelf.CONTEXT -> R.string.chat_memory_shelf_context
    ChatMemoryShelf.REFERENCE -> R.string.chat_memory_shelf_reference
}

@Composable
private fun MessageList(
    messages: List<ChatUiMessage>,
    onOpenMemories: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val copiedText = stringResource(R.string.chat_copied_text)
    val listState = rememberLazyListState()
    LaunchedEffect(
        messages.size,
        messages.lastOrNull()?.text?.length,
        messages.lastOrNull()?.reasoning?.length,
    ) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }
    // One-tap copy lives on the newest finished assistant reply only; while a
    // reply streams its message is pending, so the affordance waits it out.
    val lastAssistantId = messages
        .lastOrNull { it.role == "assistant" && !it.pending && it.text.isNotBlank() }
        ?.id
    LazyColumn(
        state = listState,
        modifier = modifier,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(messages, key = { it.id }) { message ->
            MessageBubble(
                message = message,
                isLastCompletedAssistant = message.id == lastAssistantId,
                onOpenMemories = onOpenMemories,
                onCopyLastReply = if (message.id == lastAssistantId) {
                    {
                        clipboard?.setText(AnnotatedString(message.text))
                        Toast.makeText(context, copiedText, Toast.LENGTH_SHORT).show()
                    }
                } else {
                    null
                },
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MessageBubble(
    message: ChatUiMessage,
    isLastCompletedAssistant: Boolean = false,
    onOpenMemories: () -> Unit = {},
    onCopyLastReply: (() -> Unit)? = null,
) {
    val isUser = message.role == "user"
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var showMenu by remember { mutableStateOf(false) }
    val copiedText = stringResource(R.string.chat_copied_text)
    val copiedImage = stringResource(R.string.chat_copied_image)
    val copyImageFailed = stringResource(R.string.chat_copy_image_failed)
    val copyImageLabel = stringResource(R.string.chat_copy_image)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
    ) {
        Column(
            modifier = Modifier
                .clip(
                    RoundedCornerShape(
                        topStart = 12.dp,
                        topEnd = 12.dp,
                        bottomStart = if (isUser) 12.dp else 4.dp,
                        bottomEnd = if (isUser) 4.dp else 12.dp,
                    ),
                )
                .background(
                    if (isUser) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                )
                .combinedClickable(onClick = {}, onLongClick = { showMenu = true })
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            if (message.reasoning.isNotEmpty()) {
                var thinkingExpanded by remember(message.id) { mutableStateOf(false) }
                val activelyThinking = message.pending &&
                    message.text.isEmpty() &&
                    message.images.isEmpty() &&
                    message.videos.isEmpty()
                val showReasoningBody = thinkingExpanded || activelyThinking
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            bottom = if (
                                message.text.isNotEmpty() ||
                                message.images.isNotEmpty() ||
                                message.videos.isNotEmpty()
                            ) {
                                6.dp
                            } else {
                                0.dp
                            },
                        )
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.55f))
                        .clickable { thinkingExpanded = !thinkingExpanded }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (activelyThinking) {
                            CircularProgressIndicator(modifier = Modifier.size(12.dp), strokeWidth = 1.8.dp)
                        } else {
                            Icon(
                                imageVector = if (showReasoningBody) {
                                    Icons.Filled.KeyboardArrowDown
                                } else {
                                    Icons.Filled.KeyboardArrowRight
                                },
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                        Text(
                            text = stringResource(
                                if (activelyThinking) R.string.chat_thinking_active else R.string.chat_thinking_done,
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (showReasoningBody) {
                        Text(
                            text = message.reasoning,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
            }
            message.images.forEach { img ->
                // Small hand-decoded preview (no image loader dependency);
                // keyed on message id + payload hash so dynamically appended MCP tool images decode cleanly.
                val previewMaxDim = if (isUser) 256 else 768
                val preview = remember(message.id, img.base64.hashCode(), previewMaxDim) {
                    ChatImagePrep.decodePreview(img.base64, maxDim = previewMaxDim)?.asImageBitmap()
                }
                preview?.let {
                    Image(
                        bitmap = it,
                        contentDescription = stringResource(R.string.chat_image),
                        contentScale = if (isUser) ContentScale.FillWidth else ContentScale.Fit,
                        modifier = Modifier
                            .padding(bottom = if (message.text.isNotEmpty() || message.videos.isNotEmpty()) 6.dp else 0.dp)
                            .fillMaxWidth(if (isUser) 0.8f else 0.95f)
                            .heightIn(max = if (isUser) 220.dp else 460.dp)
                            .clip(RoundedCornerShape(8.dp)),
                    )
                }
            }
            message.videos.forEachIndexed { idx, vid ->
                InlineChatVideoCard(
                    messageId = message.id,
                    index = idx,
                    video = vid,
                    modifier = Modifier.padding(bottom = if (message.text.isNotEmpty()) 6.dp else 0.dp),
                )
            }
            if (message.pending &&
                message.text.isEmpty() &&
                message.reasoning.isEmpty() &&
                message.images.isEmpty() &&
                message.videos.isEmpty()
            ) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp))
            } else if (message.text.isNotEmpty()) {
                Text(message.text)
            }
            message.toolBudgetExhaustedRounds?.let { usedRounds ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier
                        .padding(top = 6.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.tertiaryContainer)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Warning,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = stringResource(R.string.chat_tool_budget_exhausted, usedRounds, usedRounds),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                    )
                }
            }
            if (message.memoryNotices.isNotEmpty()) {
                Column(
                    modifier = Modifier.padding(top = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    message.memoryNotices.forEach { notice ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f))
                                .clickable { onOpenMemories() }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Psychology,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(14.dp),
                            )
                            Text(
                                text = notice,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
            if (isLastCompletedAssistant) {
                IconButton(
                    onClick = { onCopyLastReply?.invoke() },
                    modifier = Modifier
                        .size(28.dp)
                        .align(Alignment.End),
                ) {
                    Icon(
                        Icons.Filled.ContentCopy,
                        contentDescription = stringResource(R.string.chat_copy_last_reply),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
        DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
            if (message.text.isNotEmpty()) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_copy_text)) },
                    leadingIcon = { Icon(Icons.Filled.ContentCopy, contentDescription = null) },
                    onClick = {
                        clipboard?.setText(AnnotatedString(message.text))
                        Toast.makeText(context, copiedText, Toast.LENGTH_SHORT).show()
                        showMenu = false
                    },
                )
            }
            if (message.reasoning.isNotEmpty()) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_copy_thinking)) },
                    leadingIcon = { Icon(Icons.Filled.ContentCopy, contentDescription = null) },
                    onClick = {
                        clipboard?.setText(AnnotatedString(message.reasoning))
                        Toast.makeText(context, copiedText, Toast.LENGTH_SHORT).show()
                        showMenu = false
                    },
                )
            }
            if (message.images.isNotEmpty()) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_copy_image)) },
                    leadingIcon = { Icon(Icons.Filled.Photo, contentDescription = null) },
                    onClick = {
                        showMenu = false
                        val img = message.images.first()
                        scope.launch {
                            val uri = ChatImagePrep.decodeToCache(context, img.base64, img.mimeType)
                            if (uri != null) {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newUri(context.contentResolver, copyImageLabel, uri))
                                Toast.makeText(context, copiedImage, Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(context, copyImageFailed, Toast.LENGTH_SHORT)
                                    .show()
                            }
                        }
                    },
                )
            }
            if (message.videos.isNotEmpty()) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_share_video)) },
                    leadingIcon = { Icon(Icons.Filled.Share, contentDescription = null) },
                    onClick = {
                        showMenu = false
                        val vid = message.videos.first()
                        val key = "${message.id.take(8)}_0_${vid.base64.hashCode().toUInt().toString(16)}"
                        scope.launch {
                            val file = ChatImagePrep.decodeVideoToCache(context, vid.base64, vid.mimeType, key)
                            val uri = file?.let { ChatImagePrep.toFileProviderUri(context, it) }
                            if (uri != null) {
                                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                    type = vid.mimeType.ifBlank { "video/mp4" }
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                runCatching {
                                    context.startActivity(Intent.createChooser(sendIntent, null))
                                }
                            }
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun InlineChatVideoCard(
    messageId: String,
    index: Int,
    video: ChatVideo,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val cacheKey = remember(messageId, index, video.base64.hashCode()) {
        "${messageId.take(8)}_${index}_${video.base64.hashCode().toUInt().toString(16)}"
    }
    var videoFile by remember(cacheKey) { mutableStateOf<File?>(null) }
    var poster by remember(cacheKey) { mutableStateOf<Bitmap?>(null) }
    var playing by remember(cacheKey) { mutableStateOf(false) }

    LaunchedEffect(cacheKey) {
        val f = ChatImagePrep.decodeVideoToCache(context, video.base64, video.mimeType, cacheKey)
        videoFile = f
        if (f != null) {
            poster = ChatImagePrep.extractVideoPoster(f, maxDim = 768)
        }
    }

    val aspect = remember(poster) {
        val p = poster
        if (p != null && p.height > 0) {
            (p.width.toFloat() / p.height.toFloat()).coerceIn(0.55f, 2.35f)
        } else {
            16f / 9f
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth(0.95f)
            .heightIn(min = 160.dp, max = 420.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        val readyFile = videoFile
        if (playing && readyFile != null) {
            AndroidView(
                factory = { ctx ->
                    VideoView(ctx).apply {
                        val mc = MediaController(ctx)
                        mc.setAnchorView(this)
                        setMediaController(mc)
                        setVideoPath(readyFile.absolutePath)
                        setOnPreparedListener { mp ->
                            mp.isLooping = true
                            start()
                        }
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(aspect),
            )
            IconButton(
                onClick = {
                    val uri = ChatImagePrep.toFileProviderUri(context, readyFile) ?: return@IconButton
                    val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, video.mimeType.ifBlank { "video/mp4" })
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    runCatching { context.startActivity(viewIntent) }
                },
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.55f)),
            ) {
                Icon(
                    imageVector = Icons.Filled.OpenInNew,
                    contentDescription = stringResource(R.string.chat_video_open_external),
                    tint = Color.White,
                    modifier = Modifier.size(18.dp),
                )
            }
        } else {
            poster?.let { bmp ->
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = stringResource(R.string.chat_video),
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(aspect)
                        .clickable(enabled = readyFile != null) { playing = true },
                )
            } ?: Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(aspect)
                    .clickable(enabled = readyFile != null) { playing = true },
            )

            if (readyFile == null) {
                CircularProgressIndicator(
                    color = Color.White,
                    modifier = Modifier.size(28.dp),
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(52.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.65f))
                        .clickable { playing = true },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.PlayArrow,
                        contentDescription = stringResource(R.string.chat_video_tap_to_play),
                        tint = Color.White,
                        modifier = Modifier.size(32.dp),
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(8.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color.Black.copy(alpha = 0.65f))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.Movie,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(13.dp),
                )
                Text(
                    text = stringResource(R.string.chat_video_tap_to_play),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White,
                )
            }
        }
    }
}

@Composable
private fun Composer(
    streaming: Boolean,
    staged: List<StagedImage>,
    onStage: () -> Unit,
    onPasteImage: (Uri) -> Unit,
    onRemoveStaged: (String) -> Unit,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
    onSlashCommand: (ChatSlashCommands.ParsedSlashCommand) -> Unit,
) {
    var text by remember { mutableStateOf("") }
    val slashSuggestions = remember(text) { ChatSlashCommands.suggestionsFor(text) }
    val context = LocalContext.current
    val view = LocalView.current
    val pasteUnavailable = stringResource(R.string.chat_paste_image_unavailable)
    val systemClipboard = remember {
        view.context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    }
    // The clipboard isn't observable, and on Android 10+ it's only readable
    // while the window has focus — so sample it at the two moments the state
    // can change while the composer is on screen: resume and field focus.
    // A stale miss only hides the button; the click handler re-reads the clip.
    var clipboardHasImage by remember { mutableStateOf(false) }
    fun refreshClipboard() {
        clipboardHasImage = runCatching {
            ChatClipboard.hasImage(systemClipboard?.primaryClip)
        }.getOrDefault(false)
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshClipboard()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .imePadding()
            .padding(8.dp),
    ) {
        if (slashSuggestions.isNotEmpty()) {
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(bottom = 6.dp),
            ) {
                items(slashSuggestions, key = { it.command }) { item ->
                    AssistChip(
                        onClick = {
                            if (item.takesArgument && text.trim() == item.command) {
                                ChatSlashCommands.parse(item.command)?.let(onSlashCommand)
                                text = ""
                            } else if (item.takesArgument && !text.startsWith("${item.command} ")) {
                                text = "${item.command} "
                            } else {
                                ChatSlashCommands.parse(item.command)?.let(onSlashCommand)
                                text = ""
                            }
                        },
                        label = { Text(item.command) },
                    )
                }
            }
        }
        if (staged.isNotEmpty()) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(bottom = 8.dp),
            ) {
                staged.forEach { item ->
                    StagedThumbnail(item, onRemove = { onRemoveStaged(item.id) })
                }
            }
        }
        Row(verticalAlignment = Alignment.Bottom) {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier
                    .weight(1f)
                    .onFocusChanged { if (it.isFocused) refreshClipboard() },
                placeholder = { Text(stringResource(R.string.chat_message_hint)) },
                maxLines = 5,
            )
            IconButton(
                onClick = onStage,
                enabled = !streaming && staged.size < 4,
            ) {
                Icon(
                    Icons.Filled.AddPhotoAlternate,
                    contentDescription = stringResource(R.string.chat_attach_title),
                )
            }
            // Paste an image from the system clipboard into the staged row —
            // pairs with vision: copy a screenshot anywhere, send it to the
            // model. Same guards as attach; stageImage enforces the cap again.
            IconButton(
                onClick = {
                    val uri = runCatching {
                        ChatClipboard.firstImageUri(systemClipboard?.primaryClip)
                    }.getOrNull()
                    if (uri != null) {
                        onPasteImage(uri)
                    } else {
                        Toast.makeText(context, pasteUnavailable, Toast.LENGTH_SHORT).show()
                    }
                },
                enabled = clipboardHasImage && !streaming && staged.size < 4,
            ) {
                Icon(
                    Icons.Filled.ContentPaste,
                    contentDescription = stringResource(R.string.chat_paste_image),
                )
            }
            if (streaming) {
                IconButton(onClick = onStop) {
                    Icon(Icons.Filled.Stop, contentDescription = stringResource(R.string.chat_stop))
                }
            } else {
                IconButton(
                    onClick = {
                        val slash = ChatSlashCommands.parse(text)
                        if (slash != null && staged.isEmpty()) {
                            onSlashCommand(slash)
                        } else {
                            onSend(text)
                        }
                        text = ""
                    },
                    enabled = text.isNotBlank() || staged.isNotEmpty(),
                ) {
                    Icon(Icons.Filled.Send, contentDescription = stringResource(R.string.chat_send))
                }
            }
        }
    }
}

@Composable
private fun StagedThumbnail(item: StagedImage, onRemove: () -> Unit) {
    Box(modifier = Modifier.size(64.dp)) {
        val preview = remember(item.id) { item.preview?.asImageBitmap() }
        preview?.let {
            Image(
                bitmap = it,
                contentDescription = stringResource(R.string.chat_image),
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(64.dp)
                    .clip(RoundedCornerShape(8.dp)),
            )
        }
        // Remove affordance pinned to the corner so a mis-picked image can be
        // dropped before it costs a request.
        Icon(
            Icons.Filled.Close,
            contentDescription = stringResource(R.string.chat_remove_image),
            tint = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .size(20.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.primary)
                .clickable(onClick = onRemove),
        )
    }
}