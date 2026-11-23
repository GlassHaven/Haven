package sh.haven.app.desktop

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import sh.haven.core.glkvm.GlkvmClient

/**
 * [GlkvmDesktopSession] input routing in relative mouse mode: raw touchpad
 * deltas become relative moves, taps click in place, nothing warps
 * and nothing homes, and absolute devices keep their existing path.
 */
class GlkvmDesktopSessionRelativeMouseTest {

    private lateinit var client: GlkvmClient
    private lateinit var session: GlkvmDesktopSession

    @Before
    fun setUp() {
        client = mockk(relaxed = true)
        every { client.frameWidth } returns 1920
        every { client.frameHeight } returns 1080
        session = GlkvmDesktopSession(
            client = client,
            onFrame = {}, onConnected = {}, onError = {}, onDisconnected = {},
        )
    }

    @After
    fun tearDown() {
        session.close()
    }

    private fun relativeDevice() {
        every { client.mouseMode } returns GlkvmClient.MouseMode.RELATIVE
        every { client.mouseSwitchable } returns false
        every { client.readMouseState() } returns GlkvmClient.MouseState(GlkvmClient.MouseMode.RELATIVE, false)
    }

    private fun absoluteDevice() {
        every { client.mouseMode } returns GlkvmClient.MouseMode.ABSOLUTE
        every { client.mouseSwitchable } returns false
        every { client.readMouseState() } returns GlkvmClient.MouseState(GlkvmClient.MouseMode.ABSOLUTE, false)
    }

    @Test
    fun `detection publishes relative without moving the cursor`() {
        relativeDevice()
        assertFalse(session.relativeMouse.value)
        session.applyMouseMode()
        assertTrue(session.relativeMouse.value)
        verify(exactly = 0) { client.sendMouseRelative(any(), any()) }
        verify(exactly = 0) { client.sendMouseMove(any(), any()) }
    }

    @Test
    fun `detection leaves absolute devices alone`() {
        absoluteDevice()
        session.applyMouseMode()
        assertFalse(session.relativeMouse.value)
        verify(exactly = 0) { client.sendMouseRelative(any(), any()) }
    }

    @Test
    fun `detection failure keeps absolute behaviour`() {
        every { client.mouseMode } returns GlkvmClient.MouseMode.ABSOLUTE
        every { client.readMouseState() } throws RuntimeException("boom")
        session.applyMouseMode()
        assertFalse(session.relativeMouse.value)
    }

    @Test
    fun `touchpad deltas go out as relative moves only on a relative mouse`() {
        absoluteDevice()
        session.sendMouseDelta(3, -1)
        verify(exactly = 0) { client.sendMouseRelative(any(), any()) }
        relativeDevice()
        session.applyMouseMode()
        session.sendMouseDelta(3, -1)
        verify(exactly = 1) { client.sendMouseRelative(3, -1) }
    }

    @Test
    fun `absolute moves are ignored in relative mode`() {
        relativeDevice()
        session.applyMouseMode()
        session.sendMouseMove(40, 30)
        verify(exactly = 0) { client.sendMouseMove(any(), any()) }
        verify(exactly = 0) { client.sendMouseRelative(any(), any()) }
    }

    @Test
    fun `relative tap sends a button click in place with no move`() {
        relativeDevice()
        session.applyMouseMode()
        session.sendMouseClick(40, 30, button = 3)
        session.sendMouseClick(0, 0, button = 1)
        verifyOrder {
            client.sendMouseButtonClick("right")
            client.sendMouseButtonClick("left")
        }
        verify(exactly = 0) { client.sendMouseClick(any(), any(), any()) }
        verify(exactly = 0) { client.sendMouseMove(any(), any()) }
        verify(exactly = 0) { client.sendMouseRelative(any(), any()) }
    }

    @Test
    fun `button press and release pass straight through in relative mode`() {
        relativeDevice()
        session.applyMouseMode()
        session.sendMouseButton(1, true)
        session.sendMouseButton(1, false)
        verifyOrder {
            client.sendMouseButton("left", true)
            client.sendMouseButton("left", false)
        }
    }

    @Test
    fun `relative wheel does not re-assert an absolute position`() {
        relativeDevice()
        session.applyMouseMode()
        Thread.sleep(GlkvmDesktopSession.GLKVM_WOBBLE_REASSERT_MS + 50)
        session.sendMouseWheel(deltaY = 1)
        verify(exactly = 0) { client.sendMouseMove(any(), any()) }
        verify(exactly = 1) { client.sendWheel(-1) }
    }

    @Test
    fun `absolute devices keep the absolute move click and wheel re-assert`() {
        absoluteDevice()
        session.applyMouseMode()
        session.sendMouseMove(100, 200)
        session.sendMouseClick(300, 400, button = 1)
        verifyOrder {
            client.sendMouseMove(100, 200)
            client.sendMouseClick(300, 400, "left")
        }
        verify(exactly = 0) { client.sendMouseRelative(any(), any()) }
        Thread.sleep(GlkvmDesktopSession.GLKVM_WOBBLE_REASSERT_MS + 50)
        session.sendMouseWheel(deltaY = -1)
        verify(exactly = 1) { client.sendMouseMove(300, 400) } // re-asserted last click position
        verify(exactly = 1) { client.sendWheel(1) }
    }
}
