package sh.haven.feature.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import sh.haven.core.data.preferences.UserPreferencesRepository.TerminalKeyboardReflowMode

class TerminalKeyboardReflowModeTest {

    @Test
    fun `OFF disables keyboard PTY reflow even for tmux alt-screen and mouse-mode`() {
        val tmuxFlags = resolveKeyboardReflowFlags(
            mode = TerminalKeyboardReflowMode.OFF,
            isMouseMode = true,
            isAltScreen = true,
            isMultiplexer = true,
            muxPaneState = OscHandler.MuxPaneState(innerAltScreen = true, windowPanes = 2),
        )
        assertEquals(KeyboardReflowFlags(reflowOnKeyboard = false, allowAltScreenKeyboardReflow = false), tmuxFlags)

        val plainFlags = resolveKeyboardReflowFlags(
            mode = TerminalKeyboardReflowMode.OFF,
            isMouseMode = false,
            isAltScreen = false,
        )
        assertEquals(KeyboardReflowFlags(reflowOnKeyboard = false, allowAltScreenKeyboardReflow = false), plainFlags)
    }

    @Test
    fun `AUTO reflows standalone alt-screen TUIs while keeping primary shells and primary mouse-mode CLIs un-reflowed`() {
        assertEquals(
            KeyboardReflowFlags(reflowOnKeyboard = false, allowAltScreenKeyboardReflow = true),
            resolveKeyboardReflowFlags(TerminalKeyboardReflowMode.AUTO, isMouseMode = false, isAltScreen = false),
        )
        // Primary-screen CLI agents (claude/agy/opencode) may enable mouse tracking without
        // entering alt-screen; AUTO must not SIGWINCH them on keyboard toggles (#936).
        assertEquals(
            KeyboardReflowFlags(reflowOnKeyboard = false, allowAltScreenKeyboardReflow = true),
            resolveKeyboardReflowFlags(TerminalKeyboardReflowMode.AUTO, isMouseMode = true, isAltScreen = false),
        )
        // Standalone alt-screen TUIs (vim, htop, mc, less) reflow automatically (#936).
        assertEquals(
            KeyboardReflowFlags(reflowOnKeyboard = true, allowAltScreenKeyboardReflow = true),
            resolveKeyboardReflowFlags(TerminalKeyboardReflowMode.AUTO, isMouseMode = false, isAltScreen = true),
        )
    }

    @Test
    fun `AUTO inside multiplexer only reflows when inner pane is alt-screen or window has split panes`() {
        // Single primary-screen tmux pane (shell or claude/agy): no SIGWINCH dump;
        // allowAltScreenKeyboardReflow = false so local canvas shift + panning works.
        assertEquals(
            KeyboardReflowFlags(reflowOnKeyboard = false, allowAltScreenKeyboardReflow = false),
            resolveKeyboardReflowFlags(
                mode = TerminalKeyboardReflowMode.AUTO,
                isMouseMode = true,
                isAltScreen = true,
                isMultiplexer = true,
                muxPaneState = OscHandler.MuxPaneState(innerAltScreen = false, windowPanes = 1),
            ),
        )
        // Before first OSC title arrives on a known multiplexer tab, keep single-pane safe default.
        assertEquals(
            KeyboardReflowFlags(reflowOnKeyboard = false, allowAltScreenKeyboardReflow = false),
            resolveKeyboardReflowFlags(
                mode = TerminalKeyboardReflowMode.AUTO,
                isMouseMode = true,
                isAltScreen = true,
                isMultiplexer = true,
                muxPaneState = null,
            ),
        )
        // Inner TUI (vim/htop inside tmux -> alternate_on=1): reflow so TUI + status bar fit!
        assertEquals(
            KeyboardReflowFlags(reflowOnKeyboard = true, allowAltScreenKeyboardReflow = true),
            resolveKeyboardReflowFlags(
                mode = TerminalKeyboardReflowMode.AUTO,
                isMouseMode = true,
                isAltScreen = true,
                isMultiplexer = true,
                muxPaneState = OscHandler.MuxPaneState(innerAltScreen = true, windowPanes = 1),
            ),
        )
        // Split tmux window (window_panes=2): reflow so top pane, bottom pane, and status bar fit!
        assertEquals(
            KeyboardReflowFlags(reflowOnKeyboard = true, allowAltScreenKeyboardReflow = true),
            resolveKeyboardReflowFlags(
                mode = TerminalKeyboardReflowMode.AUTO,
                isMouseMode = true,
                isAltScreen = true,
                isMultiplexer = true,
                muxPaneState = OscHandler.MuxPaneState(innerAltScreen = false, windowPanes = 2),
            ),
        )
    }

    @Test
    fun `OscHandler extracts haven-mux inner pane state and forwards stripped clean OSC title`() {
        val osc = OscHandler()
        assertNull(osc.muxPaneState.value)

        val raw = "\u001B]2;msi-z790 [haven-mux:alt=1,panes=2]\u0007hello".toByteArray(Charsets.UTF_8)
        val rebuilt = java.io.ByteArrayOutputStream()
        // Feed 1 byte at a time to exercise chunk-boundary state handling.
        for (i in raw.indices) {
            osc.process(raw, i, 1)
            if (osc.outputLen > 0) {
                rebuilt.write(osc.outputBuf, 0, osc.outputLen)
            }
        }

        assertEquals(
            OscHandler.MuxPaneState(innerAltScreen = true, windowPanes = 2),
            osc.muxPaneState.value,
        )
        assertEquals(
            "\u001B]2;msi-z790\u0007hello",
            String(rebuilt.toByteArray(), Charsets.UTF_8),
        )
    }

    @Test
    fun `default keyboard reflow mode is AUTO`() {
        assertEquals(TerminalKeyboardReflowMode.AUTO, TerminalKeyboardReflowMode.fromString(null))
        assertEquals(TerminalKeyboardReflowMode.AUTO, TerminalKeyboardReflowMode.fromString("unknown"))
    }

    @Test
    fun `ALWAYS reflows even plain shells and single-pane tmux`() {
        assertEquals(
            KeyboardReflowFlags(reflowOnKeyboard = true, allowAltScreenKeyboardReflow = true),
            resolveKeyboardReflowFlags(
                mode = TerminalKeyboardReflowMode.ALWAYS,
                isMouseMode = false,
                isAltScreen = false,
                isMultiplexer = true,
                muxPaneState = OscHandler.MuxPaneState(innerAltScreen = false, windowPanes = 1),
            ),
        )
    }
}
