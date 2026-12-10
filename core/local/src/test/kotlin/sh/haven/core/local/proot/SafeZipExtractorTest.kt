package sh.haven.core.local.proot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * #959 Part B — the native zip extraction hygiene the extract UI relies on.
 * The tests pin the #960 acceptance criteria: zip-slip refusal (nothing
 * written), absolute-path refusal, symlink entries inert (never created as
 * links, and nothing resolves through a pre-existing outside symlink),
 * per-entry and total size caps, and the plain happy path.
 */
class SafeZipExtractorTest {

    private fun tempDir(prefix: String): File =
        File.createTempFile(prefix, "").apply {
            delete()
            mkdirs()
        }

    private fun buildZip(
        file: File,
        entries: List<Pair<String, ByteArray?>>,
    ) {
        ZipOutputStream(file.outputStream()).use { zos ->
            for ((name, content) in entries) {
                val entry = ZipEntry(name)
                zos.putNextEntry(entry)
                if (content != null) zos.write(content)
                zos.closeEntry()
            }
        }
    }

    @Test
    fun `a plain zip extracts with correct counts and content`() {
        val dir = tempDir("haven-zip-ok")
        try {
            val zip = File(dir, "a.zip")
            buildZip(
                zip,
                listOf(
                    "hello.txt" to "hello".toByteArray(),
                    "nested/deep.txt" to "deep".toByteArray(),
                    "emptydir/" to null,
                ),
            )
            val target = File(dir, "out")
            val outcome = extractZipSafely(zip, target)
            assertTrue("expected success, got $outcome", outcome is ZipExtractOutcome.Success)
            outcome as ZipExtractOutcome.Success
            assertEquals(2, outcome.files)
            assertEquals(1, outcome.directories)
            assertEquals(9L, outcome.bytes)
            assertEquals("hello", File(target, "hello.txt").readText())
            assertEquals("deep", File(target, "nested/deep.txt").readText())
            assertTrue(File(target, "emptydir").isDirectory)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a zip-slip entry refuses the whole archive and writes nothing`() {
        val dir = tempDir("haven-zip-slip")
        try {
            val zip = File(dir, "evil.zip")
            buildZip(
                zip,
                listOf(
                    "good.txt" to "fine".toByteArray(),
                    "../../escaped.txt" to "pwned".toByteArray(),
                ),
            )
            val target = File(dir, "out")
            val outcome = extractZipSafely(zip, target)
            assertTrue("expected failure, got $outcome", outcome is ZipExtractOutcome.Failure)
            // Nothing written: not the good entry, not the escape, not the dir.
            assertFalse(target.exists())
            assertFalse(File(dir, "escaped.txt").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `an absolute entry name is refused`() {
        val dir = tempDir("haven-zip-abs")
        try {
            val zip = File(dir, "abs.zip")
            buildZip(zip, listOf("/tmp/haven-abs-evIL.txt" to "x".toByteArray()))
            val outcome = extractZipSafely(zip, File(dir, "out"))
            assertTrue("expected failure, got $outcome", outcome is ZipExtractOutcome.Failure)
            assertFalse(File("/tmp/haven-abs-evIL.txt").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a symlink entry lands as an inert regular file, never a link`() {
        val dir = tempDir("haven-zip-link")
        try {
            val zip = File(dir, "link.zip")
            buildZip(
                zip,
                listOf(
                    "real.txt" to "real".toByteArray(),
                    "sneaky" to "/etc/passwd".toByteArray(),
                ),
            )
            val target = File(dir, "out")
            val outcome = extractZipSafely(zip, target)
            assertTrue("expected success, got $outcome", outcome is ZipExtractOutcome.Success)
            assertEquals("real", File(target, "real.txt").readText())
            // The symlink entry is a regular file holding the target string —
            // not a link, so nothing can be written through it.
            val sneaky = File(target, "sneaky")
            assertFalse(Files.isSymbolicLink(sneaky.toPath()))
            assertEquals("/etc/passwd", sneaky.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `an entry resolving through a pre-existing outside symlink is refused`() {
        val dir = tempDir("haven-zip-prelink")
        try {
            val outside = tempDir("haven-zip-outside")
            val target = File(dir, "out")
            target.mkdirs()
            // A symlink inside the target pointing outside it.
            Files.createSymbolicLink(File(target, "link").toPath(), outside.toPath())
            val zip = File(dir, "via-link.zip")
            buildZip(zip, listOf("link/evil.txt" to "pwned".toByteArray()))
            val outcome = extractZipSafely(zip, target)
            assertTrue("expected failure, got $outcome", outcome is ZipExtractOutcome.Failure)
            assertFalse(File(outside, "evil.txt").exists())
            outside.deleteRecursively()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `an entry over the per-entry limit is refused`() {
        val dir = tempDir("haven-zip-cap")
        try {
            val zip = File(dir, "big.zip")
            buildZip(zip, listOf("big.bin" to ByteArray(4096)))
            val outcome = extractZipSafely(
                zip,
                File(dir, "out"),
                ZipExtractLimits(maxEntryBytes = 1024),
            )
            assertTrue("expected failure, got $outcome", outcome is ZipExtractOutcome.Failure)
            assertFalse(File(dir, "out/big.bin").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `the total limit stops a multi-entry archive mid-way`() {
        val dir = tempDir("haven-zip-total")
        try {
            val zip = File(dir, "many.zip")
            buildZip(
                zip,
                listOf(
                    "one.bin" to ByteArray(2048),
                    "two.bin" to ByteArray(2048),
                ),
            )
            val target = File(dir, "out")
            val outcome = extractZipSafely(
                zip,
                target,
                ZipExtractLimits(maxTotalBytes = 3072),
            )
            assertTrue("expected failure, got $outcome", outcome is ZipExtractOutcome.Failure)
            // The first entry was already written; the refusal stops the second.
            assertTrue(File(target, "one.bin").exists())
            assertFalse(File(target, "two.bin").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a corrupt zip is reported, not thrown`() {
        val dir = tempDir("haven-zip-corrupt")
        try {
            val zip = File(dir, "corrupt.zip")
            zip.writeBytes("this is not a zip file".toByteArray())
            val outcome = extractZipSafely(zip, File(dir, "out"))
            assertTrue("expected failure, got $outcome", outcome is ZipExtractOutcome.Failure)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `an empty zip succeeds with zero counts`() {
        val dir = tempDir("haven-zip-empty")
        try {
            val zip = File(dir, "empty.zip")
            buildZip(zip, emptyList())
            val outcome = extractZipSafely(zip, File(dir, "out"))
            assertTrue("expected success, got $outcome", outcome is ZipExtractOutcome.Success)
            outcome as ZipExtractOutcome.Success
            assertEquals(0, outcome.files)
            assertEquals(0, outcome.directories)
            assertEquals(0L, outcome.bytes)
        } finally {
            dir.deleteRecursively()
        }
    }
}