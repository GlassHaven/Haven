package sh.haven.app.desktop

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import sh.haven.core.glkvm.GlkvmClient
import java.io.IOException
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * [GlkvmDesktopSession] choosing between the live H.264 stream and snapshot
 * polling: anything that is not `video/h264`, a stream that will not open, and a
 * decoder that cannot start all leave the session polling snapshots, and pausing
 * the tab drops the stream.
 *
 * The first poll goes through the [pollSnap] hook (no real JPEG decode here),
 * which also stands in for the snapshot loop that takes over on fallback.
 */
class GlkvmDesktopSessionVideoTest {

    private lateinit var client: GlkvmClient
    private val snapshots = AtomicInteger(0)
    private lateinit var session: GlkvmDesktopSession

    @Before
    fun setUp() {
        client = mockk(relaxed = true)
        session = GlkvmDesktopSession(
            client = client,
            pollIntervalMs = 10L,
            onFrame = {}, onConnected = {}, onError = {}, onDisconnected = {},
            pollSnap = { snapshots.incrementAndGet() },
        )
    }

    @After
    fun tearDown() {
        session.close()
    }

    private fun waitFor(timeoutMs: Long = 5_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond() && System.currentTimeMillis() < end) Thread.sleep(10)
        assertTrue("condition not met in ${timeoutMs}ms", cond())
    }

    private fun stream(h264: Boolean, contentType: String?, input: InputStream = InputStream.nullInputStream()) =
        mockk<GlkvmClient.VideoStream>(relaxed = true) {
            every { isH264 } returns h264
            every { this@mockk.contentType } returns contentType
            every { this@mockk.input } returns input
        }

    @Test
    fun `an MJPEG stream is closed once and the session keeps polling snapshots`() {
        val mjpeg = stream(false, "multipart/x-mixed-replace;boundary=x")
        every { client.openVideoStream() } returns mjpeg

        session.start()
        waitFor { snapshots.get() >= 4 }

        verify(exactly = 1) { client.openVideoStream() }
        verify(exactly = 1) { mjpeg.close() }
    }

    @Test
    fun `a stream that never opens falls back to snapshots after a few tries`() {
        every { client.openVideoStream() } throws IOException("refused")

        session.start()
        waitFor { snapshots.get() >= 4 }

        // MAX_VIDEO_OPEN_FAILURES attempts, then no more.
        verify(exactly = GlkvmDesktopSession.MAX_VIDEO_OPEN_FAILURES) { client.openVideoStream() }
    }

    @Test
    fun `video disabled never touches the stream`() {
        session.close()
        session = GlkvmDesktopSession(
            client = client,
            pollIntervalMs = 10L,
            onFrame = {}, onConnected = {}, onError = {}, onDisconnected = {},
            pollSnap = { snapshots.incrementAndGet() },
            useVideoStream = false,
        )
        session.start()
        waitFor { snapshots.get() >= 4 }
        verify(exactly = 0) { client.openVideoStream() }
    }

    @Test
    fun `an H264 stream whose decoder cannot start falls back to snapshots`() {
        // SPS, PPS, IDR, then a P slice that completes the first access unit.
        val sc = byteArrayOf(0, 0, 0, 1)
        val sps = byteArrayOf(
            0x67, 0x64, 0xc0.toByte(), 0x28, 0xac.toByte(), 0x1b, 0x1a, 0xe0.toByte(), 0x78, 0x02, 0x27,
            0xe5.toByte(), 0x9a.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0xa0.toByte(), 0x00,
            0x00, 0x03, 0x00, 0x20, 0x00, 0x00, 0x0f, 0x11, 0xe1.toByte(), 0x10, 0x8d.toByte(), 0xc0.toByte(),
        )
        val pps = byteArrayOf(0x68, 0xee.toByte(), 0x31, 0xb2.toByte(), 0x1b)
        val idr = byteArrayOf(0x65, 0xb8.toByte(), 0x00, 0x03)
        val p = byteArrayOf(0x41, 0x9a.toByte(), 0x21, 0x6c)
        val data = sc + sps + sc + pps + sc + idr + sc + p + sc
        val h264 = stream(true, "video/h264", data.inputStream())
        every { client.openVideoStream() } returns h264

        session.start()
        waitFor { snapshots.get() >= 4 }

        // Unit tests have no MediaCodec, so the decoder fails; the session must give up
        // on video for good rather than reconnect forever.
        verify(atLeast = 1) { h264.close() }
        verify(atMost = GlkvmDesktopSession.MAX_VIDEO_OPEN_FAILURES) { client.openVideoStream() }
    }

    @Test
    fun `an unchanged video frame refreshes liveness without painting`() {
        var painted = 0
        session.close()
        session = GlkvmDesktopSession(
            client = client,
            pollIntervalMs = 10L,
            onFrame = { painted++ }, onConnected = {}, onError = {}, onDisconnected = {},
            pollSnap = { snapshots.incrementAndGet() },
        )
        val seqBefore = session.frameSeq.value
        assertEquals(0L, session.lastFrameAtMs)

        session.noteVideoFrameUnchanged()

        // The stall watchdog reads lastFrameAtMs, so a static screen is not a dead stream...
        assertTrue(session.lastFrameAtMs > 0L)
        // ...but nothing is repainted: no bitmap callback and no frameSeq bump.
        assertEquals(0, painted)
        assertEquals(seqBefore, session.frameSeq.value)
    }

    @Test
    fun `pausing drops an open stream and resume reopens it`() {
        val pipeOut = PipedOutputStream()
        val pipeIn = PipedInputStream(pipeOut)
        val opens = AtomicInteger(0)
        val first = stream(true, "video/h264", pipeIn)
        every { first.close() } answers { pipeOut.close() }
        val second = stream(true, "video/h264", InputStream.nullInputStream())
        every { client.openVideoStream() } answers {
            if (opens.incrementAndGet() == 1) first else second
        }

        session.start()
        waitFor { opens.get() == 1 }

        session.pause()
        verify(timeout = 5_000, atLeast = 1) { first.close() }

        session.resume()
        waitFor { opens.get() >= 2 }
    }
}
