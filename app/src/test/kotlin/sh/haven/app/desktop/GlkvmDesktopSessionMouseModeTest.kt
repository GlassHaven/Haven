package sh.haven.app.desktop

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.haven.core.data.db.entities.ConnectionProfile.GlkvmMouseMode
import sh.haven.core.glkvm.GlkvmClient
import sh.haven.core.glkvm.GlkvmClient.MouseMode

/**
 * Mouse mode selection in [GlkvmDesktopSession]: the profile setting
 * (Auto / Absolute / Relative) against what the device offers, the switch call
 * and its confirmation, single-output devices staying locked, and the
 * in-session switch.
 */
class GlkvmDesktopSessionMouseModeTest {

    /** A mocked device holding one active mouse mode; [setMouseMode] switches it when it can. */
    private class Device(var mode: MouseMode, val switchable: Boolean, val refuses: Boolean = false) {
        val client: GlkvmClient = mockk(relaxed = true)
        val setCalls = mutableListOf<MouseMode>()

        init {
            every { client.frameWidth } returns 1920
            every { client.frameHeight } returns 1080
            every { client.mouseMode } answers { mode }
            every { client.mouseSwitchable } answers { switchable }
            every { client.readMouseState() } answers { GlkvmClient.MouseState(mode, switchable) }
            every { client.setMouseMode(any()) } answers {
                val wanted = firstArg<MouseMode>()
                setCalls += wanted
                if (switchable && !refuses) mode = wanted
                mode
            }
        }
    }

    private fun session(device: Device, setting: GlkvmMouseMode) = GlkvmDesktopSession(
        client = device.client,
        mouseMode = setting,
        onFrame = {}, onConnected = {}, onError = {}, onDisconnected = {},
    )

    @Test
    fun `every setting on every device ends in the expected mode`() {
        data class Case(
            val setting: GlkvmMouseMode,
            val device: String,
            val start: MouseMode,
            val switchable: Boolean,
            val expected: MouseMode,
            val expectSetCall: Boolean,
        )

        val abs = MouseMode.ABSOLUTE
        val rel = MouseMode.RELATIVE
        val cases = listOf(
            // Auto never switches: it follows the device.
            Case(GlkvmMouseMode.AUTO, "absolute only", abs, false, abs, false),
            Case(GlkvmMouseMode.AUTO, "relative only", rel, false, rel, false),
            Case(GlkvmMouseMode.AUTO, "both, absolute active", abs, true, abs, false),
            Case(GlkvmMouseMode.AUTO, "both, relative active", rel, true, rel, false),
            // Absolute: switch only when both outputs exist and relative is active.
            Case(GlkvmMouseMode.ABSOLUTE, "absolute only", abs, false, abs, false),
            Case(GlkvmMouseMode.ABSOLUTE, "relative only", rel, false, rel, false),
            Case(GlkvmMouseMode.ABSOLUTE, "both, absolute active", abs, true, abs, false),
            Case(GlkvmMouseMode.ABSOLUTE, "both, relative active", rel, true, abs, true),
            // Relative: switch only when both outputs exist and absolute is active.
            Case(GlkvmMouseMode.RELATIVE, "absolute only", abs, false, abs, false),
            Case(GlkvmMouseMode.RELATIVE, "relative only", rel, false, rel, false),
            Case(GlkvmMouseMode.RELATIVE, "both, absolute active", abs, true, rel, true),
            Case(GlkvmMouseMode.RELATIVE, "both, relative active", rel, true, rel, false),
        )
        for (c in cases) {
            val label = "${c.setting} on ${c.device}"
            val device = Device(c.start, c.switchable)
            val s = session(device, c.setting)
            try {
                s.applyMouseMode()
                assertEquals(label, c.expected == rel, s.relativeMouse.value)
                assertEquals(label, c.switchable, s.mouseSwitchable.value)
                assertEquals("$label: switch call", if (c.expectSetCall) listOf(c.expected) else emptyList<MouseMode>(), device.setCalls)
            } finally {
                s.close()
            }
        }
    }

    @Test
    fun `the session uses what the device reports when it refuses to switch`() {
        val device = Device(MouseMode.ABSOLUTE, switchable = true, refuses = true)
        val s = session(device, GlkvmMouseMode.RELATIVE)
        try {
            s.applyMouseMode()
            assertEquals(listOf(MouseMode.RELATIVE), device.setCalls)
            assertFalse(s.relativeMouse.value)
        } finally {
            s.close()
        }
    }

    @Test
    fun `a failed switch still publishes the device state`() {
        val device = Device(MouseMode.ABSOLUTE, switchable = true)
        every { device.client.setMouseMode(any()) } throws RuntimeException("boom")
        val s = session(device, GlkvmMouseMode.RELATIVE)
        try {
            s.applyMouseMode()
            assertFalse(s.relativeMouse.value)
            assertTrue(s.mouseSwitchable.value)
        } finally {
            s.close()
        }
    }

    @Test
    fun `the in-session switch changes the input path live`() {
        val device = Device(MouseMode.ABSOLUTE, switchable = true)
        val s = session(device, GlkvmMouseMode.AUTO)
        try {
            s.applyMouseMode()
            assertFalse(s.relativeMouse.value)
            s.sendMouseMove(10, 20)
            verify(exactly = 1) { device.client.sendMouseMove(10, 20) }

            s.setMouseMode(relative = true)
            assertEquals(listOf(MouseMode.RELATIVE), device.setCalls)
            assertTrue(s.relativeMouse.value)
            // Absolute warps stop and taps click in place, with no reconnect.
            s.sendMouseMove(30, 40)
            s.sendMouseClick(30, 40, button = 1)
            verify(exactly = 1) { device.client.sendMouseMove(any(), any()) }
            verify(exactly = 1) { device.client.sendMouseButtonClick("left") }
            s.sendMouseDelta(5, 6)
            verify(exactly = 1) { device.client.sendMouseRelative(5, 6) }

            s.setMouseMode(relative = false)
            assertEquals(listOf(MouseMode.RELATIVE, MouseMode.ABSOLUTE), device.setCalls)
            assertFalse(s.relativeMouse.value)
            s.sendMouseDelta(7, 8)
            verify(exactly = 0) { device.client.sendMouseRelative(7, 8) }
            s.sendMouseMove(50, 60)
            verify(exactly = 1) { device.client.sendMouseMove(50, 60) }
        } finally {
            s.close()
        }
    }

    @Test
    fun `the in-session switch does nothing on a single-output device`() {
        val device = Device(MouseMode.RELATIVE, switchable = false)
        val s = session(device, GlkvmMouseMode.AUTO)
        try {
            s.applyMouseMode()
            assertFalse(s.mouseSwitchable.value)
            s.setMouseMode(relative = false)
            assertTrue(s.relativeMouse.value)
        } finally {
            s.close()
        }
    }
}
