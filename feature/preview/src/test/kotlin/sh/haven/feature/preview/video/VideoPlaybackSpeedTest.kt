package sh.haven.feature.preview.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoPlaybackSpeedTest {

    @Test
    fun `formatLabel renders compact integer and fractional multipliers`() {
        assertEquals("0.25×", VideoPlaybackSpeed.formatLabel(0.25f))
        assertEquals("0.5×", VideoPlaybackSpeed.formatLabel(0.5f))
        assertEquals("0.75×", VideoPlaybackSpeed.formatLabel(0.75f))
        assertEquals("1×", VideoPlaybackSpeed.formatLabel(1.0f))
        assertEquals("1.25×", VideoPlaybackSpeed.formatLabel(1.25f))
        assertEquals("1.5×", VideoPlaybackSpeed.formatLabel(1.5f))
        assertEquals("1.75×", VideoPlaybackSpeed.formatLabel(1.75f))
        assertEquals("2×", VideoPlaybackSpeed.formatLabel(2.0f))
    }

    @Test
    fun `next cycles through presets and wraps from 2x back to 0_25x`() {
        assertEquals(1.25f, VideoPlaybackSpeed.next(1.0f), 0.001f)
        assertEquals(1.5f, VideoPlaybackSpeed.next(1.25f), 0.001f)
        assertEquals(0.25f, VideoPlaybackSpeed.next(2.0f), 0.001f)
        assertEquals(0.25f, VideoPlaybackSpeed.next(3.3f), 0.001f)
    }

    @Test
    fun `clamp bounds arbitrary values to supported preset range`() {
        assertEquals(0.25f, VideoPlaybackSpeed.clamp(0.1f), 0.001f)
        assertEquals(2.0f, VideoPlaybackSpeed.clamp(4.0f), 0.001f)
        assertEquals(1.5f, VideoPlaybackSpeed.clamp(1.5f), 0.001f)
    }

    @Test
    fun `matches compares speeds within tolerance`() {
        assertTrue(VideoPlaybackSpeed.matches(1.0f, 1.004f))
        assertFalse(VideoPlaybackSpeed.matches(1.0f, 1.25f))
    }
}
