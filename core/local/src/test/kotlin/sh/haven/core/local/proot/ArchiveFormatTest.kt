package sh.haven.core.local.proot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

/**
 * #959 Part B — the magic-byte contract the extract UI routes on. The tests
 * pin the signatures from the #960 issue body (PK\x03\x04, Rar!\x1A\x07,
 * 7z\xBC\xAF\x27\x1C) so a future edit can't silently widen or narrow what
 * counts as an archive.
 */
class ArchiveFormatTest {

    @Test
    fun `zip is detected by the local file header signature`() {
        val header = byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(20)
        assertEquals(ArchiveFormat.ZIP, detectArchiveFormat(header))
    }

    @Test
    fun `an empty zip is detected by the end-of-central-directory signature`() {
        val header = byteArrayOf(0x50, 0x4B, 0x05, 0x06) + ByteArray(18)
        assertEquals(ArchiveFormat.ZIP, detectArchiveFormat(header))
    }

    @Test
    fun `rar is detected version-agnostically`() {
        // RAR4: Rar!\x1A\x07\x00 ...
        val rar4 = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00) + ByteArray(8)
        // RAR5: Rar!\x1A\x07\x01\x00 ...
        val rar5 = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00) + ByteArray(8)
        assertEquals(ArchiveFormat.RAR, detectArchiveFormat(rar4))
        assertEquals(ArchiveFormat.RAR, detectArchiveFormat(rar5))
    }

    @Test
    fun `7z is detected by its six-byte signature`() {
        val header = byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C) + ByteArray(8)
        assertEquals(ArchiveFormat.SEVEN_ZIP, detectArchiveFormat(header))
    }

    @Test
    fun `non-archives and short headers are not archives`() {
        assertNull(detectArchiveFormat(ByteArray(0)))
        assertNull(detectArchiveFormat(byteArrayOf(0x50))) // 1 byte
        assertNull(detectArchiveFormat("hello world".toByteArray()))
        // A real file type that must not sniff as an archive: PNG.
        assertNull(
            detectArchiveFormat(
                byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
            ),
        )
        // PK prefix that is not a zip signature.
        assertNull(detectArchiveFormat(byteArrayOf(0x50, 0x4B, 0x03, 0x05)))
    }

    @Test
    fun `file detection reads the magic bytes from disk`() {
        val dir = File.createTempFile("haven-archive-test", "").apply {
            delete()
            mkdirs()
        }
        try {
            // Mislabeled on purpose: detection must ignore the extension.
            val zip = File(dir, "mislabeled.txt")
            zip.writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(16))
            assertEquals(ArchiveFormat.ZIP, detectArchiveFormat(zip))

            val rar = File(dir, "note.7z")
            rar.writeBytes(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00) + ByteArray(8))
            assertEquals(ArchiveFormat.RAR, detectArchiveFormat(rar))

            val empty = File(dir, "empty")
            empty.writeBytes(ByteArray(0))
            assertNull(detectArchiveFormat(empty))
        } finally {
            dir.deleteRecursively()
        }
    }
}