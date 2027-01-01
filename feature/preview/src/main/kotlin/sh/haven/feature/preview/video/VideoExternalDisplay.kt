package sh.haven.feature.preview.video

import android.app.Presentation
import android.content.Context
import android.graphics.Color as AndroidColor
import android.graphics.drawable.ColorDrawable
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.SurfaceView
import android.view.ViewGroup
import android.view.WindowManager
import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import sh.haven.core.ui.LocalExternalDisplayProjectionController

internal const val VIDEO_PLAYER_PRESENTATION_OWNER = "video-player"

/**
 * Pure decision helper selecting the external `DISPLAY_CATEGORY_PRESENTATION`
 * display ID for in-app video playback (#790 / #961).
 */
fun resolveVideoExternalDisplayId(
    availableDisplayIds: List<Int>,
    projectionEnabled: Boolean,
    hasActiveMedia: Boolean,
): Int? = if (projectionEnabled && hasActiveMedia) {
    availableDisplayIds.firstOrNull()
} else {
    null
}

/**
 * Pure decision helper determining whether [VideoPlayerScreen] should suppress
 * its local phone `PlayerView` and route playback onto the external TV
 * [Presentation] (#961).
 *
 * Returns `true` immediately on the very first composition frame when
 * [targetDisplayId] is non-null (unless [failedDisplayId] recorded a
 * presentation failure for that display), preventing the phone `PlayerView`
 * from mounting on frame 1 and stealing `ExoPlayer`'s single video `Surface`.
 */
fun shouldProjectVideoToExternal(
    targetDisplayId: Int?,
    failedDisplayId: Int?,
): Boolean = targetDisplayId != null && targetDisplayId != failedDisplayId

/**
 * Active Media3 playback session shared between the activity-root external
 * display [Presentation] host and [VideoPlayerScreen].
 *
 * Hosting the [ExoPlayer] and external [Presentation] at the activity root
 * mirrors VNC/RDP external projection (#790): when playing on a TV over HDMI,
 * USB-C DisplayPort, or wireless display, switching to `Terminal`, `Connect`,
 * `Desktop`, or `Settings` on the phone keeps the video playing uninterrupted
 * on the TV.
 */
@OptIn(UnstableApi::class)
class VideoPlaybackSession internal constructor(
    val player: ExoPlayer,
    private val onToggleExternalDisplay: () -> Unit,
) {
    var isPlaying by mutableStateOf(false)
        internal set

    var hasExternalDisplay by mutableStateOf(false)
        internal set

    var isProjectingToExternal by mutableStateOf(false)
        internal set

    var subtitleSizeSp by mutableStateOf(SubtitleTextSize.DEFAULT_SP)

    fun toggleExternalDisplay() {
        onToggleExternalDisplay()
    }
}

val LocalVideoPlaybackSession = staticCompositionLocalOf<VideoPlaybackSession?> { null }

/**
 * Activity-root host for the in-app Media3 player and its external-display
 * [Presentation] window (#790 / #961).
 *
 * Allocates zero resources when [state] is `null`. While [state] is non-null,
 * owns the [ExoPlayer] and optional [VideoExternalPresentation] so TV playback
 * survives tab switches on the phone.
 */
@Composable
fun ProvideVideoPlaybackHost(
    state: VideoPlayerUiState?,
    onPlaybackError: (errorCode: Int, message: String?) -> Unit,
    onPlaybackSnapshot: (positionMs: Long, playWhenReady: Boolean) -> Unit,
    content: @Composable () -> Unit,
) {
    if (state == null) {
        CompositionLocalProvider(LocalVideoPlaybackSession provides null) {
            content()
        }
    } else {
        ActiveVideoPlaybackHost(
            state = state,
            onPlaybackError = onPlaybackError,
            onPlaybackSnapshot = onPlaybackSnapshot,
            content = content,
        )
    }
}

