package sh.haven.app.agent

import android.content.Context
import android.os.Environment
import org.json.JSONObject
import sh.haven.core.ffmpeg.FfmpegExecutor
import sh.haven.core.ffmpeg.TranscodeCommand
import sh.haven.core.local.ProotManager
import sh.haven.core.local.proot.GuestToolCatalog
import sh.haven.core.mcp.McpError
import sh.haven.feature.sftp.GuestFfmpegCommands
import java.io.File

/**
 * Runs an MCP `convert_file` transcode using either Haven's bundled FFmpeg or
 * the PRoot Linux guest's `ffmpeg-tools` pack (#961).
 */
internal suspend fun runAgentMediaConvert(
    context: Context,
    ffmpegExecutor: FfmpegExecutor,
    prootManager: ProotManager,
    args: JSONObject,
): JSONObject {
    val sourceUrl = args.optString("sourceUrl").ifEmpty {
        throw McpError(-32602, "Missing required argument: sourceUrl")
    }
    val container = args.optString("container").ifEmpty {
        throw McpError(-32602, "Missing required argument: container")
    }
    val videoEncoder = args.optString("videoEncoder", "copy").ifEmpty { "copy" }
    val audioEncoder = args.optString("audioEncoder", "copy").ifEmpty { "copy" }
    val preferGuest = args.optBoolean("useGuestFfmpeg", false)
    val guestReady = prootManager.isRootfsInstalled &&
        GuestToolCatalog.FFMPEG_TOOLS.isToolPresent(prootManager.activeRootfsDir, "ffmpeg")
    val useGuest = when {
        preferGuest -> {
            if (!guestReady) {
                throw McpError(
                    -32603,
                    "Guest Linux ffmpeg is not installed in the active PRoot distro (install the ffmpeg-tools pack first)",
                )
            }
            true
        }
        ffmpegExecutor.isAvailable() -> false
        guestReady -> true
        else -> throw McpError(-32603, "ffmpeg is not available in this build and guest ffmpeg is not installed")
    }
    val outputName = args.optString("outputName", "").ifEmpty {
        "agent-convert-${System.currentTimeMillis()}"
    }
    val started = System.currentTimeMillis()
    if (useGuest) {
        if (!prootManager.shareStorageWithGuest) {
            throw McpError(-32603, "Storage sharing with the Linux guest is disabled (enable share_storage_with_guest)")
        }
        @Suppress("DEPRECATION")
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val outputDir = File(downloadsDir, "haven-agent-convert").apply { mkdirs() }
        val outputFile = File(outputDir, "$outputName.$container")
        val cmd = TranscodeCommand(input = sourceUrl, output = outputFile.absolutePath)
            .videoCodec(videoEncoder)
            .audioCodec(audioEncoder)
            .build()
        val shellCmd = GuestFfmpegCommands.buildTranscodeCommand(cmd)
        val (output, exitCode) = prootManager.runCommandInProot(shellCmd, timeoutMs = 10 * 60_000L)
        val elapsedMs = System.currentTimeMillis() - started
        if (exitCode != 0) {
            val tail = output.lineSequence().toList().takeLast(8).joinToString("\n")
            throw McpError(-32603, "guest ffmpeg exit $exitCode: $tail")
        }
        return JSONObject().apply {
            put("outputPath", outputFile.absolutePath)
            put("sizeBytes", outputFile.length())
            put("durationMs", elapsedMs)
            put("container", container)
            put("videoEncoder", videoEncoder)
            put("audioEncoder", audioEncoder)
            put("backend", "guest")
        }
    }
    val outputDir = File(context.cacheDir, "agent-convert").apply { mkdirs() }
    val outputFile = File(outputDir, "$outputName.$container")
    val cmd = TranscodeCommand(input = sourceUrl, output = outputFile.absolutePath)
        .videoCodec(videoEncoder)
        .audioCodec(audioEncoder)
        .build()
    val result = ffmpegExecutor.execute(cmd)
    val elapsedMs = System.currentTimeMillis() - started
    if (result.exitCode != 0) {
        val tail = result.stderr.lineSequence().toList().takeLast(8).joinToString("\n")
        throw McpError(-32603, "ffmpeg exit ${result.exitCode}: $tail")
    }
    return JSONObject().apply {
        put("outputPath", outputFile.absolutePath)
        put("sizeBytes", outputFile.length())
        put("durationMs", elapsedMs)
        put("container", container)
        put("videoEncoder", videoEncoder)
        put("audioEncoder", audioEncoder)
        put("backend", "bundled")
    }
}
