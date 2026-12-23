package sh.haven.feature.terminal

import androidx.compose.ui.text.AnnotatedString
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.connectbot.terminal.SelectionController
import org.connectbot.terminal.SelectionRange
import org.connectbot.terminal.TerminalDimensions
import org.connectbot.terminal.TerminalEmulator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the smart-copy pipeline in [SelectionToolbar].
 *
 * Covers:
 * - [smartCopy] extraction across the three snapshot shapes it has to handle
 *   (single-row, multi-row hard-break, multi-row soft-wrap, TUI-bordered).
 * - [SmartTerminalClipboard.setText] fallback behaviour when smartCopy can't
 *   contribute non-blank content — this is the path that caused the v5.19.x
 *   clipboard-overwrite regression.
 */
class SmartCopyTest {

    private fun emulator(lines: List<String>, columns: Int? = null): TerminalEmulator {
        val width = columns ?: lines.maxOfOrNull { it.length } ?: 80
        return mockk(relaxed = true) {
            every { dimensions } returns TerminalDimensions(rows = lines.size, columns = width)
            every { getSnapshotLineTexts() } returns lines
        }
    }

    private fun controller(range: SelectionRange?, selectedText: String = ""): SelectionController =
        mockk(relaxed = true) {
            every { getSelectionRange() } returns range
            every { getSelectedText() } returns selectedText
        }

    // ---------- smartCopy ----------

    @Test
    fun `single-row selection returns the controller's text`() {
        val out = smartCopy(
            controller(
                SelectionRange(startRow = 0, startCol = 6, endRow = 0, endCol = 10),
                selectedText = "world",
            ),
            emulator(listOf("hello world")),
        )
        assertEquals("world", out)
    }

    @Test
    fun `selection spanning negative scrollback rows returns controller text (#805)`() {
        val out = smartCopy(
            controller(
                SelectionRange(startRow = -5, startCol = 0, endRow = 1, endCol = 4),
                selectedText = "scrollback line\nrow0\nrow1",
            ),
            emulator(listOf("row0  │ right", "row1  │ right")),
        )
        assertEquals("scrollback line\nrow0\nrow1", out)
    }

    @Test
    fun `multi-row hard-break selection keeps the controller's newlines`() {
        // The controller (backed by SelectionManager.getSelectedText) reports
        // hard-broken rows by inserting "\n" between them — these rows aren't
        // softWrapped, so smartCopy passes that through verbatim.
        val out = smartCopy(
            controller(
                SelectionRange(startRow = 0, startCol = 0, endRow = 1, endCol = 2),
                selectedText = "foo\nbar",
            ),
            emulator(listOf("foo", "bar"), columns = 40),
        )
        assertEquals("foo\nbar", out)
    }

    @Test
    fun `soft-wrapped selection joins without newlines via the controller`() {
        // The two rows happen to fill the 10-column viewport exactly, but
        // the controller already knows (via libvterm's softWrapped flag)
        // that they're one logical line — smartCopy returns the joined form.
        val out = smartCopy(
            controller(
                SelectionRange(startRow = 0, startCol = 0, endRow = 1, endCol = 9),
                selectedText = "abcdefghijklmnopqrst",
            ),
            emulator(listOf("abcdefghij", "klmnopqrst"), columns = 10),
        )
        assertEquals("abcdefghijklmnopqrst", out)
    }

    @Test
    fun `TUI selection inside one panel copies the highlighted text verbatim (#639)`() {
        // Three rows, each with a Unicode box-drawing border at column 6, and
        // the selection anchored on the left panel ("left  "). The selection
        // does not cross the border column, so it is an ordinary selection:
        // the controller's verbatim text is copied, full rows and adjacent
        // panels are not substituted (#639).
        val out = smartCopy(
            controller(
                SelectionRange(startRow = 0, startCol = 0, endRow = 2, endCol = 5),
                selectedText = "left\nline2\nline3",
            ),
            emulator(
                listOf(
                    "left  │ right",
                    "line2 │ data ",
                    "line3 │ more ",
                ),
            ),
        )
        assertEquals("left\nline2\nline3", out)
    }

