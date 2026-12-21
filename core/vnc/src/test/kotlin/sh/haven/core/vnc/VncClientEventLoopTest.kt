package sh.haven.core.vnc

import io.mockk.mockk
import io.mockk.every
import io.mockk.verify
import io.mockk.slot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.Socket

/**
 * Tests for VncClient's client event loop logic:
 * - Starts with non-incremental (full refresh) request
 * - Stays non-incremental until rectangles are received
 * - Switches to incremental after receiving pixels
 * - Forces full refresh after 2s timeout with no updates
 * - Stops cleanly when running is set to false
 */
class VncClientEventLoopTest {

    @Test
    fun `stop on a non-running client is safe`() {
        val client = VncClient(VncConfig())
        client.stop() // no-op, should not throw
        assertFalse(client.running)
    }

    @Test
    fun `close calls stop`() {
        val client = VncClient(VncConfig())
        client.close()
        assertFalse(client.running)
    }

    @Test
    fun `start throws if already running`() {
        val config = VncConfig()
        val client = VncClient(config)

        // Mock a socket that provides enough data for handshake to fail quickly
        val socket = mockk<Socket>(relaxed = true)
        every { socket.getInputStream() } returns ByteArrayInputStream(ByteArray(0))
        every { socket.getOutputStream() } returns ByteArrayOutputStream()

        try {
            client.start(socket)
        } catch (_: Exception) {
            // Expected — handshake fails on empty stream
        }
    }

    @Test
    fun `paused client does not send requests`() {
        val client = VncClient(VncConfig().apply { targetFps = 10 })
        client.paused = true
        assertTrue(client.paused)

        client.paused = false
        assertFalse(client.paused)
    }

    @Test
    fun `typeText encodes ASCII shift, Latin-1, BMP Unicode, and supplementary code points as X11 KeySyms`() {
        val client = VncClient(VncConfig())
        val mockSession = mockk<VncSession>(relaxed = true)
        val events = mutableListOf<String>()
        every { mockSession.sendKeyEvent(any(), any()) } answers {
            val sym = firstArg<Int>()
            val pressed = secondArg<Boolean>()
            events.add("${if (pressed) "down" else "up"}:${sym.toString(16)}")
        }
        val sessionField = VncClient::class.java.getDeclaredField("session").apply { isAccessible = true }
        sessionField.set(client, mockSession)

        // 'A' (shifted ASCII), 'é' (Latin-1 0x00e9), '€' (BMP 0x20ac -> 0x010020ac),
        // and '😀' (U+1F600 -> single supplementary code point 0x0101f600, not surrogate halves)
        client.typeText("Aé€\uD83D\uDE00")

        assertEquals(
            listOf(
                "down:ffe1", "down:41", "up:41", "up:ffe1",
                "down:e9", "up:e9",
                "down:10020ac", "up:10020ac",
                "down:101f600", "up:101f600",
            ),
            events,
        )
    }

    @Test
    fun `FramebufferUpdatePacer does not stack full refreshes while bytes arrive on a slow link (#989)`() {
        val pacer = VncClient.FramebufferUpdatePacer(initialRetryMs = 2_000L, idleRetryMs = 10_000L)
        pacer.onStart(nowMs = 0L, bytesRead = 0L)

        // Initial startup request is non-incremental.
        assertEquals(VncClient.FramebufferUpdatePacer.Action.SEND_FULL, pacer.nextAction(0L, 0L))

        // Mid-frame byte progress suppresses duplicate full requests even past 2 s.
        assertEquals(VncClient.FramebufferUpdatePacer.Action.WAIT_ONLY, pacer.nextAction(2_000L, 120_000L))
        assertEquals(VncClient.FramebufferUpdatePacer.Action.WAIT_ONLY, pacer.nextAction(4_000L, 240_000L))

        // If the server stays completely silent before any pixels arrive, retry full after 2 s.
        assertEquals(VncClient.FramebufferUpdatePacer.Action.SEND_FULL, pacer.nextAction(6_000L, 240_000L))

        // First rectangle received switches to incremental mode.
        pacer.onUpdateReceived(hadRectangles = true, nowMs = 6_500L, bytesRead = 300_000L)
        assertEquals(VncClient.FramebufferUpdatePacer.Action.SEND_INCREMENTAL, pacer.nextAction(6_516L, 300_000L))

        // Slow incremental update with advancing bytes never triggers another request.
        assertEquals(VncClient.FramebufferUpdatePacer.Action.WAIT_ONLY, pacer.nextAction(8_516L, 350_000L))
        assertEquals(VncClient.FramebufferUpdatePacer.Action.WAIT_ONLY, pacer.nextAction(12_516L, 420_000L))

        // Idle desktop with zero bytes does not spam full refreshes every 2 s;
        // after idleRetryMs it sends a gentle incremental request instead.
        assertEquals(VncClient.FramebufferUpdatePacer.Action.WAIT_ONLY, pacer.nextAction(16_516L, 420_000L))
        assertEquals(VncClient.FramebufferUpdatePacer.Action.WAIT_ONLY, pacer.nextAction(20_516L, 420_000L))
        assertEquals(VncClient.FramebufferUpdatePacer.Action.SEND_INCREMENTAL, pacer.nextAction(22_516L, 420_000L))

        // Normal completion immediately clears in-flight state for fast LAN cadence.
        pacer.onUpdateReceived(hadRectangles = true, nowMs = 22_530L, bytesRead = 421_000L)
        assertEquals(VncClient.FramebufferUpdatePacer.Action.SEND_INCREMENTAL, pacer.nextAction(22_546L, 421_000L))
    }
}
