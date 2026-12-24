package sh.haven.core.glkvm

/**
 * Integer YUV 4:2:0 to packed ARGB conversion for decoded video frames.
 *
 * Works on plain byte arrays so it can be tested on the JVM and run on several
 * row bands in parallel ([convert] takes a row range). The planes are the
 * tightly copied crop window of the decoder's output image: the luma plane has
 * [yStride] bytes per row; both chroma planes have [cStride] bytes per row and
 * one sample every [cPixelStride] bytes (1 for planar I420, 2 for NV12/NV21
 * style interleaving, where U and V are offsets into the same bytes).
 */
object YuvToArgb {

    /** Which RGB matrix the stream was encoded with. */
    enum class Matrix { BT601, BT709 }

    /**
     * Convert rows `[rowStart, rowEnd)` into [out], which holds `width * height`
     * ints, row-major. Bands never overlap in what they write, so different
     * ranges can run on different threads.
     *
     * Odd [width] is handled; the last luma column reuses the last chroma sample.
     */
    fun convert(
        y: ByteArray,
        yStride: Int,
        u: ByteArray,
        uOffset: Int,
        v: ByteArray,
        vOffset: Int,
        cStride: Int,
        cPixelStride: Int,
        width: Int,
        rowStart: Int,
        rowEnd: Int,
        matrix: Matrix,
        fullRange: Boolean,
        out: IntArray,
    ) {
        // Fixed-point (x256) coefficients. Limited range scales luma by 255/219.
        val yMul: Int
        val yOff: Int
        val rv: Int
        val gu: Int
        val gv: Int
        val bu: Int
        if (fullRange) {
            yMul = 256; yOff = 0
            if (matrix == Matrix.BT709) { rv = 403; gu = 48; gv = 120; bu = 475 }
            else { rv = 359; gu = 88; gv = 183; bu = 454 }
        } else {
            yMul = 298; yOff = 16
            if (matrix == Matrix.BT709) { rv = 459; gu = 55; gv = 136; bu = 541 }
            else { rv = 409; gu = 100; gv = 208; bu = 516 }
        }

        for (row in rowStart until rowEnd) {
            val yRow = row * yStride
            val cRow = (row shr 1) * cStride
            val outRow = row * width
            for (x in 0 until width) {
                val ci = cRow + (x shr 1) * cPixelStride
                val d = (u[uOffset + ci].toInt() and 0xFF) - 128
                val e = (v[vOffset + ci].toInt() and 0xFF) - 128
                val c = yMul * ((y[yRow + x].toInt() and 0xFF) - yOff) + 128
                var r = (c + rv * e) shr 8
                var g = (c - gu * d - gv * e) shr 8
                var b = (c + bu * d) shr 8
                if (r < 0) r = 0 else if (r > 255) r = 255
                if (g < 0) g = 0 else if (g > 255) g = 255
                if (b < 0) b = 0 else if (b > 255) b = 255
                out[outRow + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }
}
