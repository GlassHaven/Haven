package sh.haven.core.glkvm

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Colour accuracy and plane-layout handling of [YuvToArgb]. */
class YuvToArgbTest {

    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    private fun px(argb: Int) = intArrayOf((argb shr 16) and 0xFF, (argb shr 8) and 0xFF, argb and 0xFF)

    private fun assertRgb(expected: IntArray, argb: Int, tol: Int = 2) {
        assertEquals(0xFF, (argb ushr 24) and 0xFF)
        val got = px(argb)
        for (i in 0..2) assertTrue("channel $i expected ${expected[i]} got ${got[i]}", kotlin.math.abs(expected[i] - got[i]) <= tol)
    }

    /** 2x2 frame of one flat colour, planar chroma. */
    private fun flat(y: Int, u: Int, v: Int, m: YuvToArgb.Matrix, full: Boolean): Int {
        val out = IntArray(4)
        YuvToArgb.convert(
            ByteArray(4) { y.toByte() }, 2,
            byteArrayOf(u.toByte()), 0, byteArrayOf(v.toByte()), 0, 1, 1,
            2, 0, 2, m, full, out,
        )
        return out[0]
    }

    @Test
    fun `limited range black and white map to full swing`() {
        assertRgb(intArrayOf(0, 0, 0), flat(16, 128, 128, YuvToArgb.Matrix.BT709, false))
        assertRgb(intArrayOf(255, 255, 255), flat(235, 128, 128, YuvToArgb.Matrix.BT709, false))
    }

    @Test
    fun `BT709 limited primaries`() {
        assertRgb(intArrayOf(255, 0, 0), flat(63, 102, 240, YuvToArgb.Matrix.BT709, false), tol = 3)
        assertRgb(intArrayOf(0, 255, 0), flat(173, 42, 26, YuvToArgb.Matrix.BT709, false), tol = 3)
        assertRgb(intArrayOf(0, 0, 255), flat(32, 240, 118, YuvToArgb.Matrix.BT709, false), tol = 3)
    }

    @Test
    fun `BT601 limited red`() {
        assertRgb(intArrayOf(255, 0, 0), flat(81, 90, 240, YuvToArgb.Matrix.BT601, false), tol = 3)
    }

    @Test
    fun `full range passes luma straight through`() {
        assertRgb(intArrayOf(0, 0, 0), flat(0, 128, 128, YuvToArgb.Matrix.BT709, true))
        assertRgb(intArrayOf(255, 255, 255), flat(255, 128, 128, YuvToArgb.Matrix.BT709, true))
        assertRgb(intArrayOf(128, 128, 128), flat(128, 128, 128, YuvToArgb.Matrix.BT601, true))
    }

    @Test
    fun `out of range input is clamped not wrapped`() {
        assertRgb(intArrayOf(255, 255, 255), flat(255, 128, 128, YuvToArgb.Matrix.BT709, false))
        assertRgb(intArrayOf(0, 0, 0), flat(0, 128, 128, YuvToArgb.Matrix.BT709, false))
    }

    @Test
    fun `interleaved chroma gives the same pixels as planar chroma`() {
        val w = 4
        val h = 4
        val y = ByteArray(w * h) { (40 + it * 9).toByte() }
        val us = b(100, 130, 150, 90)
        val vs = b(120, 200, 60, 128)
        val planar = IntArray(w * h)
        YuvToArgb.convert(y, w, us, 0, vs, 0, 2, 1, w, 0, h, YuvToArgb.Matrix.BT709, false, planar)

        // NV12-style: U and V alternate in one buffer, pixelStride 2.
        val uv = ByteArray(8)
        for (i in 0 until 4) { uv[i * 2] = us[i]; uv[i * 2 + 1] = vs[i] }
        val inter = IntArray(w * h)
        YuvToArgb.convert(y, w, uv, 0, uv, 1, 4, 2, w, 0, h, YuvToArgb.Matrix.BT709, false, inter)
        assertArrayEquals(planar, inter)
    }

    @Test
    fun `row bands converted separately equal one pass`() {
        val w = 6
        val h = 8
        val y = ByteArray(w * h) { (16 + it * 3).toByte() }
        val u = ByteArray(3 * 4) { (90 + it * 5).toByte() }
        val v = ByteArray(3 * 4) { (200 - it * 7).toByte() }
        val whole = IntArray(w * h)
        YuvToArgb.convert(y, w, u, 0, v, 0, 3, 1, w, 0, h, YuvToArgb.Matrix.BT709, false, whole)
        val banded = IntArray(w * h)
        YuvToArgb.convert(y, w, u, 0, v, 0, 3, 1, w, 0, 4, YuvToArgb.Matrix.BT709, false, banded)
        YuvToArgb.convert(y, w, u, 0, v, 0, 3, 1, w, 4, h, YuvToArgb.Matrix.BT709, false, banded)
        assertArrayEquals(whole, banded)
    }

    @Test
    fun `odd width stays inside the chroma row`() {
        val out = IntArray(3 * 2)
        YuvToArgb.convert(
            ByteArray(6) { 120 }, 3,
            b(110, 140), 0, b(130, 100), 0, 2, 1,
            3, 0, 2, YuvToArgb.Matrix.BT709, false, out,
        )
        assertTrue(out.all { (it ushr 24) == 0xFF })
    }
}
