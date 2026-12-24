package sh.haven.core.glkvm

/**
 * Pure Annex B plumbing for the GLKVM live video stream: split the byte stream
 * into NAL units, group them into access units (one per frame), and read the
 * picture size out of the SPS so a decoder can be configured before its first
 * frame. No Android dependencies, so all of it is unit-testable on the JVM.
 */

/** One decodable frame's worth of NAL units (without start codes). */
class AccessUnit(val nals: List<ByteArray>) {

    /** True when the unit holds an IDR slice (a random access point). */
    val isKeyFrame: Boolean get() = nals.any { nalType(it) == NAL_IDR }

    /** First SPS in the unit, without start code, or null. */
    val sps: ByteArray? get() = nals.firstOrNull { nalType(it) == NAL_SPS }

    /** First PPS in the unit, without start code, or null. */
    val pps: ByteArray? get() = nals.firstOrNull { nalType(it) == NAL_PPS }

    /** True when the unit has at least one coded slice (otherwise it is parameter sets / SEI only). */
    val hasPicture: Boolean get() = nals.any { val t = nalType(it); t == NAL_SLICE || t == NAL_IDR }

    /** The unit as one Annex B buffer with 4-byte start codes, as MediaCodec input wants it. */
    fun toAnnexB(): ByteArray {
        var size = 0
        for (n in nals) size += START_CODE.size + n.size
        val out = ByteArray(size)
        var o = 0
        for (n in nals) {
            START_CODE.copyInto(out, o)
            o += START_CODE.size
            n.copyInto(out, o)
            o += n.size
        }
        return out
    }

    companion object {
        const val NAL_SLICE = 1
        const val NAL_IDR = 5
        const val NAL_SEI = 6
        const val NAL_SPS = 7
        const val NAL_PPS = 8
        const val NAL_AUD = 9
        const val NAL_PREFIX = 14

        val START_CODE = byteArrayOf(0, 0, 0, 1)

        fun nalType(nal: ByteArray): Int = if (nal.isEmpty()) -1 else nal[0].toInt() and 0x1F
    }
}

/**
 * Incremental Annex B splitter. Feed it arbitrary stream chunks; it emits each
 * NAL unit (header byte included, start code and trailing zero padding removed)
 * once the next start code shows the unit is complete. Bytes before the first
 * start code are discarded. Handles 3- and 4-byte start codes and codes that
 * straddle two chunks.
 */
class AnnexBNalSplitter {
    private var buf = ByteArray(INITIAL_CAPACITY)
    private var len = 0

    /** Index of the first byte of the NAL being collected, or -1 before the first start code. */
    private var nalStart = -1

    /** Where the next start-code scan resumes; always at least 2 bytes before [len] so a split code is seen. */
    private var scanPos = 0

    fun feed(data: ByteArray, offset: Int, length: Int, onNal: (ByteArray) -> Unit) {
        if (length <= 0) return
        if (len + length > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, len + length))
        data.copyInto(buf, len, offset, offset + length)
        len += length

        var i = scanPos
        while (i + 2 < len) {
            if (buf[i] == ZERO && buf[i + 1] == ZERO && buf[i + 2] == ONE) {
                if (nalStart >= 0) emit(nalStart, i, onNal)
                nalStart = i + 3
                i += 3
            } else {
                i++
            }
        }
        // Keep the unfinished NAL, or just the last two bytes while waiting for the first start code.
        val keepFrom = if (nalStart >= 0) nalStart else maxOf(0, i)
        if (keepFrom > 0) {
            buf.copyInto(buf, 0, keepFrom, len)
            len -= keepFrom
            i -= keepFrom
            if (nalStart >= 0) nalStart -= keepFrom
        }
        scanPos = maxOf(i, nalStart.coerceAtLeast(0))
    }

    private fun emit(from: Int, to: Int, onNal: (ByteArray) -> Unit) {
        var end = to
        // A 4-byte start code leaves one zero before the 00 00 01; trailing_zero_8bits may add more.
        while (end > from && buf[end - 1] == ZERO) end--
        if (end > from) onNal(buf.copyOfRange(from, end))
    }

    private companion object {
        const val INITIAL_CAPACITY = 256 * 1024
        const val ZERO: Byte = 0
        const val ONE: Byte = 1
    }
}

/**
 * Groups NAL units into access units. A new unit starts at an access unit
 * delimiter, SPS, PPS, SEI or prefix NAL that follows a coded slice, or at a
 * slice whose `first_mb_in_slice` is 0 when the current unit already holds one
 * (H.264 7.4.1.2.3). [push] returns the unit completed by the NAL, so a unit is
 * released when the first NAL of the next one arrives.
 */
class AccessUnitAssembler {
    private val pending = ArrayList<ByteArray>()
    private var hasSlice = false

    fun push(nal: ByteArray): AccessUnit? {
        val type = AccessUnit.nalType(nal)
        val startsNewUnit = hasSlice && when (type) {
            AccessUnit.NAL_AUD, AccessUnit.NAL_SEI, AccessUnit.NAL_SPS,
            AccessUnit.NAL_PPS, AccessUnit.NAL_PREFIX -> true
            AccessUnit.NAL_SLICE, AccessUnit.NAL_IDR -> firstMbInSliceIsZero(nal)
            else -> false
        }
        var done: AccessUnit? = null
        if (startsNewUnit) {
            done = AccessUnit(ArrayList(pending))
            pending.clear()
            hasSlice = false
        }
        pending.add(nal)
        if (type == AccessUnit.NAL_SLICE || type == AccessUnit.NAL_IDR) hasSlice = true
        return done
    }

