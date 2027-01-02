package sh.haven.feature.preview.video

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.SubtitleView
import kotlin.math.abs

/**
 * Font-size state and viewport-fraction scaling for the Media3 [SubtitleView]
 * in [VideoPlayerScreen] and external TV `Presentation` playback (#961).
 *
 * Media3's [SubtitleView] defaults to [DEFAULT_VIEWPORT_FRACTION] (`0.0533f`,
 * 5.33% of viewport height). Scaling around [DEFAULT_SP] (`17sp`) down to
 * [MIN_SP] (`7sp`, ~2.2% of viewport height) lets `A−` / `A+` shrink or grow
 * subtitles cleanly on both phone displays and large external TVs.
 */
@OptIn(UnstableApi::class)
object SubtitleTextSize {
    const val DEFAULT_SP: Float = 17f
    const val MIN_SP: Float = 7f
    const val MAX_SP: Float = 32f
    const val STEP_SP: Float = 2f
    const val DEFAULT_VIEWPORT_FRACTION: Float = SubtitleView.DEFAULT_TEXT_SIZE_FRACTION

    fun bigger(current: Float): Float = (current + STEP_SP).coerceAtMost(MAX_SP)

    fun smaller(current: Float): Float = (current - STEP_SP).coerceAtLeast(MIN_SP)

    fun clamp(value: Float): Float = value.coerceIn(MIN_SP, MAX_SP)

    fun toViewportFraction(sp: Float): Float =
        DEFAULT_VIEWPORT_FRACTION * (clamp(sp) / DEFAULT_SP)

    fun shouldApplyEmbeddedFontSizes(sp: Float): Boolean =
        abs(clamp(sp) - DEFAULT_SP) < 0.01f
}

@OptIn(UnstableApi::class)
internal fun SubtitleView.applyHavenSubtitleSize(sp: Float) {
    setApplyEmbeddedFontSizes(SubtitleTextSize.shouldApplyEmbeddedFontSizes(sp))
    setFractionalTextSize(SubtitleTextSize.toViewportFraction(sp))
}
