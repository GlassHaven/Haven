package sh.haven.feature.terminal

import sh.haven.core.toolbar.KeyboardToolbar
import sh.haven.core.toolbar.shortcutToolbarBaseVisible
import sh.haven.core.toolbar.shortcutToolbarVisible
import sh.haven.core.ui.findWindow
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Cable
import androidx.compose.material.icons.filled.Autorenew
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloseFullscreen
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DriveFileRenameOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.VerticalSplit
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.toArgb
import androidx.compose.material3.OutlinedTextField
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.graphics.luminance
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Surface
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInParent
import androidx.core.view.ViewCompat
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.Color
import sh.haven.core.ui.KeyEventInterceptor
import sh.haven.core.ui.PhysicalDeadKeyComposer
import sh.haven.core.ui.rebindImeTarget
import sh.haven.core.ui.repairBrokenFocusChain
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.core.content.res.ResourcesCompat
import androidx.core.view.WindowCompat
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.core.view.WindowInsetsCompat
import androidx.hilt.navigation.compose.hiltViewModel
import org.connectbot.terminal.InlineImageProtocolType
import org.connectbot.terminal.ModifierManager
import org.connectbot.terminal.TerminalEmulator
import sh.haven.core.terminal.HavenKeyboardMode
import sh.haven.core.terminal.HavenTerminal
import sh.haven.core.terminal.defaultKeyboardModeForDevice
import sh.haven.core.data.preferences.ToolbarItem
import sh.haven.core.data.preferences.ToolbarLayout
import sh.haven.core.data.preferences.UserPreferencesRepository
import sh.haven.core.ssh.SessionAttachNotice
import sh.haven.core.ssh.SessionManager

/** Horizontal padding on the tab strip. */
private val TAB_STRIP_PADDING = 4.dp

/**
 * Tabs shown in the justified strip. Past this, evenly stretched tabs shrink to
 * slivers — and a scrolling strip hides tabs behind a swipe with no affordance
 * showing they exist — so the strip becomes a switcher: one chip for the active
 * tab, a dropdown listing them all.
 */
private const val MAX_JUSTIFIED_TABS = 3

/** Distinct colors for grouping tabs by connection profile. */
/**
 * How recently the IME must have gone away for the backgrounding to be the cause (#515).
 *
 * Android takes the keyboard down as part of moving the app out, and the insets
 * report it gone *before* ON_PAUSE arrives — so "was the keyboard up?" cannot be
 * answered by reading them at pause. It has to be answered by how long ago it
 * went. A system-driven hide lands within a couple of hundred milliseconds of
 * the pause; a user tapping it away happened whenever they tapped, which is
 * essentially never that recent.
 *
 * Generous rather than tight: restoring a keyboard the user had just dismissed
 * is a nuisance they can undo with one tap, while failing to restore one they
 * wanted is the bug being fixed.
 */
private const val IME_BACKGROUND_HIDE_WINDOW_MS = 400L

private val TAB_GROUP_COLORS = listOf(
    Color(0xFF42A5F5), // blue
    Color(0xFF66BB6A), // green
    Color(0xFFFF7043), // orange
    Color(0xFFAB47BC), // purple
    Color(0xFFFFCA28), // amber
    Color(0xFF26C6DA), // cyan
    Color(0xFFEF5350), // red
    Color(0xFF8D6E63), // brown
)

/**
 * Whether the "an app wants the mouse but the preference is off" hint has been
 * shown since this process started (#586).
 *
 * Deliberately process-scoped rather than remembered per composable: the point
 * is one notice per session, and a `remember` would fire again on every tab
 * switch or configuration change. Not persisted either — a user who turns the
 * app off and comes back a week later has earned the reminder.
 */
private var mouseHintShownThisSession = false

/**
 * Whether to tell the user that a TUI app asked for the mouse while the
 * preference is off (#586).
 *
 * Pure so the three rules are actually assertable: say nothing unless an app
 * genuinely asked, say nothing when the preference is already on, and say it
 * at most once. A silent no-op here is what made #580 look like broken touch
 * input for two days, and an over-eager version that nagged on every tab
 * switch would be worse than the silence it replaces.
 */
internal data class KeyboardReflowFlags(
    val reflowOnKeyboard: Boolean,
    val allowAltScreenKeyboardReflow: Boolean,
)

internal fun resolveKeyboardReflowFlags(
    mode: UserPreferencesRepository.TerminalKeyboardReflowMode,
    isMouseMode: Boolean,
    isAltScreen: Boolean,
    isMultiplexer: Boolean = false,
    muxPaneState: OscHandler.MuxPaneState? = null,
): KeyboardReflowFlags = when (mode) {
    UserPreferencesRepository.TerminalKeyboardReflowMode.OFF ->
        KeyboardReflowFlags(reflowOnKeyboard = false, allowAltScreenKeyboardReflow = false)
    UserPreferencesRepository.TerminalKeyboardReflowMode.AUTO -> {
        val effectiveMux = isMultiplexer || muxPaneState != null
        if (effectiveMux) {
            val muxNeedsReflow = muxPaneState != null &&
                (muxPaneState.innerAltScreen || muxPaneState.windowPanes > 1)
            KeyboardReflowFlags(
                reflowOnKeyboard = muxNeedsReflow,
                allowAltScreenKeyboardReflow = muxNeedsReflow,
            )
        } else {
            KeyboardReflowFlags(
                reflowOnKeyboard = isAltScreen,
                allowAltScreenKeyboardReflow = true,
            )
        }
    }
    UserPreferencesRepository.TerminalKeyboardReflowMode.ALWAYS ->
        KeyboardReflowFlags(reflowOnKeyboard = true, allowAltScreenKeyboardReflow = true)
}

internal fun shouldShowMouseHint(
    appRequestedMouse: Boolean,
    preferenceEnabled: Boolean,
    alreadyShown: Boolean,
): Boolean = appRequestedMouse && !preferenceEnabled && !alreadyShown

/** Content color for a tab chip: black or white by the chip color's effective luminance. */
@Composable
private fun tabContentColor(tabColor: Color?, selected: Boolean): Color {
    val bg = tabColor ?: return if (selected) {
        MaterialTheme.colorScheme.onSecondaryContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    val alpha = if (selected) 0.55f else 0.25f
    // Blend tab color over surface to get effective luminance
    val surfaceLum = MaterialTheme.colorScheme.surface.luminance()
    val effectiveLum = surfaceLum * (1 - alpha) + bg.luminance() * alpha
    return if (effectiveLum > 0.5f) Color.Black else Color.White
}

/**
 * A tab chip's fixed minimum height. A chip whose title gains a host line
 * stays as tall as one without, so a strip mixing both stays level and the
 * second line costs no terminal rows.
 */
private val TAB_CHIP_MIN_HEIGHT = 40.dp

/**
 * A tab's title, with the connection it belongs to in small type underneath
 * when [subtitle] is set (see [resolveTabSubtitle]). Line heights are trimmed
 * in the two-line form so both fit the chip height a single line used.
 */
@Composable
private fun TabTitleText(
    title: String,
    subtitle: String?,
    modifier: Modifier = Modifier,
    centered: Boolean = true,
    fontWeight: FontWeight? = null,
    titleStyle: TextStyle = MaterialTheme.typography.labelLarge,
) {
    Column(
        modifier = modifier,
        horizontalAlignment = if (centered) Alignment.CenterHorizontally else Alignment.Start,
    ) {
        Text(
            title,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            fontWeight = fontWeight,
            style = if (subtitle == null) titleStyle else titleStyle.copy(lineHeight = 17.sp),
        )
        if (subtitle != null) {
            Text(
                subtitle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontWeight = FontWeight.Normal,
                    lineHeight = 14.sp,
                    letterSpacing = 0.2.sp,
                ),
                color = LocalContentColor.current.copy(alpha = 0.72f),
            )
        }
    }
}

/**
 * The long-press tab menu: new tab, move, close, details/rename/save-connection,
 * plus connected-without-tab and remote (tmux/zellij) sessions. Shared by the
 * justified strip (anchored to the long-pressed tab) and the switcher chip
 * (anchored to it for the active tab), so both modes expose the same actions.
 */
