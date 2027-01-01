package sh.haven.feature.preview.video

/**
 * Double-tap gesture zones and seek arithmetic for the [VideoPlayerScreen]
 * remote touchpad (#961).
 */
enum class VideoDoubleTapAction {
    SEEK_BACK,
    TOGGLE_PLAY_PAUSE,
    SEEK_FORWARD,
}

object VideoTouchSeek {
    const val SEEK_INCREMENT_MS: Long = 10_000L
    const val SEEK_SECONDS: Int = 10
    private const val LEFT_ZONE_MAX_FRACTION: Float = 0.38f
    private const val RIGHT_ZONE_MIN_FRACTION: Float = 0.62f

    fun classifyDoubleTap(tapX: Float, widthPx: Float): VideoDoubleTapAction {
        if (widthPx <= 0f) return VideoDoubleTapAction.TOGGLE_PLAY_PAUSE
        val fraction = (tapX / widthPx).coerceIn(0f, 1f)
        return when {
            fraction < LEFT_ZONE_MAX_FRACTION -> VideoDoubleTapAction.SEEK_BACK
            fraction > RIGHT_ZONE_MIN_FRACTION -> VideoDoubleTapAction.SEEK_FORWARD
            else -> VideoDoubleTapAction.TOGGLE_PLAY_PAUSE
        }
    }

    fun computeTargetPositionMs(
        currentPositionMs: Long,
        durationMs: Long,
        deltaMs: Long,
    ): Long {
        val raw = (currentPositionMs.coerceAtLeast(0L) + deltaMs).coerceAtLeast(0L)
        return if (durationMs > 0L) raw.coerceAtMost(durationMs) else raw
    }

    fun accumulateFeedbackSeconds(previousSeconds: Int, nextDeltaSeconds: Int): Int =
        if ((previousSeconds < 0 && nextDeltaSeconds < 0) ||
            (previousSeconds > 0 && nextDeltaSeconds > 0)
        ) {
            previousSeconds + nextDeltaSeconds
        } else {
            nextDeltaSeconds
        }

    fun formatDeltaLabel(deltaSeconds: Int): String =
        if (deltaSeconds < 0) "−${-deltaSeconds}s" else "+${deltaSeconds}s"
}
