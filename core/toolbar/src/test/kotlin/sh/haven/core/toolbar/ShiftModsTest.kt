package sh.haven.core.toolbar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.haven.core.data.preferences.ToolbarItem
import sh.haven.core.data.preferences.ToolbarKey
import sh.haven.core.data.preferences.ToolbarLayout

/**
 * #665 — "shift+left doesn't work in Codex in SSH."
 *
 * The toolbar dispatches nav keys straight into libvterm's dispatchKey with a
 * modifier bitmask (TerminalNative: 1=Shift, 2=Alt, 4=Ctrl). The sticky Shift
 * toggle lives here in the toolbar, so it can only reach dispatchKey through
 * these bits — previously every site passed 0 and Shift+Left collapsed to a
 * bare left arrow.
 *
 * This pins the bit convention at the toolbar boundary: bit 0, matching
 * MODIFIER_SHIFT in termlib's KeyboardHandler. A wrong bit (2=Alt) or a
 * dropped fold fails here rather than only on a device with a shell that
 * binds shift+arrow.
 */
class ShiftModsTest {
    @Test
    fun `sticky shift folds as bit 0`() {
        assertEquals(1, shiftMods(shiftActive = true))
    }

    @Test
    fun `no shift dispatches unmodified`() {
        assertEquals(0, shiftMods(shiftActive = false))
    }

    /** #772: Desktop sessions expose the Win modifier after Alt in row 2 by default. */
    @Test
    fun `effectiveToolbarLayout inserts WIN after ALT when hasWinKey is true`() {
        val effective = effectiveToolbarLayout(ToolbarLayout.DEFAULT, hasWinKey = true)
        val row2Keys = effective.row2.filterIsInstance<ToolbarItem.BuiltIn>().map { it.key }
        val altIdx = row2Keys.indexOf(ToolbarKey.ALT)
        assertTrue("ALT must be present in default row 2", altIdx >= 0)
        assertEquals(ToolbarKey.WIN, row2Keys[altIdx + 1])
    }

    /** #772: User-placed WIN key is kept at its chosen position on Desktop sessions. */
    @Test
    fun `effectiveToolbarLayout preserves user-placed WIN key`() {
        val customLayout = ToolbarLayout(
            listOf(
                listOf(ToolbarItem.BuiltIn(ToolbarKey.WIN), ToolbarItem.BuiltIn(ToolbarKey.ESC_KEY)),
                listOf(ToolbarItem.BuiltIn(ToolbarKey.CTRL), ToolbarItem.BuiltIn(ToolbarKey.ALT)),
            ),
        )
        val effective = effectiveToolbarLayout(customLayout, hasWinKey = true)
        assertEquals(customLayout, effective)
    }

    /** #772: Terminal sessions filter out WIN so it does not leave an empty cell. */
    @Test
    fun `effectiveToolbarLayout strips WIN when hasWinKey is false`() {
        val withWin = effectiveToolbarLayout(ToolbarLayout.DEFAULT, hasWinKey = true)
        val terminalLayout = effectiveToolbarLayout(withWin, hasWinKey = false)
        val allKeys = terminalLayout.rows.flatten()
            .filterIsInstance<ToolbarItem.BuiltIn>()
            .map { it.key }
        assertFalse(ToolbarKey.WIN in allKeys)
    }

    /**
     * #773: When a toolbar popup (Text Input, Snippets, Add Custom Key) opens,
     * the main window's IME hides (`imeVisible` drops `true -> false`). While
     * `toolbarPopupOpen` is true, `keyboardVisible` must remain true so
     * `KeyboardToolbar` is not unmounted out from under the popup.
     */
    @Test
    fun `stepDesktopImeVisibility keeps toolbar mounted when popup steals IME focus`() {
        // 1. Popup opens while IME is still reported visible on that frame.
        val openStep = stepDesktopImeVisibility(
            keyboardVisible = true,
            wasImeVisible = true,
            imeVisible = true,
            physicalKeyboardAttached = false,
            toolbarPopupOpen = true,
            wasToolbarPopupOpen = false,
        )
        assertTrue(openStep.keyboardVisible)
        assertFalse(openStep.wasImeVisible)
        assertFalse(openStep.transferFocusToCanvas)
        assertFalse(openStep.restoreSoftKeyboard)

        // 2. Main window loses focus to the popup window -> imeVisible drops to false.
        val imeHideStep = stepDesktopImeVisibility(
            keyboardVisible = openStep.keyboardVisible,
            wasImeVisible = openStep.wasImeVisible,
            imeVisible = false,
            physicalKeyboardAttached = false,
            toolbarPopupOpen = true,
            wasToolbarPopupOpen = true,
        )
        assertTrue(imeHideStep.keyboardVisible)
        assertFalse(imeHideStep.wasImeVisible)
        assertFalse(imeHideStep.transferFocusToCanvas)
        assertFalse(imeHideStep.restoreSoftKeyboard)

        // 3. Popup closes -> toolbar stays visible and requests soft keyboard restoration.
        val closeStep = stepDesktopImeVisibility(
            keyboardVisible = imeHideStep.keyboardVisible,
            wasImeVisible = imeHideStep.wasImeVisible,
            imeVisible = false,
            physicalKeyboardAttached = false,
            toolbarPopupOpen = false,
            wasToolbarPopupOpen = true,
        )
        assertTrue(closeStep.keyboardVisible)
        assertFalse(closeStep.wasImeVisible)
        assertFalse(closeStep.transferFocusToCanvas)
        assertTrue(closeStep.restoreSoftKeyboard)
    }

