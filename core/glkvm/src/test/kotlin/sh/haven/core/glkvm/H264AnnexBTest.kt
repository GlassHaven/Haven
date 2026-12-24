package sh.haven.core.glkvm

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Annex B splitting, access unit grouping and SPS parsing for the GLKVM H.264
 * stream. The SPS below is the one a GL.iNet device sends for its 1080p capture
 * (High profile, level 4.0).
 */
class H264AnnexBTest {

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    private val sc4 = bytes(0, 0, 0, 1)
    private val sc3 = bytes(0, 0, 1)

    private val sps = bytes(
        0x67, 0x64, 0xc0, 0x28, 0xac, 0x1b, 0x1a, 0xe0, 0x78, 0x02, 0x27, 0xe5, 0x9a, 0x80, 0x80,
        0x80, 0xa0, 0x00, 0x00, 0x03, 0x00, 0x20, 0x00, 0x00, 0x0f, 0x11, 0xe1, 0x10, 0x8d, 0xc0,
    )
    private val pps = bytes(0x68, 0xee, 0x31, 0xb2, 0x1b)

    /** An IDR slice with first_mb_in_slice = 0 (top bit of the byte after the header is 1). */
    private val idr = bytes(0x65, 0xb8, 0x00, 0x03, 0x00, 0x00, 0x42)

    /** A P slice with first_mb_in_slice = 0. */
    private val p1 = bytes(0x41, 0x9a, 0x21, 0x6c)

    /** A second slice of the same picture: first_mb_in_slice != 0 (top bit clear). */
    private val p1Slice2 = bytes(0x41, 0x4a, 0x01, 0x02)

    private fun split(chunks: List<ByteArray>): List<ByteArray> {
        val splitter = AnnexBNalSplitter()
        val out = mutableListOf<ByteArray>()
        for (c in chunks) splitter.feed(c, 0, c.size) { out.add(it) }
        return out
    }

    // -- splitter ------------------------------------------------------------

    @Test
    fun `splits mixed three and four byte start codes`() {
        val stream = sc4 + sps + sc4 + pps + sc3 + idr + sc4 + p1
        val nals = split(listOf(stream))
        // The last NAL has no following start code, so it is still pending.
        assertEquals(3, nals.size)
        assertArrayEquals(sps, nals[0])
        assertArrayEquals(pps, nals[1])
        assertArrayEquals(idr, nals[2])
    }

    @Test
    fun `byte at a time feeding yields the same units as one chunk`() {
        val stream = sc4 + sps + sc4 + pps + sc4 + idr + sc4 + p1 + sc4 + p1 + sc4
        val whole = split(listOf(stream))
        val dribble = split(stream.map { byteArrayOf(it) })
        assertEquals(whole.size, dribble.size)
        whole.indices.forEach { assertArrayEquals(whole[it], dribble[it]) }
        assertEquals(5, whole.size)
    }

    @Test
    fun `start code split across chunks is found`() {
        val a = sc4 + sps + bytes(0, 0)
        val b = bytes(1) + pps + sc4
        val nals = split(listOf(a, b))
        assertEquals(2, nals.size)
        assertArrayEquals(sps, nals[0])
        assertArrayEquals(pps, nals[1])
    }

    @Test
    fun `trailing zero padding and leading junk are dropped`() {
        val stream = bytes(9, 9, 9) + sc4 + pps + bytes(0, 0, 0) + sc4 + idr + sc4
        val nals = split(listOf(stream))
        assertEquals(2, nals.size)
        assertArrayEquals(pps, nals[0])
        assertArrayEquals(idr, nals[1])
    }

    @Test
    fun `large NAL larger than the initial buffer survives`() {
        val big = ByteArray(700_000) { if (it == 0) 0x65 else 0x55 }
        val nals = split(listOf(sc4 + big + sc4, sc4))
        assertEquals(1, nals.size)
        assertArrayEquals(big, nals[0])
    }

    // -- access units --------------------------------------------------------

