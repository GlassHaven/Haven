package sh.haven.feature.sftp

import sh.haven.core.security.posixShellQuote

/**
 * Pure command and path helpers for optional guest-side ffmpeg (#961).
 *
 * Bundled ffmpeg remains the default; this path lets proot guests with the
 * `ffmpeg-tools` pack transcode or probe loopback bridge URLs (`127.0.0.1`)
 * and write outputs directly into shared storage paths visible inside proot.
 * Host-side callers own the `SftpStreamServer.release(...)` teardown in
 * `finally`, so the guest never needs `curl` to drop the bridge entry.
 */
object GuestFfmpegCommands {

    fun buildTranscodeCommand(args: List<String>): String = buildString {
        append("ffmpeg")
        for (arg in args) {
            append(' ').append(posixShellQuote(arg))
        }
        append(" < /dev/null")
    }

    fun buildProbeCommand(args: List<String>): String = buildString {
        append("ffprobe")
        for (arg in args) {
            append(' ').append(posixShellQuote(arg))
        }
        append(" < /dev/null")
    }

    /**
     * Resolve an output file path visible at the same path inside proot
     * (`/storage/` or `/sdcard/`), or null when the target directory is not
     * reachable verbatim by the guest.
     */
    fun resolveGuestOutputPath(
        downloadsDir: String,
        outName: String,
        sourcePath: String?,
        destination: ConvertDestination,
        isLocalProfile: Boolean,
        isSharedSource: Boolean,
    ): String? {
        val dir = if (isSharedSource || destination == ConvertDestination.DOWNLOADS) {
            downloadsDir
        } else if (isLocalProfile && !sourcePath.isNullOrEmpty()) {
            sourcePath.substringBeforeLast('/', "").ifEmpty { "/" }
        } else {
            return null
        }
        val cleanDir = dir.trimEnd('/')
        val full = if (cleanDir.isEmpty()) "/$outName" else "$cleanDir/$outName"
        return full.takeIf(::isGuestVisiblePath)
    }
}
