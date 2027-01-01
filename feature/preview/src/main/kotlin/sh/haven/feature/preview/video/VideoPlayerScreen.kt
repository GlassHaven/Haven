package sh.haven.feature.preview.video

import android.view.View
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerControlView
import androidx.media3.ui.PlayerView
import androidx.media3.ui.TrackSelectionDialogBuilder
import sh.haven.core.ui.ExternalDisplayToggle
import sh.haven.feature.preview.R

/**
 * UI state for the in-app Media3 player overlay. Owned by the host ViewModel so
 * playback backend, resume position, and HLS fallback state survive rotation.
 */
data class VideoPlayerUiState(
    val fileName: String,
    val sourceUri: String = "",
    val loading: Boolean = false,
    val backend: PlaybackBackend = PlaybackBackend.DIRECT,
    val hlsFallbackAvailable: Boolean = false,
    val preparingHls: Boolean = false,
    val errorMessage: String? = null,
    val reloadToken: Int = 0,
    val resumePositionMs: Long = 0L,
    val playWhenReady: Boolean = true,
)

/**
 * In-app fullscreen media player backed by AndroidX Media3 (`ExoPlayer`).
 *
 * Plays local files and Range-capable loopback HTTP streams (Rclone, SMB, SFTP,
 * Root, SAF) directly through Android's hardware `MediaCodec` stack with zero
 * extra native libraries. On codec/container failure, reports the Media3 error
 * code to the host via [onPlaybackError] so the host can seamlessly escalate to
 * Haven's local `HlsStreamServer` (FFmpeg remux/transcode) and feed the
 * resulting `.m3u8` URL back into the same player.
 *
 * When an HDMI, USB-C DisplayPort, or wireless presentation display is
 * attached (#790), projects full-screen video and subtitles directly onto the
 * external display via `android.app.Presentation`, blanks the phone screen to
 * pure `#000000` black with tap-to-dim remote controls, and keeps playback
 * running on the TV across tab switches when hosted inside
 * [ProvideVideoPlaybackHost].
 */
