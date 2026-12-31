package sh.haven.feature.terminal

import io.mockk.mockk
import io.mockk.verify
import org.connectbot.terminal.TerminalEmulator
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.haven.core.data.preferences.UserPreferencesRepository.TerminalColorScheme

class ApplyTerminalSchemeTest {

    @Test
    fun `stock colours come back once after a palette, and only then`() {
        val emulator = mockk<TerminalEmulator>(relaxed = true)
        val palette = IntArray(16) { it }

        applyTerminalScheme(emulator, null, 1, 2)
        verify(exactly = 0) { emulator.applyColorScheme(any(), any(), any()) }

        applyTerminalScheme(emulator, palette, 1, 2)
        verify(exactly = 1) { emulator.applyColorScheme(palette, 1, 2) }

        applyTerminalScheme(emulator, null, 3, 4)
        verify(exactly = 1) {
            emulator.applyColorScheme(match { it.size == 16 && it[1] == 0xFFE00000.toInt() }, 3, 4)
        }

        applyTerminalScheme(emulator, null, 5, 6)
        verify(exactly = 2) { emulator.applyColorScheme(any(), any(), any()) }
        verify(exactly = 2) { emulator.setDefaultColors(any(), any()) }
    }

    @Test
    fun `only the user's own schemes ignore the palette setting`() {
        val builtIn = TerminalColorScheme.NORD.scheme
        val mine = builtIn.copy(key = "custom:1")
        assertTrue(appliesPalette(mine, applySetting = false))
        assertFalse(appliesPalette(builtIn, applySetting = false))
        assertTrue(appliesPalette(builtIn, applySetting = true))

        val emulator = mockk<TerminalEmulator>(relaxed = true)
        applyOwnPalette(emulator, builtIn)
        verify(exactly = 0) { emulator.applyColorScheme(any(), any(), any()) }
        applyOwnPalette(emulator, mine)
        verify(exactly = 1) {
            emulator.applyColorScheme(mine.ansiPaletteArgb(), mine.foreground.toInt(), mine.background.toInt())
        }
    }
}
