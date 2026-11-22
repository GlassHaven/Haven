package sh.haven.core.glkvm

/**
 * Tells whether a decoded YUV frame is identical to the last one let through.
 *
 * A screen that is not changing still arrives as a steady stream of frames
 * (the encoder emits all-skip P-frames), and every one of them decodes to the
 * exact same pixels. Converting those to ARGB and repainting is the most
 * expensive part of the video path, so the decoder asks this class first and
 * drops a frame that matches.
 *
 * The check compares every byte of all three planes rather than a sample, so a
 * change of any size (a one-pixel cursor step, a blinking caret, a chroma-only
 * tint) is never mistaken for a repeat. On a static screen that costs one
 * linear pass over the planes, a small fraction of the colour conversion it
 * replaces, and on a changing screen the scan stops at the first differing
 * byte.
 *
 * Not thread-safe; one decoder output thread owns an instance.
 */
class FrameChangeDetector {
    private var y = ByteArray(0)
    private var u = ByteArray(0)
    private var v = ByteArray(0)
    private var yLen = -1
    private var uLen = -1
    private var vLen = -1

    /**
     * True when the first [yLen], [uLen] and [vLen] bytes of [y], [u] and [v]
     * equal the frame last reported as changed. Otherwise remembers this frame
     * as the new reference and returns false. The first frame, and the first
     * after [reset] or a size change, always count as changed.
     */
    fun isUnchanged(y: ByteArray, yLen: Int, u: ByteArray, uLen: Int, v: ByteArray, vLen: Int): Boolean {
        if (yLen == this.yLen && uLen == this.uLen && vLen == this.vLen &&
            same(y, this.y, yLen) && same(u, this.u, uLen) && same(v, this.v, vLen)
        ) {
            return true
        }
        this.y = remember(y, yLen, this.y)
        this.u = remember(u, uLen, this.u)
        this.v = remember(v, vLen, this.v)
        this.yLen = yLen
        this.uLen = uLen
        this.vLen = vLen
        return false
    }

    /** Forget the reference frame, so the next frame counts as changed (colour matrix or range switched). */
    fun reset() {
        yLen = -1
        uLen = -1
        vLen = -1
    }

    private fun remember(src: ByteArray, len: Int, old: ByteArray): ByteArray {
        val dst = if (old.size >= len) old else ByteArray(len)
        System.arraycopy(src, 0, dst, 0, len)
        return dst
    }

    private fun same(a: ByteArray, b: ByteArray, len: Int): Boolean {
        for (i in 0 until len) if (a[i] != b[i]) return false
        return true
    }
}