@OptIn(UnstableApi::class)
@Composable
fun VideoPlayerScreen(
    state: VideoPlayerUiState,
    onBack: () -> Unit,
    onPlaybackError: (errorCode: Int, message: String?) -> Unit,
    onPlaybackSnapshot: (positionMs: Long, playWhenReady: Boolean) -> Unit,
    onRetry: () -> Unit,
    onOpenWith: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val sharedSession = LocalVideoPlaybackSession.current
    if (sharedSession != null) {
        VideoPlayerScreenContent(
            state = state,
            session = sharedSession,
            onBack = onBack,
            onPlaybackSnapshot = onPlaybackSnapshot,
            onRetry = onRetry,
            onOpenWith = onOpenWith,
            modifier = modifier,
        )
    } else {
        ActiveVideoPlaybackHost(
            state = state,
            onPlaybackError = onPlaybackError,
            onPlaybackSnapshot = onPlaybackSnapshot,
        ) {
            val localSession = LocalVideoPlaybackSession.current ?: return@ActiveVideoPlaybackHost
            VideoPlayerScreenContent(
                state = state,
                session = localSession,
                onBack = onBack,
                onPlaybackSnapshot = onPlaybackSnapshot,
                onRetry = onRetry,
                onOpenWith = onOpenWith,
                modifier = modifier,
            )
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun VideoPlayerScreenContent(
    state: VideoPlayerUiState,
    session: VideoPlaybackSession,
    onBack: () -> Unit,
    onPlaybackSnapshot: (positionMs: Long, playWhenReady: Boolean) -> Unit,
    onRetry: () -> Unit,
    onOpenWith: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val currentOnSnapshot by rememberUpdatedState(onPlaybackSnapshot)
    val context = LocalContext.current
    var remoteControlsVisible by remember { mutableStateOf(true) }
    var seekFeedbackSeconds by remember { mutableIntStateOf(0) }
    var seekFeedbackSeq by remember { mutableIntStateOf(0) }
    var playbackSpeed by remember(session.player) {
        mutableStateOf(VideoPlaybackSpeed.clamp(session.player.playbackParameters.speed))
    }
    var speedMenuExpanded by remember { mutableStateOf(false) }

    LaunchedEffect(seekFeedbackSeq) {
        if (seekFeedbackSeq > 0) {
            kotlinx.coroutines.delay(750L)
            seekFeedbackSeconds = 0
        }
    }

    LaunchedEffect(session.player, playbackSpeed) {
        if (!VideoPlaybackSpeed.matches(session.player.playbackParameters.speed, playbackSpeed)) {
            session.player.setPlaybackSpeed(playbackSpeed)
        }
    }

    // Pause phone-only playback when navigating away to another tab, while
    // allowing TV-projected playback (#790) to continue uninterrupted.
    DisposableEffect(session) {
        onDispose {
            if (!session.isProjectingToExternal && session.player.isPlaying) {
                currentOnSnapshot(
                    session.player.currentPosition.coerceAtLeast(0L),
                    session.player.playWhenReady,
                )
                session.player.pause()
            }
        }
    }

    val isProjecting = session.isProjectingToExternal
    val showTopBar = !isProjecting || remoteControlsVisible || state.loading || state.preparingHls || state.errorMessage != null

    Surface(
        modifier = modifier.fillMaxSize(),
        color = Color.Black,
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            if (isProjecting) {
                // External display mode (#790 / #961): video surface renders
                // directly on the TV Presentation while the phone blanks to
                // pure OLED #000000 black and serves as a tap-to-dim remote
                // control with double-tap left/right (±10s) seek and center
                // play/pause gestures.
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black)
                        .pointerInput(session.player) {
                            detectTapGestures(
                                onTap = {
                                    remoteControlsVisible = !remoteControlsVisible
                                },
                                onDoubleTap = { offset ->
                                    when (VideoTouchSeek.classifyDoubleTap(offset.x, size.width.toFloat())) {
                                        VideoDoubleTapAction.SEEK_BACK -> {
                                            val target = VideoTouchSeek.computeTargetPositionMs(
                                                currentPositionMs = session.player.currentPosition,
                                                durationMs = session.player.duration,
                                                deltaMs = -VideoTouchSeek.SEEK_INCREMENT_MS,
                                            )
                                            session.player.seekTo(target)
                                            seekFeedbackSeconds = VideoTouchSeek.accumulateFeedbackSeconds(
                                                seekFeedbackSeconds,
                                                -VideoTouchSeek.SEEK_SECONDS,
                                            )
                                            seekFeedbackSeq++
                                        }
                                        VideoDoubleTapAction.SEEK_FORWARD -> {
                                            val target = VideoTouchSeek.computeTargetPositionMs(
                                                currentPositionMs = session.player.currentPosition,
                                                durationMs = session.player.duration,
                                                deltaMs = VideoTouchSeek.SEEK_INCREMENT_MS,
                                            )
                                            session.player.seekTo(target)
                                            seekFeedbackSeconds = VideoTouchSeek.accumulateFeedbackSeconds(
                                                seekFeedbackSeconds,
                                                VideoTouchSeek.SEEK_SECONDS,
                                            )
                                            seekFeedbackSeq++
                                        }
                                        VideoDoubleTapAction.TOGGLE_PLAY_PAUSE -> {
                                            if (session.player.isPlaying) {
                                                session.player.pause()
                                            } else {
                                                session.player.play()
                                            }
                                        }
                                    }
                                },
                            )
                        },
                ) {
                    if (seekFeedbackSeconds != 0) {
                        Surface(
                            color = Color.White.copy(alpha = 0.18f),
                            shape = RoundedCornerShape(24.dp),
                            modifier = Modifier
                                .align(
                                    if (seekFeedbackSeconds < 0) {
                                        Alignment.CenterStart
                                    } else {
                                        Alignment.CenterEnd
                                    },
                                )
                                .padding(horizontal = 36.dp),
                        ) {
                            Text(
                                text = VideoTouchSeek.formatDeltaLabel(seekFeedbackSeconds),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White,
                                modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                            )
                        }
                    }
                    if (remoteControlsVisible && !state.loading && !state.preparingHls && state.errorMessage == null) {
                        Column(
                            modifier = Modifier
                                .align(Alignment.Center)
                                .padding(horizontal = 32.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Default.Tv,
                                contentDescription = null,
                                tint = Color.White.copy(alpha = 0.55f),
                                modifier = Modifier.size(40.dp),
                            )
                            Text(
                                text = stringResource(R.string.preview_video_external_playing),
                                style = MaterialTheme.typography.titleSmall,
                                color = Color.White.copy(alpha = 0.72f),
                                textAlign = TextAlign.Center,
                            )
                            Text(
                                text = stringResource(R.string.preview_video_external_tap_to_blank),
                                style = MaterialTheme.typography.bodySmall,
                                color = Color.White.copy(alpha = 0.42f),
                                textAlign = TextAlign.Center,
                            )
                        }
                    }

                    // Always-visible 1dp anchor keeps the phone Activity awake
                    // while playing on TV even after tapping to blank the
                    // controls to pure #000000 OLED black (View.GONE releases
                    // keepScreenOn on Android).
                    AndroidView(
                        factory = { ctx -> View(ctx) },
                        update = { view -> view.keepScreenOn = session.isPlaying },
                        onRelease = { view -> view.keepScreenOn = false },
                        modifier = Modifier.size(1.dp),
                    )

                    // PlayerControlView binds transport controls without
                    // touching the TV Presentation's video surface.
                    AndroidView(
                        factory = { ctx ->
                            PlayerControlView(ctx).apply {
                                this.player = session.player
                                showTimeoutMs = 0
                                layoutParams = ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                )
                            }
                        },
                        update = { view ->
                            if (view.player !== session.player) {
                                view.player = session.player
                            }
                            if (remoteControlsVisible) {
                                if (!view.isVisible) view.show()
                            } else {
                                if (view.isVisible) view.hideImmediately()
                            }
                        },
                        onRelease = { view ->
                            view.player = null
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.BottomCenter)
                            .navigationBarsPadding(),
                    )
                }
            } else {
                AndroidView(
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            this.player = session.player
                            useController = true
                            controllerAutoShow = true
                            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            )
                        }
                    },
                    update = { view ->
                        if (view.player !== session.player) {
                            view.player = session.player
                        }
                        view.subtitleView?.applyHavenSubtitleSize(session.subtitleSizeSp)
                        view.keepScreenOn = session.isPlaying
                    },
                    onRelease = { view ->
                        view.keepScreenOn = false
                        view.player = null
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }

            // Top overlay bar with gradient scrim so title and actions stay
            // readable over bright frames. Hidden when the user blanks the
            // phone screen during TV projection.
            if (showTopBar) {
                val tracksLabel = stringResource(R.string.preview_video_tracks)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(Color.Black.copy(alpha = 0.72f), Color.Transparent),
                            ),
                        )
                        .statusBarsPadding()
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.preview_video_close),
                            tint = Color.White,
                        )
                    }
                    Text(
                        text = state.fileName,
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (state.backend == PlaybackBackend.HLS_FALLBACK) {
                        Spacer(modifier = Modifier.width(8.dp))
                        Surface(
                            color = Color.White.copy(alpha = 0.16f),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.preview_video_hls_badge),
                                style = MaterialTheme.typography.labelSmall,
                                color = Color.White,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    }
                    if (session.hasExternalDisplay) {
                        Spacer(modifier = Modifier.width(4.dp))
                        ExternalDisplayToggle(
                            active = isProjecting,
                            onToggle = { session.toggleExternalDisplay() },
                        )
                    }
                    // Explicit playback-speed selector (#961): applies to the
                    // shared ExoPlayer so phone and external TV playback stay in sync.
                    Box {
                        TextButton(onClick = { speedMenuExpanded = true }) {
                            Text(
                                text = VideoPlaybackSpeed.formatLabel(playbackSpeed),
                                color = Color.White,
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                        DropdownMenu(
                            expanded = speedMenuExpanded,
                            onDismissRequest = { speedMenuExpanded = false },
                        ) {
                            VideoPlaybackSpeed.PRESETS.forEach { preset ->
                                val selected = VideoPlaybackSpeed.matches(preset, playbackSpeed)
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = VideoPlaybackSpeed.formatLabel(preset),
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                        )
                                    },
                                    onClick = {
                                        playbackSpeed = preset
                                        session.player.setPlaybackSpeed(preset)
                                        speedMenuExpanded = false
                                    },
                                )
                            }
                        }
                    }
                    // Explicit track picker: the default controller tune
                    // button does not always surface, so subtitle/audio
                    // selection must not depend on it (#961).
                    IconButton(onClick = {
                        TrackSelectionDialogBuilder(
                            context,
                            tracksLabel,
                            session.player,
                            C.TRACK_TYPE_TEXT,
                        ).build().show()
                    }) {
                        Icon(
                            imageVector = Icons.Filled.Tune,
                            contentDescription = tracksLabel,
                            tint = Color.White,
                        )
                    }
                    IconButton(
                        onClick = { session.subtitleSizeSp = SubtitleTextSize.smaller(session.subtitleSizeSp) },
                    ) {
                        Text(
                            text = "A−",
                            color = Color.White,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                    IconButton(
                        onClick = { session.subtitleSizeSp = SubtitleTextSize.bigger(session.subtitleSizeSp) },
                    ) {
                        Text(
                            text = "A+",
                            color = Color.White,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                    if (onOpenWith != null) {
                        IconButton(onClick = onOpenWith) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                contentDescription = stringResource(R.string.preview_markdown_open_with),
                                tint = Color.White,
                            )
                        }
                    }
                }
            }

            if (state.loading || state.preparingHls) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.55f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.padding(24.dp),
                    ) {
                        CircularProgressIndicator(color = Color.White)
                        Text(
                            text = stringResource(
                                if (state.preparingHls) {
                                    R.string.preview_video_preparing_hls
                                } else {
                                    R.string.preview_video_loading
                                },
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color.White,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            } else if (state.errorMessage != null) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.78f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.padding(24.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.ErrorOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(40.dp),
                        )
                        Text(
                            text = stringResource(R.string.preview_video_error_title),
                            style = MaterialTheme.typography.titleMedium,
                            color = Color.White,
                            textAlign = TextAlign.Center,
                        )
                        if (state.errorMessage.isNotBlank()) {
                            Text(
                                text = state.errorMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = Color.White.copy(alpha = 0.78f),
                                textAlign = TextAlign.Center,
                            )
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Button(onClick = onRetry) {
                                Text(stringResource(R.string.preview_video_retry))
                            }
                            if (onOpenWith != null) {
                                OutlinedButton(onClick = onOpenWith) {
                                    Text(
                                        text = stringResource(R.string.preview_markdown_open_with),
                                        color = Color.White,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
