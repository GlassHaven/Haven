package sh.haven.core.ui

/**
 * Default fraction of [viewSize] by which manual viewport panning/pinching may
 * pull a zoomed desktop edge inward away from the display bezel, making small
 * controls at far corners or edges reachable away from curved glass, rounded
 * screen corners, system gesture insets, and floating toolbars.
 *
 * Ramps linearly from `0` at `zoom = 1f` to the full allowance at `zoom >= 1.5f`
 * so pinching all the way back out to `1x` still re-centres cleanly (#738).
 */
const val DEFAULT_VIEWPORT_EDGE_OVERSCROLL_FRACTION = 0.30f

fun viewportEdgeOverscrollPx(
    viewSize: Float,
    zoom: Float,
    overscrollFraction: Float = DEFAULT_VIEWPORT_EDGE_OVERSCROLL_FRACTION,
): Float {
    if (viewSize <= 0f || zoom <= 1f || overscrollFraction <= 0f) return 0f
    val ramp = ((zoom - 1f) / 0.5f).coerceIn(0f, 1f)
    return viewSize * overscrollFraction * ramp
}

/**
 * Constrain a viewport pan so the zoomed content rectangle covers the viewport
 * (or allows up to [overscrollPx] of deliberate edge inset when zoomed in)
 * while still collapsing residual pan to `0` at `zoom = 1` (#738).
 *
 * @param pan current translation on this axis, in view pixels.
 * @param contentSize the content's fit-scaled size on this axis (before [zoom]).
 * @param viewSize viewport size on this axis.
 * @param zoom the applied scale factor.
 * @param overscrollPx optional inward margin (in view pixels) allowing a zoomed
 *   edge to be dragged away from the physical display bezel toward the centre.
 */
fun clampPanToCover(
    pan: Float,
    contentSize: Float,
    viewSize: Float,
    zoom: Float,
    overscrollPx: Float = 0f,
): Float {
    if (viewSize <= 0f || contentSize <= 0f || zoom <= 0f) return 0f
    val extra = overscrollPx.coerceAtLeast(0f)
    val maxPan = ((contentSize * zoom - viewSize) / 2f + extra).coerceAtLeast(0f)
    return pan.coerceIn(-maxPan, maxPan)
}
