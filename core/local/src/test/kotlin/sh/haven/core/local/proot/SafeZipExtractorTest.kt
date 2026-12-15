package sh.haven.core.local.proot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.charset.Charset
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * #959 Part B — the native zip extraction hygiene the extract UI relies on.
 * The tests pin the #960 acceptance criteria: zip-slip refusal (nothing
 * written), absolute-path refusal, symlink entries inert (never created as
 * links, and nothing resolves through a pre-existing outside symlink),
 * per-entry and total size caps, and the plain happy path.
 *
 * The hand-rolled parser's rulings get their own pins: central-directory-only
 * truth for streamed (data-descriptor) entries, zip64, comment-aware EOCD
 * scan, multi-disk refusal, metadata caps, blank-name skipping, CRC policy
 * (verify when non-zero, skip when zero — WinZip AE-2), and duplicate names.
 *
 * The listing surface (#959 step 2) gets its own pins: CP437 name decoding
 * through the hand-rolled table, UTF-8-flag precedence over the selector,
 * the AES / ZipCrypto / plain classification badges, and the runtime
 * charset filter.
 *
 * WinZip AES decryption (#959 step 3) is pinned by round-tripping the
 * committed 7z-26.00 fixtures against sha256 ground truth, the
 * NeedsPassword / wrong-password / tamper / ZipCrypto refusals, and
 * PBKDF2 vectors generated independently (CPython hashlib).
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

    // region parser pins (step 1)

    @Test
    fun `a streamed entry carries a data descriptor and zeroed local sizes`() {
        val dir = tempDir("haven-zip-dd")
        try {
            val zip = File(dir, "dd.zip")
            val content = "streamed".toByteArray()
            buildZip(zip, listOf("f.txt" to content))
            val bytes = zip.readBytes()
            // The first local header sits at offset 0: flag bit 3 set, sizes
            // zeroed — the central directory is the only trustworthy source.
            assertEquals(0x04034b50L, le32(bytes, 0))
            val flags = le16(bytes, 6)
            assertTrue("expected the data-descriptor flag (bit 3)", flags and 0x0008 != 0)
            assertEquals(0L, le32(bytes, 18))
            assertEquals(0L, le32(bytes, 22))
            // Central-directory record carries the truth.
            val eocd = findEocd(bytes)
            val cdOff = le32(bytes, eocd + 16).toInt()
            assertEquals(content.size.toLong(), le32(bytes, cdOff + 24)) // usize
            assertTrue("compressed size should be set", le32(bytes, cdOff + 20) > 0)
            // And the archive extracts through the descriptor path.
            val outcome = extractZipSafely(zip, File(dir, "out"))
            assertTrue("expected success, got $outcome", outcome is ZipExtractOutcome.Success)
            assertEquals("streamed", File(File(dir, "out"), "f.txt").readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a zip64 archive extracts correctly`() {
        val dir = tempDir("haven-zip-z64")
        try {
            // Hand-crafted fixture (zip64.zip): neither android.jar nor the
            // host JDKs expose Zip64Mode, and CPython's force_zip64 skips
            // the extension for small entries — so the sentinel-bearing
            // archive is packed byte-wise and committed as a resource.
            val zip = resourceToTemp("zip64.zip", dir)
            val bytes = zip.readBytes()
            // The zip64 EOCD record and its locator must be present, and the
            // regular EOCD must carry the sentinels that trigger the zip64 path.
            assertTrue("expected a zip64 EOCD record", containsSig(bytes, 0x06064b50))
            assertTrue("expected a zip64 EOCD locator", containsSig(bytes, 0x07064b50))
            val eocd = findEocd(bytes)
            assertEquals(0xFFFFFFFFL, le32(bytes, eocd + 12))
            assertEquals(0xFFFFFFFFL, le32(bytes, eocd + 16))
            val outcome = extractZipSafely(zip, File(dir, "out"))
            assertTrue("expected success, got $outcome", outcome is ZipExtractOutcome.Success)
            outcome as ZipExtractOutcome.Success
            assertEquals(1, outcome.files)
            assertEquals(13L, outcome.bytes)
            assertEquals("zip64 payload", File(File(dir, "out"), "big.txt").readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `an archive comment is skipped, and a lying comment length is refused`() {
        val dir = tempDir("haven-zip-comment")
        try {
            val zip = File(dir, "commented.zip")
            ZipOutputStream(zip.outputStream()).use { zos ->
                zos.setComment("a comment long enough to exercise the EOCD backward scan")
                zos.putNextEntry(ZipEntry("c.txt"))
                zos.write("commented".toByteArray())
                zos.closeEntry()
            }
            val outcome = extractZipSafely(zip, File(dir, "out"))
            assertTrue("expected success, got $outcome", outcome is ZipExtractOutcome.Success)
            assertEquals("commented", File(File(dir, "out"), "c.txt").readText())

            // A recorded comment length that does not match the remaining
            // bytes must not be trusted: no valid EOCD remains.
            val bytes = zip.readBytes()
            val eocd = findEocd(bytes)
            bytes[eocd + 20] = 0xFF.toByte()
            bytes[eocd + 21] = 0xFF.toByte()
            zip.writeBytes(bytes)
            val bad = extractZipSafely(zip, File(dir, "out2"))
            assertTrue("expected failure, got $bad", bad is ZipExtractOutcome.Failure)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a multi-disk archive is refused`() {
        val dir = tempDir("haven-zip-multidisk")
        try {
            val zip = File(dir, "split.zip")
            buildZip(zip, listOf("f.txt" to "x".toByteArray()))
            val bytes = zip.readBytes()
            val eocd = findEocd(bytes)
            bytes[eocd + 4] = 1 // number of this disk
            zip.writeBytes(bytes)
            val outcome = extractZipSafely(zip, File(dir, "out"))
            assertTrue("expected failure, got $outcome", outcome is ZipExtractOutcome.Failure)
            assertFalse(File(dir, "out").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `the central-directory metadata caps are enforced`() {
        val dir = tempDir("haven-zip-caps")
        try {
            val zip = File(dir, "caps.zip")
            buildZip(
                zip,
                listOf(
                    "one.txt" to "1".toByteArray(),
                    "two.txt" to "2".toByteArray(),
                ),
            )
            try {
                parseZip(zip, maxEntries = 1)
                fail("expected a ZipFormatException for the entry-count cap")
            } catch (e: ZipFormatException) {
                assertTrue("unexpected message: ${e.message}", e.message!!.contains("entries"))
            }
            try {
                parseZip(zip, maxCdBytes = 10)
                fail("expected a ZipFormatException for the central-directory cap")
            } catch (e: ZipFormatException) {
                assertTrue("unexpected message: ${e.message}", e.message!!.contains("central directory"))
            }
            assertEquals(2, parseZip(zip).size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a blank entry name is skipped`() {
        val dir = tempDir("haven-zip-blank")
        try {
            val zip = File(dir, "blank.zip")
            buildZip(
                zip,
                listOf(
                    " " to "ignored".toByteArray(),
                    "kept.txt" to "kept".toByteArray(),
                ),
            )
            val target = File(dir, "out")
            val outcome = extractZipSafely(zip, target)
            assertTrue("expected success, got $outcome", outcome is ZipExtractOutcome.Success)
            outcome as ZipExtractOutcome.Success
            assertEquals(1, outcome.files)
            assertEquals("kept", File(target, "kept.txt").readText())
            assertFalse(File(target, " ").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a tampered stored entry fails CRC verification`() {
        val dir = tempDir("haven-zip-crc")
        try {
            val zip = File(dir, "crc.zip")
            val content = "TAMPER-ME-PLEASE".toByteArray()
            val crcValue = CRC32().apply { update(content) }.value
            ZipOutputStream(zip.outputStream()).use { zos ->
                val entry = ZipEntry("f.txt").apply {
                    method = ZipEntry.STORED
                    size = content.size.toLong()
                    compressedSize = content.size.toLong()
                    crc = crcValue
                }
                zos.putNextEntry(entry)
                zos.write(content)
                zos.closeEntry()
            }
            // Flip one stored content byte in place (stored data appears once).
            val bytes = zip.readBytes()
            val at = indexOf(bytes, content)
            assertTrue("content bytes not found in the archive", at >= 0)
            bytes[at] = (bytes[at].toInt() xor 0x01).toByte()
            zip.writeBytes(bytes)
            val target = File(dir, "out")
            val outcome = extractZipSafely(zip, target)
            assertTrue("expected failure, got $outcome", outcome is ZipExtractOutcome.Failure)
            assertFalse(File(target, "f.txt").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a zero stored CRC skips verification`() {
        val dir = tempDir("haven-zip-crc0")
        try {
            val zip = File(dir, "crc0.zip")
            buildZip(zip, listOf("f.txt" to "no crc stored".toByteArray()))
            // Zero the first central-directory record's CRC field (WinZip
            // AE-2 style): the entry must extract without verification.
            val bytes = zip.readBytes()
            val eocd = findEocd(bytes)
            val cdOff = le32(bytes, eocd + 16).toInt()
            for (i in 0 until 4) bytes[cdOff + 16 + i] = 0
            zip.writeBytes(bytes)
            val target = File(dir, "out")
            val outcome = extractZipSafely(zip, target)
            assertTrue("expected success, got $outcome", outcome is ZipExtractOutcome.Success)
            assertEquals("no crc stored", File(target, "f.txt").readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `duplicate entry names stay legal`() {
        val dir = tempDir("haven-zip-dup")
        try {
            val zip = File(dir, "dup.zip")
            buildZip(zip, listOf("dup.txt" to "payload".toByteArray()))
            // ZipOutputStream refuses duplicate names, so the second central
            // directory record is duplicated by hand — both records point at
            // the same local header, exactly like producers that write the
            // same name twice.
            val bytes = zip.readBytes()
            val eocd = findEocd(bytes)
            val cdOff = le32(bytes, eocd + 16).toInt()
            val cdSize = le32(bytes, eocd + 12).toInt()
            val nameLen = le16(bytes, cdOff + 28)
            val extraLen = le16(bytes, cdOff + 30)
            val commentLen = le16(bytes, cdOff + 32)
            val recLen = 46 + nameLen + extraLen + commentLen
            val record = bytes.copyOfRange(cdOff, cdOff + recLen)
            val patched = bytes.copyOf(bytes.size + recLen)
            System.arraycopy(bytes, eocd, patched, eocd + recLen, bytes.size - eocd)
            System.arraycopy(record, 0, patched, cdOff + cdSize, recLen)
            val newEocd = eocd + recLen
            val entries = le16(patched, newEocd + 10) + 1
            patched[newEocd + 10] = (entries and 0xFF).toByte()
            patched[newEocd + 11] = ((entries shr 8) and 0xFF).toByte()
            val newCdSize = cdSize + recLen
            for (i in 0 until 4) {
                patched[newEocd + 12 + i] = ((newCdSize shr (8 * i)) and 0xFF).toByte()
            }
            val dup = File(dir, "dup2.zip")
            dup.writeBytes(patched)
            val target = File(dir, "out")
            val outcome = extractZipSafely(dup, target)
            assertTrue("expected success, got $outcome", outcome is ZipExtractOutcome.Success)
            outcome as ZipExtractOutcome.Success
            assertEquals(2, outcome.files)
            assertEquals("payload", File(target, "dup.txt").readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    // endregion

    // region listing pins (step 2)

    @Test
    fun `listing decodes cp437 names with the cp437 selector and by default`() {
        val dir = tempDir("haven-zip-list-cp437")
        try {
            val zip = resourceToTemp("cp437-name.zip", dir)
            val entries = listZipEntries(zip)
            assertEquals(listOf("Çäöüñ.txt", "plain.txt"), entries.map { it.name })
            val explicit = listZipEntries(zip, ZipNameEncoding.CP437)
            assertEquals(entries.map { it.name }, explicit.map { it.name })
            assertTrue(entries.all { it.classification == ZipEntryClassification.PLAIN })
            assertTrue(entries.none { it.isDirectory })
            assertTrue(entries.all { it.method == 0 && it.flags and 0x0001 == 0 })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `listing replaces undecodable cp437 bytes under the utf8 selector`() {
        val dir = tempDir("haven-zip-list-utf8")
        try {
            val zip = resourceToTemp("cp437-name.zip", dir)
            val entries = listZipEntries(zip, ZipNameEncoding.UTF_8)
            // The five CP437 high bytes are invalid UTF-8: one replacement
            // char each, and demonstrably not the CP437 decoding.
            assertEquals("\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD.txt", entries[0].name)
            assertEquals("plain.txt", entries[1].name)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `utf8-flagged entries decode as utf8 regardless of selector`() {
        val dir = tempDir("haven-zip-list-utf8flag")
        try {
            val zip = File(dir, "utf8.zip")
            buildZip(zip, listOf("café.txt" to "x".toByteArray()))
            // The JDK sets the language-encoding flag (bit 11) and writes the
            // name as UTF-8; the flag must win over the selector.
            assertEquals("café.txt", listZipEntries(zip, ZipNameEncoding.CP437)[0].name)
            assertEquals("café.txt", listZipEntries(zip, ZipNameEncoding.UTF_8)[0].name)
            assertEquals("café.txt", listZipEntries(zip, ZipNameEncoding.ISO_8859_1)[0].name)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `classification badges aes zipcrypto and plain entries`() {
        val dir = tempDir("haven-zip-list-class")
        try {
            val aes = resourceToTemp("aes128-deflate.zip", dir)
            val aesEntries = listZipEntries(aes)
            assertTrue("aes fixture should have entries", aesEntries.isNotEmpty())
            // Directory entries are never encrypted; only the file entries are AES.
            val aesFiles = aesEntries.filter { !it.isDirectory }
            assertTrue(aesFiles.isNotEmpty())
            assertTrue(aesFiles.all { it.classification == ZipEntryClassification.AES })
            assertTrue(aesFiles.all { it.method == 99 && it.flags and 0x0001 != 0 })
            assertTrue(
                "directory entries stay plain",
                aesEntries.filter { it.isDirectory }.all { it.classification == ZipEntryClassification.PLAIN },
            )

            val zc = resourceToTemp("zipcrypto.zip", dir)
            val zcEntries = listZipEntries(zc)
            assertTrue("zipcrypto fixture should have entries", zcEntries.isNotEmpty())
            assertTrue(zcEntries.all { it.classification == ZipEntryClassification.ZIP_CRYPTO })
            assertTrue(zcEntries.all { it.method != 99 && it.flags and 0x0001 != 0 })

            val plainZip = File(dir, "plain.zip")
            buildZip(plainZip, listOf("dir/" to null, "dir/a.txt" to "a".toByteArray()))
            val plain = listZipEntries(plainZip)
            assertEquals(2, plain.size)
            assertTrue(plain[0].isDirectory)
            assertFalse(plain[1].isDirectory)
            assertTrue(plain.all { it.classification == ZipEntryClassification.PLAIN })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `runtime charset filter matches the registry except for hand-rolled cp437`() {
        // CP437 and UTF-8 are always available (hand-rolled table / spec-required).
        assertTrue(ZipNameEncoding.CP437.isSupportedOnThisRuntime)
        assertTrue(ZipNameEncoding.UTF_8.isSupportedOnThisRuntime)
        for (e in ZipNameEncoding.entries) {
            if (e == ZipNameEncoding.CP437) continue
            assertEquals(
                "support mismatch for ${e.charsetName}",
                Charset.isSupported(e.charsetName),
                e.isSupportedOnThisRuntime,
            )
        }
    }

    // endregion

    // region extracted-name pins

    @Test
    fun `extraction writes the cp437-decoded names on disk`() {
        val dir = tempDir("haven-zip-extract-cp437")
        try {
            val zip = resourceToTemp("cp437-name.zip", dir)
            val target = File(dir, "out")
            val outcome = extractZipSafely(zip, target)
            assertTrue("expected success, got $outcome", outcome is ZipExtractOutcome.Success)
            assertEquals(
                listOf("plain.txt", "Çäöüñ.txt"),
                target.listFiles()!!.map { it.name }.sorted(),
            )
            assertEquals("cp437 name fixture\n", File(target, "Çäöüñ.txt").readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `extraction writes the replacement-char names under the utf8 selector`() {
        val dir = tempDir("haven-zip-extract-cp437-utf8")
        try {
            val zip = resourceToTemp("cp437-name.zip", dir)
            val target = File(dir, "out")
            val outcome = extractZipSafely(zip, target, nameEncoding = ZipNameEncoding.UTF_8)
            assertTrue("expected success, got $outcome", outcome is ZipExtractOutcome.Success)
            assertEquals(
                listOf("plain.txt", "\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD.txt"),
                target.listFiles()!!.map { it.name }.sorted(),
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    // endregion

    // region AES decryption pins (step 3)

    /** sha256 ground truth from the 7z reference extraction of the fixture content. */
    private val aesGroundTruth = mapOf(
        "hello.txt" to "bb47ec522d73986ea9ed159912e3be9694b0352ec13d76b58d1acc79e2cc50ac",
        "subdir/inner.txt" to "64741ebb969586b9cbfa685b8bb3d8ab21cbef47243b260e72983b2f8b14daba",
        "data.bin" to "1c5d5be333b34342f482d8f0c43c257b45e251541f53f965b579f2446449779b",
    )

    @Test
    fun `aes fixtures round-trip with the password and match sha256 ground truth`() {
        val fixtures = listOf(
            "aes128-deflate.zip",
            "aes192-deflate.zip",
            "aes256-deflate.zip",
            "aes256-store.zip",
        )
        for (name in fixtures) {
            val dir = tempDir("haven-zip-aes")
            try {
                val zip = resourceToTemp(name, dir)
                val target = File(dir, "out")
                val outcome = extractZipSafely(zip, target, password = "hunter2")
                assertTrue("$name: expected success, got $outcome", outcome is ZipExtractOutcome.Success)
                outcome as ZipExtractOutcome.Success
                assertEquals("$name: files", 3, outcome.files)
                assertEquals("$name: directories", 1, outcome.directories)
                assertEquals("$name: bytes", 65564L, outcome.bytes)
                for ((rel, sha) in aesGroundTruth) {
                    val f = File(target, rel)
                    assertTrue("$name: $rel missing", f.isFile)
                    assertEquals("$name: $rel content", sha, sha256Hex(f.readBytes()))
                }
                // The verify-then-commit temp file must not outlive the entry.
                assertTrue(
                    "$name: temp file left behind",
                    target.listFiles()!!.all { !it.name.startsWith(".haven-aes-") },
                )
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `aes archive without a password reports NeedsPassword and writes nothing`() {
        val dir = tempDir("haven-zip-aes-nopw")
        try {
            val zip = resourceToTemp("aes128-deflate.zip", dir)
            val target = File(dir, "out")
            val outcome = extractZipSafely(zip, target)
            assertTrue("expected NeedsPassword, got $outcome", outcome is ZipExtractOutcome.NeedsPassword)
            outcome as ZipExtractOutcome.NeedsPassword
            // CD order: data.bin, hello.txt, subdir/ (a directory is never encrypted), subdir/inner.txt.
            assertEquals(listOf("data.bin", "hello.txt", "subdir/inner.txt"), outcome.entries)
            assertFalse(target.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `wrong password fails with the indistinguishable wrong-password message`() {
        val dir = tempDir("haven-zip-aes-badpw")
        try {
            val zip = resourceToTemp("aes128-deflate.zip", dir)
            val target = File(dir, "out")
            val outcome = extractZipSafely(zip, target, password = "not-hunter2")
            assertTrue("expected failure, got $outcome", outcome is ZipExtractOutcome.Failure)
            val reason = (outcome as ZipExtractOutcome.Failure).reason
            assertTrue("reason should name the wrong password: $reason", reason.contains("wrong password"))
            // The first entry fails at the password-verify check; nothing lands on disk.
            assertTrue("nothing extracted: $reason", target.listFiles()!!.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `tampered ciphertext fails the authentication check`() {
        val dir = tempDir("haven-zip-aes-tamper-auth")
        try {
            val zip = resourceToTemp("tampered-auth.zip", dir)
            val outcome = extractZipSafely(zip, File(dir, "out"), password = "hunter2")
            assertTrue("expected failure, got $outcome", outcome is ZipExtractOutcome.Failure)
            val reason = (outcome as ZipExtractOutcome.Failure).reason
            assertTrue("reason should name the authentication check: $reason", reason.contains("authentication"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `tampered salt is indistinguishable from a wrong password`() {
        val dir = tempDir("haven-zip-aes-tamper-salt")
        try {
            val zip = resourceToTemp("tampered-salt.zip", dir)
            val outcome = extractZipSafely(zip, File(dir, "out"), password = "hunter2")
            assertTrue("expected failure, got $outcome", outcome is ZipExtractOutcome.Failure)
            val reason = (outcome as ZipExtractOutcome.Failure).reason
            assertTrue("reason should be the wrong-password message: $reason", reason.contains("wrong password"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `zipcrypto entries are refused even when a password is supplied`() {
        val dir = tempDir("haven-zip-aes-zipcrypto")
        try {
            val zip = resourceToTemp("zipcrypto.zip", dir)
            val target = File(dir, "out")
            val outcome = extractZipSafely(zip, target, password = "hunter2")
            assertTrue("expected failure, got $outcome", outcome is ZipExtractOutcome.Failure)
            val reason = (outcome as ZipExtractOutcome.Failure).reason
            assertTrue("reason should name ZipCrypto: $reason", reason.contains("ZipCrypto"))
            assertFalse(target.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `pbkdf2 hmac-sha1 matches independently generated vectors`() {
        // CPython hashlib.pbkdf2_hmac("sha1", b"hunter2", salt, 1000, dklen=2*keyLen+2)
        // over the three fixture salts — an independent implementation pinning
        // the hand-rolled PBKDF2 (no SecretKeyFactory password encoding).
        val vectors = listOf(
            Triple("aa90fa4230568774", 34, "10480f36b7921a2d555f3069dc524b20881dc14833e56251d11ba65379f6ce106ea6"),
            Triple(
                "8e4f0eac2fc2e3282aa938cf",
                50,
                "f67388f6f36c6caa1a2bf4d2ee623d466ef6f7ab5b33b95dbed9c5c859582a36bd23e83ca1db06e834877535e5b3456cc2ca",
            ),
            Triple(
                "ac6c7aa02ab61fa35f2cec5ff93e6d3c",
                66,
                "e35c05073dfb40ca7367902622cd8ac32c0fedca24998404ad4770a194cd42e840fbb6c16329d9e69edecbf513b670a7e872531bb6ee81210ade8597afb1da7afa1c",
            ),
        )
        for ((saltHex, dkLen, expectedHex) in vectors) {
            val dk = pbkdf2HmacSha1("hunter2".toByteArray(Charsets.UTF_8), unhex(saltHex), 1000, dkLen)
            assertEquals("derived length for salt $saltHex", dkLen, dk.size)
            assertEquals("derived key for salt $saltHex", expectedHex, dk.joinToString("") { "%02x".format(it) })
        }
    }

    @Test
    fun `an ae-1 version byte in the central directory is accepted`() {
        val dir = tempDir("haven-zip-aes-ae1")
        try {
            val zip = resourceToTemp("aes128-deflate.zip", dir)
            val bytes = zip.readBytes()
            val cdOff = le32(bytes, findEocd(bytes) + 16).toInt()
            // 0x9901 field, size 7, version AE-2 (02 00), "AE" marker.
            val needle = byteArrayOf(0x01, 0x99.toByte(), 0x07, 0x00, 0x02, 0x00, 0x41, 0x45)
            var hit = -1
            var i = cdOff
            outer@ while (i <= bytes.size - needle.size) {
                for (j in needle.indices) {
                    if (bytes[i + j] != needle[j]) {
                        i++
                        continue@outer
                    }
                }
                hit = i
                break
            }
            assertTrue("no 0x9901 AE-2 field found at or after the central directory", hit >= 0)
            bytes[hit + 4] = 0x01.toByte() // version: AE-2 -> AE-1; the local header keeps AE-2
            zip.writeBytes(bytes)

            val target = File(dir, "out")
            val outcome = extractZipSafely(zip, target, password = "hunter2")
            assertTrue("expected success, got $outcome", outcome is ZipExtractOutcome.Success)
            outcome as ZipExtractOutcome.Success
            assertEquals(3, outcome.files)
            assertEquals(65564L, outcome.bytes)
        } finally {
            dir.deleteRecursively()
        }
    }

    // endregion

    private fun sha256Hex(b: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun unhex(s: String): ByteArray =
        ByteArray(s.length / 2) {
            ((Character.digit(s[2 * it], 16) shl 4) or Character.digit(s[2 * it + 1], 16)).toByte()
        }

    private fun resourceToTemp(name: String, dir: File): File {
        val out = File(dir, name)
        javaClass.getResourceAsStream("/zip/$name").use { input ->
            requireNotNull(input) { "fixture /zip/$name missing" }
            out.outputStream().use { input.copyTo(it) }
        }
        return out
    }

    private fun le16(bytes: ByteArray, at: Int): Int =
        (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8)

    private fun le32(bytes: ByteArray, at: Int): Long =
        (bytes[at].toLong() and 0xFF) or
            ((bytes[at + 1].toLong() and 0xFF) shl 8) or
            ((bytes[at + 2].toLong() and 0xFF) shl 16) or
            ((bytes[at + 3].toLong() and 0xFF) shl 24)

    private fun findEocd(bytes: ByteArray): Int {
        var i = bytes.size - 22
        while (i >= 0) {
            if (bytes[i] == 0x50.toByte() && bytes[i + 1] == 0x4b.toByte() &&
                bytes[i + 2] == 0x05.toByte() && bytes[i + 3] == 0x06.toByte()
            ) {
                return i
            }
            i--
        }
        throw AssertionError("no EOCD found")
    }

    private fun containsSig(bytes: ByteArray, sig: Int): Boolean =
        indexOf(
            bytes,
            byteArrayOf(
                (sig and 0xFF).toByte(),
                ((sig shr 8) and 0xFF).toByte(),
                ((sig shr 16) and 0xFF).toByte(),
                ((sig shr 24) and 0xFF).toByte(),
            ),
        ) >= 0

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }
}