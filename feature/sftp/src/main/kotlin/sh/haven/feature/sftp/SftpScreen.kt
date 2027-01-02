package sh.haven.feature.sftp

import android.graphics.BitmapFactory
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Cable
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.FileCopy
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material.icons.filled.Unarchive
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.RadioButton
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.Slider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import sh.haven.core.data.db.entities.ConnectionProfile
import kotlinx.coroutines.launch
import sh.haven.core.rclone.SyncConfig
import sh.haven.core.rclone.SyncFilters
import sh.haven.core.rclone.SyncMode
import sh.haven.feature.sftp.SftpViewModel.Companion.isMediaFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun SftpScreen(
    pendingSmbProfileId: String? = null,
    pendingRcloneProfileId: String? = null,
    onEditorOpenChanged: (Boolean) -> Unit = {},
    onImageToolOpenChanged: (Boolean) -> Unit = {},
    onMarkdownPreviewOpenChanged: (Boolean) -> Unit = {},
    onVideoPlayerOpenChanged: (Boolean) -> Unit = {},
    /**
     * Applied to the screen's Scaffold. The NavHost uses this to install a
     * single pager-level gesture handler that both drives tab-swipe and
     * dispatches a fast-flick → navigate-up action (#89), so all the
     * horizontal-drag decision-making lives in one place instead of
     * competing layers.
     */
    sftpModifier: Modifier = Modifier,
    /**
     * Fired after the user resolves a pending terminal-attach folder pick
     * (either confirm or cancel). The host uses it to scroll back to the
     * Terminal page so the user lands where the path will be injected
     * instead of being stranded on the SFTP screen.
     */
    onAttachFinished: () -> Unit = {},
    /**
     * Fired after the user resolves a pending chat-attach file pick (confirm
     * or cancel); the host scrolls back to the Chat page where the staged
     * image lands.
     */
    onChatAttachFinished: () -> Unit = {},
    /** Open a phone-attached USB drive in a VM (#287); the resulting "USB: …"
     * connection then appears here as a tab. Wired by the host to the same flow
     * as Desktop → Manage → "Open USB drive…". */
    onOpenUsbDrive: () -> Unit = {},
    viewModel: SftpViewModel = hiltViewModel(),
    sftpShareViewModel: SftpShareViewModel = hiltViewModel(),
) {
    val sftpShareUiState by sftpShareViewModel.uiState.collectAsState()
    val sftpShareState by sftpShareViewModel.shareState.collectAsState()
    val savedSshKeysForShare by sftpShareViewModel.savedSshKeys.collectAsState()
    val connectedProfiles by viewModel.connectedProfiles.collectAsState()
    val activeProfileId by viewModel.activeProfileId.collectAsState()
    val currentPath by viewModel.currentPath.collectAsState()
    val entries by viewModel.entries.collectAsState()
    val sortMode by viewModel.sortMode.collectAsState()
    val showHidden by viewModel.showHidden.collectAsState()
    val loading by viewModel.loading.collectAsState()
    val transferProgress by viewModel.transferProgress.collectAsState()
    val error by viewModel.error.collectAsState()
    val message by viewModel.message.collectAsState()
    val lastDownload by viewModel.lastDownload.collectAsState()
    val uploadConflict by viewModel.uploadConflict.collectAsState()
    val pasteConflict by viewModel.conflictPrompt.collectAsState()
    val pastePendingCount by viewModel.pastePendingCount.collectAsState()
    val pastePendingBytes by viewModel.pastePendingBytes.collectAsState()
    val fileClipboard by viewModel.clipboard.collectAsState()
    val isRclone by viewModel.isRcloneProfile.collectAsState()
    val hasRcloneRemotes by viewModel.hasRcloneRemotes.collectAsState()
    val syncProgress by viewModel.syncProgress.collectAsState()
    val showSyncDialog by viewModel.showSyncDialog.collectAsState()
    val syncDialogSource by viewModel.syncDialogSource.collectAsState()
    val availableRemotes by viewModel.availableRemotes.collectAsState()
    val dryRunResult by viewModel.dryRunResult.collectAsState()
    val hasMediaFiles by viewModel.hasMediaFiles.collectAsState()
    val mediaExtensions by viewModel.mediaExtensionsSet.collectAsState()
    val capabilities by viewModel.remoteCapabilities.collectAsState()
    val folderSizeResult by viewModel.folderSizeResult.collectAsState()
    val folderSizeLoading by viewModel.folderSizeLoading.collectAsState()
    val dlnaRunning by viewModel.dlnaServerRunning.collectAsState()
    val previewState by viewModel.previewState.collectAsState()
    val previewDuration by viewModel.previewDuration.collectAsState()
    val convertDialogEntry by viewModel.convertDialogEntry.collectAsState()
    val convertDialogIsSharedStream by viewModel.convertDialogIsSharedStream.collectAsState()
    val mediaSheetEntry by viewModel.mediaSheetEntry.collectAsState()
    val trimDialogEntry by viewModel.trimDialogEntry.collectAsState()
    val extractAudioDialogEntry by viewModel.extractAudioDialogEntry.collectAsState()
    val contactSheetDialogEntry by viewModel.contactSheetDialogEntry.collectAsState()
    val mediaInfoState by viewModel.mediaInfoState.collectAsState()
    val activeTransportLabel by viewModel.activeTransportLabel.collectAsState()
    val showFullscreenPreview by viewModel.showFullscreenPreview.collectAsState()
    val audioPreviewState by viewModel.audioPreviewState.collectAsState()
    val inputHasVideo by viewModel.inputHasVideo.collectAsState()
    val previewIsRemote by viewModel.previewIsRemote.collectAsState()
    val editorFile by viewModel.editorFile.collectAsState()
    val editorSaving by viewModel.editorSaving.collectAsState()
    val archiveExtraction by viewModel.archiveExtraction.collectAsState()
    // Push system light/dark to the VM so the auto-switch pref resolves correctly.
    val systemIsDark = isSystemInDarkTheme()
    LaunchedEffect(systemIsDark) { viewModel.setSystemIsDark(systemIsDark) }
    val termColorScheme by viewModel.terminalColorScheme.collectAsState()
    val editorOpen = editorFile !is SftpViewModel.EditorFileState.Closed
    LaunchedEffect(editorOpen) { onEditorOpenChanged(editorOpen) }

    val imageToolFile by viewModel.imageToolFile.collectAsState()
    val imageToolSaving by viewModel.imageToolSaving.collectAsState()
    val imageToolOpen = imageToolFile !is SftpViewModel.ImageToolFileState.Closed
    LaunchedEffect(imageToolOpen) { onImageToolOpenChanged(imageToolOpen) }

    val markdownPreview by viewModel.markdownPreview.collectAsState()
    val markdownPreviewNotice by viewModel.markdownPreviewNotice.collectAsState()
    val markdownPreviewOpen = markdownPreview !is SftpViewModel.MarkdownPreviewFileState.Closed
    LaunchedEffect(markdownPreviewOpen) { onMarkdownPreviewOpenChanged(markdownPreviewOpen) }

    val videoPlayer by viewModel.videoPlayer.collectAsState()
    val videoPlayerOpen = videoPlayer != null
    LaunchedEffect(videoPlayerOpen) { onVideoPlayerOpenChanged(videoPlayerOpen) }

    val fileFilter by viewModel.fileFilter.collectAsState()
    val filterMode by viewModel.filterMode.collectAsState()

    val selectedPaths by viewModel.selectedPaths.collectAsState()
    val agentServedPaths by viewModel.agentServedPaths.collectAsState()
    val selectionMode by viewModel.selectionMode.collectAsState()
    val attachRequest by viewModel.attachRequest.collectAsState()
    val attachProgress by viewModel.attachProgress.collectAsState()
    val attachActive = attachRequest != null
    // Chat attach pick: armed by the chat composer's FILES option. Suppressed
    // while the terminal folder-pick banner is active — that flow owns the
    // screen when both are somehow pending.
    val chatAttachPending by viewModel.chatAttachPending.collectAsState()
    val chatAttachActive = chatAttachPending && !attachActive
    val chmodRequest by viewModel.chmodRequest.collectAsState()
    val chownRequest by viewModel.chownRequest.collectAsState()

    var showRenameDialog by remember { mutableStateOf<SftpEntry?>(null) }
    var showEncryptSheet by remember { mutableStateOf<SftpEntry?>(null) }
    // #415: the SAF "local folder" location pending removal (long-press-free — removed
    // from the top bar's unlink action), confirmed via a dialog.
    var safToRemove by remember { mutableStateOf<ConnectionProfile?>(null) }

    LaunchedEffect(pendingSmbProfileId) {
        pendingSmbProfileId?.let { viewModel.setPendingSmbProfile(it) }
    }

    LaunchedEffect(pendingRcloneProfileId) {
        pendingRcloneProfileId?.let { viewModel.setPendingRcloneProfile(it) }
    }

    viewModel.syncConnectedProfiles()

    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(error) {
        error?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.dismissError()
        }
    }

    LaunchedEffect(lastDownload) {
        val dl = lastDownload ?: return@LaunchedEffect
        viewModel.dismissMessage() // clear the plain message so it doesn't double-show

        // Auto-install APK files directly
        if (dl.fileName.endsWith(".apk", ignoreCase = true)) {
            try {
                val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                    setDataAndType(dl.uri, "application/vnd.android.package-archive")
                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            } catch (e: Exception) {
                @Suppress("LocalContextGetResourceValueCall")
                snackbarHostState.showSnackbar("Install failed: ${e.message}")
            }
            viewModel.clearLastDownload()
            return@LaunchedEffect
        }

        @Suppress("LocalContextGetResourceValueCall")
        val downloadedMessage = context.getString(R.string.sftp_downloaded, dl.fileName)
        @Suppress("LocalContextGetResourceValueCall")
        val openLabel = context.getString(R.string.sftp_open)
        val result = snackbarHostState.showSnackbar(
            message = downloadedMessage,
            actionLabel = openLabel,
            duration = androidx.compose.material3.SnackbarDuration.Long,
        )
        if (result == androidx.compose.material3.SnackbarResult.ActionPerformed) {
            try {
                val mimeType = context.contentResolver.getType(dl.uri) ?: "*/*"
                val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                    setDataAndType(dl.uri, mimeType)
                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(intent)
            } catch (e: Exception) {
                @Suppress("LocalContextGetResourceValueCall")
                snackbarHostState.showSnackbar(context.getString(R.string.sftp_no_app_to_open))
            }
        }
        viewModel.clearLastDownload()
    }

    LaunchedEffect(message) {
        // Only show plain messages when there's no download result (download has its own snackbar)
        val msg = message ?: return@LaunchedEffect
        if (lastDownload == null) {
            snackbarHostState.showSnackbar(msg)
        }
        viewModel.dismissMessage()
    }

    // File picker for upload
    val uploadLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            // Query the actual display name from the content resolver
            val fileName = context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && nameIndex >= 0) cursor.getString(nameIndex) else null
            } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "upload"
            viewModel.uploadFile(fileName, uri)
        }
    }

    // New folder dialog state
    var showNewFolderDialog by remember { mutableStateOf(false) }

    // Folder upload picker
    val folderUploadLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            viewModel.uploadFolder(uri)
        }
    }

    // "Add folder location" picker (#415): grant a SAF tree once, keep it as a
    // persistent Files tab. The grant is persisted inside addSafFolder().
    val addFolderLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            viewModel.addSafFolder(uri)
        }
    }

    // Directory picker for download (#816: pass the entry's real MIME type so
    // Android's DownloadsStorageProvider / MediaStore indexes images, video,
    // and audio with their media type instead of application/octet-stream).
    var pendingDownload by remember { mutableStateOf<SftpEntry?>(null) }
    val downloadLauncher = rememberLauncherForActivityResult(
        object : androidx.activity.result.contract.ActivityResultContract<Pair<String, String>, android.net.Uri?>() {
            override fun createIntent(context: android.content.Context, input: Pair<String, String>): android.content.Intent =
                android.content.Intent(android.content.Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(android.content.Intent.CATEGORY_OPENABLE)
                    .setType(input.second)
                    .putExtra(android.content.Intent.EXTRA_TITLE, input.first)

            override fun parseResult(resultCode: Int, intent: android.content.Intent?): android.net.Uri? =
                intent.takeIf { resultCode == android.app.Activity.RESULT_OK }?.data
        }
    ) { uri ->
        if (uri != null) {
            pendingDownload?.let { entry ->
                viewModel.downloadFile(entry, uri)
            }
        }
        pendingDownload = null
    }

    // Batch-download destination (#962): pick a directory, then write one
    // document per selected file into it. OpenDocumentTree rather than
    // ACTION_CREATE_DOCUMENT because there is no single file to name.
    val batchDownloadLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            viewModel.downloadSelectedToTree(uri)
        }
    }

    val clipboardManager = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var showSortMenu by remember { mutableStateOf(false) }
    var showFilterBar by rememberSaveable { mutableStateOf(false) }

    if (editorOpen) {
        var editorWordWrap by rememberSaveable { mutableStateOf(true) }
        androidx.activity.compose.BackHandler { viewModel.closeEditor() }
        sh.haven.feature.editor.EditorScreen(
            state = when (val ef = editorFile) {
                is SftpViewModel.EditorFileState.Loading -> sh.haven.feature.editor.EditorState.Loading
                is SftpViewModel.EditorFileState.Open -> sh.haven.feature.editor.EditorState.Loaded(ef.content, ef.fileName, ef.filePath)
                is SftpViewModel.EditorFileState.Error -> sh.haven.feature.editor.EditorState.Error(ef.message)
                else -> sh.haven.feature.editor.EditorState.Idle
            },
            wordWrap = editorWordWrap,
            saving = editorSaving,
            terminalBackground = termColorScheme.background.toInt(),
            terminalForeground = termColorScheme.foreground.toInt(),
            onToggleWordWrap = { editorWordWrap = !editorWordWrap },
            onSave = { content -> viewModel.saveEditorContent(content) },
            onBack = { viewModel.closeEditor() },
        )
        return
    }

    // #959: the archive extraction overlay — same early-return full-screen
    // swap as the editor above.
    val archiveState = archiveExtraction
    if (archiveState != null) {
        androidx.activity.compose.BackHandler { viewModel.closeArchiveExtraction() }
        sh.haven.feature.archive.ExtractScreen(
            state = archiveState,
            onBack = { viewModel.closeArchiveExtraction() },
            onPasswordChange = { viewModel.onArchivePasswordChange(it) },
            onEncodingChange = { viewModel.onArchiveEncodingChange(it) },
            onExtract = { viewModel.extractArchive() },
            onInstallGuestTools = { viewModel.installGuestArchiveTools() },
            onOpenExtracted = { viewModel.openArchiveExtracted() },
            onDismissFailure = { viewModel.dismissArchiveFailure() },
        )
        return
    }

    // After the editor: Edit from the preview opens the editor on top, and
    // closing it lands back here.
    if (markdownPreviewOpen) {
        androidx.activity.compose.BackHandler { viewModel.markdownPreviewBack() }
        sh.haven.feature.preview.markdown.MarkdownPreviewScreen(
            state = when (val mp = markdownPreview) {
                is SftpViewModel.MarkdownPreviewFileState.Open -> sh.haven.feature.preview.markdown.MarkdownPreviewState.Loaded(
                    fileName = mp.fileName,
                    filePath = mp.filePath,
                    content = mp.content,
                    anchor = mp.anchor,
                    restoreScroll = mp.restoreScroll,
                )
                is SftpViewModel.MarkdownPreviewFileState.Error ->
                    sh.haven.feature.preview.markdown.MarkdownPreviewState.Error(mp.fileName, mp.message)
                is SftpViewModel.MarkdownPreviewFileState.Loading ->
                    sh.haven.feature.preview.markdown.MarkdownPreviewState.Loading(mp.fileName)
                SftpViewModel.MarkdownPreviewFileState.Closed ->
                    sh.haven.feature.preview.markdown.MarkdownPreviewState.Loading("")
            },
            readFile = viewModel::readMarkdownPreviewImage,
            onBack = { viewModel.markdownPreviewBack() },
            onOpenFile = { path, anchor -> viewModel.openMarkdownPreviewLink(path, anchor) },
            onEdit = { viewModel.editMarkdownPreview() },
            onOpenWith = { viewModel.openMarkdownPreviewWith() },
            notice = markdownPreviewNotice,
            onNoticeShown = { viewModel.dismissMarkdownPreviewNotice() },
        )
        return
    }

    val activeVideoPlayer = videoPlayer
    if (activeVideoPlayer != null) {
        androidx.activity.compose.BackHandler { viewModel.closeInAppPlayer() }
        sh.haven.feature.preview.video.VideoPlayerScreen(
            state = activeVideoPlayer,
            onBack = { viewModel.closeInAppPlayer() },
            onPlaybackError = { code, msg -> viewModel.onVideoPlaybackError(code, msg) },
            onPlaybackSnapshot = { pos, playWhenReady ->
                viewModel.onVideoPlaybackSnapshot(pos, playWhenReady)
            },
            onRetry = { viewModel.retryVideoPlayback() },
            onOpenWith = { viewModel.openVideoPlayerWithExternalApp() },
        )
        return
    }

    if (imageToolOpen) {
        androidx.activity.compose.BackHandler { viewModel.closeImageTools() }
        sh.haven.feature.imagetools.ImageToolsScreen(
            state = when (val it = imageToolFile) {
                is SftpViewModel.ImageToolFileState.Loading -> sh.haven.feature.imagetools.ImageToolState.Loading
                is SftpViewModel.ImageToolFileState.Open -> sh.haven.feature.imagetools.ImageToolState.Loaded(
                    it.bitmap, it.cachePath, it.fileName, it.bitmap.width, it.bitmap.height,
                )
                is SftpViewModel.ImageToolFileState.Processing -> sh.haven.feature.imagetools.ImageToolState.Processing(it.label)
                is SftpViewModel.ImageToolFileState.Preview -> sh.haven.feature.imagetools.ImageToolState.Preview(
                    it.originalBitmap, it.resultBitmap, it.resultCachePath, it.fileName,
                )
                is SftpViewModel.ImageToolFileState.Error -> sh.haven.feature.imagetools.ImageToolState.Error(it.message)
                else -> sh.haven.feature.imagetools.ImageToolState.Idle
            },
            saving = imageToolSaving,
            onApplyPerspective = { corners, w, h -> viewModel.applyPerspective(corners, w, h) },
            onApplyCrop = { l, t, r, b, w, h -> viewModel.applyCrop(l, t, r, b, w, h) },
            onApplyRotate = { deg, w, h -> viewModel.applyRotate(deg, w, h) },
            onSave = { viewModel.saveImageToolResult() },
            onReset = { viewModel.resetImageTool() },
            onBack = { viewModel.closeImageTools() },
        )
        return
    }

    // Back press while in selection mode clears selection instead of
    // navigating up / exiting the screen.
    androidx.activity.compose.BackHandler(enabled = selectionMode) {
        viewModel.clearSelection()
    }

    // Back press while a terminal-attach folder pick is pending cancels
    // it (resolving the coordinator's deferred with null) so the terminal
    // unblocks instead of leaving the picker active across navigation.
    androidx.activity.compose.BackHandler(enabled = attachActive) {
        viewModel.cancelAttach()
        onAttachFinished()
    }

    // Back press while a chat-attach file pick is pending cancels it, so the
    // chat screen unblocks (its awaitPick resolves null) instead of leaving
    // the pick armed across navigation.
    androidx.activity.compose.BackHandler(enabled = chatAttachActive) {
        viewModel.cancelChatAttach()
        onChatAttachFinished()
    }

    // When the picker opens, pre-select the terminal's active SSH session's
    // profile so the user lands in the right host's filesystem instead of
    // wherever they last browsed. Keyed on the request reference so a
    // subsequent attach with the same initialProfileId re-triggers; manual
    // profile switches mid-pick aren't fought because the key doesn't
    // change while one request is active.
    // Keyed on activeProfileId too: when the pick request arrives the tab's
    // own profile sync may still be mid-flight (activeProfileId null, only
    // settling on "local" a frame later), and a request-only key would miss
    // that. Manual profile switches mid-pick aren't fought: switching between
    // remotes leaves the condition false, and "local" is never a valid pick
    // destination, so snapping off it is the banner's own rule.
    LaunchedEffect(attachRequest, activeProfileId) {
        val req = attachRequest ?: return@LaunchedEffect
        val initialId = req.initialProfileId
        if (initialId != null) {
            if (activeProfileId != initialId) {
                // #981: when the tab reported its directory (OSC 7), open the
                // picker there instead of the profile's last-browsed folder.
                viewModel.selectProfile(initialId, req.initialPath)
            } else if (req.initialPath != null) {
                // Already on the carrier profile: move to the tab's directory
                // rather than staying wherever it was last browsed.
                viewModel.navigateTo(req.initialPath)
            }
        } else if (activeProfileId == null || activeProfileId == "local" || activeProfileId == SftpViewModel.ROOT_PROFILE_ID) {
            // No carrier profile (e.g. attach from a local shell tab — the
            // terminal strips local profiles because the banner can't confirm
            // a local destination) and the tab is parked on no profile or the
            // synthetic Local/Root one: land on the first connected remote instead,
            // which is usually the SSH host the upload will ride. With nothing
            // remote connected the tab stays put and the banner's
            // pick-a-profile state is the only honest offer.
            viewModel.connectedProfiles.value
                .firstOrNull { it.id != "local" && !it.isSaf && !it.isRoot }
                ?.let { viewModel.selectProfile(it.id) }
        }
    }

    // #277: learn whether rclone has configured remotes so the connection-independent
    // "New sync" top-bar action can show even with nothing connected.
    LaunchedEffect(Unit) { viewModel.refreshRcloneRemotesAvailable() }

    Scaffold(
        modifier = sftpModifier,
        // Defer to the app Scaffold background so the global background-opacity
        // (wallpaper see-through) applies here too.
        containerColor = Color.Transparent,
        // contentColorFor(Transparent) has no scheme match and resolves to
        // Unspecified, so any Text without an explicit colour falls back to
        // black — invisible in dark theme. Pin it to onSurface.
        contentColor = MaterialTheme.colorScheme.onSurface,
        // The outer pager already has .imePadding() on its modifier; letting
        // this inner Scaffold's contentWindowInsets also include WindowInsets.ime
        // (the default) creates a double-source: both the outer imePadding and
        // the inner Scaffold track the same IME animation, generating redundant
        // IME-driven nested-scroll events. Those events reach the pager's
        // DefaultPagerNestedScrollConnection (which is active even with
        // userScrollEnabled=false) and amplify a horizontal swipe by ~1 IME-height
        // when the keyboard dismisses mid-drag. Excluding the IME here removes
        // the second source and restores 1:1 swipe tracking.
        contentWindowInsets = ScaffoldDefaults.contentWindowInsets.exclude(WindowInsets.ime),
        topBar = {
            if (selectionMode) {
                SelectionTopBar(
                    count = selectedPaths.size,
                    totalVisible = entries.size,
                    onClear = { viewModel.clearSelection() },
                    onSelectAll = { viewModel.selectAll() },
                    onDelete = { viewModel.deleteSelected() },
                    onCopy = {
                        val targets = entries.filter { it.path in selectedPaths }
                        viewModel.copyToClipboard(targets, isCut = false)
                        viewModel.clearSelection()
                    },
                    onCut = {
                        val targets = entries.filter { it.path in selectedPaths }
                        viewModel.copyToClipboard(targets, isCut = true)
                        viewModel.clearSelection()
                    },
                    onDownload = { batchDownloadLauncher.launch(null) },
                    onPermissions = { viewModel.openChmodDialogForSelection() },
                    supportsPermissions = viewModel.supportsPermissions(),
                    onOwnership = { viewModel.openChownDialogForSelection() },
                    supportsOwnership = viewModel.supportsOwnership(),
                )
            } else TopAppBar(
                title = {
                    var editingPath by remember { mutableStateOf(false) }
                    var pathText by remember(currentPath) { mutableStateOf(currentPath) }
                    if (editingPath) {
                        BasicTextField(
                            value = pathText,
                            onValueChange = { pathText = it },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.titleMedium.copy(
                                color = MaterialTheme.colorScheme.onSurface,
                            ),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                            keyboardActions = KeyboardActions(onGo = {
                                editingPath = false
                                viewModel.navigateTo(pathText)
                            }),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                currentPath,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .weight(1f, fill = false)
                                    .clickable { editingPath = true },
                            )
                            // Show a transport badge when SCP or Root is active so
                            // users always know why browsing is shell-based / UID-0.
                            if (activeTransportLabel == "SCP" || activeTransportLabel == "Root") {
                                Spacer(Modifier.width(8.dp))
                                Surface(
                                    color = if (activeTransportLabel == "Root") {
                                        MaterialTheme.colorScheme.errorContainer
                                    } else {
                                        MaterialTheme.colorScheme.secondaryContainer
                                    },
                                    shape = MaterialTheme.shapes.small,
                                ) {
                                    Text(
                                        activeTransportLabel!!.uppercase(),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (activeTransportLabel == "Root") {
                                            MaterialTheme.colorScheme.onErrorContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSecondaryContainer
                                        },
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }
                    }
                },
                navigationIcon = {
                    if (currentPath != "/" && activeProfileId != null) {
                        IconButton(onClick = { viewModel.navigateUp() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.sftp_navigate_up))
                        }
                    }
                },
                actions = {
                    // #277: start an rclone sync without first opening a connection.
                    // Shown whenever rclone has configured remotes and we're NOT already
                    // browsing a connected rclone profile (whose Sync FAB already covers
                    // this). Opens the same dialog with no source pre-filled.
                    if (hasRcloneRemotes && !isRclone) {
                        IconButton(onClick = { viewModel.showSyncDialog() }) {
                            Icon(
                                Icons.Filled.Sync,
                                contentDescription = stringResource(R.string.sftp_new_sync),
                            )
                        }
                    }
                    if (activeProfileId != null) {
                        IconButton(onClick = {
                            showFilterBar = !showFilterBar
                            if (!showFilterBar) viewModel.setFileFilter("")
                        }) {
                            Icon(
                                Icons.Filled.FilterList,
                                contentDescription = stringResource(R.string.sftp_filter),
                                tint = if (fileFilter.isNotEmpty()) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                        IconButton(onClick = { viewModel.toggleShowHidden() }) {
                            Icon(
                                if (showHidden) Icons.Filled.Visibility else Icons.Filled.VisibilityOff,
                                contentDescription = if (showHidden) stringResource(R.string.sftp_hide_hidden_files) else stringResource(R.string.sftp_show_hidden_files),
                            )
                        }
                        Box {
                            IconButton(onClick = { showSortMenu = true }) {
                                Icon(Icons.AutoMirrored.Filled.Sort, stringResource(R.string.sftp_sort))
                            }
                            SortDropdown(
                                expanded = showSortMenu,
                                currentMode = sortMode,
                                onDismiss = { showSortMenu = false },
                                onSelect = { mode ->
                                    viewModel.setSortMode(mode)
                                    showSortMenu = false
                                },
                            )
                        }
                        IconButton(onClick = { viewModel.refresh() }) {
                            Icon(Icons.Filled.Refresh, stringResource(R.string.sftp_refresh))
                        }
                        val activeProfileObj = connectedProfiles.find { it.id == activeProfileId }
                        if (activeProfileId == "local" || activeProfileObj?.isSaf == true || sftpShareState.running) {
                            IconButton(onClick = {
                                sftpShareViewModel.openDialog(activeProfileObj?.takeIf { it.isSaf })
                            }) {
                                Icon(
                                    Icons.Filled.Share,
                                    contentDescription = stringResource(R.string.sftp_share_action),
                                    tint = if (sftpShareState.running) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                            }
                        }
                        // #415: remove the active SAF "local folder" location (release the
                        // grant + drop the tab). Only a SAF tab has a location to remove.
                        if (connectedProfiles.find { it.id == activeProfileId }?.isSaf == true) {
                            IconButton(onClick = {
                                safToRemove = connectedProfiles.find { it.id == activeProfileId }
                            }) {
                                Icon(Icons.Filled.LinkOff, stringResource(R.string.sftp_remove_folder_location))
                            }
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        floatingActionButton = {
            if (activeProfileId != null) {
                var fabExpanded by remember { mutableStateOf(false) }
                Column(horizontalAlignment = Alignment.End) {
                    AnimatedVisibility(visible = fabExpanded) {
                        Column(
                            horizontalAlignment = Alignment.End,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(bottom = 8.dp),
                        ) {
                            SmallFloatingActionButton(onClick = {
                                fabExpanded = false
                                showNewFolderDialog = true
                            }) {
                                Icon(Icons.Filled.CreateNewFolder, stringResource(R.string.sftp_new_folder))
                            }
                            // #415: pick a SAF tree (Termux home, USB, Downloads…) and keep
                            // it as a persistent Files tab you can browse and edit in place.
                            SmallFloatingActionButton(onClick = {
                                fabExpanded = false
                                addFolderLauncher.launch(null)
                            }) {
                                Icon(Icons.Filled.FolderOpen, stringResource(R.string.sftp_add_folder_location))
                            }
                            // Upload targets a connected remote (or a writable SAF
                            // folder) — the synthetic Local tab is a browse/source
                            // only and these error "Not connected" there (same
                            // reason activeProfileId=="local" blocks a paste dest,
                            // sftp_attach_local_no_upload). Hiding them on Local also
                            // stops "Upload folder" being mistaken for the browse
                            // picker "Add folder location" right above it (#415).
                            if (activeProfileId != "local") {
                                SmallFloatingActionButton(onClick = {
                                    fabExpanded = false
                                    folderUploadLauncher.launch(null)
                                }) {
                                    Box(
                                        contentAlignment = Alignment.Center,
                                        modifier = Modifier.size(24.dp),
                                    ) {
                                        Icon(
                                            Icons.Filled.Folder,
                                            stringResource(R.string.sftp_upload_folder),
                                            modifier = Modifier.size(24.dp),
                                        )
                                        Icon(
                                            Icons.Filled.ArrowUpward,
                                            contentDescription = null,
                                            modifier = Modifier
                                                .size(14.dp)
                                                .padding(top = 2.dp),
                                            tint = MaterialTheme.colorScheme.primaryContainer,
                                        )
                                    }
                                }
                                SmallFloatingActionButton(onClick = {
                                    fabExpanded = false
                                    uploadLauncher.launch(arrayOf("*/*"))
                                }) {
                                    Icon(Icons.Filled.Upload, stringResource(R.string.sftp_upload_file))
                                }
                            }
                            if (hasMediaFiles) {
                                SmallFloatingActionButton(onClick = {
                                    fabExpanded = false
                                    viewModel.playFolder()
                                }) {
                                    Icon(Icons.Filled.PlayArrow, stringResource(R.string.sftp_play_folder))
                                }
                            }
                            if (isRclone) {
                                SmallFloatingActionButton(onClick = {
                                    fabExpanded = false
                                    viewModel.showSyncDialog()
                                }) {
                                    Icon(Icons.Filled.Sync, stringResource(R.string.sftp_sync))
                                }
                                SmallFloatingActionButton(onClick = {
                                    fabExpanded = false
                                    viewModel.toggleDlnaServer()
                                }) {
                                    Icon(
                                        if (dlnaRunning) Icons.Filled.Stop else Icons.Filled.CastConnected,
                                        stringResource(
                                            if (dlnaRunning) R.string.sftp_stop_dlna
                                            else R.string.sftp_start_dlna
                                        ),
                                    )
                                }
                            }
                        }
                    }
                    if (fileClipboard != null) {
                        FloatingActionButton(onClick = { viewModel.pasteFromClipboard() }) {
                            Icon(Icons.Filled.ContentPaste, stringResource(R.string.sftp_paste))
                        }
                    } else {
                        FloatingActionButton(onClick = { fabExpanded = !fabExpanded }) {
                            Icon(
                                when {
                                    fabExpanded -> Icons.Filled.CreateNewFolder
                                    hasMediaFiles -> Icons.Filled.PlayArrow
                                    else -> Icons.Filled.Upload
                                },
                                if (fabExpanded) stringResource(R.string.sftp_fab_close) else stringResource(R.string.sftp_fab_actions),
                            )
                        }
                    }
                }
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            // Folder-pick banner — visible while the terminal's attach
            // flow is awaiting a destination choice. The user navigates
            // freely (including switching profiles / rclone remotes) and
            // taps "Use this folder" once happy, or backs out via Cancel.
            attachRequest?.let { req ->
                // The "local" / "root" pseudo-profiles are the device's own filesystem;
                // letting the user "upload" to them would just copy a file the
                // app already has on-device, so they're not valid attach
                // destinations. Block confirm and explain on the banner.
                val isLocalDest = activeProfileId == "local" || activeProfileId == SftpViewModel.ROOT_PROFILE_ID
                val canConfirm = activeProfileId != null && !isLocalDest
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                ) {
                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                        Text(
                            text = stringResource(R.string.sftp_attach_choose_folder, req.fileName),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                        )
                        Text(
                            text = when {
                                activeProfileId == null -> stringResource(R.string.sftp_attach_pick_profile)
                                isLocalDest -> stringResource(R.string.sftp_attach_local_no_upload)
                                else -> stringResource(R.string.sftp_attach_will_upload_into, currentPath)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            TextButton(onClick = {
                                viewModel.cancelAttach()
                                onAttachFinished()
                            }) {
                                Text(stringResource(R.string.common_cancel))
                            }
                            Spacer(Modifier.width(4.dp))
                            Button(
                                onClick = {
                                    viewModel.confirmAttachFolder()
                                    onAttachFinished()
                                },
                                enabled = canConfirm,
                            ) {
                                Text(stringResource(R.string.sftp_attach_use_folder))
                            }
                        }
                    }
                }
            }
            // Chat-pick banner — visible while the chat composer awaits a
            // file from this browser. Tapping a file confirms it; folder
            // taps keep navigating.
            if (chatAttachActive) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                ) {
                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                        Text(
                            text = stringResource(R.string.sftp_chat_attach_pick_file),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                        )
                        Text(
                            text = when {
                                activeProfileId == null -> stringResource(R.string.sftp_attach_pick_profile)
                                else -> stringResource(R.string.sftp_chat_attach_will_pick_from, currentPath)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            TextButton(onClick = {
                                viewModel.cancelChatAttach()
                                onChatAttachFinished()
                            }) {
                                Text(stringResource(R.string.common_cancel))
                            }
                        }
                    }
                }
            }
            attachProgress?.let { p ->
                Column(modifier = Modifier.fillMaxWidth()) {
                    if (p.totalBytes > 0) {
                        LinearProgressIndicator(
                            progress = { p.transferredBytes.toFloat() / p.totalBytes.toFloat() },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    Text(
                        stringResource(R.string.sftp_attach_sending, p.fileName),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                    )
                }
            }
            AnimatedVisibility(visible = showFilterBar && activeProfileId != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = fileFilter,
                        onValueChange = { viewModel.setFileFilter(it) },
                        placeholder = {
                            Text(
                                if (filterMode == SftpViewModel.FilterMode.GLOB) "*.txt, config*" else "\\.(txt|md)$",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        textStyle = MaterialTheme.typography.bodySmall,
                        trailingIcon = if (fileFilter.isNotEmpty()) {
                            {
                                IconButton(onClick = { viewModel.setFileFilter("") }) {
                                    Icon(Icons.Filled.Close, contentDescription = null, modifier = Modifier.size(18.dp))
                                }
                            }
                        } else null,
                    )
                    Spacer(Modifier.width(8.dp))
                    FilterChip(
                        selected = filterMode == SftpViewModel.FilterMode.REGEX,
                        onClick = {
                            viewModel.setFilterMode(
                                if (filterMode == SftpViewModel.FilterMode.GLOB) SftpViewModel.FilterMode.REGEX
                                else SftpViewModel.FilterMode.GLOB,
                            )
                        },
                        label = {
                            Text(
                                if (filterMode == SftpViewModel.FilterMode.GLOB) stringResource(R.string.sftp_filter_mode_glob) else stringResource(R.string.sftp_filter_mode_regex),
                                style = MaterialTheme.typography.labelSmall,
                            )
                        },
                    )
                }
            }
            val sp = syncProgress
            if (sp != null) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    if (sp.totalBytes > 0) {
                        LinearProgressIndicator(
                            progress = { sp.fraction },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            buildString {
                                append("${sp.mode.label}: ${sp.transfersCompleted}/${sp.totalTransfers} files")
                                if (sp.deletes > 0 || sp.deletedDirs > 0) {
                                    val total = sp.deletes + sp.deletedDirs
                                    append(", $total deleted")
                                }
                                if (sp.errors > 0) append(" (${sp.errors} errors)")
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            "${Formatter.formatFileSize(context, sp.speed.toLong())}/s  ${sp.etaFormatted}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "${Formatter.formatFileSize(context, sp.bytes)} / ${Formatter.formatFileSize(context, sp.totalBytes)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        TextButton(onClick = { viewModel.cancelSync() }) {
                            Text(stringResource(R.string.common_cancel), style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            } else if (pastePendingCount > 0 && !loading) {
                // Persistent resume banner — a previous paste was interrupted
                // (process death, connection drop, explicit cancel) and the
                // queue still has PENDING rows. Stays visible across tab
                // switches and app restarts until the user resumes or
                // discards.
                var confirmDiscard by remember { mutableStateOf(false) }
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                stringResource(R.string.sftp_paste_unfinished),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                            Text(
                                "$pastePendingCount ${if (pastePendingCount == 1) "file" else "files"} · " +
                                    Formatter.formatFileSize(context, pastePendingBytes) + " remaining",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        }
                        TextButton(onClick = { confirmDiscard = true }) {
                            Text(stringResource(R.string.sftp_paste_discard))
                        }
                        Spacer(Modifier.width(4.dp))
                        Button(onClick = { viewModel.resumePasteQueue() }) {
                            Text(stringResource(R.string.sftp_paste_resume))
                        }
                    }
                }
                if (confirmDiscard) {
                    AlertDialog(
                        onDismissRequest = { confirmDiscard = false },
                        title = { Text(stringResource(R.string.sftp_paste_discard_title)) },
                        text = { Text(stringResource(R.string.sftp_paste_discard_body)) },
                        confirmButton = {
                            TextButton(onClick = {
                                viewModel.discardPasteQueue()
                                confirmDiscard = false
                            }) { Text(stringResource(R.string.sftp_paste_discard)) }
                        },
                        dismissButton = {
                            TextButton(onClick = { confirmDiscard = false }) { Text(stringResource(R.string.sftp_paste_keep)) }
                        },
                    )
                }
            } else if (loading) {
                val progress = transferProgress
                if (progress != null && (progress.totalBytes > 0 || progress.fileName.isNotEmpty())) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        if (progress.totalBytes > 0) {
                            LinearProgressIndicator(
                                progress = { progress.fraction },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 2.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                progress.fileName,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (progress.totalBytes > 0) {
                                Text(
                                    if (progress.isPercentage) "${(progress.fraction * 100).toInt()}%"
                                    else "${Formatter.formatFileSize(context, progress.transferredBytes)} / ${Formatter.formatFileSize(context, progress.totalBytes)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }

            if (connectedProfiles.isEmpty()) {
                EmptyState(onOpenUsbDrive = onOpenUsbDrive)
            } else {
                // Server tabs
                if (connectedProfiles.size > 1) {
                    val activeIndex = connectedProfiles.indexOfFirst { it.id == activeProfileId }
                        .coerceAtLeast(0)
                    PrimaryScrollableTabRow(
                        selectedTabIndex = activeIndex,
                        modifier = Modifier.fillMaxWidth(),
                        edgePadding = 8.dp,
                    ) {
                        connectedProfiles.forEach { profile ->
                            Tab(
                                selected = profile.id == activeProfileId,
                                onClick = { viewModel.selectProfile(profile.id) },
                                text = {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        if (profile.isLocal) {
                                            Icon(
                                                Icons.Filled.Folder,
                                                contentDescription = null,
                                                modifier = Modifier.size(14.dp),
                                            )
                                        } else if (profile.isRoot) {
                                            Icon(
                                                Icons.Filled.Security,
                                                contentDescription = null,
                                                modifier = Modifier.size(14.dp),
                                            )
                                        } else if (profile.isSaf) {
                                            Icon(
                                                Icons.Filled.FolderOpen,
                                                contentDescription = null,
                                                modifier = Modifier.size(14.dp),
                                            )
                                        } else if (profile.isRclone) {
                                            Icon(
                                                Icons.Filled.Cloud,
                                                contentDescription = null,
                                                modifier = Modifier.size(14.dp),
                                            )
                                        }
                                        Text(profile.label, maxLines = 1)
                                    }
                                },
                            )
                        }
                    }
                }

                // Storage permission banner for local file browser
                if (viewModel.needsStoragePermission) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    val intent = android.content.Intent(
                                        android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                        android.net.Uri.parse("package:${context.packageName}"),
                                    )
                                    context.startActivity(intent)
                                }
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                Icons.Filled.Folder,
                                null,
                                tint = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.size(28.dp),
                            )
                            Spacer(Modifier.width(14.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    stringResource(R.string.sftp_storage_permission_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                )
                                Text(
                                    stringResource(R.string.sftp_storage_permission_body),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.8f),
                                )
                            }
                        }
                    }
                }

                // Clipboard banner
                fileClipboard?.let { cb ->
                    Surface(tonalElevation = 2.dp) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                if (cb.isCut) Icons.Filled.ContentCut else Icons.Filled.FileCopy,
                                null,
                                modifier = Modifier.size(16.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                if (cb.isCut) {
                                    stringResource(
                                        if (cb.entries.size > 1) R.string.sftp_items_cut_plural else R.string.sftp_items_cut,
                                        cb.entries.size,
                                    )
                                } else {
                                    stringResource(
                                        if (cb.entries.size > 1) R.string.sftp_items_copied_plural else R.string.sftp_items_copied,
                                        cb.entries.size,
                                    )
                                },
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { viewModel.clearClipboard() }) {
                                Text(stringResource(R.string.common_cancel))
                            }
                        }
                    }
                }

                // File list — always renders the LazyColumn so the parent-dir
                // "..\" row stays available even when the directory is empty.
                // Horizontal-drag handling (tab-swipe + fast-flick→up, #89)
                // lives at the NavHost level via `pagerSwipeOverride`; this
                // composable just focuses on list rendering.
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    // ".." parent directory entry
                    if (currentPath != "/" && currentPath.isNotEmpty()) {
                        item(key = "__parent__") {
                            ListItem(
                                headlineContent = { Text("..") },
                                supportingContent = { Text(stringResource(R.string.sftp_parent_directory)) },
                                leadingContent = {
                                    Icon(
                                        Icons.AutoMirrored.Filled.ArrowBack,
                                        contentDescription = stringResource(R.string.sftp_navigate_up_icon),
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                },
                                modifier = Modifier.clickable { viewModel.navigateUp() },
                            )
                        }
                    }
                    if (entries.isEmpty() && !loading) {
                        item(key = "__empty__") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 48.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    stringResource(R.string.sftp_empty_directory),
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    itemsIndexed(entries, key = { index, entry -> "${activeProfileId}:${index}:${entry.path}" }) { _, entry ->
                            FileListItem(
                                entry = entry,
                                showHidden = showHidden,
                                selected = entry.path in selectedPaths,
                                selectionActive = selectionMode,
                                agentServing = entry.path in agentServedPaths,
                                onToggleSelect = { viewModel.toggleSelection(entry) },
                                onEnterSelection = { viewModel.toggleSelection(entry) },
                                onPermissions = if (viewModel.supportsPermissions()) {
                                    { viewModel.openChmodDialog(entry) }
                                } else null,
                                onOwnership = if (viewModel.supportsOwnership()) {
                                    { viewModel.openChownDialog(entry) }
                                } else null,
                                onTap = {
                                    if (selectionMode) {
                                        viewModel.toggleSelection(entry)
                                    } else if (chatAttachActive) {
                                        // Chat attach pick: tapping a file
                                        // confirms it into the chat composer;
                                        // folders keep navigating. Root (/) is
                                        // excluded from ChatRemoteReader.
                                        if (entry.isDirectory) {
                                            viewModel.navigateTo(entry.path)
                                        } else if (!viewModel.isRootProfile()) {
                                            viewModel.confirmChatAttach(entry)
                                            onChatAttachFinished()
                                        }
                                    } else if (attachActive) {
                                        // Attach picker mode: only folder-navigation taps do
                                        // anything; file taps are no-op so the user can't
                                        // accidentally trigger a download / preview / play.
                                        if (entry.isDirectory) viewModel.navigateTo(entry.path)
                                    } else if (entry.isDirectory) {
                                        viewModel.navigateTo(entry.path)
                                    } else if (sh.haven.feature.preview.markdown.MarkdownLinks.isMarkdownFile(entry.name)) {
                                        // Markdown reads better rendered; Edit in the
                                        // preview (or long-press) still opens the editor.
                                        viewModel.openMarkdownPreview(entry)
                                    } else if (sh.haven.feature.editor.TextMateSupport.scopeForFileName(entry.name) != null) {
                                        viewModel.openInEditor(entry)
                                    } else if (entry.isMediaFile(mediaExtensions)) {
                                        // Media file across any backend (Local, Rclone, SMB, SFTP,
                                        // Root, SAF): play in-app via Media3 with automatic local
                                        // FFmpeg/HLS fallback (#961).
                                        viewModel.openInAppPlayer(entry)
                                    } else if (viewModel.isLocalProfile()) {
                                        // Open local file with system app
                                        try {
                                            val file = java.io.File(entry.path)
                                            val uri = androidx.core.content.FileProvider.getUriForFile(
                                                context, "${context.packageName}.fileprovider", file
                                            )
                                            val ext = file.extension.lowercase()
                                            val mime = android.webkit.MimeTypeMap.getSingleton()
                                                .getMimeTypeFromExtension(ext) ?: "*/*"
                                            val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                                                setDataAndType(uri, mime)
                                                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                            }
                                            context.startActivity(intent)
                                        } catch (_: Exception) {
                                            scope.launch {
                                                @Suppress("LocalContextGetResourceValueCall")
                                                snackbarHostState.showSnackbar(context.getString(R.string.sftp_no_app_to_open))
                                            }
                                        }
                                    } else if (isLikelyTextFile(entry.name)) {
                                        // #415: plain-text / extensionless files (common in Termux
                                        // and other SAF/SSH trees) have no TextMate grammar, so a tap
                                        // fell through to nothing. Open them in the editor — same as
                                        // the long-press "Open in editor". Local files are handled
                                        // above (system app); this covers SAF/SFTP/SMB/rclone.
                                        viewModel.openInEditor(entry)
                                    } else {
                                        // No known handler for this extension: default the tap
                                        // to the long-press "Open with…" chooser instead of doing
                                        // nothing — the user picks the app (or cancels) there.
                                        viewModel.openWithExternalApp(entry)
                                    }
                                },
                                onDownload = {
                                    pendingDownload = entry
                                    downloadLauncher.launch(entry.name to viewModel.mimeTypeForDownload(entry))
                                },
                                onDelete = { viewModel.deleteEntry(entry) },
                                onCopyPath = {
                                    clipboardManager.setText(AnnotatedString(entry.path))
                                    @Suppress("LocalContextGetResourceValueCall")
                                    val pathCopiedMsg = context.getString(R.string.sftp_path_copied)
                                    scope.launch {
                                        snackbarHostState.showSnackbar(pathCopiedMsg)
                                    }
                                },
                                onCopy = { viewModel.copyToClipboard(listOf(entry), isCut = false) },
                                onCut = { viewModel.copyToClipboard(listOf(entry), isCut = true) },
                                onMediaSheet = if (!entry.isDirectory && entry.isMediaFile(mediaExtensions)) {
                                    { viewModel.openMediaSheet(entry) }
                                } else null,
                                onPlayInBrowser = if (!entry.isDirectory && entry.isMediaFile(mediaExtensions)) {
                                    { viewModel.playInBrowser(entry) }
                                } else null,
                                onStream = if (!entry.isDirectory && entry.isMediaFile(mediaExtensions)) {
                                    { viewModel.streamFile(entry) }
                                } else null,
                                onStreamFolder = if (entry.isDirectory) {
                                    { viewModel.streamFolder(entry.path) }
                                } else null,
                                onOpenWith = if (!entry.isDirectory) {
                                    { viewModel.openWithExternalApp(entry) }
                                } else null,
                                onPlay = if (!entry.isDirectory && entry.isMediaFile(mediaExtensions)) {
                                    { viewModel.openInAppPlayer(entry) }
                                } else null,
                                onSync = if (isRclone && entry.isDirectory) {
                                    { viewModel.showSyncDialog(entry.path) }
                                } else null,
                                onRename = { showRenameDialog = entry },
                                onShareLink = if (isRclone && capabilities.publicLink) {
                                    { viewModel.sharePublicLink(entry) }
                                } else null,
                                onFolderSize = if (isRclone && entry.isDirectory) {
                                    { viewModel.calculateFolderSize(entry) }
                                } else null,
                                onOpenInEditor = if (!entry.isDirectory) {
                                    { viewModel.openInEditor(entry) }
                                } else null,
                                onPreview = if (!entry.isDirectory && sh.haven.feature.preview.markdown.MarkdownLinks.isMarkdownFile(entry.name)) {
                                    { viewModel.openMarkdownPreview(entry) }
                                } else null,
                                onOpenInImageTools = if (!entry.isDirectory && isImageFile(entry.name)) {
                                    { viewModel.openInImageTools(entry) }
                                } else null,
                                onExtractArchive = if (!entry.isDirectory && isArchiveFile(entry.name) && viewModel.isLocalProfile()) {
                                    { viewModel.openArchiveExtraction(entry) }
                                } else null,
                                onEncrypt = if (!entry.isDirectory && !entry.name.endsWith(".age")) {
                                    { showEncryptSheet = entry }
                                } else null,
                                onDecrypt = if (!entry.isDirectory && entry.name.endsWith(".age")) {
                                    { viewModel.decryptFile(entry) }
                                } else null,
                            )
                        }
                    }  // LazyColumn
            }
        }
    }

    // Permissions dialog — opened either for a single entry (context
    // menu → Permissions…) or for the current multi-selection (selection
    // top bar → shield icon).
    chmodRequest?.let { req ->
        val title = if (req.batch) {
            stringResource(R.string.sftp_permissions_dialog_title_batch, selectedPaths.size)
        } else {
            req.entry?.name ?: stringResource(R.string.sftp_permissions_dialog_title)
        }
        ChmodDialog(
            initialMode = req.currentMode,
            title = title,
            onDismiss = { viewModel.dismissChmodDialog() },
            onApply = { mode ->
                if (req.batch) viewModel.chmodSelected(mode)
                else req.entry?.let { viewModel.chmodEntry(it, mode) }
                viewModel.dismissChmodDialog()
            },
        )
    }

    // Ownership dialog — single entry via context menu, or batch via
    // selection top bar → person icon.
    chownRequest?.let { req ->
        val title = if (req.batch) {
            stringResource(R.string.sftp_ownership_dialog_title_batch, selectedPaths.size)
        } else {
            req.entry?.name ?: stringResource(R.string.sftp_ownership_dialog_title)
        }
        ChownDialog(
            title = title,
            initialOwner = req.currentOwner,
            onDismiss = { viewModel.dismissChownDialog() },
            onApply = { owner ->
                if (req.batch) viewModel.chownSelected(owner)
                else req.entry?.let { viewModel.chownEntry(it, owner) }
                viewModel.dismissChownDialog()
            },
        )
    }

    // New Folder dialog
    if (showNewFolderDialog) {
        var folderName by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showNewFolderDialog = false },
            title = { Text(stringResource(R.string.sftp_new_folder_title)) },
            text = {
                OutlinedTextField(
                    value = folderName,
                    onValueChange = { folderName = it },
                    label = { Text(stringResource(R.string.sftp_folder_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showNewFolderDialog = false
                        viewModel.createDirectory(folderName)
                    },
                    enabled = folderName.isNotBlank(),
                ) { Text(stringResource(R.string.sftp_create)) }
            },
            dismissButton = {
                TextButton(onClick = { showNewFolderDialog = false }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }

    // Upload conflict dialog
    uploadConflict?.let { conflict ->
        AlertDialog(
            onDismissRequest = { viewModel.resolveConflict(SftpViewModel.ConflictChoice.SKIP) },
            title = { Text(stringResource(R.string.sftp_file_already_exists)) },
            text = { Text(stringResource(R.string.sftp_file_exists_message, conflict.fileName)) },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { viewModel.resolveConflict(SftpViewModel.ConflictChoice.REPLACE) }) {
                        Text(stringResource(R.string.sftp_replace))
                    }
                    TextButton(onClick = { viewModel.resolveConflict(SftpViewModel.ConflictChoice.REPLACE_ALL) }) {
                        Text(stringResource(R.string.sftp_replace_all))
                    }
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { viewModel.resolveConflict(SftpViewModel.ConflictChoice.SKIP) }) {
                        Text(stringResource(R.string.sftp_skip))
                    }
                    TextButton(onClick = { viewModel.resolveConflict(SftpViewModel.ConflictChoice.SKIP_ALL) }) {
                        Text(stringResource(R.string.sftp_skip_all))
                    }
                }
            },
        )
    }

    // Paste-time conflict dialog (Windows Explorer-style: Resume / Overwrite /
    // Skip / Rename, with an "Apply to all" checkbox for batch paste).
    pasteConflict?.let { prompt ->
        PasteConflictDialog(prompt = prompt)
    }

    // Sync dialog
    if (showSyncDialog) {
        val savedSyncProfiles by viewModel.savedSyncProfiles.collectAsState()
        val activeSavedSyncProfileId by viewModel.activeSavedSyncProfileId.collectAsState()
        SyncDialog(
            source = syncDialogSource ?: "",
            remotes = availableRemotes,
            savedProfiles = savedSyncProfiles,
            activeSavedProfileId = activeSavedSyncProfileId,
            onLoadSavedProfile = viewModel::setActiveSavedSyncProfileId,
            onSaveProfile = viewModel::saveSyncProfile,
            onDeleteSavedProfile = viewModel::deleteSyncProfile,
            onDismiss = {
                viewModel.setActiveSavedSyncProfileId(null)
                viewModel.dismissSyncDialog()
            },
            onStart = { config -> viewModel.startSync(config) },
        )
    }

    // Dry run results
    dryRunResult?.let { result ->
        AlertDialog(
            onDismissRequest = { viewModel.dismissDryRunResult() },
            title = { Text(stringResource(R.string.sftp_dry_run_results)) },
            text = { Text(result) },
            confirmButton = {
                TextButton(onClick = { viewModel.dismissDryRunResult() }) {
                    Text(stringResource(R.string.common_ok))
                }
            },
        )
    }

    // Rename dialog
    showRenameDialog?.let { entry ->
        var newName by remember(entry) { mutableStateOf(entry.name) }
        AlertDialog(
            onDismissRequest = { showRenameDialog = null },
            title = { Text(stringResource(R.string.sftp_rename_title)) },
            text = {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    label = { Text(stringResource(R.string.sftp_new_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRenameDialog = null
                        viewModel.renameEntry(entry, newName)
                    },
                    enabled = newName.isNotBlank() && newName != entry.name,
                ) { Text(stringResource(R.string.common_rename)) }
            },
            dismissButton = {
                TextButton(onClick = { showRenameDialog = null }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }

    // #415: confirm removing a SAF "local folder" location. Only Haven's access to
    // the folder is dropped — the files themselves are untouched.
    safToRemove?.let { profile ->
        AlertDialog(
            onDismissRequest = { safToRemove = null },
            icon = { Icon(Icons.Filled.LinkOff, contentDescription = null) },
            title = { Text(stringResource(R.string.sftp_remove_folder_title)) },
            text = { Text(stringResource(R.string.sftp_remove_folder_message, profile.label)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.removeSafFolder(profile.id)
                    safToRemove = null
                }) { Text(stringResource(R.string.sftp_remove_folder_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { safToRemove = null }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }

    if (sftpShareUiState.visible) {
        SftpShareDialog(
            uiState = sftpShareUiState,
            shareState = sftpShareState,
            savedSshKeys = savedSshKeysForShare,
            onPickSafFolder = { uri -> sftpShareViewModel.onSafFolderPicked(uri) },
            onPortChange = { sftpShareViewModel.updatePortText(it) },
            onUsernameChange = { sftpShareViewModel.updateUsername(it) },
            onReadOnlyChange = { sftpShareViewModel.updateReadOnly(it) },
            onDurationChange = { sftpShareViewModel.updateDurationMinutes(it) },
            onPastedKeyChange = { sftpShareViewModel.updatePastedPublicKey(it) },
            onNewKeyAllowWriteChange = { sftpShareViewModel.updateNewKeyAllowWrite(it) },
            onAddPastedKey = { sftpShareViewModel.addPastedClientKey() },
            onAddSavedKey = { sftpShareViewModel.addSavedSshKey(it) },
            onRevokeKey = { sftpShareViewModel.revokeAuthorizedKey(it) },
            onDisconnectClient = { sftpShareViewModel.disconnectClient(it) },
            onStart = { sftpShareViewModel.startSharing() },
            onStop = { sftpShareViewModel.stopSharing() },
            onDismiss = { sftpShareViewModel.dismissDialog() },
        )
    }

    // age encrypt dialog — pick a stored identity and/or paste a recipient
    showEncryptSheet?.let { entry ->
        val identities by viewModel.ageIdentities.collectAsState()
        AgeEncryptDialog(
            entry = entry,
            identities = identities,
            onDismiss = { showEncryptSheet = null },
            onEncrypt = { recipients ->
                showEncryptSheet = null
                viewModel.encryptFile(entry, recipients)
            },
        )
    }

    // Media actions bottom sheet — primary entry for ffmpeg-powered features
    mediaSheetEntry?.let { entry ->
        MediaActionsSheet(
            entry = entry,
            onDismiss = { viewModel.dismissMediaSheet() },
            onMediaInfo = { viewModel.loadMediaInfo(entry) },
            onTrim = { viewModel.openTrimDialog(entry) },
            onExtractAudio = { viewModel.openExtractAudioDialog(entry) },
            onContactSheet = { viewModel.openContactSheetDialog(entry) },
            onConvert = { viewModel.openConvertDialog(entry) },
        )
    }

    mediaInfoState?.let { state ->
        MediaInfoDialog(state = state, onDismiss = { viewModel.dismissMediaInfo() })
    }

    trimDialogEntry?.let { entry ->
        TrimDialog(
            entry = entry,
            onDismiss = { viewModel.dismissTrimDialog() },
            onConfirm = { start, end, out ->
                viewModel.dismissTrimDialog()
                viewModel.trimFile(entry, start, end, out)
            },
        )
    }

    extractAudioDialogEntry?.let { entry ->
        ExtractAudioDialog(
            entry = entry,
            onDismiss = { viewModel.dismissExtractAudioDialog() },
            onConfirm = { codec, bitrate, out ->
                viewModel.dismissExtractAudioDialog()
                viewModel.extractAudio(entry, codec, bitrate, out)
            },
        )
    }

    contactSheetDialogEntry?.let { entry ->
        ContactSheetDialog(
            entry = entry,
            onDismiss = { viewModel.dismissContactSheetDialog() },
            onConfirm = { cols, rows, tw, th, out ->
                viewModel.dismissContactSheetDialog()
                viewModel.makeContactSheet(entry, cols, rows, tw, th, out)
            },
        )
    }

    // Convert format picker + filter UI + preview
    convertDialogEntry?.let { entry ->
        val isAudioOnlyInput = !inputHasVideo

        // Container format options
        val containers = if (isAudioOnlyInput) {
            listOf("mp3" to "MP3", "wav" to "WAV", "ogg" to "OGG", "opus" to "Opus", "flac" to "FLAC", "m4a" to "M4A")
        } else {
            listOf("mp4" to "MP4", "mkv" to "MKV", "webm" to "WebM", "mov" to "MOV", "avi" to "AVI", "mpegts" to "MPEG-TS")
        }
        // Video encoder options (filtered by container)
        val videoEncoders = listOf(
            "libx264" to "H.264 (x264)", "libx265" to "H.265 (x265)",
            "libvpx-vp9" to "VP9", "libvpx" to "VP8",
            "mpeg4" to "MPEG-4", "copy" to "Copy (no re-encode)",
        )
        // Audio encoder options
        val audioEncoders = listOf(
            "aac" to "AAC", "libmp3lame" to "MP3 (LAME)", "libopus" to "Opus",
            "libvorbis" to "Vorbis", "pcm_s16le" to "PCM 16-bit",
            "flac" to "FLAC", "copy" to "Copy (no re-encode)",
        )

        // Default container matches the source extension where possible so
        // that copy+copy remux works out of the box without changing anything.
        val sourceExt = entry.name.substringAfterLast('.', "").lowercase()
        val defaultContainer = when (sourceExt) {
            // Video containers we expose
            "mp4", "mkv", "webm", "mov", "avi" -> sourceExt
            "m4v" -> "mp4"
            "ts", "mpg", "mpeg" -> "mpegts"
            // Audio containers we expose
            "mp3", "wav", "ogg", "opus", "flac", "m4a" -> sourceExt
            "aac" -> "m4a"
            else -> if (isAudioOnlyInput) "mp3" else "mp4"
        }
        // Agent prefill — when the dialog was opened by an MCP
        // open_convert_dialog_with_args verb, the supplied container /
        // codec choices override our extension-based defaults so the
        // user sees what the agent suggested. Read once per entry.
        val agentPrefill = remember(entry) { viewModel.convertDialogPrefill.value }
        var selectedContainer by rememberSaveable(entry) {
            mutableStateOf(agentPrefill?.container ?: defaultContainer)
        }
        // Default both encoders to "copy" (stream remux) — fastest, lossless,
        // works instantly when the source codecs fit the chosen container.
        // User can switch to a real encoder if they need to transcode.
        var selectedVideoEnc by rememberSaveable(entry) {
            mutableStateOf(agentPrefill?.videoEncoder ?: "copy")
        }
        var selectedAudioEnc by rememberSaveable(entry) {
            mutableStateOf(agentPrefill?.audioEncoder ?: "copy")
        }
        val filterState = rememberSaveable(saver = FilterState.Saver) { FilterState() }
        val compressionState = rememberSaveable(saver = CompressionState.Saver) { CompressionState() }
        val isAudioOnly = isAudioOnlyInput
        var previewSeek by rememberSaveable { mutableFloatStateOf(0f) }
        var previewStale by rememberSaveable { mutableStateOf(false) }
        // For rclone profiles: default to streaming over HTTP (fast); user
        // can force a full download for offline conversion or reliability.
        var downloadFirst by rememberSaveable { mutableStateOf(false) }
        // Where to save the transcoded file — Downloads (local) or alongside
        // the source (which uploads back to cloud/SFTP/SMB for remote profiles).
        var destinationKey by rememberSaveable { mutableStateOf("downloads") }

        // Prepare preview (probe duration, cache remote file) on dialog open
        LaunchedEffect(entry) {
            viewModel.preparePreview(entry)
        }

        // If the probe reveals the input is audio-only AND the current container
        // is a video-only container, switch to a sensible audio container
        // matching the source extension (keeping the copy+copy default intact).
        LaunchedEffect(isAudioOnlyInput) {
            if (isAudioOnlyInput && selectedContainer in listOf("mp4", "mkv", "webm", "mov", "avi", "mpegts")) {
                selectedContainer = when (sourceExt) {
                    "mp3", "wav", "ogg", "opus", "flac", "m4a" -> sourceExt
                    "aac" -> "m4a"
                    else -> "mp3"
                }
            }
        }

        // When the user changes video encoder, re-seed the CRF to that
        // encoder's neutral default so the slider position stays meaningful
        // (CRF 23 means something very different for x264 vs VP9).
        LaunchedEffect(selectedVideoEnc) {
            if (selectedVideoEnc != "copy") compressionState.rebaseForEncoder(selectedVideoEnc)
        }

        // Set initial seek to 10% once duration is known
        LaunchedEffect(previewDuration) {
            if (previewDuration > 0 && previewSeek == 0f) {
                previewSeek = (previewDuration * 0.1).toFloat()
            }
        }

        val onDismiss = {
            viewModel.dismissConvertDialog()
        }
        val guestFfmpegState by viewModel.guestFfmpegState.collectAsState()
        val bundledFfmpeg = viewModel.bundledFfmpegAvailable
        var useGuestFfmpeg by remember(entry.path, bundledFfmpeg, guestFfmpegState.ready, agentPrefill?.useGuestFfmpeg) {
            val requested = agentPrefill?.useGuestFfmpeg
            mutableStateOf(
                when {
                    requested == true && guestFfmpegState.ready -> true
                    requested == false && bundledFfmpeg -> false
                    else -> !bundledFfmpeg && guestFfmpegState.ready
                },
            )
        }

        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.sftp_convert_title)) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(entry.name, style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(12.dp))

                    // --- Preview area (video files only) ---
                    if (!isAudioOnly) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(180.dp)
                                .clip(MaterialTheme.shapes.medium)
                                .background(MaterialTheme.colorScheme.surfaceVariant),
                        ) {
                            when (val ps = previewState) {
                                is SftpViewModel.PreviewState.Idle -> {
                                    Text(
                                        stringResource(R.string.sftp_preview_preparing_long),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                is SftpViewModel.PreviewState.Generating -> {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        CircularProgressIndicator(modifier = Modifier.size(32.dp))
                                        if (previewIsRemote) {
                                            Spacer(Modifier.height(8.dp))
                                            Text(
                                                stringResource(R.string.sftp_preview_fetching_cloud),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                                is SftpViewModel.PreviewState.Ready -> {
                                    val bitmap = remember(ps.imagePath) {
                                        BitmapFactory.decodeFile(ps.imagePath)
                                    }
                                    if (bitmap != null) {
                                        Image(
                                            bitmap = bitmap.asImageBitmap(),
                                            contentDescription = stringResource(R.string.sftp_preview_frame_desc),
                                            contentScale = ContentScale.Fit,
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .clickable { viewModel.setFullscreenPreview(true) },
                                        )
                                    }
                                    if (previewStale) {
                                        Text(
                                            stringResource(R.string.sftp_preview_tap_to_refresh),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier
                                                .align(Alignment.BottomEnd)
                                                .background(
                                                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.8f),
                                                    shape = MaterialTheme.shapes.small,
                                                )
                                                .padding(horizontal = 6.dp, vertical = 2.dp),
                                        )
                                    }
                                }
                                is SftpViewModel.PreviewState.Failed -> {
                                    Text(
                                        ps.error,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                        }

                        // Seek slider + Preview button
                        if (previewDuration > 0) {
                            Spacer(Modifier.height(4.dp))
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Slider(
                                    value = previewSeek,
                                    onValueChange = { previewSeek = it; previewStale = true },
                                    valueRange = 0f..previewDuration.toFloat(),
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    formatTimestamp(previewSeek.toDouble()),
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.padding(start = 4.dp),
                                )
                            }
                        }

                        // Preview button
                        FilledTonalButton(
                            onClick = {
                                previewStale = false
                                viewModel.previewFrame(
                                    previewSeek.toDouble(),
                                    filterState.buildVideoFilters(),
                                )
                            },
                            enabled = previewState !is SftpViewModel.PreviewState.Generating,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.sftp_preview))
                        }

                        Spacer(Modifier.height(12.dp))
                        HorizontalDivider()
                        Spacer(Modifier.height(8.dp))
                    }

                    // Format selection — container + encoder dropdowns
                    Text(stringResource(R.string.sftp_convert_container), style = MaterialTheme.typography.labelMedium)
                    DropdownSelector(
                        options = containers,
                        selected = selectedContainer,
                        onSelect = { selectedContainer = it },
                    )
                    Spacer(Modifier.height(8.dp))

                    if (!isAudioOnly) {
                        Text(stringResource(R.string.sftp_convert_video_encoder), style = MaterialTheme.typography.labelMedium)
                        DropdownSelector(
                            options = videoEncoders,
                            selected = selectedVideoEnc,
                            onSelect = { selectedVideoEnc = it },
                        )
                        Spacer(Modifier.height(8.dp))
                    }

                    Text(stringResource(R.string.sftp_convert_audio_encoder), style = MaterialTheme.typography.labelMedium)
                    DropdownSelector(
                        options = audioEncoders,
                        selected = selectedAudioEnc,
                        onSelect = { selectedAudioEnc = it },
                    )
                    Spacer(Modifier.height(12.dp))

                    // Output destination selector
                    Text(stringResource(R.string.sftp_convert_save_to), style = MaterialTheme.typography.labelMedium)
                    val sourceFolderLabel = when {
                        viewModel.isLocalProfile() || viewModel.isRootProfile() -> stringResource(R.string.sftp_convert_dest_same_folder_local)
                        isRclone -> stringResource(R.string.sftp_convert_dest_same_folder_cloud)
                        else -> stringResource(R.string.sftp_convert_dest_same_folder_server)
                    }
                    val destinationOptions = if (convertDialogIsSharedStream) {
                        listOf("downloads" to stringResource(R.string.sftp_convert_dest_downloads))
                    } else {
                        listOf(
                            "downloads" to stringResource(R.string.sftp_convert_dest_downloads),
                            "source" to sourceFolderLabel,
                        )
                    }
                    destinationOptions.forEach { (key, label) ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { destinationKey = key }
                                .padding(vertical = 2.dp),
                        ) {
                            RadioButton(
                                selected = destinationKey == key,
                                onClick = { destinationKey = key },
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(label)
                        }
                    }
                    Spacer(Modifier.height(8.dp))

                    // "Download first" toggle — rclone only. By default Haven
                    // streams the file directly into ffmpeg via HTTP (fast);
                    // enabling this forces a full download before transcode,
                    // useful for offline conversion or flaky connections.
                    if (isRclone) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { downloadFirst = !downloadFirst }
                                .padding(vertical = 4.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    stringResource(R.string.sftp_convert_download_first),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Text(
                                    if (downloadFirst) {
                                        stringResource(R.string.sftp_convert_download_first_on)
                                    } else {
                                        stringResource(R.string.sftp_convert_download_first_off)
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            androidx.compose.material3.Switch(
                                checked = downloadFirst,
                                onCheckedChange = { downloadFirst = it },
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                    }

                    // Compression section (collapsible) — visible when the
                    // user is actually re-encoding. The copy encoder does a
                    // remux and takes no quality / scale flags, so we hide
                    // the whole panel to avoid misleading users.
                    if (selectedVideoEnc != "copy" || selectedAudioEnc != "copy") {
                        CompressionSection(
                            state = compressionState,
                            audioOnly = isAudioOnly || selectedVideoEnc == "copy",
                            videoEncoder = selectedVideoEnc,
                            onChanged = { previewStale = true },
                        )
                        Spacer(Modifier.height(4.dp))
                    }

                    // Filter section (collapsible)
                    FilterSection(
                        state = filterState,
                        isAudioOnly = isAudioOnly,
                        onFilterChanged = { previewStale = true },
                    )

                    // Audio preview playback
                    if (previewDuration > 0) {
                        Spacer(Modifier.height(8.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            when (audioPreviewState) {
                                is SftpViewModel.AudioPreviewState.Playing -> {
                                    FilledTonalButton(
                                        onClick = { viewModel.stopAudioPreview() },
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Icon(Icons.Filled.Stop, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text(stringResource(R.string.sftp_preview_stop))
                                    }
                                }
                                is SftpViewModel.AudioPreviewState.Generating -> {
                                    FilledTonalButton(
                                        onClick = {},
                                        enabled = false,
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                                        Spacer(Modifier.width(4.dp))
                                        Text(stringResource(R.string.sftp_preview_preparing))
                                    }
                                }
                                else -> {
                                    FilledTonalButton(
                                        onClick = {
                                            viewModel.previewAudio(
                                                previewSeek.toDouble(),
                                                filterState.buildAudioFilters(),
                                                filterState.buildVideoFilters(),
                                            )
                                        },
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text(stringResource(R.string.sftp_preview_play5s))
                                    }
                                }
                            }
                        }
                        if (audioPreviewState is SftpViewModel.AudioPreviewState.Failed) {
                            Text(
                                (audioPreviewState as SftpViewModel.AudioPreviewState.Failed).error,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                    }

                    // Guest Linux FFmpeg toggle / installer (#961)
                    if (guestFfmpegState.ready && bundledFfmpeg) {
                        Spacer(Modifier.height(10.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    stringResource(R.string.sftp_convert_use_guest_ffmpeg),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Text(
                                    stringResource(R.string.sftp_convert_use_guest_ffmpeg_help),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            androidx.compose.material3.Switch(
                                checked = useGuestFfmpeg,
                                onCheckedChange = { useGuestFfmpeg = it },
                            )
                        }
                    } else if (guestFfmpegState.ready && !bundledFfmpeg) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            stringResource(R.string.sftp_convert_guest_ffmpeg_ready),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    } else if (!guestFfmpegState.ready && guestFfmpegState.canInstall) {
                        Spacer(Modifier.height(10.dp))
                        androidx.compose.material3.OutlinedButton(
                            onClick = { viewModel.installGuestFfmpegTools() },
                            enabled = !guestFfmpegState.installing,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            if (guestFfmpegState.installing) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.sftp_convert_installing_guest_ffmpeg))
                            } else {
                                Text(stringResource(R.string.sftp_convert_install_guest_ffmpeg))
                            }
                        }
                        guestFfmpegState.error?.let { err ->
                            Text(
                                err,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                    }

                    // Live CLI preview
                    Spacer(Modifier.height(12.dp))
                    val cliPreview = remember(
                        selectedContainer, selectedVideoEnc, selectedAudioEnc,
                        filterState.brightness, filterState.contrast,
                        filterState.saturation, filterState.gamma,
                        filterState.sharpen, filterState.denoise,
                        filterState.stabilize, filterState.autoColor,
                        filterState.speed, filterState.rotation,
                        filterState.volume, filterState.normalizeAudio,
                        compressionState.crf, compressionState.preset,
                        compressionState.scaleHeight, compressionState.audioBitrate,
                    ) {
                        val cmd = sh.haven.core.ffmpeg.TranscodeCommand("input", "output.$selectedContainer")
                        if (!isAudioOnly) {
                            cmd.videoCodec(selectedVideoEnc)
                            if (selectedVideoEnc != "copy") {
                                if (compressionState.crf > 0) cmd.crf(compressionState.crf)
                                if (selectedVideoEnc == "libx264" || selectedVideoEnc == "libx265") {
                                    cmd.preset(compressionState.preset)
                                }
                                if (selectedVideoEnc == "libvpx-vp9") cmd.extra("-b:v", "0")
                                compressionState.scaleHeight?.let { cmd.scale("-2:$it") }
                            }
                        } else {
                            cmd.extra("-vn")
                        }
                        cmd.audioCodec(selectedAudioEnc)
                        if (compressionState.audioBitrate != null &&
                            selectedAudioEnc != "copy" && selectedAudioEnc != "flac") {
                            cmd.audioBitrate(compressionState.audioBitrate!!)
                        }
                        cmd.videoFilters(filterState.buildVideoFilters())
                            .audioFilters(filterState.buildAudioFilters())
                        "ffmpeg " + cmd.build().joinToString(" ") { arg ->
                            if (arg.contains(',') || arg.contains('=')) "\"$arg\"" else arg
                        }
                    }
                    SelectionContainer {
                        Text(
                            cliPreview,
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(
                                    MaterialTheme.colorScheme.surfaceVariant,
                                    shape = MaterialTheme.shapes.small,
                                )
                                .padding(8.dp),
                        )
                    }
                }
            },
            confirmButton = {
                val canConvert = bundledFfmpeg || guestFfmpegState.ready
                TextButton(
                    enabled = canConvert,
                    onClick = {
                        val isSharedStream = convertDialogIsSharedStream
                        viewModel.dismissConvertDialog(releaseSharedSource = !isSharedStream)
                        viewModel.convertFile(
                            entry = entry,
                            container = selectedContainer,
                            videoEncoder = if (isAudioOnly) null else selectedVideoEnc,
                            audioEncoder = selectedAudioEnc,
                            videoFilters = filterState.buildVideoFilters(),
                            audioFilters = filterState.buildAudioFilters(),
                            downloadFirst = downloadFirst,
                            destination = if (!isSharedStream && destinationKey == "source") {
                                ConvertDestination.SOURCE_FOLDER
                            } else {
                                ConvertDestination.DOWNLOADS
                            },
                            crf = compressionState.crf,
                            preset = compressionState.preset,
                            scaleHeight = compressionState.scaleHeight,
                            audioBitrate = compressionState.audioBitrate,
                            useGuestFfmpeg = useGuestFfmpeg,
                        )
                    },
                ) { Text(stringResource(R.string.sftp_convert)) }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
            },
        )

        // Fullscreen preview overlay
        if (showFullscreenPreview) {
            val ps = previewState
            if (ps is SftpViewModel.PreviewState.Ready) {
                val fullBitmap = remember(ps.imagePath) {
                    BitmapFactory.decodeFile(ps.imagePath)
                }
                if (fullBitmap != null) {
                    androidx.compose.ui.window.Dialog(
                        onDismissRequest = { viewModel.setFullscreenPreview(false) },
                        properties = androidx.compose.ui.window.DialogProperties(
                            usePlatformDefaultWidth = false,
                        ),
                    ) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .fillMaxSize()
                                .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.9f))
                                .clickable { viewModel.setFullscreenPreview(false) },
                        ) {
                            Image(
                                bitmap = fullBitmap.asImageBitmap(),
                                contentDescription = stringResource(R.string.sftp_fullscreen_preview),
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(16.dp),
                            )
                            // Timestamp badge
                            Text(
                                formatTimestamp(previewSeek.toDouble()),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.inverseOnSurface,
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(bottom = 32.dp)
                                    .background(
                                        MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.7f),
                                        shape = MaterialTheme.shapes.small,
                                    )
                                    .padding(horizontal = 12.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }
        }
    }

    // Folder size loading
    if (folderSizeLoading) {
        AlertDialog(
            onDismissRequest = { viewModel.cancelFolderSize() },
            title = { Text(stringResource(R.string.sftp_folder_size_title)) },
            text = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp))
                    Text(stringResource(R.string.sftp_calculating_size))
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { viewModel.cancelFolderSize() }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }

    // Folder size result
    folderSizeResult?.let { result ->
        AlertDialog(
            onDismissRequest = { viewModel.dismissFolderSize() },
            title = { Text(stringResource(R.string.sftp_folder_size_title)) },
            text = { Text(result) },
            confirmButton = {
                TextButton(onClick = { viewModel.dismissFolderSize() }) {
                    Text(stringResource(R.string.common_ok))
                }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SyncDialog(
    source: String,
    remotes: List<String>,
    savedProfiles: List<sh.haven.core.data.db.entities.SyncProfile>,
    activeSavedProfileId: String?,
    onLoadSavedProfile: (String?) -> Unit,
    onSaveProfile: (existingId: String?, name: String, config: SyncConfig) -> Unit,
    onDeleteSavedProfile: (String) -> Unit,
    onDismiss: () -> Unit,
    onStart: (SyncConfig) -> Unit,
) {
    var srcFs by remember { mutableStateOf(source) }
    var dstRemote by remember { mutableStateOf(remotes.firstOrNull() ?: "") }
    var dstPath by remember { mutableStateOf("") }
    var mode by remember { mutableStateOf(SyncMode.COPY) }
    var showFilters by remember { mutableStateOf(false) }
    var includeText by remember { mutableStateOf("") }
    var excludeText by remember { mutableStateOf("") }
    var minSize by remember { mutableStateOf("") }
    var maxSize by remember { mutableStateOf("") }
    var bwLimit by remember { mutableStateOf("") }
    var dryRun by remember { mutableStateOf(false) }
    var remoteExpanded by remember { mutableStateOf(false) }
    var savedExpanded by remember { mutableStateOf(false) }
    var showSaveAsDialog by remember { mutableStateOf(false) }

    // Whenever the user picks a saved profile from the dropdown, populate
    // every field. Splitting the dstFs back into remote+path is the
    // inverse of the assembly at confirm time below.
    LaunchedEffect(activeSavedProfileId) {
        val id = activeSavedProfileId ?: return@LaunchedEffect
        val p = savedProfiles.firstOrNull { it.id == id } ?: return@LaunchedEffect
        srcFs = p.srcFs
        val colonIdx = p.dstFs.indexOf(':')
        if (colonIdx > 0) {
            dstRemote = p.dstFs.substring(0, colonIdx)
            dstPath = p.dstFs.substring(colonIdx + 1)
        } else {
            dstRemote = remotes.firstOrNull() ?: ""
            dstPath = p.dstFs
        }
        mode = runCatching { SyncMode.valueOf(p.mode) }.getOrDefault(SyncMode.COPY)
        includeText = p.includePatterns
        excludeText = p.excludePatterns
        minSize = p.minSize.orEmpty()
        maxSize = p.maxSize.orEmpty()
        bwLimit = p.bandwidthLimit.orEmpty()
        showFilters = includeText.isNotBlank() || excludeText.isNotBlank() ||
            minSize.isNotBlank() || maxSize.isNotBlank() || bwLimit.isNotBlank()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.sftp_folder_sync)) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                // Saved sync profiles (#159). Only renders the dropdown when
                // there are saved entries — first-time users still see the
                // dialog at the same starting size.
                if (savedProfiles.isNotEmpty()) {
                    val activeName = activeSavedProfileId?.let { id ->
                        savedProfiles.firstOrNull { it.id == id }?.name
                    } ?: stringResource(R.string.sftp_saved_sync_pick)
                    ExposedDropdownMenuBox(
                        expanded = savedExpanded,
                        onExpandedChange = { savedExpanded = it },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        OutlinedTextField(
                            value = activeName,
                            onValueChange = {},
                            readOnly = true,
                            label = { Text(stringResource(R.string.sftp_saved_sync_label)) },
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(savedExpanded) },
                            singleLine = true,
                            modifier = Modifier.menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable).fillMaxWidth(),
                        )
                        ExposedDropdownMenu(
                            expanded = savedExpanded,
                            onDismissRequest = { savedExpanded = false },
                        ) {
                            savedProfiles.forEach { p ->
                                DropdownMenuItem(
                                    text = { Text(p.name) },
                                    onClick = {
                                        onLoadSavedProfile(p.id)
                                        savedExpanded = false
                                    },
                                    trailingIcon = {
                                        IconButton(
                                            onClick = { onDeleteSavedProfile(p.id) },
                                            modifier = Modifier.size(32.dp),
                                        ) {
                                            Icon(
                                                Icons.Filled.Delete,
                                                contentDescription = stringResource(R.string.common_delete),
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                    },
                                )
                            }
                        }
                    }
                }

                // Source
                OutlinedTextField(
                    value = srcFs,
                    onValueChange = { srcFs = it },
                    label = { Text(stringResource(R.string.sftp_source)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                // Destination remote + path
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    ExposedDropdownMenuBox(
                        expanded = remoteExpanded,
                        onExpandedChange = { remoteExpanded = it },
                        modifier = Modifier.weight(1f),
                    ) {
                        OutlinedTextField(
                            value = dstRemote,
                            onValueChange = {},
                            readOnly = true,
                            label = { Text(stringResource(R.string.sftp_destination)) },
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(remoteExpanded) },
                            singleLine = true,
                            modifier = Modifier.menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
                        )
                        ExposedDropdownMenu(
                            expanded = remoteExpanded,
                            onDismissRequest = { remoteExpanded = false },
                        ) {
                            remotes.forEach { remote ->
                                DropdownMenuItem(
                                    text = { Text(remote) },
                                    onClick = {
                                        dstRemote = remote
                                        remoteExpanded = false
                                    },
                                )
                            }
                        }
                    }
                    OutlinedTextField(
                        value = dstPath,
                        onValueChange = { dstPath = it },
                        label = { Text(stringResource(R.string.sftp_destination_path)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }

                // Mode selector
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    SyncMode.entries.forEach { m ->
                        FilterChip(
                            selected = mode == m,
                            onClick = { mode = m },
                            label = {
                                Text(
                                    when (m) {
                                        SyncMode.COPY -> stringResource(R.string.sftp_mode_copy)
                                        SyncMode.SYNC -> stringResource(R.string.sftp_mode_sync)
                                        SyncMode.MOVE -> stringResource(R.string.sftp_mode_move)
                                    },
                                )
                            },
                        )
                    }
                }
                Text(
                    when (mode) {
                        SyncMode.COPY -> stringResource(R.string.sftp_mode_copy_desc)
                        SyncMode.SYNC -> stringResource(R.string.sftp_mode_sync_desc)
                        SyncMode.MOVE -> stringResource(R.string.sftp_mode_move_desc)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                // Advanced filters (collapsible)
                TextButton(onClick = { showFilters = !showFilters }) {
                    Icon(
                        if (showFilters) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                        null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.sftp_advanced_filters))
                }

                if (showFilters) {
                    OutlinedTextField(
                        value = includeText,
                        onValueChange = { includeText = it },
                        label = { Text(stringResource(R.string.sftp_include_patterns)) },
                        placeholder = { Text("*.mp3\n*.flac") },
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = excludeText,
                        onValueChange = { excludeText = it },
                        label = { Text(stringResource(R.string.sftp_exclude_patterns)) },
                        placeholder = { Text("*.tmp\nThumbs.db") },
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = minSize,
                            onValueChange = { minSize = it },
                            label = { Text(stringResource(R.string.sftp_min_size)) },
                            placeholder = { Text("e.g. 1M") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = maxSize,
                            onValueChange = { maxSize = it },
                            label = { Text(stringResource(R.string.sftp_max_size)) },
                            placeholder = { Text("e.g. 1G") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    OutlinedTextField(
                        value = bwLimit,
                        onValueChange = { bwLimit = it },
                        label = { Text(stringResource(R.string.sftp_bandwidth_limit)) },
                        placeholder = { Text("e.g. 10M") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                // Dry run checkbox
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = dryRun, onCheckedChange = { dryRun = it })
                    Text(stringResource(R.string.sftp_dry_run))
                }

                // Save / Save-as row (#159). Only meaningful when src and a
                // destination remote are both set — bare-form saves would
                // round-trip with empty fields. Save overwrites the loaded
                // saved profile (visible only when one is loaded). Save-as
                // always prompts for a name.
                if (srcFs.isNotBlank() && dstRemote.isNotBlank()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (activeSavedProfileId != null) {
                            val loadedName = savedProfiles.firstOrNull { it.id == activeSavedProfileId }?.name
                            TextButton(onClick = {
                                if (loadedName != null) {
                                    val dst = if (dstPath.isNotBlank()) "$dstRemote:$dstPath" else "$dstRemote:"
                                    onSaveProfile(
                                        activeSavedProfileId,
                                        loadedName,
                                        SyncConfig(
                                            srcFs = srcFs,
                                            dstFs = dst,
                                            mode = mode,
                                            filters = SyncFilters(
                                                includePatterns = includeText.lines().filter { it.isNotBlank() },
                                                excludePatterns = excludeText.lines().filter { it.isNotBlank() },
                                                minSize = minSize.ifBlank { null },
                                                maxSize = maxSize.ifBlank { null },
                                                bandwidthLimit = bwLimit.ifBlank { null },
                                            ),
                                            dryRun = dryRun,
                                        ),
                                    )
                                }
                            }) {
                                Text(stringResource(R.string.sftp_saved_sync_save))
                            }
                        }
                        TextButton(onClick = { showSaveAsDialog = true }) {
                            Text(stringResource(R.string.sftp_saved_sync_save_as))
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val dstFs = if (dstPath.isNotBlank()) "$dstRemote:$dstPath" else "$dstRemote:"
                    onStart(
                        SyncConfig(
                            srcFs = srcFs,
                            dstFs = dstFs,
                            mode = mode,
                            filters = SyncFilters(
                                includePatterns = includeText.lines().filter { it.isNotBlank() },
                                excludePatterns = excludeText.lines().filter { it.isNotBlank() },
                                minSize = minSize.ifBlank { null },
                                maxSize = maxSize.ifBlank { null },
                                bandwidthLimit = bwLimit.ifBlank { null },
                            ),
                            dryRun = dryRun,
                        ),
                    )
                },
                enabled = srcFs.isNotBlank() && dstRemote.isNotBlank(),
            ) {
                Text(if (dryRun) stringResource(R.string.sftp_preview) else stringResource(R.string.sftp_start_sync))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        },
    )

    // Save-as nested dialog (#159). Prompts for a name then persists the
    // current SyncDialog values as a fresh SyncProfile via onSaveProfile.
    if (showSaveAsDialog) {
        var newName by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showSaveAsDialog = false },
            title = { Text(stringResource(R.string.sftp_saved_sync_save_as_title)) },
            text = {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    label = { Text(stringResource(R.string.sftp_saved_sync_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val dst = if (dstPath.isNotBlank()) "$dstRemote:$dstPath" else "$dstRemote:"
                        onSaveProfile(
                            null,
                            newName,
                            SyncConfig(
                                srcFs = srcFs,
                                dstFs = dst,
                                mode = mode,
                                filters = SyncFilters(
                                    includePatterns = includeText.lines().filter { it.isNotBlank() },
                                    excludePatterns = excludeText.lines().filter { it.isNotBlank() },
                                    minSize = minSize.ifBlank { null },
                                    maxSize = maxSize.ifBlank { null },
                                    bandwidthLimit = bwLimit.ifBlank { null },
                                ),
                                dryRun = dryRun,
                            ),
                        )
                        showSaveAsDialog = false
                    },
                    enabled = newName.isNotBlank(),
                ) { Text(stringResource(R.string.common_save)) }
            },
            dismissButton = {
                TextButton(onClick = { showSaveAsDialog = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
}

/**
 * Pick the age recipient(s) to encrypt a file to: any stored identity
 * (radio-selected; defaults to the first) and/or a pasted `age1…`
 * recipient. v1 of VISION §2 age encryption.
 */
@Composable
private fun AgeEncryptDialog(
    entry: SftpEntry,
    identities: List<sh.haven.core.data.db.entities.AgeIdentityEntity>,
    onDismiss: () -> Unit,
    onEncrypt: (List<String>) -> Unit,
) {
    var selectedId by remember(identities) { mutableStateOf(identities.firstOrNull()?.id) }
    var pasted by remember { mutableStateOf("") }
    val recipients = buildList {
        identities.firstOrNull { it.id == selectedId }?.let { add(it.recipient) }
        pasted.trim().takeIf { it.startsWith("age1") }?.let { add(it) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.sftp_encrypt_title)) },
        text = {
            Column {
                Text(entry.name, style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(8.dp))
                identities.forEach { id ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(selected = selectedId == id.id, onClick = { selectedId = id.id }),
                    ) {
                        RadioButton(selected = selectedId == id.id, onClick = { selectedId = id.id })
                        Spacer(Modifier.width(4.dp))
                        Column {
                            Text(id.label, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                id.recipient,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = pasted,
                    onValueChange = { pasted = it },
                    label = { Text(stringResource(R.string.sftp_encrypt_recipient_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onEncrypt(recipients) },
                enabled = recipients.isNotEmpty(),
            ) { Text(stringResource(R.string.sftp_encrypt_action)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileListItem(
    entry: SftpEntry,
    onTap: () -> Unit,
    onDownload: () -> Unit,
    onDelete: () -> Unit,
    onCopyPath: () -> Unit,
    showHidden: Boolean = false,
    selected: Boolean = false,
    selectionActive: Boolean = false,
    agentServing: Boolean = false,
    onToggleSelect: () -> Unit = {},
    onEnterSelection: () -> Unit = {},
    onCopy: () -> Unit = {},
    onCut: () -> Unit = {},
    onPermissions: (() -> Unit)? = null,
    onOwnership: (() -> Unit)? = null,
    onPlay: (() -> Unit)? = null,
    onSync: (() -> Unit)? = null,
    onMediaSheet: (() -> Unit)? = null,
    onPlayInBrowser: (() -> Unit)? = null,
    onStream: (() -> Unit)? = null,
    onStreamFolder: (() -> Unit)? = null,
    onOpenWith: (() -> Unit)? = null,
    onRename: () -> Unit = {},
    onShareLink: (() -> Unit)? = null,
    onFolderSize: (() -> Unit)? = null,
    onOpenInEditor: (() -> Unit)? = null,
    onPreview: (() -> Unit)? = null,
    onOpenInImageTools: (() -> Unit)? = null,
    onExtractArchive: (() -> Unit)? = null,
    onEncrypt: (() -> Unit)? = null,
    onDecrypt: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    var showMenu by remember { mutableStateOf(false) }

    val dateFormat = remember { SimpleDateFormat(android.text.format.DateFormat.getBestDateTimePattern(Locale.getDefault(), "yMdjm"), Locale.getDefault()) }

    Box {
        ListItem(
            headlineContent = {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        entry.name,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (agentServing) {
                        Surface(
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                            shape = MaterialTheme.shapes.small,
                        ) {
                            Text(
                                stringResource(R.string.sftp_agent_chip),
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                            )
                        }
                    }
                }
            },
            supportingContent = {
                @Suppress("LocalContextGetResourceValueCall")
                val sizeText: String? = if (entry.isDirectory) {
                    val count = if (showHidden) entry.childCount else (entry.visibleChildCount ?: entry.childCount)
                    count?.let {
                        context.getString(
                            if (it == 1) R.string.sftp_folder_item_count else R.string.sftp_folder_item_count_plural,
                            it,
                        )
                    }
                } else {
                    Formatter.formatFileSize(context, entry.size)
                }
                val dateText = dateFormat.format(Date(entry.modifiedTime * 1000))
                val prefixText = if (sizeText != null) "$sizeText  $dateText" else dateText
                val perms = entry.permissions.takeIf { it.isNotEmpty() }
                val onPerms = onPermissions
                if (perms != null && onPerms != null && !selectionActive) {
                    // Tapping the permission string opens the chmod dialog directly (#414).
                    // The long-press menu still works; this just makes it discoverable —
                    // users look at the perms text when they want to change them.
                    val linkColor = MaterialTheme.colorScheme.primary
                    Text(
                        buildAnnotatedString {
                            append("$prefixText  ")
                            withLink(
                                LinkAnnotation.Clickable(
                                    tag = "chmod",
                                    styles = TextLinkStyles(
                                        style = SpanStyle(color = linkColor, fontFamily = FontFamily.Monospace),
                                    ),
                                ) { onPerms() },
                            ) {
                                append(perms)
                            }
                        },
                    )
                } else {
                    val extra = perms?.let { "  $it" } ?: ""
                    Text("$prefixText$extra")
                }
            },
            leadingContent = {
                if (selectionActive) {
                    Icon(
                        if (selected) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked,
                        contentDescription = stringResource(
                            if (selected) R.string.sftp_selection_selected else R.string.sftp_selection_unselected
                        ),
                        tint = if (selected) MaterialTheme.colorScheme.primary
                               else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Icon(
                        if (entry.isDirectory) Icons.Filled.Folder else Icons.Filled.Description,
                        contentDescription = stringResource(if (entry.isDirectory) R.string.sftp_directory_icon else R.string.sftp_file_icon),
                        tint = if (entry.isDirectory) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            },
            modifier = Modifier
                .then(
                    if (selected) Modifier.background(MaterialTheme.colorScheme.primaryContainer)
                    else Modifier
                )
                .combinedClickable(
                    onClick = onTap,
                    onLongClick = {
                        if (selectionActive) onToggleSelect()
                        else showMenu = true
                    },
                ),
        )

        DropdownMenu(
            expanded = showMenu,
            onDismissRequest = { showMenu = false },
        ) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.sftp_selection_enter)) },
                leadingIcon = { Icon(Icons.Filled.Check, null) },
                onClick = { showMenu = false; onEnterSelection() },
            )
            if (onPermissions != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.sftp_permissions)) },
                    leadingIcon = { Icon(Icons.Filled.Security, null) },
                    onClick = { showMenu = false; onPermissions() },
                )
            }
            if (onOwnership != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.sftp_ownership)) },
                    leadingIcon = { Icon(Icons.Filled.Person, null) },
                    onClick = { showMenu = false; onOwnership() },
                )
            }
            if (onPlay != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.sftp_play)) },
                    leadingIcon = { Icon(Icons.Filled.PlayArrow, null) },
                    onClick = { showMenu = false; onPlay() },
                )
            }
            if (onSync != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.sftp_sync)) },
                    leadingIcon = { Icon(Icons.Filled.Sync, null) },
                    onClick = { showMenu = false; onSync() },
                )
            }
            if (!entry.isDirectory) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.sftp_download)) },
                    leadingIcon = { Icon(Icons.Filled.Download, null) },
                    onClick = { showMenu = false; onDownload() },
                )
            }
            if (onOpenWith != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.sftp_open_with)) },
                    leadingIcon = { Icon(Icons.AutoMirrored.Filled.OpenInNew, null) },
                    onClick = { showMenu = false; onOpenWith() },
                )
            }
            if (onPreview != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.sftp_preview)) },
                    leadingIcon = { Icon(Icons.Filled.Visibility, null) },
                    onClick = { showMenu = false; onPreview() },
                )
            }
            if (onOpenInEditor != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(sh.haven.feature.editor.R.string.editor_open_in_editor)) },
                    leadingIcon = { Icon(Icons.Filled.Description, null) },
                    onClick = { showMenu = false; onOpenInEditor() },
                )
            }
            if (onOpenInImageTools != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(sh.haven.feature.imagetools.R.string.imagetools_open)) },
                    leadingIcon = { Icon(Icons.Filled.Edit, null) },
                    onClick = { showMenu = false; onOpenInImageTools() },
                )
            }
            if (onExtractArchive != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(sh.haven.feature.archive.R.string.archive_extract)) },
                    leadingIcon = { Icon(Icons.Filled.Unarchive, null) },
                    onClick = { showMenu = false; onExtractArchive() },
                )
            }
            if (onMediaSheet != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.sftp_media)) },
                    leadingIcon = { Icon(Icons.Filled.Movie, null) },
                    onClick = { showMenu = false; onMediaSheet() },
                )
            }
            if (onPlayInBrowser != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.sftp_play_in_browser)) },
                    leadingIcon = { Icon(Icons.Filled.PlayArrow, null) },
                    onClick = { showMenu = false; onPlayInBrowser() },
                )
            }
            if (onStream != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.sftp_stream_to_network)) },
                    leadingIcon = { Icon(Icons.Filled.CastConnected, null) },
                    onClick = { showMenu = false; onStream() },
                )
            }
            if (onStreamFolder != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.sftp_stream_folder)) },
                    leadingIcon = { Icon(Icons.Filled.CastConnected, null) },
                    onClick = { showMenu = false; onStreamFolder() },
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.common_copy)) },
                leadingIcon = { Icon(Icons.Filled.FileCopy, null) },
                onClick = { showMenu = false; onCopy() },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.sftp_cut)) },
                leadingIcon = { Icon(Icons.Filled.ContentCut, null) },
                onClick = { showMenu = false; onCut() },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.common_rename)) },
                leadingIcon = { Icon(Icons.Filled.Edit, null) },
                onClick = { showMenu = false; onRename() },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.sftp_copy_path)) },
                leadingIcon = { Icon(Icons.Filled.ContentCopy, null) },
                onClick = { showMenu = false; onCopyPath() },
            )
            if (onShareLink != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.sftp_share_link)) },
                    leadingIcon = { Icon(Icons.Filled.Share, null) },
                    onClick = { showMenu = false; onShareLink() },
                )
            }
            if (onFolderSize != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.sftp_folder_size)) },
                    leadingIcon = { Icon(Icons.Filled.FolderOpen, null) },
                    onClick = { showMenu = false; onFolderSize() },
                )
            }
            if (onEncrypt != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.sftp_encrypt)) },
                    leadingIcon = { Icon(Icons.Filled.Lock, null) },
                    onClick = { showMenu = false; onEncrypt() },
                )
            }
            if (onDecrypt != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.sftp_decrypt)) },
                    leadingIcon = { Icon(Icons.Filled.LockOpen, null) },
                    onClick = { showMenu = false; onDecrypt() },
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.common_delete)) },
                leadingIcon = { Icon(Icons.Filled.Delete, null) },
                onClick = { showMenu = false; onDelete() },
            )
        }
    }
}

