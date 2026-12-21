package sh.haven.core.ffmpeg

/**
 * Pure stream-probe parser and HLS command builder (#961).
 *
 * Uses `ffprobe -of flat` output so unit tests run on the plain JVM without
 * Android's `org.json` stub. Conservative by design: a stream is copied only
 * when every field required for Android Chrome MSE / MediaCodec compatibility
 * is present and within safe bounds; otherwise it falls back to the existing
 * libx264 Main L4.0 / AAC 128k transcode.
 */
object HlsTranscodePlanner {

    private const val PROBE_ENTRIES =
        "stream=index,codec_type,codec_name,profile,level,pix_fmt,width,height,avg_frame_rate,r_frame_rate,channels,sample_rate:stream_disposition=attached_pic"

    private val FLAT_LINE = Regex("""^streams\.stream\.(\d+)\.([a-zA-Z0-9_.]+)=(.*)$""")
    private val COPY_AUDIO_RATES = setOf(22050, 24000, 32000, 44100, 48000)
    private const val MAX_COPY_FPS = 30.5

    data class StreamSummary(
        val index: Int,
        val codecType: String,
        val codecName: String? = null,
        val profile: String? = null,
        val level: Int? = null,
        val pixFmt: String? = null,
        val width: Int? = null,
        val height: Int? = null,
        val fps: Double? = null,
        val channels: Int? = null,
        val sampleRate: Int? = null,
        val isAttachedPic: Boolean = false,
    )

    data class Plan(
        val hasRealVideo: Boolean,
        val hasAudio: Boolean,
        val videoStreamIndex: Int?,
        val audioStreamIndex: Int?,
        val copyVideo: Boolean,
        val copyAudio: Boolean,
    )

    fun probeArgs(inputPath: String): List<String> = listOf(
        "-v", "error",
        "-show_entries", PROBE_ENTRIES,
        "-of", "flat",
        inputPath,
    )

    fun parseFlatProbe(output: String): List<StreamSummary> {
        val byOrdinal = sortedMapOf<Int, MutableMap<String, String>>()
        for (rawLine in output.lineSequence()) {
            val match = FLAT_LINE.matchEntire(rawLine.trim()) ?: continue
            val ordinal = match.groupValues[1].toIntOrNull() ?: continue
            val key = match.groupValues[2]
            val value = match.groupValues[3].trim().removeSurrounding("\"")
            byOrdinal.getOrPut(ordinal) { mutableMapOf() }[key] = value
        }
        return byOrdinal.values.mapNotNull { fields ->
            val codecType = fields["codec_type"]?.lowercase()?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val index = fields["index"]?.toIntOrNull() ?: return@mapNotNull null
            val fps = parseRational(fields["avg_frame_rate"])
                ?: parseRational(fields["r_frame_rate"])
            StreamSummary(
                index = index,
                codecType = codecType,
                codecName = fields["codec_name"]?.lowercase()?.takeIf { it.isNotEmpty() },
                profile = fields["profile"]?.lowercase()?.takeIf { it.isNotEmpty() },
                level = fields["level"]?.toIntOrNull(),
                pixFmt = fields["pix_fmt"]?.lowercase()?.takeIf { it.isNotEmpty() },
                width = fields["width"]?.toIntOrNull()?.takeIf { it > 0 },
                height = fields["height"]?.toIntOrNull()?.takeIf { it > 0 },
                fps = fps,
                channels = fields["channels"]?.toIntOrNull()?.takeIf { it > 0 },
                sampleRate = fields["sample_rate"]?.toIntOrNull()?.takeIf { it > 0 },
                isAttachedPic = fields["disposition.attached_pic"] == "1",
            )
        }
    }

    fun plan(probeOutput: String): Plan {
        val streams = parseFlatProbe(probeOutput)
        val video = streams.firstOrNull { it.codecType == "video" && !it.isAttachedPic }
        val audio = streams.firstOrNull { it.codecType == "audio" }
        return Plan(
            hasRealVideo = video != null,
            hasAudio = audio != null,
            videoStreamIndex = video?.index,
            audioStreamIndex = audio?.index,
            copyVideo = video != null && canCopyVideo(video),
            copyAudio = audio != null && canCopyAudio(audio),
        )
    }

