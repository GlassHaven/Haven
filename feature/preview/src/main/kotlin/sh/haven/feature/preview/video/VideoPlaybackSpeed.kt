package sh.haven.feature.preview.video

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Playback-speed presets and formatting for the in-app Media3 [VideoPlayerScreen] (#961).
 *
 * Applies to [VideoPlaybackSession.player] via `ExoPlayer.setPlaybackSpeed(Float)`,
 * so speed changes take effect on both the phone surface and external TV
 * `Presentation` projection (#790).
 */
object VideoPlaybackSpeed {
    const val DEFAULT: Float = 1.0f

    val PRESETS: List<Float> = listOf(
        0.25f,
        0.5f,
        0.75f,
        1.0f,
        1.25f,
        1.5f,
        1.75f,
        2.0f,
    )

    fun clamp(value: Float): Float = value.coerceIn(PRESETS.first(), PRESETS.last())

    fun next(current: Float): Float {
        val idx = PRESETS.indexOfFirst { abs(it - current) < 0.01f }
        return if (idx < 0 || idx == PRESETS.lastIndex) PRESETS.first() else PRESETS[idx + 1]
    }

    fun matches(a: Float, b: Float): Boolean = abs(a - b) < 0.01f

    fun formatLabel(speed: Float): String {
        val hundredths = (clamp(speed) * 100f).roundToInt()
        val whole = hundredths / 100
        val frac = hundredths % 100
        return when {
            frac == 0 -> "${whole}×"
            frac % 10 == 0 -> "${whole}.${frac / 10}×"
            else -> "${whole}.${frac.toString().padStart(2, '0')}×"
        }
    }
}