    @Test
    fun `selection crossing a border column strips to the starting panel`() {
        // The selection runs from the left edge of the left panel across the
        // border column into the right panel. Border stripping applies: the
        // copied text is bounded by the border columns and the border
        // character itself is excluded even though the selection starts on
        // the border column (startCol 0 with a border at col 0, zellij's
        // pane-edge shape).
        val out = smartCopy(
            controller(SelectionRange(startRow = 0, startCol = 0, endRow = 2, endCol = 12)),
            emulator(
                listOf(
                    "│left  │ right",
                    "│line2 │ data ",
                    "│line3 │ more ",
                ),
            ),
        )
        assertEquals("left\nline2\nline3", out)
    }

    @Test
    fun `zellij pane selection between borders copies verbatim (#639)`() {
        // The #639 shape: zellij draws a pane frame, so every row carries │
        // at columns 0 and 29. Any multi-row selection inside the pane used
        // to trip the border heuristic and copy whole rows between the
        // borders instead of the selected text. The selection's own columns
        // (1..10) contain no border column, so the copy is verbatim.
        val lines = listOf(
            "│ian@msi-z790:~$ echo AAAA-  │",
            "│AAAA-BBBB-CCCC-DDDD-EEEE    │",
            "│ian@msi-z790:~$             │",
        )
        val out = smartCopy(
            controller(
                SelectionRange(startRow = 0, startCol = 1, endRow = 2, endCol = 10),
                selectedText = "ian@msi-z\nAAAA-BBBB-\nian@msi-z",
            ),
            emulator(lines),
        )
        assertEquals("ian@msi-z\nAAAA-BBBB-\nian@msi-z", out)
    }

    @Test
    fun `scrolled-back selection skips screen-line heuristics (#639 follow-up)`() {
        // Viewport scrolled 5 lines up: the selection's rows resolve against
        // scrollback, but getSnapshotLineTexts() returns only the visible
        // screen. Any heuristic reading the screen list (border strip, URL
        // rebuild) would match lines that are not the selection's rows.
        // smartCopy must fall through to the controller's scrollback-aware
        // text even though the visible screen shows a border column the
        // selection's column span would cross.
        val out = smartCopy(
            controller(
                SelectionRange(startRow = 0, startCol = 0, endRow = 2, endCol = 12),
                selectedText = "real\nselection\ntext",
            ),
            emulator(
                listOf(
                    "left  │ right",
                    "line2 │ data ",
                    "line3 │ more ",
                ),
            ),
            scrollbackPosition = 5,
        )
        assertEquals("real\nselection\ntext", out)
    }

    @Test
    fun `ascii pipe columns do not trigger panel stripping (#581)`() {
        // Reporter's shape: a block of content lines whose column of '|' is
        // consistent (ls output, paths, tables). The old border check accepted
        // ASCII '|', so copying this pasted fragments cut at the pipe column.
        // The whole selection must now come through verbatim.
        val lines = listOf(
            "1705 | /usr/bin/gcc       | 2024-01-02 | 1.2M",
            "1706 | /usr/bin/g++       | 2024-01-02 | 1.2M",
            "1707 | /usr/bin/ld        | 2024-01-02 | 900K",
        )
        val out = smartCopy(
            controller(
                SelectionRange(startRow = 0, startCol = 0, endRow = 2, endCol = 44),
                selectedText = lines.joinToString("\n"),
            ),
            emulator(lines),
        )
        assertEquals(lines.joinToString("\n"), out)
    }

    @Test
    fun `selection starting past end of short line yields no contribution`() {
        // This is the shape that silently wrote `""` to the clipboard in
        // v5.19.x — selection columns point past where the line's real
        // content ends, so the controller has nothing selected. smartCopy
        // now returns null in that case (rather than ""), which
        // SmartTerminalClipboard.setText reads as "no contribution" and
        // keeps the caller's AnnotatedString instead of clobbering the
        // clipboard with empty text.
        val out = smartCopy(
            controller(
                SelectionRange(startRow = 0, startCol = 50, endRow = 0, endCol = 55),
                selectedText = "",
            ),
            emulator(listOf("short"), columns = 80),
        )
        assertNull(out)
    }

    @Test
    fun `null selection returns null`() {
        val out = smartCopy(
            controller(range = null),
            emulator(listOf("whatever")),
        )
        assertNull(out)
    }

    @Test
    fun `controller text is returned verbatim for full-width hard-broken rows`() {
        // Pair with the soft-wrap test above: same row layout (two rows
        // exactly filling the 10-col viewport), but the controller reports
        // them as hard-broken (libvterm's softWrapped=false). smartCopy
        // must trust the controller and preserve the newline.
        val out = smartCopy(
            controller(
                range = SelectionRange(startRow = 0, startCol = 0, endRow = 1, endCol = 9),
                selectedText = "abcdefghij\nklmnopqrst",
            ),
            emulator(listOf("abcdefghij", "klmnopqrst"), columns = 10),
        )
        assertEquals("abcdefghij\nklmnopqrst", out)
    }

