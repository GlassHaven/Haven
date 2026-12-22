package sh.haven.feature.preview.video

import androidx.media3.common.PlaybackException

/** Which transport / decode path the in-app media player is currently using. */
enum class PlaybackBackend {
    /**
     * Media3 plays the source directly (local `file://` or loopback HTTP Range
     * stream from `SftpStreamServer` / rclone) via hardware `MediaCodec`.
     */
    DIRECT,

    /**
     * Automatic fallback via Haven's loopback `HlsStreamServer` + FFmpeg
     * (`HlsTranscodePlanner` remuxes compatible H.264/AAC tracks and transcodes
     * only incompatible codecs/containers).
     */
    HLS_FALLBACK,
}

/**
 * Pure policy helpers for the in-app media player. Kept free of Android
 * framework types so the fallback and URI rules are directly JVM-testable.
 */
object MediaPlaybackPolicy {

    /**
     * Media3 [PlaybackException] error codes where the device could not parse
     * the container or initialize/run a codec for the direct stream, making an
     * FFmpeg remux/transcode via `HlsStreamServer` likely to recover playback.
     *
     * Transport/network errors (HTTP 404/500, connection reset, file missing)
     * are deliberately excluded because FFmpeg reading the same source would
     * fail the same way.
     */
    val FALLBACK_ERROR_CODES: Set<Int> = setOf(
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
    )

    private val SCHEME_PREFIX = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://.*")

    /**
     * Returns true when a playback error on [currentBackend] should
     * automatically escalate to the local FFmpeg HLS fallback.
     *
     * Never loops once already on [PlaybackBackend.HLS_FALLBACK], and never
     * triggers when no FFmpeg backend is available (e.g. `storage` or
     * `terminal` flavors without guest FFmpeg installed).
     */
    fun shouldFallbackToHls(
        errorCode: Int,
        currentBackend: PlaybackBackend,
        hlsAvailable: Boolean,
    ): Boolean {
        if (!hlsAvailable) return false
        if (currentBackend != PlaybackBackend.DIRECT) return false
        return errorCode in FALLBACK_ERROR_CODES
    }

    /**
     * Normalises a stream input returned by `SftpViewModel.resolveStreamInput`
     * into a URI string Media3 can load.
     *
     * - Existing URIs (`http://`, `https://`, `file://`, `content://`, …) are
     *   returned unchanged.
     * - Raw local filesystem paths (`/storage/emulated/0/My Movie #1.mp4`) are
     *   converted into a percent-encoded `file://` URI so spaces, `#`, `?`, and
     *   `%` in filenames are not misinterpreted as URI delimiters.
     */
    fun toPlayableUriString(input: String): String {
        if (input.isBlank()) return ""
        if (SCHEME_PREFIX.matches(input)) return input
        val normalized = if (input.startsWith("/")) input else "/$input"
        val encodedPath = normalized.split('/').joinToString("/") { segment ->
            encodePathSegment(segment)
        }
        return "file://$encodedPath"
    }

    private fun encodePathSegment(segment: String): String {
        if (segment.isEmpty()) return ""
        val bytes = segment.toByteArray(Charsets.UTF_8)
        val out = StringBuilder(bytes.size)
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            val unreserved = (c in 'A'.code..'Z'.code) ||
                (c in 'a'.code..'z'.code) ||
                (c in '0'.code..'9'.code) ||
                c == '-'.code || c == '.'.code || c == '_'.code || c == '~'.code
            if (unreserved) {
                out.append(c.toChar())
            } else {
                out.append('%')
                out.append(HEX[c ushr 4])
                out.append(HEX[c and 0x0F])
            }
        }
        return out.toString()
    }

    private val HEX = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'A', 'B', 'C', 'D', 'E', 'F',
    )
}