    private fun assemble(vararg nals: ByteArray): List<AccessUnit> {
        val a = AccessUnitAssembler()
        return nals.mapNotNull { a.push(it) }
    }

    @Test
    fun `parameter sets and IDR form one key unit and each P slice is its own unit`() {
        val units = assemble(sps, pps, idr, p1, p1, p1)
        // The last unit is still open until another NAL arrives.
        assertEquals(3, units.size)
        assertTrue(units[0].isKeyFrame)
        assertEquals(3, units[0].nals.size)
        assertArrayEquals(sps, units[0].sps)
        assertArrayEquals(pps, units[0].pps)
        assertFalse(units[1].isKeyFrame)
        assertEquals(1, units[1].nals.size)
        assertTrue(units[1].hasPicture)
    }

    @Test
    fun `second slice of a picture stays in the same unit`() {
        val units = assemble(p1, p1Slice2, p1)
        assertEquals(1, units.size)
        assertEquals(2, units[0].nals.size)
    }

    @Test
    fun `SEI or AUD after a slice starts the next unit`() {
        val sei = bytes(0x06, 0x05, 0x01, 0x00)
        val aud = bytes(0x09, 0x10)
        val units = assemble(p1, sei, p1, aud, p1)
        assertEquals(2, units.size)
        assertEquals(1, units[0].nals.size)
        assertEquals(2, units[1].nals.size) // SEI + P
    }

    @Test
    fun `toAnnexB writes four byte start codes`() {
        val au = AccessUnit(listOf(sps, pps))
        assertArrayEquals(sc4 + sps + sc4 + pps, au.toAnnexB())
    }

    // -- SPS -----------------------------------------------------------------

    @Test
    fun `parses the 1080p High profile SPS from the device`() {
        val parsed = H264Sps.parse(sps)
        assertNotNull(parsed)
        assertEquals(1920, parsed!!.width)
        assertEquals(1080, parsed.height)
        assertEquals(100, parsed.profileIdc)
        assertEquals(1, parsed.chromaFormatIdc)
    }

    @Test
    fun `applies frame cropping to a 1088 row picture`() {
        val w = BitWriter()
        w.bits(66, 8); w.bits(0, 8); w.bits(40, 8) // baseline, level 4.0
        w.ue(0) // sps id
        w.ue(0) // log2_max_frame_num_minus4
        w.ue(2) // poc type 2
        w.ue(1) // max_num_ref_frames
        w.bits(0, 1) // gaps
        w.ue(1920 / 16 - 1)
        w.ue(1088 / 16 - 1)
        w.bits(1, 1) // frame_mbs_only
        w.bits(1, 1) // direct_8x8
        w.bits(1, 1) // cropping
        w.ue(0); w.ue(0); w.ue(0); w.ue(4) // bottom 4 units x 2 rows = 8
        w.bits(0, 1) // no VUI
        w.bits(1, 1) // rbsp stop bit
        val parsed = H264Sps.parse(bytes(0x67) + w.toByteArray())
        assertEquals(1920, parsed!!.width)
        assertEquals(1080, parsed.height)
    }

    @Test
    fun `truncated or non-SPS input is rejected`() {
        assertNull(H264Sps.parse(sps.copyOf(8)))
        assertNull(H264Sps.parse(pps))
        assertNull(H264Sps.parse(ByteArray(0)))
    }

    /** Minimal MSB-first bit writer for building test SPS payloads. */
    private class BitWriter {
        private val out = java.io.ByteArrayOutputStream()
        private var cur = 0
        private var n = 0

        fun bits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) {
                cur = (cur shl 1) or ((value shr i) and 1)
                if (++n == 8) {
                    out.write(cur); cur = 0; n = 0
                }
            }
        }

        fun ue(value: Int) {
            val v = value + 1
            val len = 32 - Integer.numberOfLeadingZeros(v)
            bits(0, len - 1)
            bits(v, len)
        }

        fun toByteArray(): ByteArray {
            while (n != 0) bits(0, 1)
            return out.toByteArray()
        }
    }
}