    @Test
    fun `border-strip path bypasses controller getSelectedText`() {
        // When the selection crosses a TUI border column, the panel-extract
        // path takes over regardless of what the controller would have
        // returned — the border strip operates on full row text, not the
        // logical selection. The selection here spans cols 0..12, crossing
        // the border at col 6 into the right panel. Pass a deliberately
        // wrong getSelectedText() to prove it isn't consulted on this
        // branch.
        val out = smartCopy(
            controller(
                range = SelectionRange(startRow = 0, startCol = 0, endRow = 2, endCol = 12),
                selectedText = "WRONG_VALUE_FROM_CONTROLLER",
            ),
            emulator(
                listOf(
                    "left  │ right",
                    "line2 │ data ",
                    "line3 │ more ",
                ),
            ),
        )
        assertEquals("left\nline2\nline3", out)
    }

    @Test
    fun `smartCopy reconstructs a hanging-indent wrapped URL without newline or indent`() {
        // Selection spans the URL row and the indented tail row. The rows are
        // hard-broken (not softWrapped), so getSelectedText would return them
        // with a "\n" + indent. smartCopy rejoins into the clean URL instead.
        val out = smartCopy(
            controller(
                SelectionRange(startRow = 0, startCol = 0, endRow = 1, endCol = 5),
                selectedText = "https://github.com/GlassOnTin/iSpindlePlotter.gi\n     t",
            ),
            emulator(
                listOf(
                    "https://github.com/GlassOnTin/iSpindlePlotter.gi",
                    "     t",
                ),
                columns = 61,
            ),
        )
        assertEquals("https://github.com/GlassOnTin/iSpindlePlotter.git", out)
    }

    @Test
    fun `smartCopy keeps multi-row prose verbatim`() {
        // A real multi-row prose selection does not rejoin into a single URL,
        // so smartCopy preserves the controller's newline-bearing text.
        val out = smartCopy(
            controller(
                SelectionRange(startRow = 0, startCol = 0, endRow = 1, endCol = 13),
                selectedText = "see https://example.com\nand more notes",
            ),
            emulator(
                listOf(
                    "see https://example.com",
                    "  and more notes",
                ),
                columns = 40,
            ),
        )
        assertEquals("see https://example.com\nand more notes", out)
    }

    // ---------- SmartTerminalClipboard.setText ----------

    private fun clipboard(
        controllerRange: SelectionRange?,
        lines: List<String>,
        columns: Int = 80,
        selectedText: String = "",
        scrollbackPosition: Int = 0,
    ): Pair<SmartTerminalClipboard, androidx.compose.ui.platform.ClipboardManager> {
        val delegate = mockk<androidx.compose.ui.platform.ClipboardManager>(relaxed = true)
        val smart = SmartTerminalClipboard(
            delegate = delegate,
            getEmulator = { emulator(lines, columns = columns) },
            getController = { controller(controllerRange, selectedText = selectedText) },
            getScrollbackPosition = { scrollbackPosition },
        )
        return smart to delegate
    }

    @Test
    fun `setText uses smartCopy result when it contributes content`() {
        val (smart, delegate) = clipboard(
            controllerRange = SelectionRange(0, 6, 0, 10),
            lines = listOf("hello world"),
            selectedText = "world",
        )
        // Caller passes an unprocessed AnnotatedString; smartCopy returns
        // the controller's selected text ("world") and SmartTerminalClipboard
        // substitutes that for the caller's text.
        smart.setText(AnnotatedString("hello world"))

        val captured = slot<AnnotatedString>()
        verify { delegate.setText(capture(captured)) }
        assertEquals("world", captured.captured.text)
    }

