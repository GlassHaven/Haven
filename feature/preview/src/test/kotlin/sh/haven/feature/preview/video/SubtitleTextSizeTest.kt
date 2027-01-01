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
    fun `smaller saturates at min and allows shrinking well below 12sp (#961)`() {
        assertEquals(7f, SubtitleTextSize.MIN_SP, 0.001f)
        assertEquals(SubtitleTextSize.MIN_SP, SubtitleTextSize.smaller(SubtitleTextSize.MIN_SP), 0.001f)
        assertEquals(SubtitleTextSize.MIN_SP, SubtitleTextSize.smaller(8f), 0.001f)
    }

    @Test
    fun `toViewportFraction scales around Media3 DEFAULT_TEXT_SIZE_FRACTION 0_0533 (#961)`() {
        assertEquals(0.0533f, SubtitleTextSize.toViewportFraction(SubtitleTextSize.DEFAULT_SP), 0.0001f)
        assertEquals(0.0533f * (7f / 17f), SubtitleTextSize.toViewportFraction(7f), 0.0001f)
        assertEquals(true, SubtitleTextSize.shouldApplyEmbeddedFontSizes(SubtitleTextSize.DEFAULT_SP))
        assertEquals(false, SubtitleTextSize.shouldApplyEmbeddedFontSizes(13f))
    }

    @Test
    fun `clamp keeps in range`() {
        assertEquals(SubtitleTextSize.MIN_SP, SubtitleTextSize.clamp(5f), 0.001f)
        assertEquals(SubtitleTextSize.MAX_SP, SubtitleTextSize.clamp(99f), 0.001f)
        assertEquals(20f, SubtitleTextSize.clamp(20f), 0.001f)
    }
}
