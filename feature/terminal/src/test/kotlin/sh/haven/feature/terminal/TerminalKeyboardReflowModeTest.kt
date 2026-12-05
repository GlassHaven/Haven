package sh.haven.feature.terminal

import org.junit.Assert.assertEquals
import org.junit.Test
import sh.haven.core.data.preferences.UserPreferencesRepository.TerminalKeyboardReflowMode

class TerminalKeyboardReflowModeTest {

    @Test
    fun `OFF disables keyboard PTY reflow even for tmux alt-screen and mouse-mode`() {
        val tmuxFlags = resolveKeyboardReflowFlags(
            mode = TerminalKeyboardReflowMode.OFF,
            isMouseMode = true,
            isAltScreen = true,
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
    fun `AUTO reflows alt-screen and mouse-mode but keeps plain shell un-reflowed`() {
        assertEquals(
            KeyboardReflowFlags(reflowOnKeyboard = false, allowAltScreenKeyboardReflow = true),
            resolveKeyboardReflowFlags(TerminalKeyboardReflowMode.AUTO, isMouseMode = false, isAltScreen = false),
        )
        assertEquals(
            KeyboardReflowFlags(reflowOnKeyboard = true, allowAltScreenKeyboardReflow = true),
            resolveKeyboardReflowFlags(TerminalKeyboardReflowMode.AUTO, isMouseMode = true, isAltScreen = false),
        )
        assertEquals(
            KeyboardReflowFlags(reflowOnKeyboard = true, allowAltScreenKeyboardReflow = true),
            resolveKeyboardReflowFlags(TerminalKeyboardReflowMode.AUTO, isMouseMode = false, isAltScreen = true),
        )
    }

    @Test
    fun `default keyboard reflow mode is OFF so soft keyboard and tab switches do not SIGWINCH`() {
        assertEquals(TerminalKeyboardReflowMode.OFF, TerminalKeyboardReflowMode.fromString(null))
        assertEquals(TerminalKeyboardReflowMode.OFF, TerminalKeyboardReflowMode.fromString("unknown"))
    }

    @Test
    fun `ALWAYS reflows even plain shells`() {
        assertEquals(
            KeyboardReflowFlags(reflowOnKeyboard = true, allowAltScreenKeyboardReflow = true),
            resolveKeyboardReflowFlags(TerminalKeyboardReflowMode.ALWAYS, isMouseMode = false, isAltScreen = false),
        )
    }
}