    @Test
    fun `setText with a scrolled-back selection keeps the verbatim controller text`() {
        // The iSpindle wrapped-URL fixture, but the viewport is scrolled 5
        // lines up, so the screen rows are not the selection's rows. The
        // URL-rebuild path must not fire on screen lines the user never
        // selected; the controller's scrollback-aware text (newline kept)
        // is written instead.
        val (smart, delegate) = clipboard(
            controllerRange = SelectionRange(0, 0, 1, 9),
            lines = listOf(
                "https://github.com/GlassOnTin/iSpindlePlotter.gi",
                "     t",
            ),
            columns = 61,
            selectedText = "https://github.com/GlassOnTin/iSpindlePlotter.gi\n     t",
            scrollbackPosition = 5,
        )
        smart.setText(AnnotatedString("caller"))

        val captured = slot<AnnotatedString>()
        verify { delegate.setText(capture(captured)) }
        assertEquals(
            "https://github.com/GlassOnTin/iSpindlePlotter.gi\n     t",
            captured.captured.text,
        )
    }

    @Test
    fun `setText falls back to caller text when smartCopy has no contribution`() {
        // Selection is past the end of a short line → controller returns "",
        // smartCopy returns null. Without the fallback, the clipboard would
        // silently be cleared — the v5.19.x regression. With the fallback,
        // the caller's text (what SelectionManager extracted) is used.
        val (smart, delegate) = clipboard(
            controllerRange = SelectionRange(0, 50, 0, 55),
            lines = listOf("short"),
            selectedText = "",
        )
        smart.setText(AnnotatedString("short-from-selection"))

        val captured = slot<AnnotatedString>()
        verify { delegate.setText(capture(captured)) }
        assertEquals("short-from-selection", captured.captured.text)
    }

    @Test
    fun `setText falls back when controller is null`() {
        val delegate = mockk<androidx.compose.ui.platform.ClipboardManager>(relaxed = true)
        val smart = SmartTerminalClipboard(
            delegate = delegate,
            getEmulator = { emulator(listOf("text")) },
            getController = { null },
        )
        smart.setText(AnnotatedString("raw text"))

        val captured = slot<AnnotatedString>()
        verify { delegate.setText(capture(captured)) }
        assertEquals("raw text", captured.captured.text)
    }

    // ---------- expandAcrossUrlWrap ----------

    @Test
    fun `URL wrap walks forward across a scheme-prefixed continuation`() {
        // Tapped word "https://github.com/GlassOnTin/Haven/iss" sits at
        // row 0 cols 0..38 (the row's full trimmed width); the URL
        // continues as "ues/89" on row 1.
        val span = expandAcrossUrlWrap(
            lines = listOf(
                "https://github.com/GlassOnTin/Haven/iss",
                "ues/89",
                "more prose",
            ),
            row = 0,
            wordStartCol = 0,
            wordEndCol = 38,
        )
        assertNotNull(span)
        assertEquals(0, span!!.startRow)
        assertEquals(0, span.startCol)
        assertEquals(1, span.endRow)
        assertEquals(5, span.endCol)  // 'ues/89' ends at col 5
    }

    @Test
    fun `URL wrap walks backward from a continuation row into the scheme row`() {
        // Long-press on "ues/89" (row 1) should walk backward to pick up
        // the URL start on row 0.
        val span = expandAcrossUrlWrap(
            lines = listOf(
                "https://github.com/GlassOnTin/Haven/iss",
                "ues/89",
            ),
            row = 1,
            wordStartCol = 0,
            wordEndCol = 5,
        )
        assertNotNull(span)
        assertEquals(0, span!!.startRow)
        assertEquals(0, span.startCol)
        assertEquals(1, span.endRow)
        assertEquals(5, span.endCol)
    }

    @Test
    fun `URL wrap does not consume adjacent prose without a URL scheme`() {
        // Two long contiguous tokens on adjacent rows but no scheme in
        // the joined text — don't expand.
        val span = expandAcrossUrlWrap(
            lines = listOf(
                "abcdefghijklmnopqrstuvwxyzabcdefghijklmn",
                "opqrstuvwxyz",
            ),
            row = 0,
            wordStartCol = 0,
            wordEndCol = 39,
        )
        assertNull(span)
    }

    @Test
    fun `URL wrap returns null when word is mid-row`() {
        // Word in the middle of a row has whitespace on both sides — not
        // wrapped, nothing to do.
        val span = expandAcrossUrlWrap(
            lines = listOf(
                "  https://example.com  ",
                "  next line text  ",
            ),
            row = 0,
            wordStartCol = 2,
            wordEndCol = 20,
        )
        assertNull(span)
    }

