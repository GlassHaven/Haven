package sh.haven.feature.preview.video

import org.junit.Assert.assertEquals
import org.junit.Test

class VideoTouchSeekTest {

    @Test
    fun `classifyDoubleTap splits left seek, center play-pause, and right seek zones`() {
        assertEquals(VideoDoubleTapAction.SEEK_BACK, VideoTouchSeek.classifyDoubleTap(100f, 1000f))
        assertEquals(VideoDoubleTapAction.SEEK_BACK, VideoTouchSeek.classifyDoubleTap(370f, 1000f))
        assertEquals(VideoDoubleTapAction.TOGGLE_PLAY_PAUSE, VideoTouchSeek.classifyDoubleTap(500f, 1000f))
        assertEquals(VideoDoubleTapAction.SEEK_FORWARD, VideoTouchSeek.classifyDoubleTap(630f, 1000f))
        assertEquals(VideoDoubleTapAction.SEEK_FORWARD, VideoTouchSeek.classifyDoubleTap(950f, 1000f))
        assertEquals(VideoDoubleTapAction.TOGGLE_PLAY_PAUSE, VideoTouchSeek.classifyDoubleTap(50f, 0f))
    }

    @Test
    fun `computeTargetPositionMs clamps to zero and known duration`() {
        assertEquals(0L, VideoTouchSeek.computeTargetPositionMs(4_000L, 60_000L, -10_000L))
        assertEquals(25_000L, VideoTouchSeek.computeTargetPositionMs(15_000L, 60_000L, 10_000L))
        assertEquals(60_000L, VideoTouchSeek.computeTargetPositionMs(55_000L, 60_000L, 10_000L))
        // Unknown/live duration (C.TIME_UNSET < 0) does not cap positive seek.
        assertEquals(65_000L, VideoTouchSeek.computeTargetPositionMs(55_000L, -1L, 10_000L))
    }

    @Test
    fun `accumulateFeedbackSeconds sums consecutive taps in same direction and resets on reversal`() {
        assertEquals(-10, VideoTouchSeek.accumulateFeedbackSeconds(0, -10))
        assertEquals(-20, VideoTouchSeek.accumulateFeedbackSeconds(-10, -10))
        assertEquals(10, VideoTouchSeek.accumulateFeedbackSeconds(-20, 10))
        assertEquals(20, VideoTouchSeek.accumulateFeedbackSeconds(10, 10))
        assertEquals("−20s", VideoTouchSeek.formatDeltaLabel(-20))
        assertEquals("+10s", VideoTouchSeek.formatDeltaLabel(10))
    }
}