    /**
     * #773: Normal user back-swipe on the soft keyboard (with no toolbar popup
     * open) still dismisses `keyboardVisible` and returns focus to the canvas.
     */
    @Test
    fun `stepDesktopImeVisibility dismisses toolbar on normal IME hide without popup`() {
        val step = stepDesktopImeVisibility(
            keyboardVisible = true,
            wasImeVisible = true,
            imeVisible = false,
            physicalKeyboardAttached = false,
            toolbarPopupOpen = false,
            wasToolbarPopupOpen = false,
        )
        assertFalse(step.keyboardVisible)
        assertFalse(step.wasImeVisible)
        assertTrue(step.transferFocusToCanvas)
        assertFalse(step.restoreSoftKeyboard)
    }

    /** #1005: Fn layer is a symmetric 2x8 strip with F1..F6 aligned directly over F7..F12. */
    @Test
    fun `fnLayerToolbarLayout builds symmetric 2x8 strip with modifiers and F1 through F12`() {
        val fnLayout = fnLayerToolbarLayout()
        assertEquals(2, fnLayout.rows.size)
        assertEquals(
            listOf(
                ToolbarKey.FN, ToolbarKey.SHIFT,
                ToolbarKey.F1, ToolbarKey.F2, ToolbarKey.F3, ToolbarKey.F4, ToolbarKey.F5, ToolbarKey.F6,
            ),
            fnLayout.row1.filterIsInstance<ToolbarItem.BuiltIn>().map { it.key },
        )
        assertEquals(
            listOf(
                ToolbarKey.CTRL, ToolbarKey.ALT,
                ToolbarKey.F7, ToolbarKey.F8, ToolbarKey.F9, ToolbarKey.F10, ToolbarKey.F11, ToolbarKey.F12,
            ),
            fnLayout.row2.filterIsInstance<ToolbarItem.BuiltIn>().map { it.key },
        )
    }

    /** #1005: Reorder mode and text selection always take precedence over the Fn overlay. */
    @Test
    fun `resolveActiveFnLayer yields to reorder mode and selection`() {
        assertTrue(resolveActiveFnLayer(fnLayerActive = true, reorderMode = false, selectionActive = false))
        assertFalse(resolveActiveFnLayer(fnLayerActive = false, reorderMode = false, selectionActive = false))
        assertFalse(resolveActiveFnLayer(fnLayerActive = true, reorderMode = true, selectionActive = false))
        assertFalse(resolveActiveFnLayer(fnLayerActive = true, reorderMode = false, selectionActive = true))
    }

    /** #1005 + #772: Default layout keeps FN on both Terminal and Desktop sessions. */
    @Test
    fun `effectiveToolbarLayout keeps FN on both Terminal and Desktop default layouts`() {
        val terminalKeys = effectiveToolbarLayout(ToolbarLayout.DEFAULT, hasWinKey = false)
            .row2.filterIsInstance<ToolbarItem.BuiltIn>().map { it.key }
        val desktopKeys = effectiveToolbarLayout(ToolbarLayout.DEFAULT, hasWinKey = true)
            .row2.filterIsInstance<ToolbarItem.BuiltIn>().map { it.key }
        assertTrue(ToolbarKey.FN in terminalKeys)
        assertTrue(ToolbarKey.FN in desktopKeys)
    }

    @Test
    fun `functionKeyNumber maps F1 through F12 explicitly`() {
        val fKeys = listOf(
            ToolbarKey.F1, ToolbarKey.F2, ToolbarKey.F3, ToolbarKey.F4,
            ToolbarKey.F5, ToolbarKey.F6, ToolbarKey.F7, ToolbarKey.F8,
            ToolbarKey.F9, ToolbarKey.F10, ToolbarKey.F11, ToolbarKey.F12,
        )
        assertEquals((1..12).toList(), fKeys.map { functionKeyNumber(it) })
        assertEquals(null, functionKeyNumber(ToolbarKey.FN))
    }

    /** #1032: Space (0x20) with Ctrl must fold to NUL (0x00), and with Alt to ESC + byte. */
    @Test
    fun `encodeToolbarChar folds Ctrl+Space to NUL and preserves Alt prefix`() {
        org.junit.Assert.assertArrayEquals(
            byteArrayOf(0x20),
            encodeToolbarChar(' ', ctrl = false, alt = false),
        )
        org.junit.Assert.assertArrayEquals(
            byteArrayOf(0x00),
            encodeToolbarChar(' ', ctrl = true, alt = false),
        )
        org.junit.Assert.assertArrayEquals(
            byteArrayOf(0x1b, 0x20),
            encodeToolbarChar(' ', ctrl = false, alt = true),
        )
        org.junit.Assert.assertArrayEquals(
            byteArrayOf(0x1b, 0x00),
            encodeToolbarChar(' ', ctrl = true, alt = true),
        )
    }

    /** #1032: Terminal 3-state Ctrl/Alt must spend sticky modifiers via onCtrlAltUsed rather than toggling into lock mode. */
    @Test
    fun `consumeCtrlAlt prefers onCtrlAltUsed over 2-state toggles`() {
        var ctrlToggles = 0
        var altToggles = 0
        var consumed = 0
        val terminalCb = ToolbarCallbacks(
            onSendBytes = {},
            onDispatchKey = { _, _ -> },
            onToggleCtrl = { ctrlToggles++ },
            onToggleAlt = { altToggles++ },
            onCtrlAltUsed = { consumed++ },
            onToggleShift = {},
            onShiftUsed = {},
        )
        terminalCb.consumeCtrlAlt(ctrlActive = true, altActive = false)
        assertEquals(1, consumed)
        assertEquals(0, ctrlToggles)
        assertEquals(0, altToggles)

        val desktopCb = terminalCb.copy(onCtrlAltUsed = null)
        desktopCb.consumeCtrlAlt(ctrlActive = true, altActive = true)
        assertEquals(1, ctrlToggles)
        assertEquals(1, altToggles)
    }
}