    @Test
    fun `URL wrap stops on multi-word indented prose`() {
        // The next row is indented prose with multiple words — a line full of
        // text, not a hanging-indent wrap tail. Must not join (guards the
        // common false-positive).
        val span = expandAcrossUrlWrap(
            lines = listOf(
                "https://example.com/some/pa",
                "  indented continuation",
            ),
            row = 0,
            wordStartCol = 0,
            wordEndCol = 26,
            columns = 40,
        )
        assertNull(span)
    }

    @Test
    fun `URL wrap joins a hanging-indent single-char tail`() {
        // The exact iSpindle case: Claude Code wrapped the final 't' of
        // '.git' onto the next line behind a 5-space hanging indent. The
        // continuation is a single short run on an otherwise-blank line.
        val span = expandAcrossUrlWrap(
            lines = listOf(
                "https://github.com/GlassOnTin/iSpindlePlotter.gi",
                "     t",
            ),
            row = 0,
            wordStartCol = 0,
            wordEndCol = 47, // '.gi' ends at the row's trimmed edge
            columns = 61,
        )
        assertNotNull(span)
        assertEquals(0, span!!.startRow)
        assertEquals(0, span.startCol)
        assertEquals(1, span.endRow)
        assertEquals(5, span.endCol) // the 't' at col 5
    }

    @Test
    fun `URL wrap joins a hanging-indent multi-char tail`() {
        // Not just single characters: a short indented run like '/issues'
        // left alone on its line is a wrap tail too.
        val span = expandAcrossUrlWrap(
            lines = listOf(
                "https://github.com/GlassOnTin/Haven",
                "   /issues",
            ),
            row = 0,
            wordStartCol = 0,
            wordEndCol = 34,
            columns = 40,
        )
        assertNotNull(span)
        assertEquals(1, span!!.endRow)
        assertEquals(9, span.endCol) // '/issues' ends at col 9
    }

    @Test
    fun `URL wrap does not join an indented run that fills the line`() {
        // A long indented run is not the mostly-blank shape of a wrap tail —
        // more likely a reflowed paragraph. Don't join.
        val span = expandAcrossUrlWrap(
            lines = listOf(
                "https://example.com/aaaaaaaaaaaaaaaaaaaa",
                "   bbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
            ),
            row = 0,
            wordStartCol = 0,
            wordEndCol = 39,
            columns = 40,
        )
        assertNull(span)
    }

    // ---------- SmartTerminalClipboard.setText ----------

    @Test
    fun `setText falls back when smartCopy returns only whitespace`() {
        // The controller is allowed to return whitespace-only text (e.g. a
        // selection covering trailing padding on a row that
        // SelectionManager trims to spaces). isNullOrBlank() treats that as
        // no contribution, so we keep the caller's text.
        val (smart, delegate) = clipboard(
            controllerRange = SelectionRange(0, 5, 0, 8),
            lines = listOf("text    "),
            selectedText = "   ",
        )
        smart.setText(AnnotatedString("meaningful"))

        val captured = slot<AnnotatedString>()
        verify { delegate.setText(capture(captured)) }
        assertTrue(
            "expected caller text or non-blank smartCopy output, got \"${captured.captured.text}\"",
            captured.captured.text.isNotBlank(),
        )
    }

    // ---------- expandSelectionToWord (#716) ----------

    @Test
    fun `expandSelectionToWord uses controller visible lines when scrolled into scrollback`() {
        // Live bottom screen has whitespace at (row = 0, col = 8), whereas the
        // scrolled-back viewport line at row 0 has the token "scrollback-token"
        // spanning cols 4..19. Pre-fix, expandSelectionToWord read
        // emulator.getSnapshotLineTexts() (live screen only), saw whitespace at
        // col 8, and refused to expand (or expanded to the wrong column span).
        val ctrl = mockk<SelectionController>(relaxed = true) {
            every { getSelectionRange() } returns SelectionRange(0, 8, 0, 8)
            every { scrollbackPosition } returns 5
            every { getVisibleLineTexts() } returns listOf("    scrollback-token    ")
        }
        val emu = emulator(listOf("                 "))

        expandSelectionToWord(ctrl, emu)

        verify { ctrl.updateSelectionStart(0, 4) }
        verify { ctrl.updateSelectionEnd(0, 19) }
    }

