package sh.haven.app

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit coverage for the share-intake naming rules (#959): display-name
 * sanitization and collision-avoidance for files copied into Downloads.
 * Pure functions, so no Robolectric needed (ConnectDeepLinkTest precedent).
 */
class ShareIntakeNamesTest {

    // --- sanitize ---

    @Test
    fun `sanitize maps null and blank to the fallback`() {
        assertEquals("shared_file", ShareIntakeNames.sanitize(null))
        assertEquals("shared_file", ShareIntakeNames.sanitize(""))
        assertEquals("shared_file", ShareIntakeNames.sanitize("   "))
    }

    @Test
    fun `sanitize maps dot segments to the fallback`() {
        assertEquals("shared_file", ShareIntakeNames.sanitize("."))
        assertEquals("shared_file", ShareIntakeNames.sanitize(".."))
        assertEquals("shared_file", ShareIntakeNames.sanitize("a/b/.."))
    }

    @Test
    fun `sanitize keeps only the last path segment`() {
        assertEquals("c.txt", ShareIntakeNames.sanitize("a/b/c.txt"))
        assertEquals("c.txt", ShareIntakeNames.sanitize("a\\b\\c.txt"))
        assertEquals("c.txt", ShareIntakeNames.sanitize("/c.txt"))
    }

    @Test
    fun `sanitize strips control characters and trims`() {
        assertEquals("file.zip", ShareIntakeNames.sanitize("  fi\u0000le\u0007.zip  "))
        // Control characters are stripped, not replaced — a tab vanishes.
        assertEquals("tabbedname", ShareIntakeNames.sanitize("tabbed\tname"))
    }

    @Test
    fun `sanitize preserves ordinary and unicode names`() {
        assertEquals("report 2026.pdf", ShareIntakeNames.sanitize("report 2026.pdf"))
        assertEquals("отчёт.txt", ShareIntakeNames.sanitize("отчёт.txt"))
        assertEquals(".bashrc", ShareIntakeNames.sanitize(".bashrc"))
    }

    @Test
    fun `sanitize caps length while preserving a plausible extension`() {
        val long = "a".repeat(200) + ".zip"
        val result = ShareIntakeNames.sanitize(long)
        assertEquals(128, result.length)
        assertEquals(".zip", result.substring(result.length - 4))
    }

    @Test
    fun `sanitize caps a huge dotless blob plainly`() {
        val long = "b".repeat(300)
        val result = ShareIntakeNames.sanitize(long)
        assertEquals(128, result.length)
        assertEquals("b".repeat(128), result)
    }

    @Test
    fun `sanitize does not treat a giant tail as an extension`() {
        // "x" + 200 chars past the dot: the tail is not a plausible extension,
        // so the plain cap applies (no ".aaaa…" kept).
        val long = "x." + "a".repeat(200)
        val result = ShareIntakeNames.sanitize(long)
        assertEquals(128, result.length)
        assertEquals("x.a".padEnd(128, 'a').take(128), result)
    }

    // --- unique ---

    @Test
    fun `unique returns the desired name when free`() {
        assertEquals("file.zip", ShareIntakeNames.unique("file.zip") { false })
    }

    @Test
    fun `unique appends a counter before the extension`() {
        val taken = setOf("file.zip", "file (1).zip")
        assertEquals("file (2).zip", ShareIntakeNames.unique("file.zip") { it in taken })
    }

    @Test
    fun `unique handles names without an extension`() {
        val taken = setOf("README", "README (1)")
        assertEquals("README (2)", ShareIntakeNames.unique("README") { it in taken })
    }

    @Test
    fun `unique treats a leading dot as part of the base`() {
        val taken = setOf(".bashrc")
        assertEquals(".bashrc (1)", ShareIntakeNames.unique(".bashrc") { it in taken })
    }

    @Test
    fun `unique splits at the last dot for multi-extension names`() {
        val taken = setOf("archive.tar.gz")
        // Last dot wins: base "archive.tar", ext ".gz".
        assertEquals("archive.tar (1).gz", ShareIntakeNames.unique("archive.tar.gz") { it in taken })
    }

    @Test
    fun `unique gives up after the try cap instead of looping forever`() {
        // Every candidate taken: the last one is returned (the caller's
        // filesystem then surfaces the residual collision as a write error).
        val result = ShareIntakeNames.unique("file.zip") { true }
        assertEquals("file (999).zip", result)
    }
}