package sh.haven.feature.preview.video

/**
 * Font-size (sp) state for the Media3 subtitle view in [VideoPlayerScreen].
 *
 * Media3's [androidx.media3.ui.SubtitleView] defaults to 17sp and offers no
 * UI to change it, so subtitle legibility on a small phone screen depends on
 * the track's own styling. The A−/A+ controls step this value and apply it
 * via `PlayerView.getSubtitleView().setTextSize()`.
 */
object SubtitleTextSize {
    const val DEFAULT_SP: Float = 17f
    const val MIN_SP: Float = 12f
    const val MAX_SP: Float = 32f
    const val STEP_SP: Float = 2f

    fun bigger(current: Float): Float = (current + STEP_SP).coerceAtMost(MAX_SP)

    fun smaller(current: Float): Float = (current - STEP_SP).coerceAtLeast(MIN_SP)

    fun clamp(value: Float): Float = value.coerceIn(MIN_SP, MAX_SP)
}