@OptIn(UnstableApi::class)
@Composable
internal fun ActiveVideoPlaybackHost(
    state: VideoPlayerUiState,
    onPlaybackError: (errorCode: Int, message: String?) -> Unit,
    onPlaybackSnapshot: (positionMs: Long, playWhenReady: Boolean) -> Unit,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val sharedExternalController = LocalExternalDisplayProjectionController.current

    val currentOnError by rememberUpdatedState(onPlaybackError)
    val currentOnSnapshot by rememberUpdatedState(onPlaybackSnapshot)
    var projectionEnabled by rememberSaveable { mutableStateOf(true) }

    val displayManager = remember(context) {
        context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
    }

    // Reuse the activity-root ExternalDisplayProjectionController display list
    // when available; otherwise listen directly to DisplayManager so standalone
    // VideoPlayerScreen hosts also discover HDMI / USB-C / wireless displays.
    var fallbackDisplayIds by remember { mutableStateOf<List<Int>>(emptyList()) }
    DisposableEffect(sharedExternalController, displayManager) {
        if (sharedExternalController != null || displayManager == null) {
            return@DisposableEffect onDispose {}
        }
        val handler = Handler(Looper.getMainLooper())
        fun syncDisplays() {
            val displays = displayManager
                .getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
                .orEmpty()
            fallbackDisplayIds = displays.map { it.displayId }
        }
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = syncDisplays()
            override fun onDisplayRemoved(displayId: Int) = syncDisplays()
            override fun onDisplayChanged(displayId: Int) = syncDisplays()
        }
        displayManager.registerDisplayListener(listener, handler)
        syncDisplays()
        onDispose {
            displayManager.unregisterDisplayListener(listener)
        }
    }

    val availableDisplayIds = sharedExternalController?.availableDisplayIds ?: fallbackDisplayIds
    val hasExternalDisplay = availableDisplayIds.isNotEmpty()
    val hasActiveMedia = state.sourceUri.isNotBlank() || state.loading || state.preparingHls
    val targetDisplayId = resolveVideoExternalDisplayId(
        availableDisplayIds = availableDisplayIds,
        projectionEnabled = projectionEnabled,
        hasActiveMedia = hasActiveMedia,
    )

    val player = remember(context) {
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        ExoPlayer.Builder(context)
            .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ true)
            .setSeekBackIncrementMs(VideoTouchSeek.SEEK_INCREMENT_MS)
            .setSeekForwardIncrementMs(VideoTouchSeek.SEEK_INCREMENT_MS)
            .build()
    }

    val session = remember(player) {
        VideoPlaybackSession(
            player = player,
            onToggleExternalDisplay = { projectionEnabled = !projectionEnabled },
        )
    }

    DisposableEffect(player, session) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                session.isPlaying = playing
            }

            override fun onPlayerError(error: PlaybackException) {
                currentOnError(error.errorCode, error.localizedMessage ?: error.message)
            }
        }
        player.addListener(listener)
        onDispose {
            currentOnSnapshot(player.currentPosition.coerceAtLeast(0L), player.playWhenReady)
            player.removeListener(listener)
            player.release()
        }
    }

    DisposableEffect(lifecycleOwner, player) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                currentOnSnapshot(player.currentPosition.coerceAtLeast(0L), player.playWhenReady)
                player.pause()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(
        state.sourceUri,
        state.backend,
        state.reloadToken,
        state.loading,
        state.preparingHls,
        state.errorMessage,
    ) {
        if (state.loading || state.preparingHls || state.errorMessage != null || state.sourceUri.isBlank()) {
            player.stop()
            return@LaunchedEffect
        }
        val itemBuilder = MediaItem.Builder().setUri(state.sourceUri)
        if (state.backend == PlaybackBackend.HLS_FALLBACK) {
            itemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
        }
        val startPosition = if (state.backend == PlaybackBackend.DIRECT && state.resumePositionMs > 0L) {
            state.resumePositionMs
        } else {
            C.TIME_UNSET
        }
        player.setMediaItem(itemBuilder.build(), startPosition)
        player.playWhenReady = state.playWhenReady
        player.prepare()
    }

    // Claim exclusive external-display ownership so any pinned VNC/RDP desktop
    // Presentation yields cleanly while video is playing on the TV, and resumes
    // automatically when video projection turns off or closes.
    DisposableEffect(sharedExternalController, targetDisplayId != null) {
        if (sharedExternalController != null && targetDisplayId != null) {
            sharedExternalController.claimExclusivePresentation(VIDEO_PLAYER_PRESENTATION_OWNER)
        }
        onDispose {
            sharedExternalController?.releaseExclusivePresentation(VIDEO_PLAYER_PRESENTATION_OWNER)
        }
    }

    var presentation by remember { mutableStateOf<VideoExternalPresentation?>(null) }
    var failedDisplayId by remember { mutableStateOf<Int?>(null) }
    if (failedDisplayId != null && failedDisplayId != targetDisplayId) {
        failedDisplayId = null
    }

    DisposableEffect(targetDisplayId, displayManager, player) {
        val current = presentation
        if (current != null && current.display.displayId != targetDisplayId) {
            current.detachAndDismiss()
            presentation = null
        }
        if (targetDisplayId != null && displayManager != null && presentation == null) {
            val targetDisplay: Display? = displayManager
                .getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
                ?.firstOrNull { it.displayId == targetDisplayId }
            if (targetDisplay != null) {
                runCatching {
                    VideoExternalPresentation(context, targetDisplay).also { pres ->
                        pres.setOnDismissListener {
                            if (presentation === pres) {
                                presentation = null
                            }
                        }
                        pres.setSubtitleSizeSp(session.subtitleSizeSp)
                        pres.show()
                        pres.attachPlayer(player)
                        pres.setKeepDisplayAwake(session.isPlaying)
                        presentation = pres
                        failedDisplayId = null
                    }
                }.onFailure {
                    failedDisplayId = targetDisplayId
                }
            } else {
                failedDisplayId = targetDisplayId
            }
        }
        onDispose {
            if (targetDisplayId == null) {
                presentation?.detachAndDismiss()
                presentation = null
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            presentation?.detachAndDismiss()
            presentation = null
        }
    }

    session.hasExternalDisplay = hasExternalDisplay
    session.isProjectingToExternal = shouldProjectVideoToExternal(targetDisplayId, failedDisplayId)

    SideEffect {
        presentation?.let { pres ->
            pres.attachPlayer(player)
            pres.setSubtitleSizeSp(session.subtitleSizeSp)
            pres.setKeepDisplayAwake(session.isPlaying)
        }
    }

    CompositionLocalProvider(LocalVideoPlaybackSession provides session) {
        content()
    }
}