/**
 * Contextual app bar shown while at least one file is selected. Replaces
 * the browse-mode TopAppBar — tapping the close icon clears the selection
 * and restores the regular bar.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SelectionTopBar(
    count: Int,
    totalVisible: Int,
    onClear: () -> Unit,
    onSelectAll: () -> Unit,
    onDelete: () -> Unit,
    onCopy: () -> Unit,
    onCut: () -> Unit,
    onDownload: () -> Unit,
    onPermissions: () -> Unit,
    supportsPermissions: Boolean,
    onOwnership: () -> Unit,
    supportsOwnership: Boolean,
) {
    var confirmDelete by remember { mutableStateOf(false) }
    Surface(
        color = TopAppBarDefaults.topAppBarColors().containerColor,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(TopAppBarDefaults.windowInsets),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .padding(start = 4.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onClear) {
                    Icon(Icons.Filled.Close, stringResource(R.string.sftp_selection_clear))
                }
                Text(
                    text = stringResource(R.string.sftp_selection_count, count),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 4.dp),
                )
                if (count < totalVisible) {
                    TextButton(onClick = onSelectAll) {
                        Text(
                            text = stringResource(R.string.sftp_selection_select_all),
                            maxLines = 1,
                        )
                    }
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onCopy) {
                    Icon(Icons.Filled.FileCopy, stringResource(R.string.common_copy))
                }
                IconButton(onClick = onCut) {
                    Icon(Icons.Filled.ContentCut, stringResource(R.string.sftp_cut))
                }
                // #962: batch download — one document per selected file into the
                // directory the picker returns.
                IconButton(onClick = onDownload) {
                    Icon(Icons.Filled.Download, stringResource(R.string.sftp_download))
                }
                if (supportsPermissions) {
                    IconButton(onClick = onPermissions) {
                        Icon(Icons.Filled.Security, stringResource(R.string.sftp_permissions))
                    }
                }
                if (supportsOwnership) {
                    IconButton(onClick = onOwnership) {
                        Icon(Icons.Filled.Person, stringResource(R.string.sftp_ownership))
                    }
                }
                IconButton(onClick = { confirmDelete = true }) {
                    Icon(
                        Icons.Filled.Delete,
                        stringResource(R.string.common_delete),
                        tint = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.sftp_delete_selection_title)) },
            text = { Text(stringResource(R.string.sftp_delete_selection_message, count)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    onDelete()
                }) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
}

/**
 * Permissions editor dialog. The 9-checkbox grid (owner/group/other ×
 * r/w/x) and the octal text field are kept in sync — editing either
 * updates the other. Special bits (setuid/setgid/sticky) are not
 * exposed in the grid but survive a round-trip through the octal field.
 */