@Composable
private fun TabActionsMenu(
    viewModel: TerminalViewModel,
    tab: TerminalTab,
    index: Int,
    tabs: List<TerminalTab>,
    activeSessionId: String?,
    effectiveLayout: PaneLayout,
    canSplitWidth: Boolean,
    expanded: Boolean,
    onDismiss: () -> Unit,
    requestRename: (sessionId: String, currentLabel: String) -> Unit,
    newTabLoading: Boolean,
) {
    // Refresh remote sessions when popup opens
    LaunchedEffect(expanded) {
        if (expanded) viewModel.refreshRemoteSessions()
    }
    val pairedMutinyPeers by viewModel.pairedMutinyPeers.collectAsState()
    var showMutinySessions by remember { mutableStateOf(false) }
    var showPresentToMutiny by remember { mutableStateOf(false) }

    if (showMutinySessions) {
        MutinySessionsDialog(
            viewModel = viewModel,
            fallbackProfileId = tab.profileId,
            onDismiss = { showMutinySessions = false },
        )
    }
    if (showPresentToMutiny) {
        val ctx = LocalContext.current
        val initialClip = remember {
            val cb = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
            cb?.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty()
        }
        PresentToMutinyDialog(
            viewModel = viewModel,
            initialText = initialClip,
            onDismiss = { showPresentToMutiny = false },
        )
    }
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(
                onClick = {
                    onDismiss()
                    viewModel.addTab()
                },
                enabled = !newTabLoading,
            ) {
                if (newTabLoading) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                    )
                } else {
                    Icon(Icons.Filled.Add, null, modifier = Modifier.size(18.dp))
                }
                Spacer(Modifier.width(4.dp))
                Text(
                    if (newTabLoading) stringResource(R.string.terminal_new_tab_connecting)
                    else stringResource(R.string.terminal_sessions),
                )
            }
            Row {
                IconButton(
                    onClick = { viewModel.moveTab(index, -1) },
                    enabled = index > 0,
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.terminal_move_left), modifier = Modifier.size(18.dp))
                }
                IconButton(
                    onClick = { viewModel.moveTab(index, 1) },
                    enabled = index < tabs.size - 1,
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(Icons.AutoMirrored.Filled.ArrowForward, stringResource(R.string.terminal_move_right), modifier = Modifier.size(18.dp))
                }
            }
            TextButton(
                onClick = {
                    onDismiss()
                    viewModel.closeTab(tab.sessionId)
                },
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
            ) {
                Text(stringResource(R.string.terminal_close))
                Spacer(Modifier.width(4.dp))
                Icon(Icons.Filled.Close, null, modifier = Modifier.size(18.dp))
            }
        }
        // Details (door/path/room) + Session security + Rename + Save connection
        val renameableName = viewModel.renameableSessionName(tab.sessionId)
        val canSaveConnection = viewModel.canSaveConnection(tab.sessionId)
        val canShowDetails = viewModel.canShowDetails(tab.sessionId)
        val canShowSessionSecurity = viewModel.canShowSessionSecurity(tab.sessionId)
        if (renameableName != null || canSaveConnection || canShowDetails || canShowSessionSecurity ||
            viewModel.canOpenPlainShell(tab.sessionId)
        ) {
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
        }
        if (canShowDetails) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.terminal_details)) },
                leadingIcon = {
                    Icon(
                        Icons.Filled.Info,
                        null,
                        modifier = Modifier.size(16.dp),
                    )
                },
                onClick = {
                    onDismiss()
                    viewModel.beginShowDetails(tab.sessionId)
                },
            )
        }
        if (canShowSessionSecurity) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.terminal_session_security)) },
                leadingIcon = {
                    Icon(
                        Icons.Filled.Shield,
                        null,
                        modifier = Modifier.size(16.dp),
                    )
                },
                onClick = {
                    onDismiss()
                    viewModel.beginShowSessionSecurity(tab.sessionId)
                },
            )
        }
        if (renameableName != null) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.common_rename)) },
                leadingIcon = {
                    Icon(
                        Icons.Filled.DriveFileRenameOutline,
                        null,
                        modifier = Modifier.size(16.dp),
                    )
                },
                onClick = {
                    onDismiss()
                    requestRename(tab.sessionId, renameableName)
                },
            )
        }
        if (viewModel.canOpenPlainShell(tab.sessionId)) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.terminal_open_plain_shell)) },
                leadingIcon = {
                    Icon(
                        Icons.Filled.Terminal,
                        null,
                        modifier = Modifier.size(16.dp),
                    )
                },
                onClick = {
                    onDismiss()
                    viewModel.addPlainShellTab(tab.sessionId)
                },
            )
        }
        if (canSaveConnection) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.terminal_save_connection)) },
                leadingIcon = {
                    Icon(
                        Icons.Filled.Save,
                        null,
                        modifier = Modifier.size(16.dp),
                    )
                },
                onClick = {
                    onDismiss()
                    viewModel.beginSaveConnection(tab.sessionId)
                },
            )
        }
        if (canSplitWidth) {
            val activeSplit = effectiveLayout as? PaneLayout.SplitH
            val canSplitWithThisTab = activeSessionId != null &&
                tab.sessionId != activeSessionId &&
                activeSplit?.contains(tab.sessionId) != true
            val splitCandidates = if (tab.sessionId == activeSessionId) {
                tabs.filter { other ->
                    other.sessionId != tab.sessionId &&
                        activeSplit?.contains(other.sessionId) != true
                }
            } else {
                emptyList()
            }
            val canUnsplit = activeSplit != null
            if (canSplitWithThisTab || splitCandidates.isNotEmpty() || canUnsplit) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                if (canSplitWithThisTab) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.terminal_split_with_session)) },
                        leadingIcon = {
                            Icon(
                                Icons.Filled.VerticalSplit,
                                null,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                        onClick = {
                            onDismiss()
                            viewModel.splitWithSession(tab.sessionId)
                        },
                    )
                }
                splitCandidates.forEach { candidate ->
                    DropdownMenuItem(
                        text = {
                            Text(
                                stringResource(R.string.terminal_split_with_named, candidate.label),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        leadingIcon = {
                            Icon(
                                Icons.Filled.VerticalSplit,
                                null,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                        onClick = {
                            onDismiss()
                            viewModel.splitWithSession(candidate.sessionId)
                        },
                    )
                }
                if (canUnsplit) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.terminal_unsplit)) },
                        leadingIcon = {
                            Icon(
                                Icons.Filled.CloseFullscreen,
                                null,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                        onClick = {
                            onDismiss()
                            viewModel.unsplitPanes()
                        },
                    )
                }
            }
        }
        // Show connected sessions without tabs + remote sessions (tmux/zellij)
        val untabbed by viewModel.untabbedSessions.collectAsState()
        val remoteSessions by viewModel.remoteSessionNames.collectAsState()
        val tabbedRemoteSessions = tabs.map { it.label }.toSet()
        val untabbedRemote = remoteSessions.filter { it !in tabbedRemoteSessions }
        if (untabbed.isNotEmpty() || untabbedRemote.isNotEmpty()) {
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            // Remote sessions (tmux/zellij/screen) on current connection
            untabbedRemote.forEach { name ->
                DropdownMenuItem(
                    text = { Text(name, style = MaterialTheme.typography.bodySmall) },
                    leadingIcon = { Icon(Icons.Filled.Add, null, modifier = Modifier.size(16.dp)) },
                    onClick = {
                        onDismiss()
                        viewModel.openRemoteSession(tab.profileId, name)
                    },
                )
            }
            // Other SSH connections without tabs
            untabbed.forEach { session ->
                DropdownMenuItem(
                    text = { Text(session.label, style = MaterialTheme.typography.bodySmall) },
                    leadingIcon = { Icon(Icons.Filled.Cable, null, modifier = Modifier.size(16.dp)) },
                    onClick = {
                        onDismiss()
                        viewModel.selectTabByProfileId(session.profileId)
                    },
                )
            }
        }
        if (pairedMutinyPeers.isNotEmpty()) {
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            DropdownMenuItem(
                text = { Text(stringResource(R.string.terminal_mutiny_open_in)) },
                leadingIcon = { Icon(Icons.Filled.Terminal, null, modifier = Modifier.size(16.dp)) },
                onClick = {
                    onDismiss()
                    viewModel.handoffTabToMutiny(tab.sessionId)
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.terminal_mutiny_present_menu)) },
                leadingIcon = { Icon(Icons.Filled.Cable, null, modifier = Modifier.size(16.dp)) },
                onClick = {
                    onDismiss()
                    showPresentToMutiny = true
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.terminal_mutiny_sessions_menu)) },
                leadingIcon = { Icon(Icons.Filled.Add, null, modifier = Modifier.size(16.dp)) },
                onClick = {
                    onDismiss()
                    showMutinySessions = true
                },
            )
        }
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
fun TerminalScreen(
    navigateToProfileId: String? = null,
    newSessionProfileId: String? = null,
    openLocalShellProfileId: String? = null,
    openLocalShellDeId: String? = null,
    openLocalShellDistroId: String? = null,
    openLocalShellLabel: String? = null,
    openLocalShellNonce: Long = 0L,
    isActive: Boolean = false,
    terminalModifier: Modifier = Modifier,
    fontSize: Int = UserPreferencesRepository.DEFAULT_FONT_SIZE,
    /** #745: horizontal margin around the terminal grid, in dp. */
    horizontalPaddingDp: Int = UserPreferencesRepository.DEFAULT_HORIZONTAL_PADDING_DP,
    /**
     * Optional override for the terminal typeface — Settings → Terminal
     * font lets the user pick a Nerd Font (or any TTF/OTF) so prompts
     * with extended glyphs render instead of showing tofu boxes (#123).
     * Null means "fall back to the bundled Hack Regular".
     */
    terminalFontPath: String? = null,
    toolbarLayout: ToolbarLayout = ToolbarLayout.DEFAULT,
    /**
     * #870: visibility of the shortcut (extra keys) toolbar. SHOW keeps the
     * rows always; AUTO hides them while a physical keyboard is attached and
     * usable; HIDE always hides them. When hidden, a slim reveal handle
     * brings the rows back for the session.
     */
    shortcutToolbarMode: sh.haven.core.data.preferences.UserPreferencesRepository.TerminalShortcutToolbar =
        sh.haven.core.data.preferences.UserPreferencesRepository.TerminalShortcutToolbar.SHOW,
    navBlockMode: sh.haven.core.data.preferences.NavBlockMode = sh.haven.core.data.preferences.NavBlockMode.ALIGNED,
    toolbarUniformGrid: Boolean = false,
    toolbarHapticFeedback: Boolean = true,
    editModeControlsPlacement: sh.haven.core.data.preferences.EditModeControlsPlacement = sh.haven.core.data.preferences.EditModeControlsPlacement.LEFT,
    desktopKeyPlacement: sh.haven.core.data.preferences.DesktopKeyPlacement = sh.haven.core.data.preferences.DesktopKeyPlacement.LEFT,
    fullscreenButtonCorner: sh.haven.core.data.preferences.FullscreenButtonCorner = sh.haven.core.data.preferences.FullscreenButtonCorner.DEFAULT,
    onFullscreenButtonCornerChange: (sh.haven.core.data.preferences.FullscreenButtonCorner) -> Unit = {},
    toolbarMinKeyWidth: Int = sh.haven.core.data.preferences.UserPreferencesRepository.DEFAULT_TOOLBAR_MIN_BUTTON_WIDTH,
    showSearchButton: Boolean = false,
    showCopyOutputButton: Boolean = false,
    keepScreenOnInTerminal: Boolean = false,
    autoShowKeyboardInTerminal: Boolean = true,
    defaultComposeMode: Boolean = false,
    mouseInputEnabled: Boolean = true,
    terminalRightClick: Boolean = false,
    terminalMouseDrag: Boolean = false,
    tapToPositionCursorOnPrompt: Boolean = false,
    allowStandardKeyboard: Boolean = false,
    onToggleStandardKeyboard: () -> Unit = {},
    rawKeyboardMode: Boolean = false,
    onToggleRawKeyboard: () -> Unit = {},
    /**
     * Non-null = user has selected the Custom keyboard mode and these
     * are the EditorInfo flag toggles to apply. Null = use one of the
     * preset modes (Secure/Standard/Raw above). #115 follow-up.
     */
    customKeyboardFlags: sh.haven.core.terminal.ImeFlagSet? = null,
    interceptCtrlShiftV: Boolean = true,
    /**
     * User opt-in to resize the PTY (reflow / SIGWINCH) on a soft-keyboard
     * toggle even on the primary buffer, so a full-screen TUI's top status row
     * isn't shifted off-screen (#242). Default off keeps the #206 render-shift
     * for plain shells. OR'd with the mouse-mode heuristic below.
     */
    reflowTerminalOnKeyboard: Boolean = false,
    keyboardReflowMode: UserPreferencesRepository.TerminalKeyboardReflowMode =
        if (reflowTerminalOnKeyboard) {
            UserPreferencesRepository.TerminalKeyboardReflowMode.ALWAYS
        } else {
            UserPreferencesRepository.TerminalKeyboardReflowMode.AUTO
        },
    showTabBar: Boolean = true,
    onFullscreenChanged: (Boolean) -> Unit = {},
    onNavigateToConnections: () -> Unit = {},
    onNavigateToVnc: (host: String, port: Int, username: String?, password: String?, sshForward: Boolean, sshSessionId: String?, colorDepth: String) -> Unit = { _, _, _, _, _, _, _ -> },
    onSelectionActiveChanged: (Boolean) -> Unit = {},
    // Reports the latched swipe-arrows mode (#524b) so the host can suppress
    // the tab-switch pager gesture while the Swipe key owns horizontal swipes.
    onSwipeArrowsActiveChanged: (Boolean) -> Unit = {},
    // Reports when the active terminal wants a translucent (wallpaper
    // see-through) background, so the host can make the Scaffold/window
    // behind the terminal transparent. False otherwise.
    onTransparentChanged: (Boolean) -> Unit = {},
    /**
     * The active terminal's background colour while this pane is showing, or
     * null when it isn't (#523).
     *
     * The terminal's colours come from its own colour scheme, independent of
     * the app theme, so a black scheme under a light app theme left a white
     * strip behind the status bar with the terminal starting abruptly beneath
     * it. The host paints its container with this so the terminal reaches the
     * top of the screen.
     */
    onBackgroundColorChanged: (Color?) -> Unit = {},
    onReorderModeChanged: (Boolean) -> Unit = {},
    onToolbarLayoutChanged: (ToolbarLayout) -> Unit = {},
    snippetLibrary: List<ToolbarItem.Custom> = emptyList(),
    onSnippetLibraryChanged: (List<ToolbarItem.Custom>) -> Unit = {},
    onOpenToolbarSettings: () -> Unit = {},
    /**
     * Switch to the SFTP page — fired by the attach (paperclip) flow so
     * the user lands on the folder picker. The host (HavenNavHost) drives
     * the pager animation; this screen just signals intent.
     */
    onNavigateToSftp: () -> Unit = {},
    viewModel: TerminalViewModel = hiltViewModel(),
) {
    var reorderMode by remember { mutableStateOf(false) }
    val mutinyPaneDriver by viewModel.mutinyPaneDriver.collectAsState()
    mutinyPaneDriver?.let { driverState ->
        MutinyRemotePaneDialog(state = driverState, viewModel = viewModel)
    }
    // Fullscreen state — survives rotation via rememberSaveable.
    // Setting this true tells the parent to hide the bottom nav / side
    // rail and tells us to hide the tab bar; LaunchedEffect below also
    // hides the system status + nav bars. Mirrors the desktop fullscreen
    // pattern in VncScreen / RdpScreen.
    var fullscreen by rememberSaveable { mutableStateOf(false) }
    val view = LocalView.current
    val window = view.context.findWindow()
    LaunchedEffect(fullscreen) {
        onFullscreenChanged(fullscreen)
        if (window != null) {
            val controller = WindowCompat.getInsetsController(window, view)
            if (fullscreen) {
                controller.hide(WindowInsetsCompat.Type.systemBars())
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            } else {
                controller.show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            // Belt-and-braces: if the screen is torn down while still
            // in fullscreen (e.g. user backgrounds the app), make sure
            // the system bars come back so the next surface isn't stuck
            // edge-to-edge.
            if (fullscreen && window != null) {
                WindowCompat.getInsetsController(window, view)
                    .show(WindowInsetsCompat.Type.systemBars())
                onFullscreenChanged(false)
            }
        }
    }
    BackHandler(enabled = fullscreen) { fullscreen = false }
    val tabs by viewModel.tabs.collectAsState()
    val activeTabIndex by viewModel.activeTabIndex.collectAsState()
    val paneLayout by viewModel.paneLayout.collectAsState()
    val ctrlActive by viewModel.ctrlActive.collectAsState()
    val altActive by viewModel.altActive.collectAsState()
    val ctrlLocked by viewModel.ctrlLocked.collectAsState()
    val altLocked by viewModel.altLocked.collectAsState()
    val toolbarKeyScale by viewModel.toolbarKeyScale.collectAsState()
    val swipeArrowsMode by viewModel.swipeArrowsMode.collectAsState()
    val ambiwidthModePref by viewModel.terminalAmbiwidthMode.collectAsState()
    val termlibAmbiwidthMode = remember(ambiwidthModePref) {
        when (ambiwidthModePref) {
            UserPreferencesRepository.TerminalAmbiwidthMode.NARROW -> org.connectbot.terminal.AmbiwidthMode.NARROW
            UserPreferencesRepository.TerminalAmbiwidthMode.AUTO_NARROW -> org.connectbot.terminal.AmbiwidthMode.AUTO_NARROW
            UserPreferencesRepository.TerminalAmbiwidthMode.WIDE -> org.connectbot.terminal.AmbiwidthMode.WIDE
            UserPreferencesRepository.TerminalAmbiwidthMode.AUTO_WIDE -> org.connectbot.terminal.AmbiwidthMode.AUTO_WIDE
        }
    }
    // Toolbar Shift, hoisted out of KeyboardToolbar (#736) so the swipe path
    // can read it: Shift+swipe must modulate the step like Shift+arrow does
    // (lnav). A latch — only Tab consumes it, swipes read without consuming.
    var shiftActive by remember { mutableStateOf(false) }
    // The latch may own the horizontal pager gesture only while a tab is
    // mounted (#609). The latch persists in DataStore after the last session
    // exits (Ctrl+D), and the empty Terminal page is swipeable solely through
    // the host's pager override — reporting the raw latch there suppresses the
    // override and strands the user on the empty page with no way to swipe to
    // another tab.
    LaunchedEffect(swipeArrowsMode, tabs.isEmpty()) {
        onSwipeArrowsActiveChanged(pagerSwipeOwnedByArrows(swipeArrowsMode, tabs.isNotEmpty()))
    }
    // Push the live system light/dark mode to the ViewModel so its
    // [terminalColorScheme] flow can resolve the auto-switch pref correctly.
    // Must run before collecting the flow so the first emission reflects
    // the current system theme rather than the StateFlow's `true` default.
    val systemIsDark = isSystemInDarkTheme()
    LaunchedEffect(systemIsDark) { viewModel.setSystemIsDark(systemIsDark) }
    val colorScheme by viewModel.terminalColorScheme.collectAsState()
    val applySchemePalette by viewModel.terminalApplySchemePalette.collectAsState()
    val tabTitlesFollowSession by viewModel.tabTitlesFollowSession.collectAsState()
    val navigateToConnections by viewModel.navigateToConnections.collectAsState()
    val newTabSessionPicker by viewModel.newTabSessionPicker.collectAsState()
    val newTabLoading by viewModel.newTabLoading.collectAsState()
    val newTabMessage by viewModel.newTabMessage.collectAsState()
    val fidoTouchPrompt by viewModel.fidoTouchPrompt.collectAsState()
    var vncDialogInfo by remember { mutableStateOf<VncInfo?>(null) }
    var localVncLoading by remember { mutableStateOf(false) }
    val coroutineScope = androidx.compose.runtime.rememberCoroutineScope()

    val context = LocalContext.current

    LaunchedEffect(newTabMessage) {
        newTabMessage?.let {
            android.widget.Toast.makeText(context, it, android.widget.Toast.LENGTH_LONG).show()
            viewModel.dismissNewTabMessage()
        }
    }

    // Paperclip / attach flow: SAF picker → coordinator (the SFTP screen
    // renders the folder picker) → upload → inject the shell-quoted
    // path/URL at the cursor. The runAttachFlow launches on the VM scope
    // so it survives the screen leaving composition while the user
    // navigates the picker. Multi-select: every pick uploads into the one
    // folder chosen on the Files tab and all the paths are pasted together.
    val attachLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val activeTab = viewModel.tabs.value.getOrNull(viewModel.activeTabIndex.value)
        val activeProfileId = activeTab?.profileId
        val files = uris.map { uri ->
            val (fileName, fileSize) = viewModel.attachCoordinator.queryFileInfo(uri)
            sh.haven.feature.sftp.attach.TerminalAttachCoordinator.AttachFile(uri, fileName, fileSize)
        }
        onNavigateToSftp()
        viewModel.runAttachFlow(
            files = files,
            initialProfileId = activeProfileId,
            activeTabCwd = activeTab?.cwd?.value,
        )
    }

    // #604: Dictate key. Launches the system speech recognizer directly
    // (RecognizerIntent) instead of flipping IME flags, so dictation works on
    // devices that force a keyboard with no mic of their own (Supernote +
    // Futo). The recognition service owns the microphone and its own
    // RECORD_AUDIO grant; Haven only receives the transcript and sends it to
    // the active tab. Empty result = user cancelled or silence — stay quiet.
    val dictateLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val spoken = if (result.resultCode == Activity.RESULT_OK) {
            result.data
                ?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
        } else null
        if (!spoken.isNullOrEmpty()) {
            val tab = viewModel.tabs.value.getOrNull(viewModel.activeTabIndex.value)
            if (tab != null) {
                tab.sendInput(bracketPasteWrap(spoken, tab.bracketPasteMode.value).toByteArray())
            }
        }
    }
    val dictateUnavailableMessage = stringResource(R.string.terminal_dictate_unavailable)

    // Paperclip → bottom sheet → camera / gallery → recognise → paste.
    //
    // The bottom sheet hosts the SAF "send file" entry alongside four
    // image-recognition flows (QR / OCR × Camera / Gallery). Two launchers
    // back the four entries: TakePicture writes into a FileProvider cache
    // URI we control; PickVisualMedia returns whatever URI the picker hands
    // back. A single `pendingScanMode` decides which recogniser the result
    // is routed to so we don't need four separate launchers.
    var attachSheetVisible by remember { mutableStateOf(false) }
    var pendingGalleryScanMode by remember { mutableStateOf<TerminalViewModel.ScanMode?>(null) }
    val cameraCaptureGate = remember { CameraCaptureGate<TerminalViewModel.ScanMode>() }

    // Floating text-input dialog (ported from ConnectBot). Both pieces of
    // state are hoisted ABOVE the key(activeTab.sessionId) block below: the
    // dialog itself renders *inside* key() so its send closure can never
    // outlive its tab (a non-tap active-tab change — session death clamping
    // the index, an MCP selectTabBySessionId — tears the dialog down instead
    // of silently re-binding typed text to the wrong session), while the
    // per-tab draft map up here means switching back to a tab restores what
    // was typed there. rememberSaveable (not remember) because drafts are
    // user-authored text that must survive rotation and process death —
    // unlike the attachSheetVisible boolean above, losing them is not
    // harmless. HashMap is Serializable, so the autoSaver handles it.
    var textInputDialogVisible by rememberSaveable { mutableStateOf(false) }
    var textInputDrafts by rememberSaveable { mutableStateOf(HashMap<String, String>()) }

    val cameraScanLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.TakePicture()
    ) { success ->
        val (uri, mode) = cameraCaptureGate.consumeCaptureResult()
        if (success && uri != null) {
            if (mode != null) {
                viewModel.runScanFlow(uri, mode)
            } else {
                // Photo-attach (the sheet's TAKE_PHOTO): no recogniser — the
                // capture rides the SEND_FILE path, upload happens on the
                // Files tab and the shell-quoted path lands at the cursor.
                val activeTab = viewModel.tabs.value.getOrNull(viewModel.activeTabIndex.value)
                val (fileName, fileSize) = viewModel.attachCoordinator.queryFileInfo(uri)
                onNavigateToSftp()
                viewModel.runAttachFlow(
                    files = listOf(
                        sh.haven.feature.sftp.attach.TerminalAttachCoordinator.AttachFile(uri, fileName, fileSize),
                    ),
                    initialProfileId = activeTab?.profileId,
                    activeTabCwd = activeTab?.cwd?.value,
                )
            }
        }
    }

    val galleryScanLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        val mode = pendingGalleryScanMode
        pendingGalleryScanMode = null
        if (uri != null && mode != null) {
            viewModel.runScanFlow(uri, mode)
        }
    }

    // Inject recognised text at the cursor on the active tab, honouring
    // bracket-paste so a runaway newline can't be mis-interpreted as Enter
    // by the remote app. Drains the StateFlow via consumeScanInjection so
    // a second result doesn't fire on recomposition.
    val noActiveTabMessage = stringResource(R.string.terminal_paste_no_active_tab)
    val pendingScanInjection by viewModel.pendingScanInjection.collectAsState()
    LaunchedEffect(pendingScanInjection) {
        val text = pendingScanInjection ?: return@LaunchedEffect
        val tab = viewModel.tabs.value.getOrNull(viewModel.activeTabIndex.value)
        if (tab != null) {
            val payload = if (tab.bracketPasteMode.value) {
                "[200~$text[201~"
            } else {
                text
            }
            tab.sendInput(payload.toByteArray())
        } else {
            viewModel.showNewTabMessage(noActiveTabMessage)
        }
        viewModel.consumeScanInjection()
    }

    // Inject the uploaded file's remote path at the cursor on the active
    // tab once the Attach → "Send a file" flow finishes, honouring
    // bracket-paste the same way pendingScanInjection does above. Drains
    // the StateFlow via consumeAttachInjection so a second attach doesn't
    // fire on recomposition.
    val pendingAttachInjection by viewModel.pendingAttachInjection.collectAsState()
    LaunchedEffect(pendingAttachInjection) {
        val text = pendingAttachInjection ?: return@LaunchedEffect
        val tab = viewModel.tabs.value.getOrNull(viewModel.activeTabIndex.value)
        if (tab != null) {
            val payload = if (tab.bracketPasteMode.value) {
                "[200~$text[201~"
            } else {
                text
            }
            tab.sendInput(payload.toByteArray())
        } else {
            viewModel.showNewTabMessage(noActiveTabMessage)
        }
        viewModel.consumeAttachInjection()
    }

    // Read at composition time — stringResource is @Composable and so
    // can't be invoked from inside the click-time launchCameraScan
    // callback below. Lint also bans context.getString from a Compose
    // tree (LocalContextGetResourceValueCall).
    val noCameraMessage = stringResource(R.string.terminal_scan_no_camera)
    // Hoisted for the same reason: used from click-time callbacks below where
    // @Composable stringResource can't be called and context.getString is
    // lint-banned (LocalContextGetResourceValueCall).
    val linkOpenFailedMessage = stringResource(R.string.terminal_link_open_failed)
    val linkSchemeBlockedMessage = stringResource(R.string.terminal_link_scheme_blocked)
    val localVncFailedMessage = stringResource(R.string.terminal_local_vnc_failed)
    fun createCameraOutputUri(mode: TerminalViewModel.ScanMode?): Uri {
        val cacheRoot = java.io.File(context.cacheDir, "scan").apply { mkdirs() }
        val prefix = if (mode != null) "scan" else "photo"
        val file = java.io.File(cacheRoot, "${prefix}_${System.currentTimeMillis()}.jpg")
        return androidx.core.content.FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file,
        )
    }

    fun showNoCameraToast() {
        android.widget.Toast.makeText(
            context,
            noCameraMessage,
            android.widget.Toast.LENGTH_LONG,
        ).show()
    }

    val cameraPermissionLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        cameraCaptureGate.onPermissionResult(
            granted = granted,
            createOutputUri = ::createCameraOutputUri,
            launchTakePicture = cameraScanLauncher::launch,
            onCameraUnavailable = ::showNoCameraToast,
        )
    }

    fun requestCameraCapture(mode: TerminalViewModel.ScanMode?) {
        val hasCameraPermission = androidx.core.content.ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.CAMERA,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        cameraCaptureGate.requestCapture(
            mode = mode,
            hasCameraPermission = hasCameraPermission,
            createOutputUri = ::createCameraOutputUri,
            launchTakePicture = cameraScanLauncher::launch,
            requestPermission = cameraPermissionLauncher::launch,
            onCameraUnavailable = ::showNoCameraToast,
        )
    }

    fun launchCameraScan(mode: TerminalViewModel.ScanMode) {
        requestCameraCapture(mode)
    }

    // TAKE_PHOTO entry: the same TakePicture launcher, but with
    // pendingMode = null as the photo-attach marker — the result routes
    // to runAttachFlow (see cameraScanLauncher) instead of a recogniser.
    fun launchCameraPhoto() {
        requestCameraCapture(null)
    }

    fun launchGalleryScan(mode: TerminalViewModel.ScanMode) {
        pendingGalleryScanMode = mode
        galleryScanLauncher.launch(
            androidx.activity.result.PickVisualMediaRequest(
                androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly,
            ),
        )
    }

    if (attachSheetVisible) {
        sh.haven.feature.terminal.attach.AttachOptionsSheet(
            onDismiss = { attachSheetVisible = false },
            onSelect = { option ->
                attachSheetVisible = false
                when (option) {
                    sh.haven.feature.terminal.attach.AttachOption.SEND_FILE ->
                        attachLauncher.launch(arrayOf("*/*"))
                    sh.haven.feature.terminal.attach.AttachOption.TAKE_PHOTO ->
                        launchCameraPhoto()
                    sh.haven.feature.terminal.attach.AttachOption.SCAN_CAMERA ->
                        launchCameraScan(TerminalViewModel.ScanMode.BARCODE)
                    sh.haven.feature.terminal.attach.AttachOption.SCAN_GALLERY ->
                        launchGalleryScan(TerminalViewModel.ScanMode.BARCODE)
                    sh.haven.feature.terminal.attach.AttachOption.OCR_CAMERA ->
                        launchCameraScan(TerminalViewModel.ScanMode.OCR)
                    sh.haven.feature.terminal.attach.AttachOption.OCR_GALLERY ->
                        launchGalleryScan(TerminalViewModel.ScanMode.OCR)
                }
            },
        )
    }

    // Resolve the terminal typeface: user-supplied font path wins
    // (covers any TTF/OTF the user picked); falls back to the bundled
    // Hack Nerd Font Mono so Powerline / Devicons / Font Awesome
    // glyphs in shell prompts render out of the box (#123), then
    // platform monospace if even that fails to load. Re-read whenever
    // the path changes — callers observe the preference Flow, so a
    // Settings change triggers a recomposition with a new typeface
    // here.
    val hackTypeface = remember(terminalFontPath) {
        (terminalFontPath
            ?.let { runCatching { android.graphics.Typeface.createFromFile(it) }.getOrNull() }
            ?: ResourcesCompat.getFont(context, sh.haven.core.ui.R.font.hack_nerd_font_mono_regular)
            ?: android.graphics.Typeface.MONOSPACE).also {
            org.connectbot.terminal.FontWidthProfiler.profile(it)
        }
    }

    // Keep the screen awake while a terminal tab is in the foreground when
    // the user has opted in (Settings → "Keep screen on in terminal", #122).
    // Gated on isActive, not just composition (#758): `view` is LocalView —
    // the one Activity window every tab shares — and the HorizontalPager keeps
    // the terminal page composed when you swipe to an adjacent tab, so the
    // onDispose below never fires on that transition and the flag stayed set on
    // the shared window, keeping OTHER views awake too. Clearing it whenever the
    // terminal is not the settled page confines the wake-lock to the terminal.
    // Tabs without an active session still keep the screen on — the request is
    // "while in the terminal", not "while a shell is connected", so a
    // deliberately quiet session doesn't blank.
    DisposableEffect(view, keepScreenOnInTerminal, isActive) {
        view.keepScreenOn = keepScreenOnInTerminal && isActive
        onDispose { view.keepScreenOn = false }
    }

    LaunchedEffect(navigateToConnections) {
        if (navigateToConnections) {
            onNavigateToConnections()
            viewModel.onNavigatedToConnections()
        }
    }

    // Show/hide keyboard when this tab becomes active/inactive.
    // When this tab goes inactive (user navigated to Desktop / Connections /
    // SFTP / etc.), also clear focus: the terminal's hidden ImeInputView
    // keeps focus across pager pages otherwise, so when another screen later
    // shows the soft keyboard the IME re-binds to the terminal and the
    // user's keystrokes appear in the terminal instead of the visible
    // screen (e.g. typing on a VNC/Wayland desktop tab landed in the
    // terminal).
    val focusManager = LocalFocusManager.current

    // #511: on a Meta Quest 3 with a physical keyboard, every keypress popped the
    // soft keyboard over the session. Where a real keyboard is attached and
    // usable the soft one is an obstruction, not the input method, so it is never
    // force-shown — the user can still raise it deliberately from the toolbar.
    //
    // hardKeyboardHidden is part of the test on purpose: a docked/folded device
    // reports KEYBOARD_QWERTY with the keys physically inaccessible, and there the
    // soft keyboard is the only way to type.
    val screenConfiguration = LocalConfiguration.current
    val canSplitWidth = screenConfiguration.screenWidthDp >= SPLIT_PANE_MIN_WIDTH_DP
    val effectiveLayout = paneLayout.effectiveForWidth(screenConfiguration.screenWidthDp)
    val physicalKeyboardAttached =
        screenConfiguration.keyboard != android.content.res.Configuration.KEYBOARD_NOKEYS &&
            screenConfiguration.hardKeyboardHidden ==
            android.content.res.Configuration.HARDKEYBOARDHIDDEN_NO

    LaunchedEffect(isActive, physicalKeyboardAttached, autoShowKeyboardInTerminal) {
        val window = view.context.findWindow() ?: return@LaunchedEffect
        val controller = WindowCompat.getInsetsController(window, view)
        if (isActive && tabs.isNotEmpty()) {
            // #675: with the setting off the keyboard stays down when a session
            // opens or a tab is switched to, for read-only viewing (logs, btop).
            // The toolbar's keyboard key and the double-tap gesture still raise
            // it deliberately, so typing is never blocked — only the surprise.
            if (!physicalKeyboardAttached && autoShowKeyboardInTerminal) {
                repairBrokenFocusChain(window.decorView)
                controller.show(WindowInsetsCompat.Type.ime())
            }
        } else if (!isActive) {
            controller.hide(WindowInsetsCompat.Type.ime())
            focusManager.clearFocus(force = true)
        }
    }

    // Track keyboard-hide transitions. (This used to also fire an automatic
    // Ctrl+L "redraw" at Zellij profiles — removed for #554, see the note at
    // TerminalViewModel; zellij reflows fine on SIGWINCH by itself.)
    val imeVisible = WindowInsets.isImeVisible
    var wasImeVisible by remember { mutableStateOf(imeVisible) }
    // When the IME last went away, so the pause handler below can tell "the user
    // dismissed it" from "the system took it as we were backgrounded" (#515).
    var imeHiddenAtMs by remember { mutableLongStateOf(0L) }
    LaunchedEffect(imeVisible) {
        if (wasImeVisible && !imeVisible) {
            imeHiddenAtMs = android.os.SystemClock.elapsedRealtime()
        }
        wasImeVisible = imeVisible
    }

    // #515: Android drops the IME when Haven goes to the background and nothing
    // ever brought it back, so returning to a session always found the keyboard
    // down even though the user had left it up.
    //
    // The first attempt at this sampled the insets at ON_PAUSE, on the assumption
    // that they were still intact there. @paour's logcat says otherwise:
    //
    //     I TerminalIme: ime pause: imeVisible=false (recording)
    //
    // The system has already taken the IME away by the time we are paused, so
    // that version recorded "keyboard down" every time and had nothing to
    // restore. It shipped in v5.87.2 and did nothing for two releases.
    //
    // So the question at pause is not "is the IME up right now" but "was it up
    // until a moment ago". A hide caused by backgrounding lands within a few
    // hundred milliseconds of the pause; a hide the *user* asked for happened
    // whenever they tapped, which is almost never that recent. Hence the
    // lookback rather than an instantaneous read.
    //
    // rememberSaveable so the answer survives the process death that a
    // long backgrounding tends to end in; a plain remember would restore
    // "keyboard down" and look like the original bug.
    val currentImeVisible by rememberUpdatedState(imeVisible)
    val currentImeHiddenAtMs by rememberUpdatedState(imeHiddenAtMs)
    var imeVisibleBeforeBackground by rememberSaveable { mutableStateOf(false) }
    // Handed to the active tab's HavenTerminal: a bump asks termlib to re-run
    // its own ImeInputView.showIme(), the only show that works here.
    var imeRestoreTick by remember { mutableIntStateOf(0) }
    // A consumed tick must not replay: the inactive call sites pass 0, so a
    // later tab switch would step a page's value 0 -> stale-N and pop the
    // keyboard. Discard on any tab change.
    LaunchedEffect(activeTabIndex) { imeRestoreTick = 0 }
    androidx.lifecycle.compose.LifecycleResumeEffect(isActive, physicalKeyboardAttached) {
        val willRestore = imeVisibleBeforeBackground && isActive && !physicalKeyboardAttached
        // Device-verified on v5.87.8 (adb-driven app-switcher round trip,
        // ImeTracker): any show issued from this layer — at ON_RESUME or even
        // deferred to window-focus-gain — dies in the IMM with "Ignoring
        // showSoftInput() as view android:id/content is not served", because
        // ImeInputView deliberately drops focus and focusability while its
        // window is invisible (its Android 16 warm-return crash guard), so at
        // restore time the window holds no servable editor. Only the view's
        // own showIme() can recover: it re-arms its focusability first. So
        // this block decides WHETHER to restore and bumps imeRestoreTick once
        // the window has focus; termlib does the actual show.
        //
        //  recorded=false  the insets had already dropped the IME by the time we
        //                  were paused, so there was never anything to restore.
        //  recorded=true   the restore path ran; await-focus below says how.
        //
        // Booleans only — this line is meant for logs users attach to issues (#518).
        var awaitingFocus: android.view.ViewTreeObserver.OnWindowFocusChangeListener? = null
        val action = when {
            !willRestore -> "skip"
            view.hasWindowFocus() -> "show"
            else -> "await-focus"
        }
        android.util.Log.i(
            "TerminalIme",
            "ime restore: recorded=$imeVisibleBeforeBackground active=$isActive " +
                "physicalKeyboard=$physicalKeyboardAttached action=$action",
        )
        if (willRestore) {
            if (view.hasWindowFocus()) {
                imeRestoreTick++
            } else {
                val listener = object : android.view.ViewTreeObserver.OnWindowFocusChangeListener {
                    override fun onWindowFocusChanged(hasFocus: Boolean) {
                        if (!hasFocus) return
                        view.viewTreeObserver.removeOnWindowFocusChangeListener(this)
                        awaitingFocus = null
                        android.util.Log.i("TerminalIme", "ime restore: window focused -> tick")
                        imeRestoreTick++
                    }
                }
                awaitingFocus = listener
                view.viewTreeObserver.addOnWindowFocusChangeListener(listener)
            }
        }
        onPauseOrDispose {
            awaitingFocus?.let { view.viewTreeObserver.removeOnWindowFocusChangeListener(it) }
            awaitingFocus = null
            // Up now, or taken away so recently that the backgrounding is the
            // only plausible cause.
            val hiddenAgoMs = android.os.SystemClock.elapsedRealtime() - currentImeHiddenAtMs
            val takenByTheSystem = currentImeHiddenAtMs > 0L && hiddenAgoMs <= IME_BACKGROUND_HIDE_WINDOW_MS
            val wasUp = currentImeVisible || takenByTheSystem
            android.util.Log.i(
                "TerminalIme",
                "ime pause: imeVisible=$currentImeVisible hiddenAgo=${
                    if (currentImeHiddenAtMs > 0L) "${hiddenAgoMs}ms" else "never"
                } -> recording=$wasUp",
            )
            imeVisibleBeforeBackground = wasUp
        }
    }

    // Navigate to specific tab if requested
    LaunchedEffect(navigateToProfileId) {
        if (navigateToProfileId != null) {
            viewModel.selectTabByProfileId(navigateToProfileId)
        }
    }

    // Open new session (new tab) for profile if requested from Connections screen
    LaunchedEffect(newSessionProfileId) {
        if (newSessionProfileId != null) {
            viewModel.addSshTabForProfile(newSessionProfileId)
        }
    }

    // Open a local-shell tab for the Desktop → Manage shell button (#168).
    // Driven by a pending profile id from HavenNavHost rather than the
    // AgentUiCommandBus: the bus is replay=0 and this ViewModel only collects
    // it while this screen is composed, so a request fired from the Desktop
    // tab was dropped before TerminalScreen existed. Consuming a pending id
    // here runs once the screen is composed after the pager switch.
    LaunchedEffect(openLocalShellProfileId, openLocalShellNonce) {
        if (openLocalShellProfileId != null) {
            viewModel.addLocalTabForProfile(
                openLocalShellProfileId,
                label = openLocalShellLabel,
                desktopDeId = openLocalShellDeId,
                prootDistroIdOverride = openLocalShellDistroId,
            )
        }
    }

    // VNC settings dialog
    vncDialogInfo?.let { info ->
        VncSettingsDialog(
            host = info.host,
            initialPort = info.port,
            initialUsername = info.username,
            initialPassword = info.password,
            initialSshForward = info.sshForward,
            initialColorDepth = info.colorDepth,
            onConnect = { port, username, password, sshForward, colorDepth, save ->
                if (save) {
                    viewModel.saveVncSettings(info.profileId, port, username, password, sshForward, colorDepth)
                }
                vncDialogInfo = null
                onNavigateToVnc(info.host, port, username, password, sshForward, info.sessionId, colorDepth)
            },
            onDismiss = { vncDialogInfo = null },
        )
    }

    // Session picker dialog for new tab — shared composable from core/ui
    // (consolidated with the connect-time picker in ConnectionsScreen).
    newTabSessionPicker?.let { selection ->
        sh.haven.core.ui.SessionPickerDialog(
            title = stringResource(R.string.terminal_sessions_title, selection.managerLabel),
            sessionNames = selection.sessionNames,
            suggestedNewName = selection.suggestedNewName,
            createButtonContentDescription = stringResource(R.string.terminal_new_session_create),
            onSelect = { name -> viewModel.onNewTabSessionSelected(selection.sessionId, name) },
            onNewSession = { name ->
                viewModel.onNewTabSessionSelected(selection.sessionId, name.takeIf { it.isNotBlank() })
            },
            onDismiss = { viewModel.dismissNewTabSessionPicker() },
            canKill = selection.manager.killCommand != null,
            canRename = selection.manager.renameCommand != null,
            killContentDescription = stringResource(R.string.terminal_kill_session),
            renameContentDescription = stringResource(R.string.terminal_rename_session),
            onKill = { name -> viewModel.killRemoteSession(name) },
            onRename = { old, new -> viewModel.renameRemoteSession(old, new) },
            error = selection.error,
            plainShellLabel = stringResource(R.string.terminal_open_plain_shell),
            onPlainShell = { viewModel.onNewTabPlainShellSelected(selection.sessionId) },
            cancelLabel = stringResource(R.string.common_cancel),
            renameDialog = { currentLabel, onDismiss, onRenameTo ->
                RenameSessionDialog(currentLabel = currentLabel, onDismiss = onDismiss, onRename = onRenameTo)
            },
        )
    }

    // Security-key (FIDO2) touch/PIN prompt for a new-tab fresh dial that needs
    // an assertion — shared `:core:ui` dialog so `:feature:terminal` compiles
    // independently of `:feature:connections`.
    fidoTouchPrompt?.let { prompt ->
        val uiPrompt = when (prompt) {
            is sh.haven.core.fido.FidoTouchPrompt.WaitingForKey ->
                sh.haven.core.ui.components.FidoPromptUiState.WaitingForKey(keyLabel = prompt.keyLabel)
            is sh.haven.core.fido.FidoTouchPrompt.WrongKey ->
                sh.haven.core.ui.components.FidoPromptUiState.WrongKey(
                    keyLabel = prompt.keyLabel,
                    attemptsLeft = prompt.attemptsLeft,
                )
            is sh.haven.core.fido.FidoTouchPrompt.TouchKey ->
                sh.haven.core.ui.components.FidoPromptUiState.TouchKey(
                    transport = when (prompt.transport) {
                        sh.haven.core.fido.FidoTouchPrompt.TouchKey.Transport.USB ->
                            sh.haven.core.ui.components.FidoPromptUiState.TouchKey.Transport.USB
                        sh.haven.core.fido.FidoTouchPrompt.TouchKey.Transport.NFC ->
                            sh.haven.core.ui.components.FidoPromptUiState.TouchKey.Transport.NFC
                    },
                    keyLabel = prompt.keyLabel,
                )
            is sh.haven.core.fido.FidoTouchPrompt.EnterPin ->
                sh.haven.core.ui.components.FidoPromptUiState.EnterPin(
                    submit = prompt.submit,
                    retriesRemaining = prompt.retriesRemaining,
                    keyLabel = prompt.keyLabel,
                    settingNew = prompt.settingNew,
                    promptKey = prompt,
                )
        }
        sh.haven.core.ui.components.FidoTouchPromptDialog(
            prompt = uiPrompt,
            onCancel = { viewModel.cancelFido() },
        )
    }

    // Resolve the active terminal foreground/background. For static
    // schemes use the enum's fixed longs; for MATERIAL_YOU pull live
    // values from the system theme so the terminal stays in sync with
    // the wallpaper-driven dynamic palette. The active tab's
    // [colorScheme] (#144 — per-profile override) wins over the global
    // pref so the surrounding chrome matches whatever the emulator is
    // rendering for that tab.
    val activeTabScheme = tabs.getOrNull(activeTabIndex)?.colorScheme ?: colorScheme
    val terminalBg: Color = if (activeTabScheme.isDynamic) MaterialTheme.colorScheme.surface
        else Color(activeTabScheme.background)
    val terminalFg: Color = if (activeTabScheme.isDynamic) MaterialTheme.colorScheme.onSurface
        else Color(activeTabScheme.foreground)
    // The live scheme MATERIAL_YOU's palette is derived from (see #139).
    val themeCs = MaterialTheme.colorScheme

    // Terminal background opacity (see-through to wallpaper). The active
    // tab's per-profile override wins over the global pref, mirroring the
    // colour-scheme resolution above.
    val globalBgOpacity by viewModel.terminalBackgroundOpacity.collectAsState()
    val effectiveBgOpacity =
        (tabs.getOrNull(activeTabIndex)?.backgroundOpacity ?: globalBgOpacity).coerceIn(0f, 1f)

    // When the active terminal opts into < 1.0 opacity, the wallpaper shows
    // behind it. The window is made translucent + wallpaper-backed statically
    // in Theme.Haven (windowShowWallpaper); toggling it at runtime left the
    // surface opaque and ghosted a stale buffer. Here we only need to tell the
    // host to drop the opaque Scaffold background behind the terminal so the
    // wallpaper actually reaches the eye. Gated on isActive so other panes
    // (SFTP/Desktop) keep their opaque background.
    val showWallpaper = isActive && effectiveBgOpacity < 1f
    LaunchedEffect(showWallpaper) { onTransparentChanged(showWallpaper) }
    DisposableEffect(Unit) { onDispose { onTransparentChanged(false) } }

    // Carry the terminal's own background up to the host so it reaches behind
    // the status bar, and match the status-bar icons to it (#523).
    //
    // Only while this pane is actually showing, and only when it is opaque —
    // a translucent terminal already hands the host Color.Transparent above,
    // and painting a solid colour underneath would defeat that.
    val statusBarBg = if (isActive && effectiveBgOpacity >= 1f) terminalBg else null
    LaunchedEffect(statusBarBg) { onBackgroundColorChanged(statusBarBg) }
    DisposableEffect(Unit) { onDispose { onBackgroundColorChanged(null) } }

    val saveConnectionUi by viewModel.saveConnectionUi.collectAsState()
    saveConnectionUi?.let { ui ->
        SaveConnectionDialog(
            ui = ui,
            onDismiss = { viewModel.dismissSaveConnection() },
            onConfirm = { name -> viewModel.confirmSaveConnection(name) },
        )
    }
    val whereaboutsUi by viewModel.whereaboutsUi.collectAsState()
    whereaboutsUi?.let { w ->
        WhereaboutsDialog(
            whereabouts = w,
            onDismiss = { viewModel.dismissWhereabouts() },
        )
    }
    val sessionSecurityUi by viewModel.sessionSecurityUi.collectAsState()
    sessionSecurityUi?.let { sec ->
        SessionSecurityDialog(
            ui = sec,
            onRunServerAudit = { viewModel.runServerCryptoAudit(sec.sessionId) },
            onDismiss = { viewModel.dismissSessionSecurity() },
        )
    }

    Column(modifier = Modifier.fillMaxSize()) {
        if (tabs.isEmpty()) {
            EmptyTerminalState(
                fontSize = fontSize,
                // Match the terminal's own translucency so the empty (no-session)
                // state shows the wallpaper too, instead of a solid block.
                backgroundColor = terminalBg.copy(alpha = effectiveBgOpacity),
                foregroundColor = terminalFg,
                // #728: keep the explicit-close auto-return as-is (VM fires it
                // when closing empties the tab list), but a session that dies
                // while you're on the Terminal page (#208: only explicit close
                // bounces) leaves this empty state up - its prompt told the
                // user to connect without offering a way to get there. Tapping
                // the prompt now goes to the Connect page.
                onConnectPrompt = onNavigateToConnections,
                // Carry the page-swipe override so the empty Terminal page can
                // still be swiped to an adjacent tab. The pager's built-in
                // scroll is disabled on the Terminal page (see HavenNavHost
                // userScrollEnabled), so without this the empty state would be
                // un-swipeable.
                swipeModifier = terminalModifier,
            )
        } else {
            // Tab row — can be hidden via Settings when the user wants more terminal space
            val profileColors = remember(tabs) {
                tabs.associate { tab ->
                    val color = if (tab.colorTag in 1..TAB_GROUP_COLORS.size) {
                        TAB_GROUP_COLORS[tab.colorTag - 1]
                    } else {
                        null // No color assigned — use default theme
                    }
                    tab.profileId to color
                }
            }
            val clampedIndex = activeTabIndex.coerceIn(0, tabs.size - 1)
            val indicatorColor = profileColors[tabs.getOrNull(clampedIndex)?.profileId]

            if (showTabBar && !fullscreen) {
                // Up to MAX_JUSTIFIED_TABS the strip shares the width out evenly, so
                // a short name like "cctv" still gives a tap target wider than the
                // four characters. Past that the tabs would shrink to slivers — and
                // the scrolling strip they used to fall back to was worse: a tab
                // with a long title filled the whole row and the rest vanished with
                // no affordance showing they existed. So the strip becomes a
                // switcher: one chip for the active tab, a dropdown listing all.
                val comboMode = tabs.size > MAX_JUSTIFIED_TABS
                // A menu bound to the loop position would follow the SLOT, not the
                // tab: reordering slides a different tab underneath it and the next
                // press moves the wrong one. Keyed by session id so it tracks the
                // tab across moves, which is what lets it stay open for several.
                var tabMenuFor by remember { mutableStateOf<String?>(null) }
                // One rename dialog for both strip modes, carrying the session id
                // with the label: it is modal, and the tab that asked for it can
                // drop out of composition (mode flip) while it is open.
                var renameTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
                renameTarget?.let { (sessionId, label) ->
                    // Fresh as of the actions-menu open, which kicked off
                    // refreshRemoteSessions; tmux stays the final authority
                    // (a race surfaces through the exec stderr toast).
                    val remoteSessions by viewModel.remoteSessionNames.collectAsState()
                    RenameSessionDialog(
                        currentLabel = label,
                        existingNames = remoteSessions,
                        onDismiss = { renameTarget = null },
                        onRename = { newName ->
                            viewModel.renameAttachedSession(sessionId, newName)
                            renameTarget = null
                        },
                    )
                }
                Surface(tonalElevation = 2.dp) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = TAB_STRIP_PADDING, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (comboMode) {
                            val comboTab = tabs[clampedIndex]
                            val comboTitle by remember(comboTab.sessionId) {
                                comboTab.emulator.terminalTitle.map { it.ifBlank { null } }
                            }.collectAsState(initial = null)
                            var comboOpen by remember { mutableStateOf(false) }
                            val comboColor = profileColors[comboTab.profileId]
                            Box(modifier = Modifier.weight(1f)) {
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = TAB_CHIP_MIN_HEIGHT)
                                        .combinedClickable(
                                            onClick = { comboOpen = true },
                                            onLongClick = { tabMenuFor = comboTab.sessionId },
                                        ),
                                    shape = MaterialTheme.shapes.small,
                                    color = comboColor?.copy(alpha = 0.55f)
                                        ?: MaterialTheme.colorScheme.secondaryContainer,
                                    contentColor = tabContentColor(comboColor, selected = true),
                                    tonalElevation = 4.dp,
                                ) {
                                    Row(
                                        modifier = Modifier.padding(
                                            horizontal = 12.dp,
                                            vertical = 2.dp,
                                        ),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        val comboText = resolveTabTitle(
                                            programTitle = comboTitle,
                                            label = comboTab.label,
                                            multiplexerName = comboTab.multiplexerName,
                                            followSession = tabTitlesFollowSession,
                                        )
                                        TabTitleText(
                                            title = comboText,
                                            subtitle = resolveTabSubtitle(comboText, comboTab.hostLabel),
                                            modifier = Modifier.weight(1f, fill = false),
                                            // The chip is start-aligned (the dropdown arrow
                                            // follows the text), so its lines are too.
                                            centered = false,
                                        )
                                        Icon(
                                            Icons.Filled.ArrowDropDown,
                                            contentDescription =
                                                stringResource(R.string.terminal_switch_tab),
                                        )
                                    }
                                }
                                // Every tab, active one marked and closable; tap a row
                                // to switch to it.
                                DropdownMenu(
                                    expanded = comboOpen,
                                    onDismissRequest = { comboOpen = false },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    tabs.forEachIndexed { listIndex, listTab ->
                                        val listTitle by remember(listTab.sessionId) {
                                            listTab.emulator.terminalTitle.map { it.ifBlank { null } }
                                        }.collectAsState(initial = null)
                                        val listReconnecting by listTab.isReconnecting.collectAsState()
                                        val listColor = profileColors[listTab.profileId]
                                        val inSplitPair = (effectiveLayout as? PaneLayout.SplitH)
                                            ?.contains(listTab.sessionId) == true
                                        DropdownMenuItem(
                                            text = {
                                                Row(verticalAlignment = Alignment.CenterVertically) {
                                                    listColor?.let { color ->
                                                        Box(
                                                            modifier = Modifier
                                                                .padding(end = 8.dp)
                                                                .size(8.dp)
                                                                .background(color, CircleShape),
                                                        )
                                                    }
                                                    val listText = resolveTabTitle(
                                                        programTitle = listTitle,
                                                        label = listTab.label,
                                                        multiplexerName = listTab.multiplexerName,
                                                        followSession = tabTitlesFollowSession,
                                                    )
                                                    TabTitleText(
                                                        title = listText,
                                                        subtitle = resolveTabSubtitle(listText, listTab.hostLabel),
                                                        centered = false,
                                                        titleStyle = LocalTextStyle.current,
                                                        // The active row is marked by weight, not a
                                                        // check glyph — the trailing icons are
                                                        // actions (close), mixing a state indicator
                                                        // in with them reads as a second button.
                                                        fontWeight = when {
                                                            listIndex == clampedIndex -> FontWeight.Bold
                                                            inSplitPair -> FontWeight.Medium
                                                            else -> null
                                                        },
                                                    )
                                                }
                                            },
                                            trailingIcon = {
                                                if (listIndex == clampedIndex) {
                                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                                        if (listReconnecting) {
                                                            Icon(
                                                                Icons.Filled.Autorenew,
                                                                contentDescription = stringResource(R.string.terminal_reconnecting),
                                                                modifier = Modifier.size(14.dp),
                                                                tint = MaterialTheme.colorScheme.error,
                                                            )
                                                        }
                                                        Spacer(Modifier.width(4.dp))
                                                        Box(
                                                            modifier = Modifier
                                                                .size(24.dp)
                                                                .clickable {
                                                                    viewModel.closeTab(listTab.sessionId)
                                                                },
                                                            contentAlignment = Alignment.Center,
                                                        ) {
                                                            Icon(
                                                                Icons.Filled.Close,
                                                                contentDescription = stringResource(R.string.terminal_close),
                                                                modifier = Modifier.size(16.dp),
                                                            )
                                                        }
                                                    }
                                                }
                                            },
                                            onClick = {
                                                comboOpen = false
                                                viewModel.selectTab(listIndex)
                                            },
                                        )
                                    }
                                }
                                TabActionsMenu(
                                    viewModel = viewModel,
                                    tab = comboTab,
                                    index = clampedIndex,
                                    tabs = tabs,
                                    activeSessionId = comboTab.sessionId,
                                    effectiveLayout = effectiveLayout,
                                    canSplitWidth = canSplitWidth,
                                    expanded = tabMenuFor == comboTab.sessionId,
                                    onDismiss = { tabMenuFor = null },
                                    requestRename = { sessionId, label ->
                                        tabMenuFor = null
                                        renameTarget = sessionId to label
                                    },
                                    newTabLoading = newTabLoading,
                                )
                            }
                        } else {
                            val activeSessionIdForStrip = tabs.getOrNull(clampedIndex)?.sessionId
                            tabs.forEachIndexed { index, tab ->
                                val reconnecting by tab.isReconnecting.collectAsState()
                                // OSC 0/2 title from the running program (#625). Falls
                                // back to the session label when the program has not
                                // set one; a user rename is overridden while a title
                                // is live, matching Termux's session-drawer behaviour.
                                // With "prefer session names" on, tabs attached to a
                                // session manager keep their session name instead
                                // (resolveTabTitle). Collection continues while the
                                // preference is on so a flipped pref repaints instantly.
                                val tabTitle by remember(tab.sessionId) {
                                    tab.emulator.terminalTitle.map { it.ifBlank { null } }
                                }.collectAsState(initial = null)
                                val selected = activeTabIndex == index
                                val inSplitUnfocused = !selected &&
                                    (effectiveLayout as? PaneLayout.SplitH)?.contains(tab.sessionId) == true
                                val tabColor = profileColors[tab.profileId]
    
                                Box(modifier = Modifier.weight(1f)) {
                                    Surface(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 2.dp)
                                            .heightIn(min = TAB_CHIP_MIN_HEIGHT)
                                            .then(
                                                if (inSplitUnfocused) {
                                                    Modifier.border(
                                                        width = 1.dp,
                                                        color = MaterialTheme.colorScheme.outlineVariant,
                                                        shape = MaterialTheme.shapes.small,
                                                    )
                                                } else {
                                                    Modifier
                                                },
                                            )
                                            .combinedClickable(
                                                onClick = { viewModel.selectTab(index) },
                                                onLongClick = { tabMenuFor = tab.sessionId },
                                            ),
                                        shape = MaterialTheme.shapes.small,
                                        color = when {
                                            selected -> tabColor?.copy(alpha = 0.55f)
                                                ?: MaterialTheme.colorScheme.secondaryContainer
                                            inSplitUnfocused -> tabColor?.copy(alpha = 0.35f)
                                                ?: MaterialTheme.colorScheme.surfaceVariant
                                            else -> tabColor?.copy(alpha = 0.25f)
                                                ?: MaterialTheme.colorScheme.surface
                                        },
                                        contentColor = tabContentColor(tabColor, selected || inSplitUnfocused),
                                        tonalElevation = when {
                                            selected -> 4.dp
                                            inSplitUnfocused -> 2.dp
                                            else -> 0.dp
                                        },
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(
                                                horizontal = 12.dp,
                                                vertical = 2.dp,
                                            ),
                                            verticalAlignment = Alignment.CenterVertically,
                                            // Left-aligned text in a tab that now spans a
                                            // third of the screen reads as misplaced.
                                            horizontalArrangement = Arrangement.Center,
                                        ) {
                                            if (reconnecting) {
                                                Icon(
                                                    Icons.Filled.Autorenew,
                                                    contentDescription = stringResource(R.string.terminal_reconnecting),
                                                    modifier = Modifier.size(14.dp),
                                                    tint = MaterialTheme.colorScheme.error,
                                                )
                                            }
                                            val stripText = resolveTabTitle(
                                                programTitle = tabTitle,
                                                label = tab.label,
                                                multiplexerName = tab.multiplexerName,
                                                followSession = tabTitlesFollowSession,
                                            )
                                            // A stretched tab has a fixed width, so a long
                                            // label must give way to the close button
                                            // rather than push it off the edge.
                                            TabTitleText(
                                                title = stripText,
                                                subtitle = resolveTabSubtitle(stripText, tab.hostLabel),
                                                modifier = Modifier.weight(1f, fill = false),
                                            )
                                            // #306: a one-tap close on the active tab so
                                            // ending a session no longer needs the
                                            // long-press menu. Only on the selected tab to
                                            // keep the strip compact in portrait.
                                            if (selected) {
                                                Spacer(Modifier.width(4.dp))
                                                Box(
                                                    modifier = Modifier
                                                        .size(24.dp)
                                                        .clickable { viewModel.closeTab(tab.sessionId) },
                                                    contentAlignment = Alignment.Center,
                                                ) {
                                                    Icon(
                                                        Icons.Filled.Close,
                                                        contentDescription = stringResource(R.string.terminal_close),
                                                        modifier = Modifier.size(16.dp),
                                                    )
                                                }
                                            }
                                        }
                                    }
                                    TabActionsMenu(
                                        viewModel = viewModel,
                                        tab = tab,
                                        index = index,
                                        tabs = tabs,
                                        activeSessionId = activeSessionIdForStrip,
                                        effectiveLayout = effectiveLayout,
                                        canSplitWidth = canSplitWidth,
                                        expanded = tabMenuFor == tab.sessionId,
                                        onDismiss = { tabMenuFor = null },
                                        requestRename = { sessionId, label ->
                                            tabMenuFor = null
                                            renameTarget = sessionId to label
                                        },
                                        newTabLoading = newTabLoading,
                                    )
                                }
                        }
                        }
                        // Action buttons after tabs
                        if (effectiveLayout is PaneLayout.SplitH) {
                            IconButton(
                                onClick = { viewModel.unsplitPanes() },
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(
                                    Icons.Filled.CloseFullscreen,
                                    contentDescription = stringResource(R.string.terminal_unsplit),
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                        if (showCopyOutputButton) {
                            IconButton(
                                onClick = {
                                    val output = viewModel.copyLastCommandOutput()
                                    if (output != null) {
                                        val clip = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        clip.setPrimaryClip(ClipData.newPlainText("command output", output))
                                        @Suppress("LocalContextGetResourceValueCall")
                                        android.widget.Toast.makeText(context, context.getString(R.string.terminal_copied_output, output.length), android.widget.Toast.LENGTH_SHORT).show()
                                    } else {
                                        @Suppress("LocalContextGetResourceValueCall")
                                        android.widget.Toast.makeText(context, context.getString(R.string.terminal_no_command_output), android.widget.Toast.LENGTH_SHORT).show()
                                    }
                                },
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(
                                    Icons.Filled.ContentCopy,
                                    contentDescription = stringResource(R.string.terminal_copy_last_output),
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                        if (showSearchButton) {
                            IconButton(
                                onClick = { viewModel.sendSearchKeys() },
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(
                                    Icons.Filled.Search,
                                    contentDescription = stringResource(R.string.terminal_search),
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                        // While the strip is up the fullscreen toggle lives here, not
                        // over the terminal: a TUI's own corner controls (herdr's
                        // switch/close, a tmux status line) sat under the overlay and
                        // a tap meant for them toggled fullscreen instead.
                        IconButton(
                            onClick = { fullscreen = true },
                            modifier = Modifier.size(36.dp),
                        ) {
                            Icon(
                                Icons.Filled.Fullscreen,
                                contentDescription = stringResource(R.string.terminal_enter_fullscreen),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }

            // Terminal area
            val activeTab = tabs.getOrNull(activeTabIndex)
            if (activeTab != null) {
                val focusRequesters = remember { mutableStateMapOf<String, FocusRequester>() }
                val selectionControllers = remember {
                    mutableStateMapOf<String, org.connectbot.terminal.SelectionController>()
                }
                val composeControllers = remember {
                    mutableStateMapOf<String, org.connectbot.terminal.ComposeController>()
                }
                val fallbackFocusRequester = remember { FocusRequester() }

                val sudoPromptDetectionEnabled by viewModel.sudoPromptDetectionEnabled.collectAsState()
                val sudoDisabledToast = stringResource(R.string.terminal_sudo_disabled_toast)
                val sudoEntryPrompt by viewModel.sudoPasswordEntryPrompt.collectAsState()
                if (sudoEntryPrompt != null && tabs.any { it.sessionId == sudoEntryPrompt!!.sessionId }) {
                    val req = sudoEntryPrompt!!
                    SudoPasswordEntryDialog(
                        request = req,
                        onDismiss = { viewModel.dismissSudoPasswordEntryPrompt() },
                        onSubmit = { password, saveToProfile ->
                            viewModel.submitSudoPasswordEntry(req.sessionId, password, saveToProfile)
                        },
                        onDisableDetection = {
                            viewModel.setSudoPromptDetectionEnabled(false)
                            android.widget.Toast.makeText(view.context, sudoDisabledToast, android.widget.Toast.LENGTH_SHORT).show()
                        },
                    )
                }

                // ModifierManager bridges our Ctrl/Alt toolbar state to the
                // library's KeyboardHandler. clearTransients is a no-op here
                // because the library calls it during recomposition, not after
                // key processing. We clear modifiers ourselves via
                // onInputProcessed below.
                val modifierManager = remember(viewModel) {
                    object : ModifierManager {
                        override fun isCtrlActive() = viewModel.ctrlActive.value
                        override fun isAltActive() = viewModel.altActive.value
                        override fun isShiftActive() = false
                        // One-shot: clear the tapped modifier once the
                        // keystroke that consumed it has dispatched, so
                        // it can't get stuck (#298).
                        override fun clearTransients() = viewModel.clearStickyModifiers()
                    }
                }

                val keyboardMode = when {
                    rawKeyboardMode -> HavenKeyboardMode.Raw
                    allowStandardKeyboard -> HavenKeyboardMode.Standard
                    customKeyboardFlags != null -> HavenKeyboardMode.Custom(customKeyboardFlags!!)
                    // #684: on some OEMs (Huawei confirmed) the Secure
                    // recipe's password variation locks the IME to a
                    // minimal system keypad, so the default adapts.
                    else -> defaultKeyboardModeForDevice(Build.MANUFACTURER)
                }

                val splitLayout = effectiveLayout as? PaneLayout.SplitH
                val leftSplitTab = splitLayout?.let { s ->
                    tabs.firstOrNull { it.sessionId == s.leftSessionId }
                }
                val rightSplitTab = splitLayout?.let { s ->
                    tabs.firstOrNull { it.sessionId == s.rightSessionId }
                }

                val screenOrientation = LocalConfiguration.current.orientation
                var sharedKeyboardHiddenHeightPx by remember(screenOrientation) { mutableIntStateOf(0) }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .then(terminalModifier)
                        .onSizeChanged { size ->
                            val imeBottom = ViewCompat.getRootWindowInsets(view)
                                ?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
                            if (imeBottom == 0 && size.height > 0) {
                                sharedKeyboardHiddenHeightPx = size.height
                            }
                        },
                ) {
                    if (splitLayout != null && leftSplitTab != null && rightSplitTab != null) {
                        val leftFocused = splitLayout.focusedSide == SplitSide.LEFT
                        val rightFocused = splitLayout.focusedSide == SplitSide.RIGHT
                        val focusBorderColor =
                            (indicatorColor ?: MaterialTheme.colorScheme.primary).copy(alpha = 0.7f)
                        Row(modifier = Modifier.fillMaxSize()) {
                            Box(
                                modifier = Modifier
                                    .weight(splitLayout.splitFraction)
                                    .fillMaxHeight()
                                    .then(
                                        if (leftFocused) {
                                            Modifier.border(1.dp, focusBorderColor)
                                        } else {
                                            Modifier.pointerInput(Unit) {
                                                awaitEachGesture {
                                                    awaitFirstDown(
                                                        requireUnconsumed = false,
                                                        pass = PointerEventPass.Initial,
                                                    )
                                                    viewModel.focusPane(SplitSide.LEFT)
                                                }
                                            }
                                        },
                                    ),
                            ) {
                                key(leftSplitTab.sessionId) {
                                    TerminalPaneHost(
                                        viewModel = viewModel,
                                        tab = leftSplitTab,
                                        isActive = isActive,
                                        isFocusedPane = leftFocused,
                                        onRequestPaneFocus = { viewModel.focusPane(SplitSide.LEFT) },
                                        defaultColorScheme = colorScheme,
                                        applySchemePalette = applySchemePalette,
                                        globalBgOpacity = globalBgOpacity,
                                        horizontalPaddingDp = horizontalPaddingDp,
                                        fontSize = fontSize,
                                        hackTypeface = hackTypeface,
                                        termlibAmbiwidthMode = termlibAmbiwidthMode,
                                        autoShowKeyboardInTerminal = autoShowKeyboardInTerminal,
                                        defaultComposeMode = defaultComposeMode,
                                        imeRestoreTick = imeRestoreTick,
                                        keyboardReflowMode = keyboardReflowMode,
                                        keyboardHiddenHeightPx = sharedKeyboardHiddenHeightPx,
                                        mouseInputEnabled = mouseInputEnabled,
                                        terminalRightClick = terminalRightClick,
                                        terminalMouseDrag = terminalMouseDrag,
                                        swipeArrowsMode = swipeArrowsMode,
                                        isShiftActive = { shiftActive },
                                        interceptCtrlShiftV = interceptCtrlShiftV,
                                        keyboardMode = keyboardMode,
                                        tapToPositionCursorOnPrompt = tapToPositionCursorOnPrompt,
                                        modifierManager = modifierManager,
                                        sudoPromptDetectionEnabled = sudoPromptDetectionEnabled,
                                        sudoDisabledToast = sudoDisabledToast,
                                        linkOpenFailedMessage = linkOpenFailedMessage,
                                        linkSchemeBlockedMessage = linkSchemeBlockedMessage,
                                        focusRequesters = focusRequesters,
                                        selectionControllers = selectionControllers,
                                        composeControllers = composeControllers,
                                    )
                                }
                            }
                            SplitPaneDivider(
                                onResizeFraction = { viewModel.resizeSplit(it) },
                                onResetFraction = { viewModel.resizeSplit(DEFAULT_SPLIT_FRACTION) },
                            )
                            Box(
                                modifier = Modifier
                                    .weight(1f - splitLayout.splitFraction)
                                    .fillMaxHeight()
                                    .then(
                                        if (rightFocused) {
                                            Modifier.border(1.dp, focusBorderColor)
                                        } else {
                                            Modifier.pointerInput(Unit) {
                                                awaitEachGesture {
                                                    awaitFirstDown(
                                                        requireUnconsumed = false,
                                                        pass = PointerEventPass.Initial,
                                                    )
                                                    viewModel.focusPane(SplitSide.RIGHT)
                                                }
                                            }
                                        },
                                    ),
                            ) {
                                key(rightSplitTab.sessionId) {
                                    TerminalPaneHost(
                                        viewModel = viewModel,
                                        tab = rightSplitTab,
                                        isActive = isActive,
                                        isFocusedPane = rightFocused,
                                        onRequestPaneFocus = { viewModel.focusPane(SplitSide.RIGHT) },
                                        defaultColorScheme = colorScheme,
                                        applySchemePalette = applySchemePalette,
                                        globalBgOpacity = globalBgOpacity,
                                        horizontalPaddingDp = horizontalPaddingDp,
                                        fontSize = fontSize,
                                        hackTypeface = hackTypeface,
                                        termlibAmbiwidthMode = termlibAmbiwidthMode,
                                        autoShowKeyboardInTerminal = autoShowKeyboardInTerminal,
                                        defaultComposeMode = defaultComposeMode,
                                        imeRestoreTick = imeRestoreTick,
                                        keyboardReflowMode = keyboardReflowMode,
                                        keyboardHiddenHeightPx = sharedKeyboardHiddenHeightPx,
                                        mouseInputEnabled = mouseInputEnabled,
                                        terminalRightClick = terminalRightClick,
                                        terminalMouseDrag = terminalMouseDrag,
                                        swipeArrowsMode = swipeArrowsMode,
                                        isShiftActive = { shiftActive },
                                        interceptCtrlShiftV = interceptCtrlShiftV,
                                        keyboardMode = keyboardMode,
                                        tapToPositionCursorOnPrompt = tapToPositionCursorOnPrompt,
                                        modifierManager = modifierManager,
                                        sudoPromptDetectionEnabled = sudoPromptDetectionEnabled,
                                        sudoDisabledToast = sudoDisabledToast,
                                        linkOpenFailedMessage = linkOpenFailedMessage,
                                        linkSchemeBlockedMessage = linkSchemeBlockedMessage,
                                        focusRequesters = focusRequesters,
                                        selectionControllers = selectionControllers,
                                        composeControllers = composeControllers,
                                    )
                                }
                            }
                        }
                    } else {
                        key(activeTab.sessionId) {
                            TerminalPaneHost(
                                viewModel = viewModel,
                                tab = activeTab,
                                isActive = isActive,
                                isFocusedPane = true,
                                onRequestPaneFocus = {},
                                defaultColorScheme = colorScheme,
                                applySchemePalette = applySchemePalette,
                                globalBgOpacity = globalBgOpacity,
                                horizontalPaddingDp = horizontalPaddingDp,
                                fontSize = fontSize,
                                hackTypeface = hackTypeface,
                                termlibAmbiwidthMode = termlibAmbiwidthMode,
                                autoShowKeyboardInTerminal = autoShowKeyboardInTerminal,
                                defaultComposeMode = defaultComposeMode,
                                imeRestoreTick = imeRestoreTick,
                                keyboardReflowMode = keyboardReflowMode,
                                keyboardHiddenHeightPx = sharedKeyboardHiddenHeightPx,
                                mouseInputEnabled = mouseInputEnabled,
                                terminalRightClick = terminalRightClick,
                                terminalMouseDrag = terminalMouseDrag,
                                swipeArrowsMode = swipeArrowsMode,
                                isShiftActive = { shiftActive },
                                interceptCtrlShiftV = interceptCtrlShiftV,
                                keyboardMode = keyboardMode,
                                tapToPositionCursorOnPrompt = tapToPositionCursorOnPrompt,
                                modifierManager = modifierManager,
                                sudoPromptDetectionEnabled = sudoPromptDetectionEnabled,
                                sudoDisabledToast = sudoDisabledToast,
                                linkOpenFailedMessage = linkOpenFailedMessage,
                                linkSchemeBlockedMessage = linkSchemeBlockedMessage,
                                focusRequesters = focusRequesters,
                                selectionControllers = selectionControllers,
                                composeControllers = composeControllers,
                            )
                        }
                    }

                    // Fullscreen toggle (#138). Small low-opacity overlay in
                    // a corner (default top-right; the TopCenter slot is the
                    // disconnect banner's, so they never collide). Tap toggles
                    // fullscreen; hold-drag moves it to another corner, snapping
                    // to whichever it's released nearest and remembering it (#445).
                    // Only when there is no tab strip to hold it — in fullscreen,
                    // or with the strip turned off — since an overlay covers
                    // whatever the remote draws in that corner.
                    if (fullscreen || !showTabBar) {
                        var fsDragOffset by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
                        var fsButtonCoords by remember {
                            mutableStateOf<androidx.compose.ui.layout.LayoutCoordinates?>(null)
                        }
                        IconButton(
                            onClick = { fullscreen = !fullscreen },
                            modifier = Modifier
                                .align(fullscreenButtonCorner.toComposeAlignment())
                                .offset { androidx.compose.ui.unit.IntOffset(fsDragOffset.x.toInt(), fsDragOffset.y.toInt()) }
                                .onGloballyPositioned { fsButtonCoords = it }
                                .pointerInput(Unit) {
                                    detectDragGesturesAfterLongPress(
                                        onDrag = { change, delta ->
                                            change.consume()
                                            fsDragOffset += delta
                                        },
                                        onDragEnd = {
                                            val coords = fsButtonCoords
                                            val parent = coords?.parentLayoutCoordinates
                                            if (coords != null && parent != null) {
                                                val c = coords.boundsInParent().center
                                                onFullscreenButtonCornerChange(
                                                    sh.haven.core.data.preferences.FullscreenButtonCorner.nearest(
                                                        c.x, c.y,
                                                        parent.size.width.toFloat(),
                                                        parent.size.height.toFloat(),
                                                    ),
                                                )
                                            }
                                            fsDragOffset = androidx.compose.ui.geometry.Offset.Zero
                                        },
                                    )
                                }
                                .padding(2.dp)
                                .size(32.dp),
                        ) {
                            Icon(
                                imageVector = if (fullscreen) Icons.Filled.FullscreenExit
                                else Icons.Filled.Fullscreen,
                                contentDescription = stringResource(
                                    if (fullscreen) R.string.terminal_exit_fullscreen
                                    else R.string.terminal_enter_fullscreen,
                                ),
                                tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }

                // key() ensures hardware-key routing, selection toolbar, and
                // FloatingTextInputDialog re-bind cleanly whenever the focused
                // session changes (including tap-to-focus across split panes).
                key(activeTab.sessionId) {
                    val focusRequester = focusRequesters[activeTab.sessionId] ?: fallbackFocusRequester
                    val selectionController = selectionControllers[activeTab.sessionId]
                    val composeController = composeControllers[activeTab.sessionId]

                    // Notify parent when selection state changes.
                    // isSelectionActive is backed by Compose MutableState, so
                    // this block recomposes when selection starts/ends.
                    val selectionActive = selectionController?.isSelectionActive == true

                    // Register Activity-level key interceptor for layout-aware
                    // character mapping. This fires in dispatchKeyEvent() BEFORE
                    // the View hierarchy, bypassing termlib's hardcoded US QWERTY
                    // symbol table.
                    val currentSelectionActive by rememberUpdatedState(selectionActive)
                    val configuration = LocalConfiguration.current
                    val hasHardwareKeyboard by rememberUpdatedState(
                        configuration.keyboard != android.content.res.Configuration.KEYBOARD_NOKEYS,
                    )
                    val currentFullscreen by rememberUpdatedState(fullscreen)
                    DisposableEffect(activeTab) {
                        val deadKeyComposer = PhysicalDeadKeyComposer()
                        val interceptor = { event: android.view.KeyEvent ->
                            // F11 toggles fullscreen (#138). Caught here, before
                            // handleLayoutAwareKeyEvent forwards it to the shell —
                            // tradeoff: TUI apps that use F11 won't see it. Pinpox
                            // confirmed this scope; revisit if users push back.
                            if (event.keyCode == android.view.KeyEvent.KEYCODE_F11 &&
                                event.action == android.view.KeyEvent.ACTION_DOWN
                            ) {
                                deadKeyComposer.clear()
                                fullscreen = !currentFullscreen
                                true
                            } else if (event.keyCode == android.view.KeyEvent.KEYCODE_F11) {
                                // Swallow the matching ACTION_UP so the shell never
                                // sees a half key event.
                                true
                            } else {
                                handleLayoutAwareKeyEvent(
                                    event, activeTab,
                                    currentSelectionActive, hasHardwareKeyboard, viewModel,
                                    deadKeyComposer,
                                )
                            }
                        }
                        KeyEventInterceptor.handler = interceptor
                        onDispose {
                            if (KeyEventInterceptor.handler === interceptor) {
                                KeyEventInterceptor.handler = null
                            }
                        }
                    }
                    val currentHyperlinkUri by activeTab.hyperlinkUri.collectAsState()
                    val isBracketPaste by activeTab.bracketPasteMode.collectAsState()

                    LaunchedEffect(selectionActive) {
                        onSelectionActiveChanged(selectionActive)
                        if (selectionActive && selectionController != null) {
                            expandSelectionToWord(selectionController, activeTab.emulator)
                        }
                    }

                    // #870: the extra key rows can be hidden — always, or only
                    // while a physical keyboard makes them redundant. The gate
                    // is independent of fullscreen (which still hides the system
                    // + tab bars). Selection forces the rows back because they
                    // carry the copy/paste content; the reveal handle below
                    // brings them back per session otherwise.
                    var shortcutToolbarRevealed by rememberSaveable { mutableStateOf(false) }
                    val shortcutToolbarBase = shortcutToolbarBaseVisible(shortcutToolbarMode, physicalKeyboardAttached)
                    if (shortcutToolbarVisible(shortcutToolbarMode, physicalKeyboardAttached, shortcutToolbarRevealed, selectionActive)) {
                        KeyboardToolbar(
                            onSendBytes = { bytes -> activeTab.sendInput(bytes) },
                            // The toolbar folds its own sticky Shift into the mods it
                            // passes (#665); this wrapper folds the tapped Ctrl/Alt the
                            // toolbar can't see — bits 1 = Alt, 2 = Ctrl, per
                            // Terminal.cpp's dispatchKey. libvterm builds the sequence:
                            // Ctrl+End becomes ESC[1;5F, Shift+Left ESC[1;2D.
                            onDispatchKey = { mods, key ->
                                val tapped = viewModel.toolbarModifierMask()
                                activeTab.emulator?.dispatchKey(mods or tapped, key)
                                if (tapped != 0) viewModel.clearStickyModifiers()
                            },
                            focusRequester = focusRequester,
                            ctrlActive = ctrlActive,
                            altActive = altActive,
                            ctrlLocked = ctrlLocked,
                            altLocked = altLocked,
                            // #736: Shift lives here now (was internal to
                            // KeyboardToolbar) so the swipe path above reads the
                            // same latch the arrow buttons do.
                            shiftActive = shiftActive,
                            onToggleShift = { shiftActive = !shiftActive },
                            onShiftUsed = { shiftActive = false },
                            bracketPasteMode = isBracketPaste,
                            layout = toolbarLayout,
                            navBlockMode = navBlockMode,
                            uniformGrid = toolbarUniformGrid,
                            hapticFeedback = toolbarHapticFeedback,
                            editModeControlsPlacement = editModeControlsPlacement,
                            desktopKeyPlacement = desktopKeyPlacement,
                            minKeyWidth = toolbarMinKeyWidth.dp,
                            keyScale = toolbarKeyScale,
                            onToggleCtrl = viewModel::toggleCtrl,
                            onToggleAlt = viewModel::toggleAlt,
                            onVncTap = if (activeTab.transportType == "SSH") {{
                                coroutineScope.launch {
                                    val info = viewModel.getActiveVncInfo() ?: return@launch
                                    if (info.stored) {
                                        onNavigateToVnc(info.host, info.port, info.username, info.password, info.sshForward, info.sessionId, info.colorDepth)
                                    } else {
                                        vncDialogInfo = info
                                    }
                                }
                            }} else if (activeTab.transportType == "LOCAL" && viewModel.isLocalDesktopInstalled) {{
                                if (!localVncLoading) {
                                    localVncLoading = true
                                    coroutineScope.launch {
                                        // try/finally so a failure (e.g. keystore decrypt,
                                        // server start) can't leave the spinner stuck true and
                                        // lock the button out forever. (#208 finding 17)
                                        try {
                                            viewModel.ensureLocalVncProfile()
                                            viewModel.startLocalVncServer()
                                            kotlinx.coroutines.delay(4000)
                                            val pwd = viewModel.getLocalVncPassword()
                                            onNavigateToVnc("localhost", 5901, null, pwd, false, null, "BPP_24_TRUE")
                                        } catch (e: Exception) {
                                            android.util.Log.e("TerminalScreen", "local VNC launch failed", e)
                                            android.widget.Toast.makeText(
                                                context,
                                                localVncFailedMessage,
                                                android.widget.Toast.LENGTH_LONG,
                                            ).show()
                                        } finally {
                                            localVncLoading = false
                                        }
                                    }
                                }
                            }} else null,
                            vncLoading = localVncLoading,
                            selectionController = selectionController,
                            selectionActive = selectionActive,
                            hyperlinkUri = currentHyperlinkUri,
                            onPaste = { text -> activeTab.sendInput(text.toByteArray()) },
                            reorderMode = reorderMode,
                            onReorderModeChanged = {
                                reorderMode = it
                                onReorderModeChanged(it)
                            },
                            onToolbarLayoutChanged = onToolbarLayoutChanged,
                            snippetLibrary = snippetLibrary,
                            onSnippetLibraryChanged = onSnippetLibraryChanged,
                            onOpenSettings = onOpenToolbarSettings,
                            allowStandardKeyboard = allowStandardKeyboard,
                            onToggleStandardKeyboard = onToggleStandardKeyboard,
                            rawKeyboardMode = rawKeyboardMode,
                            onToggleRawKeyboard = onToggleRawKeyboard,
                            swipeArrowsActive = swipeArrowsMode,
                            onToggleSwipeArrows = { viewModel.toggleSwipeArrows() },
                            composeModeActive = composeController?.isComposeModeActive == true,
                            onToggleComposeMode = { composeController?.toggleComposeMode() },
                            onAttachTap = { attachSheetVisible = true },
                            onOpenTextInput = { textInputDialogVisible = true },
                            onSudoTap = { viewModel.triggerSudoFill(activeTab.sessionId) },
                            onDictateTap = {
                                // #604: resolve a speech recognizer explicitly rather
                                // than startActivity(ACTION_RECOGNIZE_SPEECH) blind —
                                // some devices (Supernote) ship none. Launching the
                                // plain implicit intent (rather than wrapping it in
                                // Intent.createChooser) lets Android's normal
                                // default-app resolution apply: with one recognizer
                                // installed it launches directly, and with several
                                // installed the OS picker's "Just once / Always"
                                // choice is remembered, so Dictate stops asking after
                                // the first pick instead of prompting on every tap.
                                val recognize = android.content.Intent(
                                    android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH,
                                ).apply {
                                    putExtra(
                                        android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                                        android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
                                    )
                                }
                                if (recognize.resolveActivity(context.packageManager) != null) {
                                    dictateLauncher.launch(recognize)
                                } else {
                                    android.widget.Toast.makeText(
                                        context,
                                        dictateUnavailableMessage,
                                        android.widget.Toast.LENGTH_LONG,
                                    ).show()
                                }
                            },
                            selectionContent = selectionController?.let { ctrl -> {
                                // The long-press menu's macros section lists the
                                // same set the toolbar's scissors sheet does —
                                // toolbar-pinned snippets plus the off-toolbar
                                // library — so the two stay in sync (#661).
                                val macros = remember(toolbarLayout, snippetLibrary) {
                                    sh.haven.core.data.preferences.SnippetOps.allSnippets(
                                        toolbarLayout,
                                        snippetLibrary,
                                    )
                                }
                                SelectionToolbarContent(
                                    controller = ctrl,
                                    hyperlinkUri = currentHyperlinkUri,
                                    bracketPasteMode = isBracketPaste,
                                    onPaste = { text -> activeTab.sendInput(text.toByteArray()) },
                                    snippets = macros,
                                    onSendSnippet = { snippet ->
                                        // Same path as a toolbar snippet tap.
                                        activeTab.sendInput(snippet.send.toByteArray())
                                    },
                                )
                            } },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (!shortcutToolbarBase && !selectionActive) {
                        ShortcutToolbarRevealHandle(
                            expanded = shortcutToolbarRevealed,
                            onToggle = { shortcutToolbarRevealed = !shortcutToolbarRevealed },
                        )
                    }

                    // Floating text-input dialog — MUST stay inside the
                    // key(activeTab.sessionId) block: an active-tab change of
                    // any kind (tap, session death clamping the index, MCP
                    // selectTabBySessionId) then tears it down and recreates
                    // it, so a send can never fire into a tab other than the
                    // one it was opened for. The draft itself lives in the
                    // per-tab textInputDrafts map hoisted above the key()
                    // boundary, so it survives the teardown.
                    if (textInputDialogVisible) {
                        FloatingTextInputDialog(
                            text = textInputDrafts[activeTab.sessionId].orEmpty(),
                            onTextChange = { draft ->
                                textInputDrafts = HashMap(textInputDrafts).apply {
                                    if (draft.isEmpty()) {
                                        remove(activeTab.sessionId)
                                    } else {
                                        put(activeTab.sessionId, draft)
                                    }
                                }
                            },
                            onSend = {
                                val draft = textInputDrafts[activeTab.sessionId].orEmpty()
                                if (draft.isNotEmpty()) {
                                    // Same bracket-wrap path as paste: an
                                    // embedded newline must arrive as pasted
                                    // text (mode 2004), not execute as a
                                    // literal Enter inside vim/psql.
                                    activeTab.sendInput(
                                        bracketPasteWrap(draft, isBracketPaste).toByteArray(),
                                    )
                                    textInputDrafts = HashMap(textInputDrafts).apply {
                                        remove(activeTab.sessionId)
                                    }
                                }
                            },
                            onDismiss = {
                                textInputDialogVisible = false
                                // Hand focus (and the IME's InputConnection)
                                // back to the terminal, so typing resumes in
                                // the session instead of going nowhere.
                                focusRequester.requestFocus()
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SplitPaneDivider(
    onResizeFraction: (Float) -> Unit,
    onResetFraction: () -> Unit,
) {
    val resizeLabel = stringResource(R.string.terminal_resize_split_panes)
    var handleCoords by remember {
        mutableStateOf<androidx.compose.ui.layout.LayoutCoordinates?>(null)
    }
    var dragging by remember { mutableStateOf(false) }
    val lineColor = if (dragging) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }
    Box(
        modifier = Modifier
            .width(12.dp)
            .fillMaxHeight()
            .background(MaterialTheme.colorScheme.surface)
            .semantics { contentDescription = resizeLabel }
            .onGloballyPositioned { handleCoords = it }
            .pointerInput(Unit) {
                detectTapGestures(onDoubleTap = { onResetFraction() })
            }
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragStart = { dragging = true },
                    onDragEnd = { dragging = false },
                    onDragCancel = { dragging = false },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        val coords = handleCoords
                        val parentWidth =
                            coords?.parentLayoutCoordinates?.size?.width?.toFloat() ?: 0f
                        if (coords != null && parentWidth > 0f) {
                            val xInRow = coords.positionInParent().x + change.position.x
                            onResizeFraction(xInRow / parentWidth)
                        }
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .width(2.dp)
                .fillMaxHeight()
                .background(lineColor),
        )
        Box(
            modifier = Modifier
                .width(4.dp)
                .height(32.dp)
                .background(lineColor, CircleShape),
        )
    }
}

@Composable
private fun TerminalPaneHost(
    viewModel: TerminalViewModel,
    tab: TerminalTab,
    isActive: Boolean,
    isFocusedPane: Boolean,
    onRequestPaneFocus: () -> Unit,
    defaultColorScheme: UserPreferencesRepository.TerminalColorScheme,
    applySchemePalette: Boolean,
    globalBgOpacity: Float,
    horizontalPaddingDp: Int,
    fontSize: Int,
    hackTypeface: android.graphics.Typeface,
    termlibAmbiwidthMode: org.connectbot.terminal.AmbiwidthMode,
    autoShowKeyboardInTerminal: Boolean,
    defaultComposeMode: Boolean,
    imeRestoreTick: Int,
    keyboardReflowMode: UserPreferencesRepository.TerminalKeyboardReflowMode,
    keyboardHiddenHeightPx: Int = 0,
    mouseInputEnabled: Boolean,
    terminalRightClick: Boolean,
    terminalMouseDrag: Boolean = false,
    swipeArrowsMode: Boolean,
    isShiftActive: () -> Boolean,
    interceptCtrlShiftV: Boolean,
    keyboardMode: HavenKeyboardMode,
    tapToPositionCursorOnPrompt: Boolean,
    modifierManager: ModifierManager,
    sudoPromptDetectionEnabled: Boolean,
    sudoDisabledToast: String,
    linkOpenFailedMessage: String,
    linkSchemeBlockedMessage: String,
    focusRequesters: androidx.compose.runtime.snapshots.SnapshotStateMap<String, FocusRequester>,
    selectionControllers: androidx.compose.runtime.snapshots.SnapshotStateMap<String, org.connectbot.terminal.SelectionController>,
    composeControllers: androidx.compose.runtime.snapshots.SnapshotStateMap<String, org.connectbot.terminal.ComposeController>,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val focusManager = LocalFocusManager.current
    val coroutineScope = androidx.compose.runtime.rememberCoroutineScope()
    val themeCs = MaterialTheme.colorScheme

    // Wire OSC handler callbacks per mounted pane so OSC 52 clipboard and
    // OSC 9/777 desktop notifications work from both visible split panes.
    val clipboard = remember {
        context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    }
    tab.oscHandler.onClipboardSet = { text ->
        clipboard.setPrimaryClip(ClipData.newPlainText("terminal", text))
    }
    tab.oscHandler.onNotification = { title, body ->
        showTerminalNotification(context, title, body, tab.label)
    }

    // Inline-image consent (#583): the ASK policy parks the request on the
    // per-session registry; answer it here for whichever pane received it.
    val inlineImagePrompt by viewModel
        .inlineImagePromptFor(tab.sessionId)
        .collectAsState()
    inlineImagePrompt?.let { prompt ->
        InlineImageConsentDialog(
            prompt = prompt,
            onAnswer = { allowed, alwaysInTab ->
                viewModel.answerInlineImage(tab.sessionId, allowed, alwaysInTab)
            },
        )
    }

    val focusRequester = remember { FocusRequester() }
    var localSelectionController by remember {
        mutableStateOf<org.connectbot.terminal.SelectionController?>(null)
    }
    var localComposeController by remember {
        mutableStateOf<org.connectbot.terminal.ComposeController?>(null)
    }

    SideEffect {
        focusRequesters[tab.sessionId] = focusRequester
    }
    DisposableEffect(tab.sessionId, focusRequester) {
        focusRequesters[tab.sessionId] = focusRequester
        onDispose {
            if (focusRequesters[tab.sessionId] === focusRequester) {
                focusRequesters.remove(tab.sessionId)
            }
            if (localSelectionController != null &&
                selectionControllers[tab.sessionId] === localSelectionController
            ) {
                selectionControllers.remove(tab.sessionId)
            }
            if (localComposeController != null &&
                composeControllers[tab.sessionId] === localComposeController
            ) {
                composeControllers.remove(tab.sessionId)
            }
        }
    }

    // Clear any lingering selection handles on a pane when focus moves to the
    // other split pane, so only one selection overlay is active at a time.
    LaunchedEffect(isFocusedPane) {
        if (!isFocusedPane && localSelectionController?.isSelectionActive == true) {
            localSelectionController?.clearSelection()
        }
    }

    // Keyed on isActive + isFocusedPane: the HorizontalPager keeps adjacent
    // pages composed, and SplitH keeps both panes composed — only the focused
    // pane on the active Terminal page binds the IME's InputConnection.
    LaunchedEffect(isActive, isFocusedPane) {
        if (!isActive || !isFocusedPane) return@LaunchedEffect
        val root = view.context.findWindow()?.decorView
        if (root == null) {
            focusRequester.requestFocus()
        } else {
            rebindImeTarget(
                root,
                requestFocus = { runCatching { focusRequester.requestFocus() } },
                clearFocus = { focusManager.clearFocus(force = true) },
            )
        }
    }

    val isMouseMode by tab.mouseMode.collectAsState()
    val isBracketPaste by tab.bracketPasteMode.collectAsState()
    val isAltScreen by tab.altScreen.collectAsState()

    val mouseDisabledHint =
        stringResource(R.string.terminal_mouse_requested_but_disabled)

    LaunchedEffect(tab, isFocusedPane, isMouseMode, mouseInputEnabled) {
        if (!isFocusedPane) return@LaunchedEffect
        android.util.Log.i(
            "HavenGesture",
            "mouseModeState tracker=$isMouseMode pref=$mouseInputEnabled " +
                "effective=${isMouseMode && mouseInputEnabled}",
        )
        if (shouldShowMouseHint(
                appRequestedMouse = isMouseMode,
                preferenceEnabled = mouseInputEnabled,
                alreadyShown = mouseHintShownThisSession,
            )
        ) {
            mouseHintShownThisSession = true
            android.widget.Toast.makeText(
                context,
                mouseDisabledHint,
                android.widget.Toast.LENGTH_LONG,
            ).show()
        }
    }

    val gestureCallback = remember(
        tab,
        isFocusedPane,
        isMouseMode,
        isAltScreen,
        mouseInputEnabled,
        terminalRightClick,
        swipeArrowsMode,
    ) {
        buildTerminalGestureCallback(
            isMouseMode = isMouseMode,
            isAltScreen = isAltScreen,
            mouseInputEnabled = mouseInputEnabled,
            terminalRightClick = terminalRightClick,
            swipeArrowsMode = swipeArrowsMode,
            isEmulatorAltScreenActive = { tab.emulator.isAltScreenActive() },
            cursorKeyAppMode = { tab.cursorKeyAppMode.value },
            isShiftActive = { isFocusedPane && isShiftActive() },
            coroutineScope = coroutineScope,
            sendInput = tab.sendInput,
        )
    }

    val realClipboard = LocalClipboardManager.current
    val smartClipboard = remember(tab, realClipboard) {
        SmartTerminalClipboard(
            delegate = realClipboard,
            getEmulator = { tab.emulator },
            getController = { localSelectionController },
            getScrollbackPosition = {
                localSelectionController?.scrollbackPosition ?: 0
            },
        )
    }

    // Per-pane colour scheme and background translucency (#144), so splitting
    // two profiles with distinct overrides renders each pane in its own palette.
    val paneScheme = tab.colorScheme ?: defaultColorScheme
    val paneBg: Color = if (paneScheme.isDynamic) themeCs.surface else Color(paneScheme.background)
    val paneFg: Color = if (paneScheme.isDynamic) themeCs.onSurface else Color(paneScheme.foreground)
    val paneBgOpacity = (tab.backgroundOpacity ?: globalBgOpacity).coerceIn(0f, 1f)
    val paneFgArgb = paneFg.toArgb()
    val paneBgArgb = paneBg.toArgb()
    val ansiPalette = remember(paneScheme, themeCs) {
        if (paneScheme.isDynamic) {
            materialYouAnsiPalette(themeCs)
        } else {
            paneScheme.ansiPaletteArgb()
        }
    }
    val applyScheme: (TerminalEmulator) -> Unit = { emu ->
        if (applySchemePalette) {
            emu.applyColorScheme(ansiPalette, paneFgArgb, paneBgArgb)
        } else {
            emu.setDefaultColors(paneFgArgb, paneBgArgb)
        }
    }
    LaunchedEffect(applySchemePalette, paneFgArgb, paneBgArgb, ansiPalette, tab.emulator) {
        tab.emulator?.let(applyScheme)
    }
    androidx.lifecycle.compose.LifecycleResumeEffect(tab.emulator) {
        tab.emulator?.let(applyScheme)
        onPauseOrDispose {}
    }

    val doPaste: () -> Unit = {
        val text = realClipboard.getText()?.text
        if (!text.isNullOrEmpty()) {
            tab.sendInput(
                bracketPasteWrap(text, isBracketPaste).toByteArray(),
            )
        }
    }
    val pasteShortcut: (() -> Unit)? = if (interceptCtrlShiftV) doPaste else null

    val muxPaneState by tab.oscHandler.muxPaneState.collectAsState()
    val reflowFlags = resolveKeyboardReflowFlags(
        mode = keyboardReflowMode,
        isMouseMode = isMouseMode,
        isAltScreen = isAltScreen,
        isMultiplexer = !tab.multiplexerName.isNullOrBlank(),
        muxPaneState = muxPaneState,
    )

    Box(modifier = Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalClipboardManager provides smartClipboard) {
            HavenTerminal(
                terminalEmulator = tab.emulator,
                modifier = Modifier
                    .fillMaxSize()
                    .background(paneBg.copy(alpha = paneBgOpacity))
                    .padding(horizontal = horizontalPaddingDp.dp),
                initialFontSize = fontSize.sp,
                typeface = hackTypeface,
                ambiwidthMode = termlibAmbiwidthMode,
                keyboardEnabled = isFocusedPane,
                showSoftKeyboard = autoShowKeyboardInTerminal && isFocusedPane,
                imeRestoreTick = if (isActive && isFocusedPane) imeRestoreTick else 0,
                reflowOnKeyboard = reflowFlags.reflowOnKeyboard,
                allowAltScreenKeyboardReflow = reflowFlags.allowAltScreenKeyboardReflow,
                keyboardHiddenHeightPx = keyboardHiddenHeightPx,
                backgroundColor = paneBg,
                foregroundColor = paneFg,
                backgroundOpacity = paneBgOpacity,
                focusRequester = focusRequester,
                modifierManager = modifierManager,
                onPasteShortcut = pasteShortcut,
                onPasteRequest = doPaste,
                onSelectionControllerAvailable = {
                    localSelectionController = it
                    selectionControllers[tab.sessionId] = it
                    viewModel.terminalSessionRegistry.setSelectionController(tab.sessionId, it)
                },
                onScrollControllerAvailable = {
                    viewModel.terminalSessionRegistry.setScrollController(tab.sessionId, it)
                },
                onGestureInjectorReady = {
                    viewModel.terminalSessionRegistry.setGestureInjector(tab.sessionId, it)
                },
                onComposeControllerAvailable = {
                    localComposeController = it
                    composeControllers[tab.sessionId] = it
                    viewModel.terminalSessionRegistry.setComposeController(tab.sessionId, it)
                    // #872: start new sessions in compose (中) mode when the
                    // user defaults to it, so CJK input works without toggling
                    // 中 each session. Compose mode is sticky within a session;
                    // the toolbar toggle still overrides per session.
                    if (defaultComposeMode && !it.isComposeModeActive) {
                        it.startComposeMode()
                    }
                },
                onTerminalTap = {
                    if (!isFocusedPane) onRequestPaneFocus()
                },
                onTerminalDoubleTap = {
                    if (!isFocusedPane) onRequestPaneFocus()
                    val window = view.context.findWindow() ?: return@HavenTerminal
                    val controller = WindowCompat.getInsetsController(window, view)
                    val rootView = window.decorView
                    val imeShowing = androidx.core.view.ViewCompat
                        .getRootWindowInsets(rootView)
                        ?.isVisible(WindowInsetsCompat.Type.ime()) == true
                    if (imeShowing) {
                        controller.hide(WindowInsetsCompat.Type.ime())
                    } else {
                        rebindImeTarget(
                            rootView,
                            requestFocus = { runCatching { focusRequester.requestFocus() } },
                            clearFocus = { focusManager.clearFocus(force = true) },
                        )
                        controller.show(WindowInsetsCompat.Type.ime())
                    }
                },
                onFontSizeChanged = { newSize ->
                    viewModel.setFontSize(newSize.value.toInt())
                },
                onHyperlinkClick = { url ->
                    val finalUrl = if (url.contains("://")) url else "https://$url"
                    val scheme = Uri.parse(finalUrl).scheme?.lowercase()
                    if (scheme in setOf("http", "https", "mailto", "tel")) {
                        try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(finalUrl)))
                        } catch (_: android.content.ActivityNotFoundException) {
                            android.widget.Toast.makeText(
                                context,
                                linkOpenFailedMessage,
                                android.widget.Toast.LENGTH_LONG,
                            ).show()
                        }
                    } else {
                        android.widget.Toast.makeText(
                            context,
                            linkSchemeBlockedMessage,
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                    }
                },
                gestureCallback = gestureCallback,
                scrollQuantumMultiplier =
                    if (swipeArrowsMode && !isMouseMode) swipeArrowsQuantumMultiplier(fontSize) else 1f,
                mouseModeActive = isMouseMode && mouseInputEnabled,
                immediateMouseDrag = isMouseMode && mouseInputEnabled && terminalMouseDrag && !swipeArrowsMode,
                keyboardMode = keyboardMode,
                tapToPositionCursorOnPrompt = tapToPositionCursorOnPrompt,
            )
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.align(Alignment.TopCenter),
        ) {
            StallBanner(stallFlow = tab.stallSeconds)
            AttachNoticeBanner(
                noticeFlow = tab.attachNotice,
                onDismiss = { viewModel.dismissAttachNotice(tab.sessionId) },
            )
            SudoPromptBanner(
                promptFlow = tab.sudoPrompt,
                detectionEnabled = sudoPromptDetectionEnabled,
                onFill = { viewModel.triggerSudoFill(tab.sessionId) },
                onDisableDetection = {
                    viewModel.setSudoPromptDetectionEnabled(false)
                    android.widget.Toast.makeText(view.context, sudoDisabledToast, android.widget.Toast.LENGTH_SHORT).show()
                },
                onDismiss = { viewModel.dismissSudoPrompt(tab.sessionId) },
            )
            SharedMutinyOfferBanner(
                offerFlow = viewModel.sharedMutinyOffer,
                sessionId = tab.sessionId,
                onPair = { viewModel.acceptSharedMutinyOffer() },
                onDismiss = { viewModel.dismissSharedMutinyOffer() },
            )
        }
    }
}

@Composable
private fun EmptyTerminalState(
    fontSize: Int,
    backgroundColor: Color,
    foregroundColor: Color,
    swipeModifier: Modifier = Modifier,
    onConnectPrompt: () -> Unit = {},
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .then(swipeModifier)
            .background(backgroundColor)
            .padding(16.dp)
            .clickable(onClickLabel = stringResource(R.string.terminal_connect_prompt)) {
                onConnectPrompt()
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = stringResource(R.string.terminal_connect_prompt),
            fontFamily = FontFamily.Monospace,
            fontSize = fontSize.sp,
            color = foregroundColor,
        )
    }
}

/**
 * Intercepts hardware keyboard events to fix character mapping for non-US layouts.
 *
 * Called from [Activity.dispatchKeyEvent] BEFORE the View hierarchy processes events,
 * bypassing termlib's hardcoded US QWERTY symbol mappings in KeyboardHandler.
 *
 * Uses Android's [android.view.KeyEvent.getUnicodeChar] which respects the device's
 * KeyCharacterMap for layout-correct characters (e.g. Shift+2 → '"' on QWERTZ
 * instead of '@').
 *
 * Also fixes AltGr (right Alt) combinations — termlib treats all Alt as ESC prefix,
 * but AltGr produces composed characters (e.g. AltGr+Q → '@' on German QWERTZ).
 *
 * Special keys (Enter, Tab, arrows, F-keys) and Ctrl/Alt combos pass through to
 * termlib which handles them correctly via key codes.
 */
private fun handleLayoutAwareKeyEvent(
    event: android.view.KeyEvent,
    activeTab: TerminalTab,
    selectionActive: Boolean,
    hasHardwareKeyboard: Boolean,
    viewModel: TerminalViewModel,
    deadKeyComposer: PhysicalDeadKeyComposer,
): Boolean {
    if (event.action != android.view.KeyEvent.ACTION_DOWN) return false

    // Only intercept physical keyboard input. Software keyboard / IME events
    // must flow through InputConnection (commitText), otherwise composing input
    // like Chinese Pinyin gets sent as raw Latin letters.
    if (!hasHardwareKeyboard) return false
    if ((event.flags and android.view.KeyEvent.FLAG_SOFT_KEYBOARD) != 0) return false
    if (event.deviceId == android.view.KeyCharacterMap.VIRTUAL_KEYBOARD) return false
    if (!event.isFromSource(android.view.InputDevice.SOURCE_KEYBOARD)) return false

    // Don't intercept during text selection — termlib manages selection keys
    if (selectionActive) {
        deadKeyComposer.clear()
        return false
    }

    val keyCode = event.keyCode

    // Skip modifier-only key presses (leaving any pending dead key intact so
    // sequences like ´ then Shift+A -> Á compose cleanly, #759).
    when (keyCode) {
        android.view.KeyEvent.KEYCODE_SHIFT_LEFT,
        android.view.KeyEvent.KEYCODE_SHIFT_RIGHT,
        android.view.KeyEvent.KEYCODE_CTRL_LEFT,
        android.view.KeyEvent.KEYCODE_CTRL_RIGHT,
        android.view.KeyEvent.KEYCODE_ALT_LEFT,
        android.view.KeyEvent.KEYCODE_ALT_RIGHT,
        android.view.KeyEvent.KEYCODE_META_LEFT,
        android.view.KeyEvent.KEYCODE_META_RIGHT,
        android.view.KeyEvent.KEYCODE_CAPS_LOCK,
        android.view.KeyEvent.KEYCODE_NUM_LOCK,
        android.view.KeyEvent.KEYCODE_SCROLL_LOCK,
        android.view.KeyEvent.KEYCODE_FUNCTION,
        -> return false
    }

    // Let termlib handle special terminal keys (navigation, function keys, numpad)
    if (isSpecialTerminalKey(keyCode)) {
        deadKeyComposer.clear()
        return false
    }

    // Let termlib handle Ctrl+key and left-Alt+key natively.
    // Control codes (Ctrl+C) and ESC prefix (Alt+x) are key-code based,
    // not layout-dependent. Exception: AltGr (right Alt) produces composed
    // characters via the KeyCharacterMap.
    val meta = event.metaState
    val hasAltGr = (meta and android.view.KeyEvent.META_ALT_RIGHT_ON) != 0
    if ((meta and android.view.KeyEvent.META_CTRL_ON) != 0 && !hasAltGr) {
        deadKeyComposer.clear()
        return false
    }
    if ((meta and android.view.KeyEvent.META_ALT_ON) != 0 && !hasAltGr) {
        deadKeyComposer.clear()
        return false
    }

    // Build modifier mask from toolbar state (shift/AltGr already baked
    // into the character by getUnicodeChar).
    var modifiers = 0
    if (viewModel.ctrlActive.value) modifiers = modifiers or 4
    if (viewModel.altActive.value) modifiers = modifiers or 2

    val unicodeChar = event.getUnicodeChar(meta)
    if (modifiers != 0) {
        deadKeyComposer.clear()
        if ((unicodeChar and android.view.KeyCharacterMap.COMBINING_ACCENT) != 0 || unicodeChar <= 0) {
            return false
        }
        activeTab.emulator.dispatchCharacter(modifiers, unicodeChar)
        if (viewModel.ctrlActive.value) viewModel.toggleCtrl()
        if (viewModel.altActive.value) viewModel.toggleAlt()
        return true
    }

    // Compose dead keys (both COMBINING_ACCENT < 0 and spacing dead accents)
    // here because Activity.dispatchKeyEvent runs before termlib's KeyboardHandler (#759).
    val composed = deadKeyComposer.onUnicodeChar(unicodeChar)
    if (!composed.handled) return false
    for (cp in composed.codePoints) {
        activeTab.emulator.dispatchCharacter(0, cp)
    }
    return true
}

/**
 * Wrap [text] in bracketed-paste markers (xterm mode 2004) when the remote
 * app has requested them, so pasted/injected text — embedded newlines
 * included — arrives as one "paste this block" event instead of being
 * interpreted keystroke-by-keystroke. `sendInput` itself never wraps;
 * callers decide. Shared by the paste path (doPaste / Ctrl+Shift+V) and the
 * floating text-input dialog's send.
 */
internal fun bracketPasteWrap(text: CharSequence, bracketPasteMode: Boolean): String =
    if (bracketPasteMode) "\u001b[200~$text\u001b[201~" else text.toString()

/** Box alignment for the fullscreen button's persisted corner (#445). */
private fun sh.haven.core.data.preferences.FullscreenButtonCorner.toComposeAlignment(): Alignment = when (this) {
    sh.haven.core.data.preferences.FullscreenButtonCorner.TOP_END -> Alignment.TopEnd
    sh.haven.core.data.preferences.FullscreenButtonCorner.TOP_START -> Alignment.TopStart
    sh.haven.core.data.preferences.FullscreenButtonCorner.BOTTOM_END -> Alignment.BottomEnd
    sh.haven.core.data.preferences.FullscreenButtonCorner.BOTTOM_START -> Alignment.BottomStart
}

/** Keys that termlib maps to VTermKey codes — let termlib handle these directly. */
private fun isSpecialTerminalKey(keyCode: Int): Boolean {
    if (keyCode in android.view.KeyEvent.KEYCODE_F1..android.view.KeyEvent.KEYCODE_F12) return true
    if (keyCode in android.view.KeyEvent.KEYCODE_NUMPAD_0..android.view.KeyEvent.KEYCODE_NUMPAD_EQUALS) return true
    return when (keyCode) {
        android.view.KeyEvent.KEYCODE_ENTER,
        android.view.KeyEvent.KEYCODE_NUMPAD_ENTER,
        android.view.KeyEvent.KEYCODE_TAB,
        android.view.KeyEvent.KEYCODE_ESCAPE,
        android.view.KeyEvent.KEYCODE_DEL,         // Backspace
        android.view.KeyEvent.KEYCODE_FORWARD_DEL, // Delete
        android.view.KeyEvent.KEYCODE_DPAD_UP,
        android.view.KeyEvent.KEYCODE_DPAD_DOWN,
        android.view.KeyEvent.KEYCODE_DPAD_LEFT,
        android.view.KeyEvent.KEYCODE_DPAD_RIGHT,
        android.view.KeyEvent.KEYCODE_MOVE_HOME,
        android.view.KeyEvent.KEYCODE_MOVE_END,
        android.view.KeyEvent.KEYCODE_PAGE_UP,
        android.view.KeyEvent.KEYCODE_PAGE_DOWN,
        android.view.KeyEvent.KEYCODE_INSERT,
        -> true
        else -> false
    }
}

/**
 * Build an SGR-encoded mouse wheel escape sequence.
 * Scroll up: button 64, scroll down: button 65.
 * Format: ESC [ < button ; col ; row M
 * col and row are 1-based terminal coordinates.
 */
private fun sgrMouseWheel(scrollUp: Boolean, col: Int, row: Int): ByteArray {
    val button = if (scrollUp) 64 else 65
    return "\u001b[<$button;$col;${row}M".toByteArray()
}

/**
 * SGR mouse button press/release sequence.
 * Format: ESC [ < button ; col ; row M (press) or m (release)
 * Button 0 = left, 2 = right. col and row are 1-based.
 */
/**
 * SGR mouse motion-while-button-held sequence (xterm button-event mode 1002).
 * Format: ESC [ < (button | 32) ; col ; row M
 * The +32 mask flags the event as motion-while-held rather than press; tmux
 * uses it to extend a running selection in copy-mode. col/row are 1-based.
 *
 * (#94 — without these, the remote sees only press+release and can't track
 * a drag-to-select.)
 */
private fun sgrMouseMotion(button: Int, col: Int, row: Int): ByteArray {
    val code = button or 32
    return "\u001b[<$code;$col;${row}M".toByteArray()
}

private fun sgrMouseButton(button: Int, col: Int, row: Int, pressed: Boolean): ByteArray {
    val suffix = if (pressed) 'M' else 'm'
    return "\u001b[<$button;$col;${row}$suffix".toByteArray()
}

/**
 * Cursor Up/Down key for the alt-screen swipe-to-arrows path (#255).
 * DECCKM set (application cursor keys — what vim/less/nano normally run
 * under) wants the SS3 form ESC O A/B; otherwise the CSI form ESC [ A/B.
 * ncurses apps match terminfo kcuu1 exactly, so the mode matters.
 */
internal fun arrowKeyBytes(up: Boolean, appMode: Boolean, shift: Boolean = false): ByteArray {
    val letter = if (up) "A" else "B"
    return arrowKeyBytesFor(letter, appMode, shift)
}

/**
 * Arrow bytes for a held-swipe direction (#524b) — literal finger mapping in
 * all four directions, SS3 in cursor-application mode like [arrowKeyBytes].
 */
internal fun arrowKeyBytesFor(
    direction: org.connectbot.terminal.SwipeHoldDirection,
    appMode: Boolean,
    shift: Boolean = false,
): ByteArray {
    val letter = when (direction) {
        org.connectbot.terminal.SwipeHoldDirection.Up -> "A"
        org.connectbot.terminal.SwipeHoldDirection.Down -> "B"
        org.connectbot.terminal.SwipeHoldDirection.Right -> "C"
        org.connectbot.terminal.SwipeHoldDirection.Left -> "D"
    }
    return arrowKeyBytesFor(letter, appMode, shift)
}

/**
 * Shared arrow encoding (#736): with Shift held, libvterm's own encoder
 * (keyboard.c case_SS3 → case_CSI) emits the modified CSI form ESC[1;2<letter>
 * regardless of DECCKM — so the swipe path sends byte-for-byte what the
 * toolbar's Shift+arrow buttons send. Without Shift the plain CSI/SS3 forms
 * are unchanged.
 */
private fun arrowKeyBytesFor(letter: String, appMode: Boolean, shift: Boolean): ByteArray {
    val body = if (shift) "1;2$letter" else letter
    val prefix = if (appMode && !shift) "\u001bO" else "\u001b["
    return (prefix + body).toByteArray()
}

/** Hold-to-repeat cadence (#524b): held-key feel — brief arm, then steady. */
internal const val SWIPE_HOLD_INITIAL_DELAY_MS = 350L
internal const val SWIPE_HOLD_REPEAT_MS = 90L

/**
 * Which arrow a swipe sends. The gesture layer reports [scrollUp] in
 * content-scroll terms — a finger dragged DOWN reveals older content, so it
 * arrives as scrollUp=true. The automatic alt-screen path (#255) keeps that
 * mapping: dragging content down in a pager sends ↑, exactly like touch
 * scrolling. The latched swipe-arrows mode (#524) is a different mental
 * model — the swipe IS the key press — so at a bare shell prompt the finger
 * direction maps literally: swipe up = ↑ walks shell history back, swipe
 * down = ↓.
 *
 * #736 auto-detection: inside a full-screen app the key-press model flips
 * back to the page-slide model — vim/htop/lnav switch to the alternate
 * screen buffer, where the reporter's page-slide feel (swipe up = next page
 * = ↓) matches the automatic mapping. So the latched mode maps literally
 * only while [altScreen] is false; the Swipe key stays the manual override
 * that forces arrows at the prompt, and #524's history-walking is unchanged.
 */
internal fun swipeArrowIsUp(
    scrollUp: Boolean,
    latchedSwipeArrows: Boolean,
    altScreen: Boolean,
): Boolean = if (latchedSwipeArrows && !altScreen) !scrollUp else scrollUp

/**
 * #736: held-swipe direction under auto-detection. The hold-to-repeat path
 * (#524b) maps the finger literally; inside an alternate-screen app the
 * page-slide model applies instead, so the hold direction flips on both
 * axes (hold up = next page = ↓; hold left = view right = →). The
 * horizontal flip follows the same rule as the vertical one — the reporter
 * felt the asymmetry directly ("they should be inverted, too") — and costs
 * nothing in pager terms: latched mode already claims horizontal holds and
 * suppresses the tab-pager gesture (#609). The separate pager question
 * (#736 gap 2) is about the unclaimed AUTOMATIC path, which this function
 * does not touch.
 */
internal fun swipeHoldArrowDirection(
    direction: org.connectbot.terminal.SwipeHoldDirection,
    latchedSwipeArrows: Boolean,
    altScreen: Boolean,
): org.connectbot.terminal.SwipeHoldDirection =
    if (latchedSwipeArrows && altScreen) {
        when (direction) {
            org.connectbot.terminal.SwipeHoldDirection.Up -> org.connectbot.terminal.SwipeHoldDirection.Down
            org.connectbot.terminal.SwipeHoldDirection.Down -> org.connectbot.terminal.SwipeHoldDirection.Up
            org.connectbot.terminal.SwipeHoldDirection.Left -> org.connectbot.terminal.SwipeHoldDirection.Right
            org.connectbot.terminal.SwipeHoldDirection.Right -> org.connectbot.terminal.SwipeHoldDirection.Left
        }
    } else direction

/**
 * #609: the latched Swipe key may suppress the tab-switch pager gesture only
 * while a terminal tab is mounted. The latch persists in DataStore after the
 * last session exits (Ctrl+D), and the empty Terminal page is swipeable solely
 * through the host's pager override — reporting the raw latch there suppresses
 * the override and strands the user on the empty page with no way to swipe to
 * another tab.
 */
internal fun pagerSwipeOwnedByArrows(latchedSwipeArrows: Boolean, hasTab: Boolean): Boolean =
    latchedSwipeArrows && hasTab

/**
 * Swipe-arrows quantum: each arrow takes 4x the content-scroll travel
 * (9dp -> 36dp, ~9mm), so a deliberate swipe steps history one entry at a
 * time instead of flashing through it (#524 reporter feedback).
 */
internal const val SWIPE_ARROWS_SCROLL_QUANTUM = 4f

/**
 * #736 vim/htop: the arrow travel is a fixed dp distance, but the content it
 * steps through scales with font size — at a large font the same finger
 * travel fires far more arrows per screen of history. Scale the quantum with
 * the font so one arrow is a constant fraction of a screenful; at the
 * default size the shipped feel is unchanged. termlib clamps sub-1 values to
 * the content-scroll default.
 */
internal fun swipeArrowsQuantumMultiplier(fontSizeSp: Int): Float =
    (SWIPE_ARROWS_SCROLL_QUANTUM * fontSizeSp / UserPreferencesRepository.DEFAULT_FONT_SIZE)
        .coerceAtLeast(1f)

internal fun buildTerminalGestureCallback(
    isMouseMode: Boolean,
    isAltScreen: Boolean,
    mouseInputEnabled: Boolean,
    terminalRightClick: Boolean,
    terminalMouseDrag: Boolean = false,
    swipeArrowsMode: Boolean,
    isEmulatorAltScreenActive: () -> Boolean,
    cursorKeyAppMode: () -> Boolean,
    isShiftActive: () -> Boolean,
    coroutineScope: kotlinx.coroutines.CoroutineScope,
    sendInput: (ByteArray) -> Unit,
): org.connectbot.terminal.TerminalGestureCallback? {
    if (!isMouseMode && !isAltScreen && !swipeArrowsMode) return null
    return object : org.connectbot.terminal.TerminalGestureCallback {
        private var mouseDragActive = false
        private var holdDirection: org.connectbot.terminal.SwipeHoldDirection? = null
        private var holdJob: kotlinx.coroutines.Job? = null

        override fun onTap(col: Int, row: Int): Boolean {
            if (!isMouseMode || !mouseInputEnabled) return false
            sendInput(sgrMouseButton(0, col + 1, row + 1, true))
            sendInput(sgrMouseButton(0, col + 1, row + 1, false))
            return true
        }

        override fun onLongPress(col: Int, row: Int): Boolean {
            // Returning false arms the copy-mode drag (the default); only a
            // right-click is a discrete action that consumes the long-press.
            if (!isMouseMode || !mouseInputEnabled || !terminalRightClick) return false
            sendInput(sgrMouseButton(2, col + 1, row + 1, true))
            sendInput(sgrMouseButton(2, col + 1, row + 1, false))
            return true
        }

        override fun onMouseDrag(
            col: Int,
            row: Int,
            phase: org.connectbot.terminal.MouseDragPhase,
        ): Boolean {
            if (!isMouseMode || !mouseInputEnabled) return false
            mouseDragActive = phase != org.connectbot.terminal.MouseDragPhase.End
            when (phase) {
                org.connectbot.terminal.MouseDragPhase.Start ->
                    sendInput(sgrMouseButton(0, col + 1, row + 1, true))
                org.connectbot.terminal.MouseDragPhase.Move ->
                    sendInput(sgrMouseMotion(0, col + 1, row + 1))
                org.connectbot.terminal.MouseDragPhase.End ->
                    sendInput(sgrMouseButton(0, col + 1, row + 1, false))
            }
            return true
        }

        override fun onScroll(col: Int, row: Int, scrollUp: Boolean): Boolean {
            // Forward SGR wheel in mouse mode unless the user explicitly latched
            // Swipe-arrows mode (outside an active long-press MouseDrag, whose
            // edge-zone auto-scroll still needs wheel ticks for tmux copy-mode).
            if (isMouseMode && (!swipeArrowsMode || mouseDragActive)) {
                sendInput(sgrMouseWheel(scrollUp, col + 1, row + 1))
                return true
            }
            // The tracker scans raw bytes, so it sees ESC[?1049h even when the
            // emulator was built with enableAltScreen=false; trust the emulator
            // on the automatic path so opt-outs fall back to local scrollback.
            if (!swipeArrowsMode && !isEmulatorAltScreenActive()) return false
            sendInput(
                arrowKeyBytes(
                    swipeArrowIsUp(scrollUp, swipeArrowsMode, isAltScreen),
                    cursorKeyAppMode(),
                    shift = isShiftActive(),
                ),
            )
            return true
        }

        private fun holdArrowBytes(dir: org.connectbot.terminal.SwipeHoldDirection) =
            arrowKeyBytesFor(
                swipeHoldArrowDirection(dir, swipeArrowsMode, isAltScreen),
                cursorKeyAppMode(),
                shift = isShiftActive(),
            )

        override fun prefersRowHeightScrollQuantum(): Boolean = swipeArrowsMode && isAltScreen

        override fun verticalSingleTouchSwipeMode(): org.connectbot.terminal.SingleTouchSwipeMode =
            when {
                !swipeArrowsMode -> org.connectbot.terminal.SingleTouchSwipeMode.Default
                isAltScreen -> org.connectbot.terminal.SingleTouchSwipeMode.TrackFingerByRowHeight
                else -> org.connectbot.terminal.SingleTouchSwipeMode.SingleStepWithReversal
            }

        override fun horizontalSingleTouchSwipeMode(): org.connectbot.terminal.SingleTouchSwipeMode =
            if (swipeArrowsMode) {
                org.connectbot.terminal.SingleTouchSwipeMode.SingleStepWithReversal
            } else {
                org.connectbot.terminal.SingleTouchSwipeMode.Default
            }

        override fun onHorizontalScroll(col: Int, row: Int, scrollLeft: Boolean): Boolean {
            if (!swipeArrowsMode) return false
            val fingerDir = if (scrollLeft) {
                org.connectbot.terminal.SwipeHoldDirection.Right
            } else {
                org.connectbot.terminal.SwipeHoldDirection.Left
            }
            sendInput(holdArrowBytes(fingerDir))
            return true
        }

        override fun onSwipeHoldStart(
            col: Int,
            row: Int,
            direction: org.connectbot.terminal.SwipeHoldDirection,
        ): Boolean {
            // #736: latched Swipe-arrows mode claims horizontal and vertical
            // swipes even when the TUI enabled DECSET ?1000 mouse tracking
            // (htop, lnav, vim mouse=a), while leaving taps/long-press/drag on
            // the mouse path above.
            if (!swipeArrowsMode) return false
            holdDirection = direction
            holdJob?.cancel()
            holdJob = coroutineScope.launch {
                sendInput(holdArrowBytes(direction))
                kotlinx.coroutines.delay(SWIPE_HOLD_INITIAL_DELAY_MS)
                while (true) {
                    holdDirection?.let { sendInput(holdArrowBytes(it)) }
                    kotlinx.coroutines.delay(SWIPE_HOLD_REPEAT_MS)
                }
            }
            return true
        }

        override fun onSwipeHold(direction: org.connectbot.terminal.SwipeHoldDirection) {
            holdDirection = direction
        }

        override fun onSwipeHoldEnd() {
            holdJob?.cancel()
            holdJob = null
            holdDirection = null
        }
    }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun VncSettingsDialog(
    host: String,
    initialPort: Int,
    initialUsername: String?,
    initialPassword: String?,
    initialSshForward: Boolean,
    initialColorDepth: String = "BPP_24_TRUE",
    onConnect: (port: Int, username: String?, password: String?, sshForward: Boolean, colorDepth: String, save: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var port by remember { mutableStateOf(initialPort.toString()) }
    var username by remember { mutableStateOf(initialUsername ?: "") }
    var password by remember { mutableStateOf(initialPassword ?: "") }
    var sshForward by remember { mutableStateOf(initialSshForward) }
    var colorDepth by remember { mutableStateOf(initialColorDepth) }
    var save by remember { mutableStateOf(true) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.terminal_vnc_desktop)) },
        text = {
            // Scrollable so the full form (colour depth + save) stays reachable
            // in landscape, where the dialog's text area is short. (#224)
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.terminal_connect_to_host, host), style = MaterialTheme.typography.bodyMedium)
                androidx.compose.foundation.layout.Spacer(Modifier.size(12.dp))
                OutlinedTextField(
                    value = port,
                    onValueChange = { port = it },
                    label = { Text(stringResource(R.string.terminal_port)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                androidx.compose.foundation.layout.Spacer(Modifier.size(8.dp))
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text(stringResource(R.string.terminal_vnc_username_label)) },
                    placeholder = { Text(stringResource(R.string.terminal_vnc_username_placeholder)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                androidx.compose.foundation.layout.Spacer(Modifier.size(8.dp))
                sh.haven.core.ui.PasswordField(
                    value = password,
                    onValueChange = { password = it },
                    label = stringResource(R.string.terminal_password),
                    modifier = Modifier.fillMaxWidth(),
                )
                androidx.compose.foundation.layout.Spacer(Modifier.size(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    androidx.compose.material3.Checkbox(
                        checked = sshForward,
                        onCheckedChange = { sshForward = it },
                    )
                    Text(stringResource(R.string.terminal_tunnel_through_ssh))
                }
                androidx.compose.foundation.layout.Spacer(Modifier.size(8.dp))
                val depthOptions = listOf(
                    "BPP_24_TRUE" to stringResource(R.string.terminal_vnc_depth_24bit),
                    "BPP_16_TRUE" to stringResource(R.string.terminal_vnc_depth_16bit),
                    "BPP_8_INDEXED" to stringResource(R.string.terminal_vnc_depth_256),
                )
                var depthExpanded by remember { mutableStateOf(false) }
                val selectedDepth = depthOptions.firstOrNull { it.first == colorDepth } ?: depthOptions.first()
                ExposedDropdownMenuBox(
                    expanded = depthExpanded,
                    onExpandedChange = { depthExpanded = it },
                ) {
                    OutlinedTextField(
                        value = selectedDepth.second,
                        onValueChange = {},
                        readOnly = true,
                        label = { Text(stringResource(R.string.terminal_vnc_color_depth)) },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(depthExpanded) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
                    )
                    ExposedDropdownMenu(
                        expanded = depthExpanded,
                        onDismissRequest = { depthExpanded = false },
                    ) {
                        depthOptions.forEach { (value, label) ->
                            DropdownMenuItem(
                                text = { Text(label) },
                                onClick = {
                                    colorDepth = value
                                    depthExpanded = false
                                },
                            )
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    androidx.compose.material3.Checkbox(
                        checked = save,
                        onCheckedChange = { save = it },
                    )
                    Text(stringResource(R.string.terminal_save_for_connection))
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val p = port.toIntOrNull() ?: 5900
                    onConnect(p, username.ifEmpty { null }, password.ifEmpty { null }, sshForward, colorDepth, save)
                },
            ) {
                Text(stringResource(R.string.terminal_connect))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        },
    )
}

/**
 * Top-aligned banner shown over the terminal when the transport has gone
 * silent: displays how long the server has been unreachable while the
 * transport keeps retrying (it recovers by itself when the network
 * returns). Hidden when the flow is null. Currently driven by Mosh; other
 * transports always emit null.
 */
@Composable
private fun StallBanner(
    stallFlow: kotlinx.coroutines.flow.StateFlow<Int?>,
    modifier: Modifier = Modifier,
) {
    val seconds by stallFlow.collectAsState()
    val visible = seconds != null
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn() + slideInVertically { -it },
        exit = fadeOut() + slideOutVertically { -it },
        modifier = modifier,
    ) {
        val s = seconds ?: 0
        Surface(
            color = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
            shape = MaterialTheme.shapes.small,
            tonalElevation = 4.dp,
            shadowElevation = 4.dp,
            modifier = Modifier.padding(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Icon(
                    Icons.Filled.WifiOff,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.terminal_no_contact, s),
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
    }
}

/** How long [AttachNoticeBanner] stays up before dismissing itself. */
private const val ATTACH_NOTICE_TIMEOUT_MS = 15_000L

/**
 * Top-aligned banner shown over an SSH terminal when the shell came up but
 * the configured session manager didn't (#731): the start command we typed
 * into the PTY failed silently (tmux/screen not installed, or a POSIX
 * one-liner through cmd.exe on a Windows host) and the user landed in a
 * plain login shell. Names the cause instead of leaving it unexplained.
 * Hidden when the flow is null (healthy attach or non-SSH tab). Dismissed by
 * its close button, or by itself after [ATTACH_NOTICE_TIMEOUT_MS].
 */
@Composable
private fun AttachNoticeBanner(
    noticeFlow: kotlinx.coroutines.flow.StateFlow<SessionAttachNotice?>,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val notice by noticeFlow.collectAsState()
    AnimatedVisibility(
        visible = notice != null,
        enter = fadeIn() + slideInVertically { -it },
        exit = fadeOut() + slideOutVertically { -it },
        modifier = modifier,
    ) {
        val n = notice ?: return@AnimatedVisibility
        // The notice explains something that already happened; once read it is
        // only covering the first lines of the terminal. Keyed on the notice so
        // a new one after a reconnect gets its own full interval.
        val currentOnDismiss by rememberUpdatedState(onDismiss)
        LaunchedEffect(n) {
            delay(ATTACH_NOTICE_TIMEOUT_MS)
            currentOnDismiss()
        }
        val text = when (n) {
            is SessionAttachNotice.ManagerUnavailable ->
                stringResource(R.string.terminal_attach_notice_unavailable, n.manager.label)
            is SessionAttachNotice.SessionMissing ->
                stringResource(R.string.terminal_attach_notice_missing, n.manager.label, n.sessionName)
        }
        Surface(
            color = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
            shape = MaterialTheme.shapes.small,
            tonalElevation = 4.dp,
            shadowElevation = 4.dp,
            modifier = Modifier.padding(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Icon(
                    Icons.Filled.Info,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = text,
                    style = MaterialTheme.typography.labelMedium,
                    // Weighted so the close button is measured first. Unweighted,
                    // the text took the whole row whenever it wrapped — which
                    // this sentence always does on a phone — and the button
                    // after it was laid out zero pixels wide: present in the
                    // tree, invisible and untappable on screen.
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.width(8.dp))
                // Without this the notice only cleared on re-attach or session
                // removal (#731 follow-up).
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = stringResource(R.string.terminal_attach_notice_dismiss),
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

/**
 * #870: the slim stand-in for a hidden shortcut toolbar. A single chevron
 * strip at the bottom of the terminal — tap to reveal the extra key rows for
 * this session, tap again to hide them. Kept deliberately short so the point
 * of the setting (reclaimed vertical space) is not given back to a fat bar.
 * The chevron direction mirrors the action: up = "pull the rows up", down =
 * "put them away".
 */
@Composable
private fun ShortcutToolbarRevealHandle(
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val description = stringResource(
        if (expanded) R.string.terminal_shortcut_toolbar_hide else R.string.terminal_shortcut_toolbar_show,
    )
    Surface(
        modifier = Modifier.fillMaxWidth(),
        tonalElevation = 2.dp,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(20.dp)
                .clickable(onClick = onToggle)
                .semantics { contentDescription = description },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (expanded) Icons.Filled.KeyboardArrowDown else Icons.Filled.KeyboardArrowUp,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SudoPromptBanner(
    promptFlow: kotlinx.coroutines.flow.StateFlow<String?>,
    detectionEnabled: Boolean,
    onFill: () -> Unit,
    onDisableDetection: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val prompt by promptFlow.collectAsState()
    AnimatedVisibility(
        visible = detectionEnabled && prompt != null,
        enter = fadeIn() + slideInVertically { -it },
        exit = fadeOut() + slideOutVertically { -it },
        modifier = modifier,
    ) {
        Surface(
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            shape = MaterialTheme.shapes.small,
            tonalElevation = 4.dp,
            shadowElevation = 4.dp,
            modifier = Modifier.padding(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            ) {
                Icon(
                    Icons.Filled.Key,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f, fill = false)) {
                    Text(
                        text = stringResource(R.string.terminal_sudo_prompt_detected),
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Text(
                        text = stringResource(R.string.terminal_sudo_prompt_subtitle),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.78f),
                    )
                }
                Spacer(Modifier.width(4.dp))
                TextButton(
                    onClick = onFill,
                ) {
                    Text(stringResource(R.string.terminal_sudo_fill_action))
                }
                TextButton(
                    onClick = onDisableDetection,
                ) {
                    Text(stringResource(R.string.terminal_sudo_turn_off_action))
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(24.dp),
                ) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = stringResource(R.string.terminal_attach_notice_dismiss),
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SharedMutinyOfferBanner(
    offerFlow: kotlinx.coroutines.flow.StateFlow<TerminalViewModel.SharedMutinyOffer?>,
    sessionId: String,
    onPair: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val offer by offerFlow.collectAsState()
    val visible = offer != null && offer?.sessionId == sessionId
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn() + slideInVertically { -it },
        exit = fadeOut() + slideOutVertically { -it },
        modifier = modifier,
    ) {
        val current = offer ?: return@AnimatedVisibility
        Surface(
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            shape = MaterialTheme.shapes.small,
            tonalElevation = 4.dp,
            shadowElevation = 4.dp,
            modifier = Modifier.padding(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            ) {
                Icon(
                    Icons.Filled.Info,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(
                        R.string.terminal_mutiny_shared_offer,
                        current.label,
                        current.sessionName,
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.width(4.dp))
                TextButton(onClick = onPair) {
                    Text(stringResource(R.string.terminal_mutiny_shared_pair))
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(24.dp),
                ) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = stringResource(R.string.terminal_mutiny_shared_dismiss),
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SudoPasswordEntryDialog(
    request: SudoPasswordEntryRequest,
    onDismiss: () -> Unit,
    onSubmit: (password: String, saveToProfile: Boolean) -> Unit,
    onDisableDetection: () -> Unit,
) {
    var password by remember { mutableStateOf("") }
    var saveForConnection by remember { mutableStateOf(true) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.terminal_sudo_entry_title, request.profileLabel)) },
        text = {
            Column {
                Text(
                    text = stringResource(R.string.terminal_sudo_entry_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                sh.haven.core.ui.PasswordField(
                    value = password,
                    onValueChange = { password = it },
                    label = stringResource(R.string.terminal_password),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { saveForConnection = !saveForConnection }
                        .padding(vertical = 4.dp),
                ) {
                    Checkbox(
                        checked = saveForConnection,
                        onCheckedChange = { saveForConnection = it },
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.terminal_save_for_connection),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                TextButton(
                    onClick = onDisableDetection,
                ) {
                    Text(stringResource(R.string.terminal_sudo_turn_off_detection))
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSubmit(password, saveForConnection) },
                enabled = password.isNotEmpty(),
            ) {
                Text(stringResource(R.string.terminal_sudo_send_action))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        },
    )
}

/**
 * Inline-image consent dialog (#583): what the terminal wants to display,
 * with Deny / Allow plus "always in this tab". Dismiss denies — nothing
 * renders without an answer.
 */
@Composable
private fun InlineImageConsentDialog(
    prompt: InlineImagePrompt,
    onAnswer: (allowed: Boolean, alwaysInTab: Boolean) -> Unit,
) {
    val request = prompt.request
    AlertDialog(
        onDismissRequest = { onAnswer(false, false) },
        title = { Text(stringResource(R.string.terminal_inline_image_title)) },
        text = {
            Column {
                Text(stringResource(R.string.terminal_inline_image_question))
                Spacer(Modifier.height(8.dp))
                Text(
                    text = when (request.protocol) {
                        InlineImageProtocolType.KITTY ->
                            stringResource(R.string.terminal_inline_image_protocol_kitty)
                        InlineImageProtocolType.ITERM2 ->
                            stringResource(R.string.terminal_inline_image_protocol_iterm2)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                request.name?.let {
                    Text(
                        text = stringResource(R.string.terminal_inline_image_name, it),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val w = request.pixelWidth
                val h = request.pixelHeight
                if (w != null && h != null) {
                    Text(
                        text = stringResource(R.string.terminal_inline_image_dimensions, w, h),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = { onAnswer(false, false) }) {
                    Text(stringResource(R.string.terminal_inline_image_deny))
                }
                TextButton(onClick = { onAnswer(true, true) }) {
                    Text(stringResource(R.string.terminal_inline_image_always_tab))
                }
                TextButton(onClick = { onAnswer(true, false) }) {
                    Text(stringResource(R.string.common_allow))
                }
            }
        },
    )
}

@Composable
private fun RenameSessionDialog(
    currentLabel: String,
    onDismiss: () -> Unit,
    onRename: (String) -> Unit,
    existingNames: List<String> = emptyList(),
) {
    var label by remember { mutableStateOf(currentLabel) }
    // tmux receives the sanitized name, so a label can collide with an
    // existing session whose text doesn't match ("my.session" renames to
    // "my-session"). Preflight on exactly what tmux would see.
    val candidate = SessionManager.sanitizeSessionName(label)
    val taken = candidate in existingNames

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.terminal_rename_session_title)) },
        text = {
            OutlinedTextField(
                value = label,
                onValueChange = { label = it },
                label = { Text(stringResource(R.string.terminal_name)) },
                singleLine = true,
                isError = taken,
                supportingText = if (taken) {
                    { Text(stringResource(R.string.terminal_rename_exists, candidate)) }
                } else {
                    null
                },
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onRename(label) },
                enabled = label.isNotBlank() && label != currentLabel && !taken,
            ) {
                Text(stringResource(R.string.terminal_rename))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        },
    )
}

/**
 * Confirm dialog for Save connection: door/path/room context, editable name,
 * stable profile id, OK / Cancel.
 */
@Composable
private fun SaveConnectionDialog(
    ui: TerminalViewModel.SaveConnectionUi,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val draft = ui.draft
    var name by remember(draft.profileId, draft.defaultName) {
        mutableStateOf(draft.defaultName)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.terminal_save_connection_title)) },
        text = {
            Column {
                Text(
                    text = stringResource(
                        R.string.terminal_save_connection_context,
                        ui.doorLabel,
                        ui.pathTransport,
                        ui.roomName,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (ui.roomMismatch && ui.roomPinnedOnCard != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(
                            R.string.terminal_save_connection_mismatch,
                            ui.roomPinnedOnCard,
                            ui.roomName,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.terminal_save_connection_name_label)) },
                    supportingText = {
                        Text(stringResource(R.string.terminal_save_connection_name_hint))
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = draft.profileId,
                    onValueChange = {},
                    readOnly = true,
                    label = { Text(stringResource(R.string.terminal_save_connection_id)) },
                    supportingText = {
                        Text(stringResource(R.string.terminal_save_connection_id_hint))
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(name) },
                enabled = name.isNotBlank(),
            ) {
                Text(
                    if (draft.isUpdate) stringResource(R.string.terminal_save_connection_update)
                    else stringResource(R.string.common_ok),
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        },
    )
}

/** Read-only door / path / room sitrep for the active terminal tab. */
@Composable
private fun WhereaboutsDialog(
    whereabouts: TerminalViewModel.ConnectionWhereabouts,
    onDismiss: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.terminal_details_title)) },
        text = {
            Column {
                Text(
                    stringResource(R.string.terminal_details_door),
                    style = MaterialTheme.typography.labelLarge,
                )
                Text(whereabouts.doorLabel, style = MaterialTheme.typography.bodyMedium)
                Text(
                    "${whereabouts.doorUser}@${whereabouts.doorHost}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    whereabouts.doorId,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    stringResource(R.string.terminal_details_path),
                    style = MaterialTheme.typography.labelLarge,
                )
                Text(whereabouts.pathTransport, style = MaterialTheme.typography.bodyMedium)
                Text(
                    whereabouts.pathDetail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    stringResource(R.string.terminal_details_room),
                    style = MaterialTheme.typography.labelLarge,
                )
                Text(
                    whereabouts.roomName
                        ?: stringResource(R.string.terminal_details_room_unknown),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    stringResource(
                        R.string.terminal_details_room_pin,
                        whereabouts.roomPinnedOnCard
                            ?: stringResource(R.string.terminal_details_room_no_pin),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (whereabouts.roomMismatch) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.terminal_details_room_mismatch),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val clip = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clip.setPrimaryClip(
                        ClipData.newPlainText("haven-whereabouts", whereabouts.summaryText),
                    )
                    @Suppress("LocalContextGetResourceValueCall")
                    android.widget.Toast.makeText(
                        context,
                        context.getString(R.string.terminal_details_copied),
                        android.widget.Toast.LENGTH_SHORT,
                    ).show()
                },
            ) {
                Icon(Icons.Filled.ContentCopy, null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.terminal_details_copy))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_close))
            }
        },
    )
}

/**
 * State machine gating [androidx.activity.result.contract.ActivityResultContracts.TakePicture]
 * on `android.permission.CAMERA`.
 *
 * Android's `MediaStore.ACTION_IMAGE_CAPTURE` contract throws [SecurityException]
 * when the calling package declares `<uses-permission android:name="android.permission.CAMERA" />`
 * in its manifest and does not hold the runtime `CAMERA` grant.
 */
internal class CameraCaptureGate<M> {
    var cameraOutputUri: Uri? = null
        private set
    var pendingMode: M? = null
        private set
    var awaitingPermission: Boolean = false
        private set

    fun requestCapture(
        mode: M?,
        hasCameraPermission: Boolean,
        createOutputUri: (M?) -> Uri,
        launchTakePicture: (Uri) -> Unit,
        requestPermission: (String) -> Unit,
        onCameraUnavailable: () -> Unit,
    ) {
        if (hasCameraPermission) {
            launchNow(mode, createOutputUri, launchTakePicture, onCameraUnavailable)
        } else {
            pendingMode = mode
            awaitingPermission = true
            requestPermission(android.Manifest.permission.CAMERA)
        }
    }

    fun onPermissionResult(
        granted: Boolean,
        createOutputUri: (M?) -> Uri,
        launchTakePicture: (Uri) -> Unit,
        onCameraUnavailable: () -> Unit,
    ) {
        val shouldLaunch = awaitingPermission
        val mode = pendingMode
        awaitingPermission = false
        pendingMode = null
        if (granted && shouldLaunch) {
            launchNow(mode, createOutputUri, launchTakePicture, onCameraUnavailable)
        }
    }

    fun consumeCaptureResult(): Pair<Uri?, M?> {
        val uri = cameraOutputUri
        val mode = pendingMode
        cameraOutputUri = null
        pendingMode = null
        return uri to mode
    }

    private fun launchNow(
        mode: M?,
        createOutputUri: (M?) -> Uri,
        launchTakePicture: (Uri) -> Unit,
        onCameraUnavailable: () -> Unit,
    ) {
        val uri = createOutputUri(mode)
        cameraOutputUri = uri
        pendingMode = mode
        try {
            launchTakePicture(uri)
        } catch (_: android.content.ActivityNotFoundException) {
            cameraOutputUri = null
            pendingMode = null
            onCameraUnavailable()
        } catch (_: SecurityException) {
            cameraOutputUri = null
            pendingMode = null
            onCameraUnavailable()
        }
    }
}

@Composable
private fun SessionSecurityDialog(
    ui: SessionSecurityUi,
    onRunServerAudit: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val copiedMsg = stringResource(R.string.terminal_security_command_copied)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.terminal_security_title, ui.label)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val neg = ui.negotiated
                if (neg == null) {
                    Text(
                        text = stringResource(R.string.terminal_security_unavailable),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text(
                        text = stringResource(
                            if (neg.isPostQuantumKex) {
                                R.string.terminal_security_pq_badge
                            } else {
                                R.string.terminal_security_classical_badge
                            },
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = if (neg.isPostQuantumKex) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.tertiary
                        },
                    )
                    Text(
                        text = stringResource(R.string.terminal_security_kex, neg.kexAlgorithm ?: "—"),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                    Text(
                        text = stringResource(R.string.terminal_security_host_key, neg.hostKeyAlgorithm ?: "—"),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                    if (neg.isLegacySha1RsaHostKey) {
                        Text(
                            text = stringResource(R.string.terminal_security_legacy_rsa_warning),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    } else if (neg.isRsaHostKey) {
                        Text(
                            text = stringResource(R.string.terminal_security_rsa_host_note),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                    }
                    val c2s = neg.cipherC2s ?: "—"
                    val s2c = neg.cipherS2c ?: c2s
                    val cipherText = if (c2s == s2c) c2s else "$c2s / $s2c"
                    Text(
                        text = stringResource(R.string.terminal_security_cipher, cipherText),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                    val macC2s = neg.macC2s
                    if (!macC2s.isNullOrBlank()) {
                        val macS2c = neg.macS2c?.takeIf { it.isNotBlank() } ?: macC2s
                        val macText = if (macC2s == macS2c) macC2s else "$macC2s / $macS2c"
                        Text(
                            text = stringResource(R.string.terminal_security_mac, macText),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    Text(
                        text = stringResource(
                            if (neg.strictKex) R.string.terminal_security_strict_kex_on
                            else R.string.terminal_security_strict_kex_off,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    neg.serverVersion?.let { ver ->
                        Text(
                            text = stringResource(R.string.terminal_security_server_banner, ver),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                if (ui.auditing) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Text(
                            text = stringResource(R.string.terminal_security_auditing),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                ui.auditError?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                ui.serverReport?.let { report ->
                    Text(
                        text = stringResource(R.string.terminal_security_server_check_header),
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Text(
                        text = stringResource(
                            if (report.hasEd25519HostKey) R.string.terminal_security_server_ed25519_yes
                            else R.string.terminal_security_server_ed25519_no,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (report.hasEd25519HostKey) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                    )
                    Text(
                        text = stringResource(
                            if (report.supportsPqKex) R.string.terminal_security_server_pq_yes
                            else R.string.terminal_security_server_pq_no,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (report.supportsPqKex) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.tertiary
                        },
                    )
                    if (report.weakestRsaBits != null && report.weakestRsaBits!! <= 2048) {
                        Text(
                            text = stringResource(
                                R.string.terminal_security_server_rsa_bits,
                                report.weakestRsaBits!!,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                    }
                    report.remediationCommands.forEach { cmd ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = cmd,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(
                                onClick = {
                                    val cb = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                                        as android.content.ClipboardManager
                                    cb.setPrimaryClip(android.content.ClipData.newPlainText("ssh-remediation", cmd))
                                    android.widget.Toast.makeText(context, copiedMsg, android.widget.Toast.LENGTH_SHORT).show()
                                },
                                modifier = Modifier.size(32.dp),
                            ) {
                                Icon(
                                    Icons.Filled.ContentCopy,
                                    contentDescription = stringResource(R.string.terminal_security_copy_command),
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onRunServerAudit,
                enabled = !ui.auditing,
            ) {
                Text(stringResource(R.string.terminal_security_check_server))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_close))
            }
        },
    )
}


