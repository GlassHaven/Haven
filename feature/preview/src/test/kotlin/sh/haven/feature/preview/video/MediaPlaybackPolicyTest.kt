package sh.haven.feature.preview.video

import androidx.media3.common.PlaybackException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaPlaybackPolicyTest {

    @Test
    fun `direct decoder and container errors escalate to HLS when available`() {
        val triggerCodes = listOf(
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
        )
        for (code in triggerCodes) {
            assertTrue(
                "Expected fallback for error code $code",
                MediaPlaybackPolicy.shouldFallbackToHls(
                    errorCode = code,
                    currentBackend = PlaybackBackend.DIRECT,
                    hlsAvailable = true,
                ),
            )
        }
    }

    @Test
    fun `never loops when already on HLS fallback`() {
        assertFalse(
            MediaPlaybackPolicy.shouldFallbackToHls(
                errorCode = PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                currentBackend = PlaybackBackend.HLS_FALLBACK,
                hlsAvailable = true,
            ),
        )
    }

    @Test
    fun `does not escalate when ffmpeg HLS backend is unavailable`() {
        assertFalse(
            MediaPlaybackPolicy.shouldFallbackToHls(
                errorCode = PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                currentBackend = PlaybackBackend.DIRECT,
                hlsAvailable = false,
            ),
        )
    }

    @Test
    fun `network and IO errors do not trigger HLS fallback`() {
        val nonFallbackCodes = listOf(
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
            PlaybackException.ERROR_CODE_TIMEOUT,
        )
        for (code in nonFallbackCodes) {
            assertFalse(
                "Did not expect fallback for IO error code $code",
                MediaPlaybackPolicy.shouldFallbackToHls(
                    errorCode = code,
                    currentBackend = PlaybackBackend.DIRECT,
                    hlsAvailable = true,
                ),
            )
        }
    }

    @Test
    fun `toPlayableUriString preserves existing schemes`() {
        val http = "http://127.0.0.1:41234/secret-token/Movies/clip%201.mkv"
        val content = "content://com.android.providers.media/document/42"
        val fileUri = "file:///storage/emulated/0/video.mp4"
        assertEquals(http, MediaPlaybackPolicy.toPlayableUriString(http))
        assertEquals(content, MediaPlaybackPolicy.toPlayableUriString(content))
        assertEquals(fileUri, MediaPlaybackPolicy.toPlayableUriString(fileUri))
    }

    @Test
    fun `toPlayableUriString converts local path and encodes reserved characters`() {
        assertEquals(
            "file:///storage/emulated/0/My%20Videos/clip%20%231%3F100%25.mkv",
            MediaPlaybackPolicy.toPlayableUriString("/storage/emulated/0/My Videos/clip #1?100%.mkv"),
        )
        assertEquals("", MediaPlaybackPolicy.toPlayableUriString("   "))
    }

    @Test
    fun `resolveVideoExternalDisplayId selects first presentation display only when enabled and active`() {
        assertEquals(
            2,
            resolveVideoExternalDisplayId(
                availableDisplayIds = listOf(2, 5),
                projectionEnabled = true,
                hasActiveMedia = true,
            ),
        )
        assertNull(
            resolveVideoExternalDisplayId(
                availableDisplayIds = emptyList(),
                projectionEnabled = true,
                hasActiveMedia = true,
            ),
        )
        assertNull(
            resolveVideoExternalDisplayId(
                availableDisplayIds = listOf(2),
                projectionEnabled = false,
                hasActiveMedia = true,
            ),
        )
        assertNull(
            resolveVideoExternalDisplayId(
                availableDisplayIds = listOf(2),
                projectionEnabled = true,
                hasActiveMedia = false,
            ),
        )
    }

    @Test
    fun `shouldProjectVideoToExternal is true on frame 1 when TV display is targeted unless presentation failed (#961)`() {
        // Frame 1 when TV is already connected before clicking a video: targetDisplayId != null,
        // failedDisplayId == null -> immediately project so phone PlayerView never mounts and
        // steals ExoPlayer's single video Surface!
        assertTrue(shouldProjectVideoToExternal(targetDisplayId = 2, failedDisplayId = null))
        assertFalse(shouldProjectVideoToExternal(targetDisplayId = null, failedDisplayId = null))
        assertFalse(shouldProjectVideoToExternal(targetDisplayId = 2, failedDisplayId = 2))
        assertTrue(shouldProjectVideoToExternal(targetDisplayId = 3, failedDisplayId = 2))
    }
}