    private fun firstMbInSliceIsZero(nal: ByteArray): Boolean =
        // first_mb_in_slice is ue(v); 0 codes as a single '1' bit, the top bit after the NAL header.
        nal.size > 1 && (nal[1].toInt() and 0x80) != 0
}

/** Coded picture size and chroma layout from a sequence parameter set. */
data class H264Sps(val width: Int, val height: Int, val profileIdc: Int, val chromaFormatIdc: Int) {
    companion object {
        private val HIGH_PROFILES = setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)

        /**
         * Parse [nal] (an SPS including its header byte). Returns null when it is
         * truncated or malformed. Frame cropping is applied, so a 1080-line
         * stream coded as 1088 rows reports 1080. VUI is not read.
         */
        fun parse(nal: ByteArray): H264Sps? = try {
            parseOrThrow(nal)
        } catch (_: IndexOutOfBoundsException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

        private fun parseOrThrow(nal: ByteArray): H264Sps? {
            if (AccessUnit.nalType(nal) != AccessUnit.NAL_SPS) return null
            val r = BitReader(unescape(nal, 1))
            val profile = r.bits(8)
            r.bits(8) // constraint flags + reserved
            r.bits(8) // level_idc
            r.ue() // seq_parameter_set_id
            var chroma = 1
            if (profile in HIGH_PROFILES) {
                chroma = r.ue()
                if (chroma == 3) r.bits(1) // separate_colour_plane_flag
                r.ue() // bit_depth_luma_minus8
                r.ue() // bit_depth_chroma_minus8
                r.bits(1) // qpprime_y_zero_transform_bypass_flag
                if (r.bits(1) == 1) { // seq_scaling_matrix_present_flag
                    val lists = if (chroma != 3) 8 else 12
                    for (i in 0 until lists) {
                        if (r.bits(1) == 1) skipScalingList(r, if (i < 6) 16 else 64)
                    }
                }
            }
            r.ue() // log2_max_frame_num_minus4
            when (r.ue()) { // pic_order_cnt_type
                0 -> r.ue() // log2_max_pic_order_cnt_lsb_minus4
                1 -> {
                    r.bits(1) // delta_pic_order_always_zero_flag
                    r.se() // offset_for_non_ref_pic
                    r.se() // offset_for_top_to_bottom_field
                    repeat(r.ue()) { r.se() } // offset_for_ref_frame[]
                }
            }
            r.ue() // max_num_ref_frames
            r.bits(1) // gaps_in_frame_num_value_allowed_flag
            val widthMbs = r.ue() + 1
            val heightMapUnits = r.ue() + 1
            val frameMbsOnly = r.bits(1)
            if (frameMbsOnly == 0) r.bits(1) // mb_adaptive_frame_field_flag
            r.bits(1) // direct_8x8_inference_flag
            var cropLeft = 0
            var cropRight = 0
            var cropTop = 0
            var cropBottom = 0
            if (r.bits(1) == 1) {
                cropLeft = r.ue()
                cropRight = r.ue()
                cropTop = r.ue()
                cropBottom = r.ue()
            }
            val cropUnitX = if (chroma == 0 || chroma == 3) 1 else 2
            val cropUnitY = (if (chroma == 1) 2 else 1) * (2 - frameMbsOnly)
            val width = widthMbs * 16 - cropUnitX * (cropLeft + cropRight)
            val height = (2 - frameMbsOnly) * heightMapUnits * 16 - cropUnitY * (cropTop + cropBottom)
            if (width <= 0 || height <= 0 || width > MAX_DIMENSION || height > MAX_DIMENSION) return null
            return H264Sps(width, height, profile, chroma)
        }

        private fun skipScalingList(r: BitReader, size: Int) {
            var last = 8
            var next = 8
            for (j in 0 until size) {
                if (next != 0) next = (last + r.se() + 256) % 256
                if (next != 0) last = next
            }
        }

        /** Strip emulation-prevention bytes (`00 00 03` -> `00 00`) from [nal] starting at [from]. */
        internal fun unescape(nal: ByteArray, from: Int): ByteArray {
            val out = ByteArray(nal.size - from)
            var o = 0
            var zeros = 0
            for (i in from until nal.size) {
                val b = nal[i].toInt() and 0xFF
                if (zeros >= 2 && b == 3) {
                    zeros = 0
                    continue
                }
                out[o++] = nal[i]
                zeros = if (b == 0) zeros + 1 else 0
            }
            return out.copyOf(o)
        }

        private const val MAX_DIMENSION = 16384
    }

    /** MSB-first bit reader with Exp-Golomb support. */
    internal class BitReader(private val data: ByteArray) {
        private var pos = 0

        fun bits(n: Int): Int {
            var v = 0
            repeat(n) {
                val byte = data[pos ushr 3].toInt()
                v = (v shl 1) or ((byte shr (7 - (pos and 7))) and 1)
                pos++
            }
            return v
        }

        fun ue(): Int {
            var zeros = 0
            while (bits(1) == 0) {
                zeros++
                require(zeros <= 31) { "bad Exp-Golomb code" }
            }
            return if (zeros == 0) 0 else ((1 shl zeros) - 1) + bits(zeros)
        }

        fun se(): Int {
            val k = ue()
            return if (k and 1 == 1) (k + 1) / 2 else -(k / 2)
        }
    }
}
