package sh.haven.core.ffmpeg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HlsTranscodePlannerTest {

    private fun videoFlat(
        ordinal: Int = 0,
        index: Int = ordinal,
        codec: String = "h264",
        profile: String = "Main",
        level: Int = 40,
        pixFmt: String = "yuv420p",
        width: Int = 1920,
        height: Int = 1080,
        fps: String = "30/1",
        attachedPic: Int = 0,
    ): String = """
        streams.stream.$ordinal.index=$index
        streams.stream.$ordinal.codec_name="$codec"
        streams.stream.$ordinal.profile="$profile"
        streams.stream.$ordinal.codec_type="video"
        streams.stream.$ordinal.width=$width
        streams.stream.$ordinal.height=$height
        streams.stream.$ordinal.pix_fmt="$pixFmt"
        streams.stream.$ordinal.level=$level
        streams.stream.$ordinal.r_frame_rate="$fps"
        streams.stream.$ordinal.avg_frame_rate="$fps"
        streams.stream.$ordinal.disposition.attached_pic=$attachedPic
    """.trimIndent()

    private fun audioFlat(
        ordinal: Int = 1,
        index: Int = ordinal,
        codec: String = "aac",
        profile: String = "LC",
        sampleRate: Int = 48000,
        channels: Int = 2,
    ): String = """
        streams.stream.$ordinal.index=$index
        streams.stream.$ordinal.codec_name="$codec"
        streams.stream.$ordinal.profile="$profile"
        streams.stream.$ordinal.codec_type="audio"
        streams.stream.$ordinal.sample_rate="$sampleRate"
        streams.stream.$ordinal.channels=$channels
        streams.stream.$ordinal.r_frame_rate="0/0"
        streams.stream.$ordinal.avg_frame_rate="0/0"
        streams.stream.$ordinal.disposition.attached_pic=0
    """.trimIndent()

    @Test
    fun `compatible H264 Main 1080p and stereo AAC-LC remux with stream copy`() {
        val probe = videoFlat() + "\n" + audioFlat()
        val plan = HlsTranscodePlanner.plan(probe)
        assertTrue(plan.hasRealVideo)
        assertTrue(plan.hasAudio)
        assertTrue(plan.copyVideo)
        assertTrue(plan.copyAudio)

        val args = HlsTranscodePlanner.buildHlsArgs("/in.mkv", "/tmp/seg%03d.ts", "/tmp/stream.m3u8", plan)
        assertTrue(args.containsSlice(listOf("-map", "0:0")))
        assertTrue(args.containsSlice(listOf("-map", "0:1")))
        assertTrue(args.containsSlice(listOf("-c:v", "copy")))
        assertTrue(args.containsSlice(listOf("-c:a", "copy")))
        assertFalse(args.contains("libx264"))
        assertFalse(args.contains("-vf"))
        assertFalse(args.contains("-r"))
    }

    @Test
    fun `portrait H264 High 1080x1920 at 29_97fps copies video and mono AAC-LC`() {
        val probe = videoFlat(profile = "High", width = 1080, height = 1920, fps = "30000/1001") +
            "\n" + audioFlat(sampleRate = 44100, channels = 1)
        val plan = HlsTranscodePlanner.plan(probe)
        assertTrue(plan.copyVideo)
        assertTrue(plan.copyAudio)
    }

    @Test
    fun `constrained baseline copies at 720p but transcodes above 720p`() {
        val ok720 = HlsTranscodePlanner.plan(videoFlat(profile = "Constrained Baseline", width = 1280, height = 720))
        assertTrue(ok720.copyVideo)

        val bad1080 = HlsTranscodePlanner.plan(videoFlat(profile = "Constrained Baseline", width = 1920, height = 1080))
        assertFalse(bad1080.copyVideo)
    }

    @Test
    fun `incompatible video falls back to libx264 while still copying compatible AAC`() {
        val cases = listOf(
            videoFlat(codec = "hevc"),
            videoFlat(pixFmt = "yuv420p10le"),
            videoFlat(width = 3840, height = 2160),
            videoFlat(fps = "60/1"),
            videoFlat(level = 51),
        )
        for (v in cases) {
            val plan = HlsTranscodePlanner.plan(v + "\n" + audioFlat())
            assertFalse("expected transcode for:\n$v", plan.copyVideo)
            assertTrue(plan.copyAudio)
            val args = HlsTranscodePlanner.buildHlsArgs("/in.mp4", "/tmp/seg%03d.ts", "/tmp/stream.m3u8", plan)
            assertTrue(args.containsSlice(listOf("-c:v", "libx264")))
            assertTrue(args.containsSlice(listOf("-profile:v", "main")))
            assertTrue(args.containsSlice(listOf("-c:a", "copy")))
        }
    }

    @Test
    fun `multichannel AAC, HE-AAC, and Opus transcode audio`() {
        val cases = listOf(
            audioFlat(channels = 6),
            audioFlat(profile = "HE-AAC"),
            audioFlat(codec = "opus"),
            audioFlat(sampleRate = 96000),
        )
        for (a in cases) {
            val plan = HlsTranscodePlanner.plan(videoFlat() + "\n" + a)
            assertTrue(plan.copyVideo)
            assertFalse("expected audio transcode for:\n$a", plan.copyAudio)
            val args = HlsTranscodePlanner.buildHlsArgs("/in.mkv", "/tmp/seg%03d.ts", "/tmp/stream.m3u8", plan)
            assertTrue(args.containsSlice(listOf("-c:v", "copy")))
            assertTrue(args.containsSlice(listOf("-c:a", "aac", "-b:a", "128k")))
        }
    }

    @Test
    fun `attached cover art does not hide real video stream`() {
        val probe = videoFlat(ordinal = 0, index = 0, codec = "mjpeg", profile = "", attachedPic = 1) +
            "\n" + videoFlat(ordinal = 1, index = 1) +
            "\n" + audioFlat(ordinal = 2, index = 2)
        val plan = HlsTranscodePlanner.plan(probe)
        assertTrue(plan.hasRealVideo)
        assertEquals(1, plan.videoStreamIndex)
        assertEquals(2, plan.audioStreamIndex)
        assertTrue(plan.copyVideo)
        assertTrue(plan.copyAudio)
    }

    @Test
    fun `audio-only file with cover art copies AAC audio stream`() {
        val probe = videoFlat(ordinal = 0, index = 0, codec = "mjpeg", attachedPic = 1) +
            "\n" + audioFlat(ordinal = 1, index = 1)
        val plan = HlsTranscodePlanner.plan(probe)
        assertFalse(plan.hasRealVideo)
        assertTrue(plan.hasAudio)
        assertTrue(plan.copyAudio)
        val args = HlsTranscodePlanner.buildHlsArgs("/in.m4a", "/tmp/seg%03d.ts", "/tmp/stream.m3u8", plan)
        assertTrue(args.containsSlice(listOf("-map", "0:1")))
        assertTrue(args.containsSlice(listOf("-c:a", "copy")))
    }

    @Test
    fun `empty probe output falls back safely to audio transcode`() {
        val plan = HlsTranscodePlanner.plan("")
        assertFalse(plan.hasRealVideo)
        assertFalse(plan.hasAudio)
        assertFalse(plan.copyVideo)
        assertFalse(plan.copyAudio)
        val args = HlsTranscodePlanner.buildHlsArgs("/in.bin", "/tmp/seg%03d.ts", "/tmp/stream.m3u8", plan)
        assertTrue(args.containsSlice(listOf("-map", "0:a:0?")))
        assertTrue(args.containsSlice(listOf("-c:a", "aac", "-b:a", "128k")))
    }

    private fun List<String>.containsSlice(slice: List<String>): Boolean {
        if (slice.size > size) return false
        return (0..size - slice.size).any { subList(it, it + slice.size) == slice }
    }
}