    @Test
    fun `expandSelectionToWord spans soft-wrapped file path across multiple rows (#928)`() {
        val visible = listOf(
            "ls /var/cache/pacman",
            "/pkg/xfce4-terminal-",
            "1.1.4-1-x86_64.zst  ",
        )
        // Long-press on row 0 col 10 ("cache") where row 0 and row 1 are softWrapped.
        val ctrlFromRow0 = mockk<SelectionController>(relaxed = true) {
            every { getSelectionRange() } returns SelectionRange(0, 10, 0, 10)
            every { scrollbackPosition } returns 0
            every { getVisibleLineTexts() } returns visible
            every { isRowSoftWrapped(0) } returns true
            every { isRowSoftWrapped(1) } returns true
            every { isRowSoftWrapped(2) } returns false
        }
        expandSelectionToWord(ctrlFromRow0, emulator(visible))
        verify { ctrlFromRow0.updateSelectionStart(0, 3) }
        verify { ctrlFromRow0.updateSelectionEnd(2, 17) }

        // Long-press on continuation row 2 col 4 (".4-1") -> walks backward across rows 1 and 0.
        val ctrlFromRow2 = mockk<SelectionController>(relaxed = true) {
            every { getSelectionRange() } returns SelectionRange(2, 4, 2, 4)
            every { scrollbackPosition } returns 0
            every { getVisibleLineTexts() } returns visible
            every { isRowSoftWrapped(0) } returns true
            every { isRowSoftWrapped(1) } returns true
            every { isRowSoftWrapped(2) } returns false
        }
        expandSelectionToWord(ctrlFromRow2, emulator(visible))
        verify { ctrlFromRow2.updateSelectionStart(0, 3) }
        verify { ctrlFromRow2.updateSelectionEnd(2, 17) }

        // Hard-broken non-URL rows (isRowSoftWrapped = false) stay confined to the tapped row.
        val ctrlHardBreak = mockk<SelectionController>(relaxed = true) {
            every { getSelectionRange() } returns SelectionRange(0, 10, 0, 10)
            every { scrollbackPosition } returns 0
            every { getVisibleLineTexts() } returns visible
            every { isRowSoftWrapped(any()) } returns false
        }
        expandSelectionToWord(ctrlHardBreak, emulator(visible))
        verify { ctrlHardBreak.updateSelectionStart(0, 3) }
        verify { ctrlHardBreak.updateSelectionEnd(0, 19) }
    }

    @Test
    fun `expandSelectionToWord and smartCopy keep 15-row padded TUI OAuth URL intact from any row`() {
        val ceefaxRows = listOf(
            " ─────────────────────────────────────────────── ",
            " https://accounts.google.com/o/oauth2/auth?acces ",
            " s_type=offline&client_id=1071006060591-tmhssin2 ",
            " h21lcre235vtolojh4g403ep.apps.googleusercontent ",
            " .com&code_challenge=HWzHe69nhm5Y6jykHKMAY4PBt4v ",
            " 7pqoXBazmIdEY8Dc&code_challenge_method=S256&pro ",
            " mpt=consent&redirect_uri=https%3A%2F%2Fantigrav ",
            " ity.google%2Foauth-callback&response_type=code& ",
            " scope=https%3A%2F%2Fwww.googleapis.com%2Fauth%2 ",
            " Fcloud-platform+https%3A%2F%2Fwww.googleapis.co ",
            " m%2Fauth%2Fuserinfo.email+https%3A%2F%2Fwww.goo ",
            " gleapis.com%2Fauth%2Fuserinfo.profile+https%3A% ",
            " 2F%2Fwww.googleapis.com%2Fauth%2Fcclog+https%3A ",
            " %2F%2Fwww.googleapis.com%2Fauth%2Fexperimentsan ",
            " dconfigs+https%3A%2F%2Fwww.googleapis.com%2Faut ",
            " h%2Faicode+openid&state=y4reLZmWzes34syIVr_kVA  ",
            " ─────────────────────────────────────────────── ",
        )
        val expectedUrl = ceefaxRows.subList(1, 16).joinToString("") { it.trim() }
        val emu = emulator(ceefaxRows).also {
            every { it.dimensions } returns org.connectbot.terminal.TerminalDimensions(columns = 49, rows = ceefaxRows.size)
        }

        for (tapRow in 1..15) {
            var currentRange = SelectionRange(tapRow, 10, tapRow, 10)
            val ctrl = mockk<SelectionController>(relaxed = true) {
                every { getSelectionRange() } answers { currentRange }
                every { updateSelectionStart(any(), any()) } answers {
                    currentRange = currentRange.copy(startRow = firstArg(), startCol = secondArg())
                }
                every { updateSelectionEnd(any(), any()) } answers {
                    currentRange = currentRange.copy(endRow = firstArg(), endCol = secondArg())
                }
                every { scrollbackPosition } returns 0
                every { getVisibleLineTexts() } returns ceefaxRows
                every { isRowSoftWrapped(any()) } returns false
            }
            expandSelectionToWord(ctrl, emu)
            assertEquals("tapRow=$tapRow start", 1 to 1, currentRange.startRow to currentRange.startCol)
            assertEquals("tapRow=$tapRow end", 15 to 46, currentRange.endRow to currentRange.endCol)
            assertEquals("tapRow=$tapRow smartCopy", expectedUrl, smartCopy(ctrl, emu, scrollbackPosition = 0))
        }
    }

