package sh.haven.feature.sftp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GuestFfmpegCommandsTest {

    @Test
    fun `buildTranscodeCommand quotes arguments and closes stdin`() {
        val cmd = GuestFfmpegCommands.buildTranscodeCommand(
            listOf("-y", "-i", "http://127.0.0.1:42000/tok/shared/a b'c.mp4", "-c:v", "copy", "/storage/emulated/0/Download/out file.mp4"),
        )
        assertEquals(
            "ffmpeg '-y' '-i' 'http://127.0.0.1:42000/tok/shared/a b'\\''c.mp4' '-c:v' 'copy' '/storage/emulated/0/Download/out file.mp4' < /dev/null",
            cmd,
        )
    }

    @Test
    fun `buildProbeCommand quotes arguments and closes stdin`() {
        val cmd = GuestFfmpegCommands.buildProbeCommand(
            listOf("-v", "error", "http://127.0.0.1:42000/tok/clip.mp4"),
        )
        assertEquals(
            "ffprobe '-v' 'error' 'http://127.0.0.1:42000/tok/clip.mp4' < /dev/null",
            cmd,
        )
    }

    @Test
    fun `resolveGuestOutputPath allows only guest-visible paths`() {
        assertEquals(
            "/storage/emulated/0/Download/clip_converted.mp4",
            GuestFfmpegCommands.resolveGuestOutputPath(
                downloadsDir = "/storage/emulated/0/Download",
                outName = "clip_converted.mp4",
                sourcePath = "http://127.0.0.1:42000/tok/clip.mp4",
                destination = ConvertDestination.SOURCE_FOLDER,
                isLocalProfile = false,
                isSharedSource = true,
            ),
        )
        assertEquals(
            "/sdcard/Movies/clip_converted.mp4",
            GuestFfmpegCommands.resolveGuestOutputPath(
                downloadsDir = "/storage/emulated/0/Download",
                outName = "clip_converted.mp4",
                sourcePath = "/sdcard/Movies/clip.mkv",
                destination = ConvertDestination.SOURCE_FOLDER,
                isLocalProfile = true,
                isSharedSource = false,
            ),
        )
        assertNull(
            GuestFfmpegCommands.resolveGuestOutputPath(
                downloadsDir = "/data/user/0/sh.haven.app/cache",
                outName = "clip_converted.mp4",
                sourcePath = null,
                destination = ConvertDestination.DOWNLOADS,
                isLocalProfile = false,
                isSharedSource = true,
            ),
        )
        assertNull(
            GuestFfmpegCommands.resolveGuestOutputPath(
                downloadsDir = "/storage/emulated/0/Download",
                outName = "clip_converted.mp4",
                sourcePath = "/home/user/clip.mkv",
                destination = ConvertDestination.SOURCE_FOLDER,
                isLocalProfile = false,
                isSharedSource = false,
            ),
        )
    }
}
