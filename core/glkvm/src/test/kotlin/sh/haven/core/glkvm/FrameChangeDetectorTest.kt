package sh.haven.core.glkvm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameChangeDetectorTest {

    private val w = 1920
    private val h = 1080
    private val cw = w / 2
    private val ch = h / 2

    private class Frame(val y: ByteArray, val u: ByteArray, val v: ByteArray) {
        fun copy() = Frame(y.copyOf(), u.copyOf(), v.copyOf())
    }

    private fun frame(): Frame {
        val f = Frame(ByteArray(w * h), ByteArray(cw * ch), ByteArray(cw * ch))
        for (i in f.y.indices) f.y[i] = (i * 31 + (i shr 7)).toByte()
        for (i in f.u.indices) f.u[i] = (i * 7).toByte()
        for (i in f.v.indices) f.v[i] = (i * 13).toByte()
        return f
    }

    private fun FrameChangeDetector.check(f: Frame) =
        isUnchanged(f.y, f.y.size, f.u, f.u.size, f.v, f.v.size)

    @Test
    fun `the first frame always counts as changed`() {
        assertFalse(FrameChangeDetector().check(frame()))
    }

    @Test
    fun `an identical frame is unchanged, again and again`() {
        val d = FrameChangeDetector()
        val f = frame()
        assertFalse(d.check(f))
        assertTrue(d.check(f.copy()))
        assertTrue(d.check(f.copy()))
    }

    @Test
    fun `a one-byte luma change anywhere is detected`() {
        val f = frame()
        // First, middle and last byte of the plane: no sampling grid can skip these.
        for (pos in listOf(0, w * h / 2 + 3, w * h - 1)) {
            val d = FrameChangeDetector()
            d.check(f)
            val g = f.copy()
            g.y[pos] = (g.y[pos] + 1).toByte()
            assertFalse("luma byte $pos", d.check(g))
        }
    }

    @Test
    fun `a cursor-sized block moving one pixel is detected`() {
        val d = FrameChangeDetector()
        val f = frame()
        fun cursorAt(x: Int, y: Int): Frame {
            val g = Frame(ByteArray(w * h), ByteArray(cw * ch), ByteArray(cw * ch))
            for (row in 0 until 19) for (col in 0 until 12) g.y[(y + row) * w + x + col] = 0xEB.toByte()
            return g
        }
        assertFalse(d.check(cursorAt(500, 300)))
        assertTrue(d.check(cursorAt(500, 300)))
        assertFalse(d.check(cursorAt(501, 300)))
        assertFalse(d.check(cursorAt(501, 301)))
        assertTrue(d.check(cursorAt(501, 301)))
        // The reference was the unmodified source frame all along.
        assertFalse(d.check(f))
    }

    @Test
    fun `a chroma-only change is detected`() {
        val f = frame()
        val d = FrameChangeDetector()
        d.check(f)
        val g = f.copy()
        g.u[g.u.size - 1] = (g.u[g.u.size - 1] + 1).toByte()
        assertFalse(d.check(g))
        val k = g.copy()
        k.v[17] = (k.v[17] + 1).toByte()
        assertFalse(d.check(k))
    }

    @Test
    fun `bytes past the compared length are ignored`() {
        val d = FrameChangeDetector()
        val y = ByteArray(100) { it.toByte() }
        val u = ByteArray(40)
        val v = ByteArray(40)
        assertFalse(d.isUnchanged(y, 90, u, 30, v, 30))
        y[95] = 99 // stale tail beyond yLen
        u[35] = 99
        assertTrue(d.isUnchanged(y, 90, u, 30, v, 30))
    }

    @Test
    fun `a different frame size is a change even when the common bytes match`() {
        val d = FrameChangeDetector()
        val y = ByteArray(100)
        val c = ByteArray(25)
        assertFalse(d.isUnchanged(y, 100, c, 25, c, 25))
        assertFalse(d.isUnchanged(y, 64, c, 16, c, 16))
        assertTrue(d.isUnchanged(y, 64, c, 16, c, 16))
    }

    @Test
    fun `reset makes the next identical frame count as changed`() {
        val d = FrameChangeDetector()
        val f = frame()
        d.check(f)
        assertTrue(d.check(f))
        d.reset()
        assertFalse(d.check(f))
        assertTrue(d.check(f))
    }

    @Test
    fun `the reference is a copy, so reusing the caller's buffers does not hide a change`() {
        val d = FrameChangeDetector()
        val f = frame()
        d.check(f)
        // The decoder overwrites the same arrays for every frame.
        f.y[1234] = (f.y[1234] + 1).toByte()
        assertFalse(d.check(f))
        assertTrue(d.check(f))
    }
}