/**
 * Full-screen hardware-accelerated Media3 [PlayerView] hosted inside an Android
 * [Presentation] window on an external HDMI / USB-C DisplayPort / wireless TV
 * display (#790 / #961).
 *
 * Renders video frames and subtitles directly via Android's `MediaCodec`
 * surface without touch overlays, while transport controls stay on the phone.
 */
@OptIn(UnstableApi::class)
private class VideoExternalPresentation(
    outerContext: Context,
    display: Display,
) : Presentation(outerContext, display) {

    private var playerView: PlayerView? = null
    private var pendingPlayer: Player? = null
    private var pendingKeepAwake: Boolean = false
    private var pendingSubtitleSizeSp: Float = SubtitleTextSize.DEFAULT_SP

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.setBackgroundDrawable(ColorDrawable(AndroidColor.BLACK))
        val view = PlayerView(context).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            setShutterBackgroundColor(AndroidColor.BLACK)
            setBackgroundColor(AndroidColor.BLACK)
            setKeepContentOnPlayerReset(false)
            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
            subtitleView?.applyHavenSubtitleSize(pendingSubtitleSizeSp)
        }
        playerView = view
        setContentView(
            view,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        pendingPlayer?.let { attachPlayerToView(view, it) }
        applyKeepAwake(pendingKeepAwake)
    }

    fun attachPlayer(player: Player?) {
        pendingPlayer = player
        val view = playerView ?: return
        if (player == null) {
            if (view.player != null) {
                view.player = null
            }
            return
        }
        attachPlayerToView(view, player)
    }

    private fun attachPlayerToView(view: PlayerView, player: Player) {
        if (view.player !== player) {
            PlayerView.switchTargetView(player, /* oldPlayerView = */ null, view)
        } else {
            (view.videoSurfaceView as? SurfaceView)?.let { surfaceView ->
                player.setVideoSurfaceView(surfaceView)
            }
        }
    }

    fun setSubtitleSizeSp(sizeSp: Float) {
        pendingSubtitleSizeSp = sizeSp
        playerView?.subtitleView?.applyHavenSubtitleSize(sizeSp)
    }

    fun setKeepDisplayAwake(awake: Boolean) {
        pendingKeepAwake = awake
        applyKeepAwake(awake)
    }

    fun detachAndDismiss() {
        attachPlayer(null)
        try {
            dismiss()
        } catch (_: Throwable) {
        }
    }

    override fun onStop() {
        playerView?.player = null
        super.onStop()
    }

    private fun applyKeepAwake(awake: Boolean) {
        playerView?.keepScreenOn = awake
        val win = window ?: return
        if (awake) {
            win.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            win.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
}