    fun buildHlsArgs(
        inputPath: String,
        segmentPattern: String,
        playlistPath: String,
        plan: Plan,
    ): List<String> = buildList {
        add("-y")
        add("-i"); add(inputPath)
        if (plan.hasRealVideo) {
            add("-map"); add("0:${plan.videoStreamIndex ?: "v:0"}")
            if (plan.hasAudio) {
                add("-map"); add("0:${plan.audioStreamIndex ?: "a:0?"}")
                if (plan.copyAudio) {
                    add("-c:a"); add("copy")
                } else {
                    add("-c:a"); add("aac"); add("-b:a"); add("128k")
                }
            } else {
                add("-an")
            }
            if (plan.copyVideo) {
                add("-c:v"); add("copy")
            } else {
                // `ultrafast` disables CABAC + 8x8dct + weight_p and makes
                // libx264 write "Constrained Baseline" into the SPS regardless
                // of `-profile:v main`. Chrome's MSE rejects Constrained
                // Baseline > 720p, so `veryfast` is the cheapest preset that
                // honours Main profile.
                add("-c:v"); add("libx264")
                add("-preset"); add("veryfast")
                add("-profile:v"); add("main")
                add("-level"); add("4.0")
                add("-pix_fmt"); add("yuv420p")
                add("-vf"); add("scale='min(1920,iw)':'min(1080,ih)':force_original_aspect_ratio=decrease,scale=trunc(iw/2)*2:trunc(ih/2)*2")
                add("-r"); add("30")
            }
        } else {
            add("-map"); add("0:${plan.audioStreamIndex ?: "a:0?"}")
            if (plan.copyAudio) {
                add("-c:a"); add("copy")
            } else {
                add("-c:a"); add("aac"); add("-b:a"); add("128k")
            }
        }
        add("-f"); add("hls")
        add("-hls_time"); add("2")
        add("-hls_list_size"); add("0")
        add("-hls_playlist_type"); add("event")
        add("-hls_flags"); add("independent_segments")
        add("-hls_segment_filename"); add(segmentPattern)
        add(playlistPath)
    }

    private fun canCopyVideo(v: StreamSummary): Boolean {
        if (v.codecName != "h264") return false
        if (v.pixFmt != "yuv420p") return false
        val w = v.width ?: return false
        val h = v.height ?: return false
        val level = v.level ?: return false
        if (level !in 1..41) return false
        val fps = v.fps ?: return false
        if (fps <= 0.0 || fps > MAX_COPY_FPS) return false
        val longEdge = maxOf(w, h)
        val shortEdge = minOf(w, h)
        return when (v.profile) {
            "main", "high" -> longEdge <= 1920 && shortEdge <= 1080
            // Chrome MSE rejects Constrained Baseline above 720p.
            "baseline", "constrained baseline" -> longEdge <= 1280 && shortEdge <= 720
            else -> false
        }
    }

    private fun canCopyAudio(a: StreamSummary): Boolean {
        if (a.codecName != "aac") return false
        if (a.profile != null && a.profile != "lc") return false
        val ch = a.channels ?: return false
        if (ch !in 1..2) return false
        val sr = a.sampleRate ?: return false
        return sr in COPY_AUDIO_RATES
    }

    private fun parseRational(raw: String?): Double? {
        if (raw.isNullOrBlank() || raw == "0/0") return null
        val parts = raw.split('/')
        return when (parts.size) {
            1 -> parts[0].toDoubleOrNull()
            2 -> {
                val num = parts[0].toDoubleOrNull() ?: return null
                val den = parts[1].toDoubleOrNull() ?: return null
                if (den == 0.0) null else num / den
            }
            else -> null
        }
    }
}
