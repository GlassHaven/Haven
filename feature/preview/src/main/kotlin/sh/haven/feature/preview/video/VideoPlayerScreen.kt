package sh.haven.feature.preview.video

import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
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
import androidx.media3.ui.PlayerView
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
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val currentOnError by rememberUpdatedState(onPlaybackError)
    val currentOnSnapshot by rememberUpdatedState(onPlaybackSnapshot)
    var isPlaying by remember { mutableStateOf(false) }

    val player = remember(context) {
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        ExoPlayer.Builder(context)
            .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ true)
            .build()
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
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

    LaunchedEffect(state.sourceUri, state.backend, state.reloadToken, state.loading, state.preparingHls, state.errorMessage) {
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

    Surface(
        modifier = modifier.fillMaxSize(),
        color = Color.Black,
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        this.player = player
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
                    if (view.player !== player) {
                        view.player = player
                    }
                    view.keepScreenOn = isPlaying
                },
                modifier = Modifier.fillMaxSize(),
            )

            // Top overlay bar with gradient scrim so title and actions stay
            // readable over bright frames.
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