    @Test
    fun `expandSelectionToWord unwraps Claude Code ⎿-decorated wrapped URL and excludes trailing single quote (#791)`() {
        val rows = listOf(
            "● Bash(curl 'https://example.com/api/v1/projects/very-long-name",
            "  ⎿  /subpath/result.json')",
        )
        val span = expandAcrossUrlWrap(
            lines = rows,
            row = 0,
            wordStartCol = 12, // starts at `'https://...`
            wordEndCol = 62,
            columns = 64,
        )
        assertNotNull("expected decorated wrapped URL to expand across ⎿ continuation", span)
        assertEquals(0 to 13, span!!.startRow to span.startCol) // after opening `'`
        assertEquals(1 to 24, span.endRow to span.endCol) // before closing `')`
    }

    @Test
    fun `expandSelectionToWord uses termlib unified getDetectedUrlSpanAt when available`() {
        val visible = listOf(
            "                    https://login.example.com/device/authorize?client_id=haven99                    ",
            "                    &code_challenge=HWzHe69nhm5Y6jykHKMAY4PBt4v7pqoXBazmIdEY8Dc1                    ",
        )
        val ctrl = mockk<SelectionController>(relaxed = true) {
            every { getSelectionRange() } returns SelectionRange(1, 30, 1, 30)
            every { scrollbackPosition } returns 0
            every { getVisibleLineTexts() } returns visible
            every { isRowSoftWrapped(any()) } returns false
            every { getDetectedUrlSpanAt(1, 30) } returns SelectionRange(0, 20, 1, 79)
        }
        expandSelectionToWord(ctrl, emulator(visible, columns = 100))
        verify { ctrl.updateSelectionStart(0, 20) }
        verify { ctrl.updateSelectionEnd(1, 79) }
    }

    @Test
    fun `SmartTerminalClipboard resolveUrlWithProbe skips PTY resize when unclipped and probes when clipped (#1006)`() = runBlocking {
        val shortUrl = "https://example.com/open/?vault=demo&file=Projects%2FShort%20note.md"
        val fullClippedUrl = shortUrl + "&extra=unwrapped"

        val unclippedEmu = mockk<TerminalEmulator>(relaxed = true) {
            every { isAltScreenActive() } returns true
            every { isAltScreenUrlPotentiallyClipped(shortUrl) } returns false
            coEvery { probeUnwrappedUrlViaTemporaryResize(any()) } returns "https://wrong.example/longer"
        }
        val delegate = mockk<androidx.compose.ui.platform.ClipboardManager>(relaxed = true)
        val unclippedSmart = SmartTerminalClipboard(
            delegate = delegate,
            getEmulator = { unclippedEmu },
            getController = { null },
            getScrollbackPosition = { 0 },
        )
        assertEquals(shortUrl, unclippedSmart.resolveUrlWithProbe(shortUrl))
        coVerify(exactly = 0) { unclippedEmu.probeUnwrappedUrlViaTemporaryResize(any()) }

        val clippedEmu = mockk<TerminalEmulator>(relaxed = true) {
            every { isAltScreenActive() } returns true
            every { isAltScreenUrlPotentiallyClipped(shortUrl) } returns true
            coEvery { probeUnwrappedUrlViaTemporaryResize(shortUrl) } returns fullClippedUrl
        }
        val clippedSmart = SmartTerminalClipboard(
            delegate = delegate,
            getEmulator = { clippedEmu },
            getController = { null },
            getScrollbackPosition = { 0 },
        )
        assertEquals(fullClippedUrl, clippedSmart.resolveUrlWithProbe(shortUrl))
        coVerify(exactly = 1) { clippedEmu.probeUnwrappedUrlViaTemporaryResize(shortUrl) }
    }
}

