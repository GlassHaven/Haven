package sh.haven.feature.terminal

import java.util.Collections
import java.util.WeakHashMap
import org.connectbot.terminal.TerminalEmulator
import sh.haven.core.data.preferences.TerminalScheme

/** libvterm's own ANSI colours (`ansi_colors` in its pen.c), which a new emulator starts with. */
private val STOCK_ANSI_PALETTE = longArrayOf(
    0xFF000000, 0xFFE00000, 0xFF00E000, 0xFFE0E000, 0xFF0000E0, 0xFFE000E0, 0xFF00E0E0, 0xFFE0E0E0,
    0xFF808080, 0xFFFF4040, 0xFF40FF40, 0xFFFFFF40, 0xFF4040FF, 0xFFFF40FF, 0xFF40FFFF, 0xFFFFFFFF,
).map { it.toInt() }.toIntArray()

/** Emulators showing a scheme's palette. Outlives any one screen, as SSH emulators do. */
private val palettedEmulators = Collections.synchronizedSet(
    Collections.newSetFromMap(WeakHashMap<TerminalEmulator, Boolean>()),
)

/**
 * Push a scheme to [emulator]. A null [palette] means the stock ANSI colours:
 * they are restored only if a scheme's palette was pushed before, so colours a
 * running program set for itself are otherwise left alone.
 */
internal fun applyTerminalScheme(emulator: TerminalEmulator, palette: IntArray?, foreground: Int, background: Int) {
    if (palette != null) {
        palettedEmulators += emulator
        emulator.applyColorScheme(palette, foreground, background)
    } else if (palettedEmulators.remove(emulator)) {
        emulator.applyColorScheme(STOCK_ANSI_PALETTE, foreground, background)
    } else {
        emulator.setDefaultColors(foreground, background)
    }
}

/** Whether [scheme] colours ANSI text too: the user's own always do, built-in ones when [applySetting] is on. */
internal fun appliesPalette(scheme: TerminalScheme, applySetting: Boolean): Boolean =
    applySetting || scheme.isCustom

/**
 * Give a new emulator the user's own palette before any output reaches it.
 * Lines keep the colours they had when they scrolled off, so waiting for the
 * tab to be shown would leave earlier output in the stock colours.
 */
internal fun applyOwnPalette(emulator: TerminalEmulator, scheme: TerminalScheme) {
    if (scheme.isCustom) {
        applyTerminalScheme(
            emulator, scheme.ansiPaletteArgb(), scheme.foreground.toInt(), scheme.background.toInt(),
        )
    }
}
