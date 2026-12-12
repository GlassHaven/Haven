package sh.haven.core.local.proot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #959 — the clean-room 7z reader's happy paths and extraction hygiene.
 * Happy-path fixtures are real 7z 26.00 archives (store/Copy, raw Deflate,
 * LZMA1, LZMA2 with an encoded header, and LZMA2 with a plain header); the
 * hostile fixtures are hand-built plain-header archives that pin the same
 * pre-pass refusals as [SafeZipExtractorTest]: zip-slip and absolute names
 * write nothing, an over-declared entry size is refused before any read, and
 * an empty archive succeeds with zero counts. A truncated archive must be
 * reported as a [ZipExtractOutcome.Failure], never thrown.
 */
class SevenZipExtractorTest {

    private fun tempDir(prefix: String): File =
        File.createTempFile(prefix, "").apply {
            delete()
            mkdirs()
        }

    /** Copy a fixture from test resources into [dir] and return the new File. */
    private fun copyFixture(dir: File, name: String): File {
        val out = File(dir, name)
        javaClass.getResourceAsStream("/7z/$name").use { input ->
            requireNotNull(input) { "fixture $name missing from test resources" }
            out.outputStream().use { input.copyTo(it) }
        }
        return out
    }

    // region: happy paths

    @Test
    fun `a stored (Copy) 7z extracts with correct counts and content`() {
        val dir = tempDir("haven-7z-store")
        try {
            val archive = copyFixture(dir, "store.7z")
            val target = File(dir, "out")
            val outcome = extract7zSafely(archive, target)
            assertTrue("expected success, got $outcome", outcome is ZipExtractOutcome.Success)
            outcome as ZipExtractOutcome.Success
            assertEquals(2, outcome.files)
            assertEquals(0, outcome.directories)
            assertEquals(40L, outcome.bytes)
            assertEquals("hello 7z world\n", File(target, "plain.txt").readText())
            assertEquals("second file content here\n", File(target, "second.txt").readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a raw deflate 7z extracts with correct counts`() {
        val dir = tempDir("haven-7z-deflate")
        try {
            val archive = copyFixture(dir, "deflate.7z")
            val target = File(dir, "out")
            val outcome = extract7zSafely(archive, target)
            assertTrue("expected success, got $outcome", outcome is ZipExtractOutcome.Success)
            outcome as ZipExtractOutcome.Success
            assertEquals(2, outcome.files)
            assertEquals(0, outcome.directories)
            assertEquals(40L, outcome.bytes)
            assertEquals("hello 7z world\n", File(target, "plain.txt").readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `an LZMA1 7z extracts with correct counts`() {
        val dir = tempDir("haven-7z-lzma1")
        try {
            val archive = copyFixture(dir, "lzma1.7z")
            val target = File(dir, "out")
            val outcome = extract7zSafely(archive, target)
            assertTrue("expected success, got $outcome", outcome is ZipExtractOutcome.Success)
            outcome as ZipExtractOutcome.Success
            assertEquals(2, outcome.files)
            assertEquals(0, outcome.directories)
            assertEquals(73L, outcome.bytes)
            assertEquals(23L, File(target, "a.txt").length())
            assertEquals(50L, File(target, "b.txt").length())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `an LZMA2 solid 7z with an encoded header extracts with correct counts`() {
        val dir = tempDir("haven-7z-lzma2")
        try {
            val archive = copyFixture(dir, "lzma2-solid.7z")
            val target = File(dir, "out")
            val outcome = extract7zSafely(archive, target)
            assertTrue("expected success, got $outcome", outcome is ZipExtractOutcome.Success)
            outcome as ZipExtractOutcome.Success
            assertEquals(4, outcome.files)
            assertEquals(1, outcome.directories)
            assertEquals(105040L, outcome.bytes)
            assertTrue(File(target, "nested").isDirectory)
            assertEquals(15L, File(target, "plain.txt").length())
            assertEquals("hello 7z world\n", File(target, "plain.txt").readText())
            assertEquals(100000L, File(target, "nested/random.bin").length())
            assertEquals(5000L, File(target, "nested/repeat.txt").length())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `an LZMA2 7z with a plain header extracts with correct counts`() {
        val dir = tempDir("haven-7z-lzma2plain")
        try {
            val archive = copyFixture(dir, "lzma2-plain-header.7z")
            val target = File(dir, "out")
            val outcome = extract7zSafely(archive, target)
            assertTrue("expected success, got $outcome", outcome is ZipExtractOutcome.Success)
            outcome as ZipExtractOutcome.Success
            assertEquals(1, outcome.files)
            assertEquals(0, outcome.directories)
            assertEquals(1164890L, outcome.bytes)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `an empty 7z succeeds with zero counts`() {
        val dir = tempDir("haven-7z-empty")
        try {
            val archive = copyFixture(dir, "empty.7z")
            val outcome = extract7zSafely(archive, File(dir, "out"))
            assertTrue("expected success, got $outcome", outcome is ZipExtractOutcome.Success)
            outcome as ZipExtractOutcome.Success
            assertEquals(0, outcome.files)
            assertEquals(0, outcome.directories)
            assertEquals(0L, outcome.bytes)
        } finally {
            dir.deleteRecursively()
        }
    }

    // endregion

    // region: hygiene

    @Test
    fun `a zip-slip entry refuses the whole archive and writes nothing`() {
        val dir = tempDir("haven-7z-slip")
        try {
            val archive = copyFixture(dir, "zip-slip.7z")
            val target = File(dir, "out")
            val outcome = extract7zSafely(archive, target)
            assertTrue("expected failure, got $outcome", outcome is ZipExtractOutcome.Failure)
            // The pre-pass runs before the target directory is even created.
            assertFalse(target.exists())
            assertFalse(File(dir, "evil.txt").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `an absolute entry name is refused`() {
        val dir = tempDir("haven-7z-abs")
        try {
            val archive = copyFixture(dir, "absolute.7z")
            val target = File(dir, "out")
            val outcome = extract7zSafely(archive, target)
            assertTrue("expected failure, got $outcome", outcome is ZipExtractOutcome.Failure)
            assertFalse(target.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `an entry whose declared size exceeds the per-entry limit is refused`() {
        val dir = tempDir("haven-7z-lying")
        try {
            val archive = copyFixture(dir, "lying-size.7z")
            // Declared expansion is 2 GiB; the default per-entry cap is 1 GiB.
            val outcome = extract7zSafely(archive, File(dir, "out"))
            assertTrue("expected failure, got $outcome", outcome is ZipExtractOutcome.Failure)
            assertFalse(File(dir, "out").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    // endregion

    // region: corruption

    @Test
    fun `a truncated archive is reported, not thrown`() {
        val dir = tempDir("haven-7z-trunc")
        try {
            val archive = copyFixture(dir, "lzma2-solid.7z")
            val bytes = archive.readBytes()
            archive.writeBytes(bytes.copyOf(bytes.size - 50)) // chop into the trailing header block
            val outcome = extract7zSafely(archive, File(dir, "out"))
            assertTrue("expected failure, got $outcome", outcome is ZipExtractOutcome.Failure)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a non-7z file is reported, not thrown`() {
        val dir = tempDir("haven-7z-not7z")
        try {
            val bogus = File(dir, "bogus.7z")
            bogus.writeBytes("this is not a 7z archive".toByteArray())
            val outcome = extract7zSafely(bogus, File(dir, "out"))
            assertTrue("expected failure, got $outcome", outcome is ZipExtractOutcome.Failure)
        } finally {
            dir.deleteRecursively()
        }
    }

    // endregion

    // region: listing & routing support

    @Test
    fun `listing a stored 7z reports both entries with their sizes`() {
        val dir = tempDir("haven-7z-list-store")
        try {
            val archive = copyFixture(dir, "store.7z")
            val outcome = list7zEntries(archive)
            assertTrue("expected success, got $outcome", outcome is SevenZipListOutcome.Success)
            val entries = (outcome as SevenZipListOutcome.Success).entries
            val byName = entries.associate { it.name to it.size }
            assertEquals(setOf("plain.txt", "second.txt"), byName.keys)
            assertEquals(15L, byName["plain.txt"])
            assertEquals(25L, byName["second.txt"])
            assertTrue(entries.none { it.isDirectory })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `listing an lzma2 plain-header 7z reports the single entry`() {
        val dir = tempDir("haven-7z-list-lzma2")
        try {
            val archive = copyFixture(dir, "lzma2-plain-header.7z")
            val outcome = list7zEntries(archive)
            assertTrue("expected success, got $outcome", outcome is SevenZipListOutcome.Success)
            val entries = (outcome as SevenZipListOutcome.Success).entries
            assertEquals(1, entries.size)
            assertEquals("comp.txt", entries[0].name)
            assertEquals(1164890L, entries[0].size)
            assertFalse(entries[0].isDirectory)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `listing a header-encrypted 7z reports HeaderEncrypted`() {
        val dir = tempDir("haven-7z-list-mhe")
        try {
            val archive = copyFixture(dir, "encrypted-mhe.7z")
            val outcome = list7zEntries(archive)
            assertEquals(SevenZipListOutcome.HeaderEncrypted, outcome)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `extracting a header-encrypted 7z fails without creating the target directory`() {
        val dir = tempDir("haven-7z-mhe-extract")
        try {
            val archive = copyFixture(dir, "encrypted-mhe.7z")
            val target = File(dir, "out")
            val outcome = extract7zSafely(archive, target)
            assertTrue("expected failure, got $outcome", outcome is ZipExtractOutcome.Failure)
            assertTrue(
                "the refusal should mention encryption: $outcome",
                (outcome as ZipExtractOutcome.Failure).reason.contains("encrypted"),
            )
            assertFalse("the target directory must not be created", target.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `listing a missing 7z is a failure, not a throw`() {
        val dir = tempDir("haven-7z-list-missing")
        try {
            val outcome = list7zEntries(File(dir, "nope.7z"))
            assertTrue("expected failure, got $outcome", outcome is SevenZipListOutcome.Failure)
        } finally {
            dir.deleteRecursively()
        }
    }

    // endregion
}