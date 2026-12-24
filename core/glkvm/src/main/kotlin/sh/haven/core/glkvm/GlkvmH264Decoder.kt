package sh.haven.core.glkvm

import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Hardware H.264 decoder for the GLKVM live stream: [AccessUnit]s in, packed
 * ARGB frames out through [sink].
 *
 * Same shape as the RDP AVC420 decoder: a persistent [MediaCodec] in byte-buffer
 * mode reading `COLOR_FormatYUV420Flexible` images, converted on the CPU into a
 * bitmap-ready array. Unlike RDP's blocking one-in/one-out call, input and
 * output run on separate threads: [decode] only queues, and an output thread
 * drains the codec. Every frame is decoded (P-frames need their references) but
 * only one per [minFrameIntervalMs] is converted and handed to [sink]; the rest
 * are released untouched. The converter is the expensive part at 1080p, so this
 * is what lets a 60 fps stream cost no more CPU than a 30 fps one.
 *
 * A frame identical to the last one shown (a static screen decodes to the same
 * pixels every time, see [FrameChangeDetector]) is not converted or passed to
 * [sink]; [onUnchanged] is called instead, so the caller still knows the stream
 * is alive and current.
 *
 * [sink] runs on the output thread. The array it receives is reused, so copy
 * out of it before returning. The codec is created on the first access unit
 * that carries an SPS, and rebuilt if a later SPS changes the picture size.
 *
 * Any codec or sink failure is remembered and rethrown as [DecoderException]
 * from the next [decode]; the caller should drop the decoder and fall back.
 */
