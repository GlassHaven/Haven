package sh.haven.feature.preview.video

import org.junit.Assert.assertEquals
import org.junit.Test

class SubtitleTextSizeTest {

    @Test
    fun `bigger steps up by 2sp`() {
        assertEquals(19f, SubtitleTextSize.bigger(17f), 0.001f)
    }

    @Test
    fun `smaller steps down by 2sp`() {
        assertEquals(15f, SubtitleTextSize.smaller(17f), 0.001f)
    }

    @Test
    fun `bigger saturates at max`() {
        assertEquals(SubtitleTextSize.MAX_SP, SubtitleTextSize.bigger(SubtitleTextSize.MAX_SP), 0.001f)
        assertEquals(SubtitleTextSize.MAX_SP, SubtitleTextSize.bigger(31f), 0.001f)
    }

    @Test
    fun `smaller saturates at min`() {
        assertEquals(SubtitleTextSize.MIN_SP, SubtitleTextSize.smaller(SubtitleTextSize.MIN_SP), 0.001f)
        assertEquals(SubtitleTextSize.MIN_SP, SubtitleTextSize.smaller(13f), 0.001f)
    }

    @Test
    fun `clamp keeps in range`() {
        assertEquals(SubtitleTextSize.MIN_SP, SubtitleTextSize.clamp(5f), 0.001f)
        assertEquals(SubtitleTextSize.MAX_SP, SubtitleTextSize.clamp(99f), 0.001f)
        assertEquals(20f, SubtitleTextSize.clamp(20f), 0.001f)
    }
}