@Composable
private fun ChmodDialog(
    initialMode: Int,
    title: String,
    onDismiss: () -> Unit,
    onApply: (Int) -> Unit,
) {
    var mode by rememberSaveable { mutableStateOf(initialMode and SftpViewModel.MODE_MASK) }
    var octalText by rememberSaveable { mutableStateOf("%04o".format(initialMode and SftpViewModel.MODE_MASK)) }

    // Keep text and mode in sync when a checkbox changes.
    fun setMode(newMode: Int) {
        mode = newMode and SftpViewModel.MODE_MASK
        octalText = "%04o".format(mode)
    }

    fun flipBit(bit: Int, on: Boolean) {
        setMode(if (on) mode or bit else mode and bit.inv())
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                OutlinedTextField(
                    value = octalText,
                    onValueChange = { text ->
                        octalText = text.take(5).filter { it.isDigit() }
                        val parsed = octalText.toIntOrNull(8)
                        if (parsed != null) mode = parsed and SftpViewModel.MODE_MASK
                    },
                    label = { Text(stringResource(R.string.sftp_permissions_octal)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(12.dp))
                Row(modifier = Modifier.fillMaxWidth()) {
                    Spacer(Modifier.weight(0.9f))
                    Text(stringResource(R.string.sftp_permissions_read),
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.weight(1f),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    Text(stringResource(R.string.sftp_permissions_write),
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.weight(1f),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    Text(stringResource(R.string.sftp_permissions_execute),
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.weight(1f),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                }
                PermissionRow(stringResource(R.string.sftp_permissions_owner),
                    readBit = 0x100, writeBit = 0x080, execBit = 0x040, mode = mode, onFlip = ::flipBit)
                PermissionRow(stringResource(R.string.sftp_permissions_group),
                    readBit = 0x020, writeBit = 0x010, execBit = 0x008, mode = mode, onFlip = ::flipBit)
                PermissionRow(stringResource(R.string.sftp_permissions_other),
                    readBit = 0x004, writeBit = 0x002, execBit = 0x001, mode = mode, onFlip = ::flipBit)
            }
        },
        confirmButton = {
            TextButton(onClick = { onApply(mode) }) {
                Text(stringResource(R.string.sftp_permissions_apply))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}

/**
 * Ownership editor. Single text field accepting `user`, `group`, or
 * `user:group` — same syntax as the remote `chown` command. Server
 * does the name→UID translation.
 */
@Composable
private fun ChownDialog(
    title: String,
    initialOwner: String,
    onDismiss: () -> Unit,
    onApply: (String) -> Unit,
) {
    var owner by rememberSaveable(initialOwner) { mutableStateOf(initialOwner) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                Text(
                    stringResource(R.string.sftp_ownership_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = owner,
                    onValueChange = { owner = it },
                    label = { Text(stringResource(R.string.sftp_ownership_label)) },
                    placeholder = { Text("user:group") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onApply(owner.trim()) },
                enabled = owner.isNotBlank(),
            ) { Text(stringResource(R.string.sftp_ownership_apply)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}

@Composable
private fun PermissionRow(
    label: String,
    readBit: Int,
    writeBit: Int,
    execBit: Int,
    mode: Int,
    onFlip: (bit: Int, on: Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(0.9f),
        )
        for (bit in listOf(readBit, writeBit, execBit)) {
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                Checkbox(
                    checked = (mode and bit) != 0,
                    onCheckedChange = { onFlip(bit, it) },
                )
            }
        }
    }
}

@Composable
private fun SortDropdown(
    expanded: Boolean,
    currentMode: SortMode,
    onDismiss: () -> Unit,
    onSelect: (SortMode) -> Unit,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        SortMode.entries.forEach { mode ->
            val label = when (mode) {
                SortMode.NAME_ASC -> stringResource(R.string.sftp_sort_name_asc)
                SortMode.NAME_DESC -> stringResource(R.string.sftp_sort_name_desc)
                SortMode.SIZE_ASC -> stringResource(R.string.sftp_sort_size_asc)
                SortMode.SIZE_DESC -> stringResource(R.string.sftp_sort_size_desc)
                SortMode.DATE_ASC -> stringResource(R.string.sftp_sort_date_asc)
                SortMode.DATE_DESC -> stringResource(R.string.sftp_sort_date_desc)
            }
            DropdownMenuItem(
                text = { Text(label) },
                leadingIcon = {
                    RadioButton(
                        selected = mode == currentMode,
                        onClick = null,
                    )
                },
                onClick = { onSelect(mode) },
            )
        }
    }
}

@Composable
private fun EmptyState(onOpenUsbDrive: () -> Unit = {}) {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            Icons.Filled.Folder,
            contentDescription = null,
            modifier = Modifier.size(64.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            stringResource(R.string.sftp_file_browser_title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 16.dp),
        )
        Text(
            stringResource(R.string.sftp_connect_to_browse),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp),
        )
        // #287: a USB drive's files surface here as a "USB: …" connection.
        TextButton(onClick = onOpenUsbDrive, modifier = Modifier.padding(top = 12.dp)) {
            Text(stringResource(R.string.sftp_open_usb_drive))
        }
    }
}

/** Format seconds as M:SS or H:MM:SS. */
/**
 * Compact dropdown selector for encoder/container choices.
 * Shows the selected label with a dropdown on tap.
 */
@Composable
private fun DropdownSelector(
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val selectedLabel = options.firstOrNull { it.first == selected }?.second ?: selected
    Box {
        Surface(
            onClick = { expanded = true },
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Text(selectedLabel, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                Icon(Icons.Filled.ExpandMore, contentDescription = null, modifier = Modifier.size(20.dp))
            }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { (key, label) ->
                DropdownMenuItem(
                    text = { Text(label) },
                    onClick = { onSelect(key); expanded = false },
                )
            }
        }
    }
}

private fun formatTimestamp(seconds: Double): String {
    val totalSec = seconds.toInt().coerceAtLeast(0)
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    else String.format(Locale.US, "%d:%02d", m, s)
}

@Composable
private fun PasteConflictDialog(prompt: ConflictPrompt) {
    val context = LocalContext.current
    var applyToAll by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { prompt.onChoice(ConflictAction.SKIP, applyToAll) },
        title = { Text(stringResource(R.string.sftp_conflict_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${prompt.fileName}", style = MaterialTheme.typography.titleSmall)
                Text(
                    stringResource(
                        R.string.sftp_conflict_size_summary,
                        Formatter.formatFileSize(context, prompt.destSize),
                        Formatter.formatFileSize(context, prompt.sourceSize),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (prompt.canResume) {
                    Text(
                        stringResource(R.string.sftp_conflict_resume_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 4.dp),
                ) {
                    Checkbox(
                        checked = applyToAll,
                        onCheckedChange = { applyToAll = it },
                    )
                    Text(
                        stringResource(R.string.sftp_conflict_apply_to_all),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        },
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                if (prompt.canResume) {
                    TextButton(onClick = { prompt.onChoice(ConflictAction.RESUME, applyToAll) }) {
                        Text(stringResource(R.string.sftp_paste_resume))
                    }
                }
                TextButton(onClick = { prompt.onChoice(ConflictAction.OVERWRITE, applyToAll) }) {
                    Text(stringResource(R.string.sftp_conflict_overwrite))
                }
                TextButton(onClick = { prompt.onChoice(ConflictAction.RENAME, applyToAll) }) {
                    Text(stringResource(R.string.sftp_conflict_keep_both))
                }
                TextButton(onClick = { prompt.onChoice(ConflictAction.SKIP, applyToAll) }) {
                    Text(stringResource(R.string.sftp_conflict_skip))
                }
            }
        },
    )
}

private val IMAGE_EXTENSIONS = setOf(
    "jpg", "jpeg", "png", "bmp", "webp", "tiff", "tif", "heic", "heif",
)

private fun isImageFile(fileName: String): Boolean {
    val ext = fileName.substringAfterLast('.', "").lowercase()
    return ext in IMAGE_EXTENSIONS
}

private val ARCHIVE_EXTENSIONS = setOf("zip", "7z", "rar")

/**
 * #959: extension gate for the "Extract…" menu item. Case-insensitive; the
 * authoritative format decision sniffs the file header when the item is
 * tapped, so the listing itself does no per-row disk I/O.
 */
private fun isArchiveFile(fileName: String): Boolean {
    val ext = fileName.substringAfterLast('.', "").lowercase()
    return ext in ARCHIVE_EXTENSIONS
}

/**
 * #415: files a tap should open in the built-in editor when they lack a TextMate
 * grammar (which handles the recognised source extensions). Covers extensionless
 * files — dotfiles, scripts, READMEs without a suffix, very common in a Termux
 * home — and a small set of plain-text suffixes TextMate doesn't claim.
 */
private val PLAIN_TEXT_EXTENSIONS = setOf(
    "txt", "text", "log", "conf", "cfg", "ini", "env", "list", "rc", "cnf", "example",
)

private fun isLikelyTextFile(fileName: String): Boolean {
    // Leading dot = a dotfile with no real extension (.bashrc, .profile) — treat as text.
    val ext = fileName.substringAfterLast('.', "")
    val hasRealExtension = ext.isNotEmpty() && fileName.substringBeforeLast('.', "").isNotEmpty()
    return !hasRealExtension || ext.lowercase() in PLAIN_TEXT_EXTENSIONS
}