class GlkvmH264Decoder(
    private val minFrameIntervalMs: Long,
    private val sink: (argb: IntArray, width: Int, height: Int) -> Unit,
    private val onUnchanged: () -> Unit = {},
) : Closeable {

    class DecoderException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

    @Volatile
    private var failure: Throwable? = null

    private var pipeline: Pipeline? = null
    private var ptsUs = 0L

    private val convertPool: Lazy<ExecutorService> = lazy {
        Executors.newFixedThreadPool(CONVERT_BANDS - 1) { r ->
            Thread(r, "glkvm-yuv").apply { isDaemon = true }
        }
    }

    /**
     * Queue one access unit. Units before the first SPS (a stream joined
     * mid-GOP) are dropped. Blocks briefly when the codec has no free input
     * buffer, and throws [DecoderException] if it stays full or has failed.
     */
    fun decode(au: AccessUnit) {
        failure?.let { throw DecoderException("decoder failed: ${it.message}", it) }
        val spsNal = au.sps
        if (spsNal != null) {
            val sps = H264Sps.parse(spsNal) ?: throw DecoderException("unreadable SPS")
            val current = pipeline
            if (current == null || current.width != sps.width || current.height != sps.height) {
                current?.close()
                pipeline = null
                val ppsNal = au.pps ?: throw DecoderException("SPS without PPS")
                pipeline = try {
                    Pipeline(sps, spsNal, ppsNal)
                } catch (e: Exception) {
                    throw DecoderException("cannot start decoder for ${sps.width}x${sps.height}: ${e.message}", e)
                }
            }
        }
        val p = pipeline ?: return
        if (!au.hasPicture) return
        p.queue(au.toAnnexB())
    }

    override fun close() {
        pipeline?.close()
        pipeline = null
        if (convertPool.isInitialized()) convertPool.value.shutdownNow()
    }

    private inner class Pipeline(sps: H264Sps, spsNal: ByteArray, ppsNal: ByteArray) : Closeable {
        val width = sps.width
        val height = sps.height
        private val codec: MediaCodec
        private val thread: Thread

        @Volatile
        private var running = true

        // Output thread state.
        private var lastDeliverNs = 0L
        private var matrix = defaultMatrix(height)
        private var fullRange = false
        private var yArr = ByteArray(0)
        private var uArr = ByteArray(0)
        private var vArr = ByteArray(0)
        private var argb = IntArray(0)
        private val changes = FrameChangeDetector()

        init {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(AccessUnit.START_CODE + spsNal))
                setByteBuffer("csd-1", ByteBuffer.wrap(AccessUnit.START_CODE + ppsNal))
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, width * height * 3 / 2)
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
                // Same low-latency hints the RDP AVC420 decoder sets (#477): the
                // standard key is ignored by many decoders, the vendor ones are
                // dropped silently where unknown.
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setInteger("vendor.qti-ext-dec-low-latency.enable", 1)
                setInteger("vendor.rtc-ext-dec-low-latency.enable", 1)
                setInteger("vendor.low-latency.enable", 1)
            }
            val mc = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            try {
                mc.configure(format, null, null, 0)
                mc.start()
            } catch (e: Exception) {
                runCatching { mc.release() }
                throw e
            }
            codec = mc
            Log.i(TAG, "H.264 decoder ${mc.codecInfo.name} started at ${width}x$height")
            thread = Thread(::drainOutput, "glkvm-h264-out").apply {
                isDaemon = true
                start()
            }
        }

        fun queue(data: ByteArray) {
            val deadline = System.nanoTime() + INPUT_WAIT_MS * 1_000_000L
            var index: Int
            while (true) {
                failure?.let { throw DecoderException("decoder failed: ${it.message}", it) }
                index = codec.dequeueInputBuffer(INPUT_POLL_US)
                if (index >= 0) break
                if (System.nanoTime() > deadline) throw DecoderException("no free decoder input buffer")
            }
            val buf = codec.getInputBuffer(index) ?: throw DecoderException("null decoder input buffer")
            if (data.size > buf.capacity()) {
                throw DecoderException("access unit of ${data.size} bytes exceeds decoder input ${buf.capacity()}")
            }
            buf.clear()
            buf.put(data)
            codec.queueInputBuffer(index, 0, data.size, ptsUs, 0)
            ptsUs += FRAME_INTERVAL_US
        }

        private fun drainOutput() {
            val info = MediaCodec.BufferInfo()
            try {
                while (running) {
                    val index = codec.dequeueOutputBuffer(info, OUTPUT_POLL_US)
                    when {
                        index >= 0 -> handleOutput(index, info)
                        index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> readColorInfo(codec.outputFormat)
                    }
                }
            } catch (e: Throwable) {
                if (running) {
                    Log.e(TAG, "H.264 output thread failed", e)
                    failure = e
                }
            }
        }

        private fun readColorInfo(format: MediaFormat) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
            val oldMatrix = matrix
            val oldFullRange = fullRange
            if (format.containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
                matrix = when (format.getInteger(MediaFormat.KEY_COLOR_STANDARD)) {
                    MediaFormat.COLOR_STANDARD_BT601_PAL,
                    MediaFormat.COLOR_STANDARD_BT601_NTSC -> YuvToArgb.Matrix.BT601
                    MediaFormat.COLOR_STANDARD_BT709,
                    MediaFormat.COLOR_STANDARD_BT2020 -> YuvToArgb.Matrix.BT709
                    else -> defaultMatrix(height)
                }
            }
            if (format.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                fullRange = format.getInteger(MediaFormat.KEY_COLOR_RANGE) == MediaFormat.COLOR_RANGE_FULL
            }
            // Same planes under another matrix or range are a different picture.
            if (matrix != oldMatrix || fullRange != oldFullRange) changes.reset()
        }

        private fun handleOutput(index: Int, info: MediaCodec.BufferInfo) {
            val now = System.nanoTime()
            val due = (now - lastDeliverNs) >= minFrameIntervalMs * 1_000_000L
            try {
                if (due && info.size > 0) {
                    val image = codec.getOutputImage(index)
                    if (image != null) {
                        try {
                            convertAndDeliver(image)
                        } finally {
                            image.close()
                        }
                        // Paces unchanged frames too, so a static screen is compared
                        // once per interval, not once per decoded frame.
                        lastDeliverNs = now
                    }
                }
            } finally {
                codec.releaseOutputBuffer(index, false)
            }
        }

        private fun convertAndDeliver(image: Image) {
            val crop = image.cropRect
            val w = if (crop.width() > 0) crop.width() else width
            val h = if (crop.height() > 0) crop.height() else height
            val left = crop.left
            val top = crop.top
            val cw = (w + 1) / 2
            val ch = (h + 1) / 2
            val planes = image.planes
            val uPs = planes[1].pixelStride

            if (yArr.size < w * h) yArr = ByteArray(w * h)
            if (uArr.size < cw * ch * uPs) uArr = ByteArray(cw * ch * uPs)
            if (vArr.size < cw * ch * uPs) vArr = ByteArray(cw * ch * uPs)
            if (argb.size != w * h) argb = IntArray(w * h)

            copyPlane(planes[0], left, top, w, h, yArr)
            copyPlane(planes[1], left / 2, top / 2, cw, ch, uArr)
            copyPlane(planes[2], left / 2, top / 2, cw, ch, vArr)

            val cLen = cw * ch * uPs
            if (changes.isUnchanged(yArr, w * h, uArr, cLen, vArr, cLen)) {
                onUnchanged()
                return
            }

            val cStride = cw * uPs
            val m = matrix
            val fr = fullRange
            val out = argb
            if (h < PARALLEL_MIN_HEIGHT || CONVERT_BANDS < 2) {
                YuvToArgb.convert(yArr, w, uArr, 0, vArr, 0, cStride, uPs, w, 0, h, m, fr, out)
            } else {
                val latch = CountDownLatch(CONVERT_BANDS - 1)
                val band = (h / CONVERT_BANDS) and 1.inv()
                for (b in 0 until CONVERT_BANDS - 1) {
                    val from = b * band
                    val to = from + band
                    convertPool.value.execute {
                        try {
                            YuvToArgb.convert(yArr, w, uArr, 0, vArr, 0, cStride, uPs, w, from, to, m, fr, out)
                        } finally {
                            latch.countDown()
                        }
                    }
                }
                YuvToArgb.convert(
                    yArr, w, uArr, 0, vArr, 0, cStride, uPs, w, (CONVERT_BANDS - 1) * band, h, m, fr, out,
                )
                if (!latch.await(CONVERT_WAIT_MS, TimeUnit.MILLISECONDS)) {
                    throw IllegalStateException("YUV conversion timed out")
                }
            }
            sink(out, w, h)
        }

        /** Copy a [cols] x [rows] window starting at ([left], [top]) of [plane] into [dst], rows packed at `cols * pixelStride`. */
        private fun copyPlane(plane: Image.Plane, left: Int, top: Int, cols: Int, rows: Int, dst: ByteArray) {
            val ps = plane.pixelStride
            val rs = plane.rowStride
            val buf = plane.buffer.duplicate()
            val cap = buf.capacity()
            if (ps == 1 && rs == cols && left == 0) {
                buf.limit(cap)
                buf.position(top * rs)
                buf.get(dst, 0, minOf(rows * rs, buf.remaining()))
                return
            }
            val rowBytes = (cols - 1) * ps + 1
            val dstStride = cols * ps
            for (r in 0 until rows) {
                val start = (top + r) * rs + left * ps
                buf.limit(cap)
                buf.position(start)
                buf.limit(minOf(start + rowBytes, cap))
                buf.get(dst, r * dstStride, buf.remaining())
            }
        }

        override fun close() {
            running = false
            runCatching { thread.join(CLOSE_JOIN_MS) }
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
    }

    private companion object {
        const val TAG = "GlkvmH264Decoder"
        const val INPUT_POLL_US = 10_000L
        const val INPUT_WAIT_MS = 500L
        const val OUTPUT_POLL_US = 100_000L
        const val CLOSE_JOIN_MS = 500L
        const val CONVERT_WAIT_MS = 1_000L

        /** PTS spacing; ordering only, the stream has no reorder. */
        const val FRAME_INTERVAL_US = 16_666L

        /** Row bands converted in parallel. */
        val CONVERT_BANDS = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
        const val PARALLEL_MIN_HEIGHT = 360

        /** When the stream does not say, HD material is BT.709 and SD is BT.601. */
        fun defaultMatrix(height: Int) = if (height >= 720) YuvToArgb.Matrix.BT709 else YuvToArgb.Matrix.BT601
    }
}
