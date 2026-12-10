package sh.haven.core.local.proot

import java.io.File
import java.io.IOException

/**
 * Archive format sniffing for #959 Part B: identify an archive by its magic
 * bytes, never by its extension. A misnamed file must not be offered to the
 * wrong extractor — a .txt that is really a zip opens as an archive, and a
 * .rar that is really text is reported as unrecognized instead of failing
 * inside the guest tool.
 *
 * Plain ZIP extraction stays native (java.util.zip, no guest needed); RAR and
 * 7z route through the guest tools from [GuestToolCatalog] — RAR is readable
 * only by unar, because the DFSG 7zip build dropped the unRAR code.
 * Encrypted zips still sniff as [ZIP]: the local file header is not
 * encrypted, so password need is discovered at extraction time, not here.
 */
enum class ArchiveFormat {
    ZIP,
    RAR,
    SEVEN_ZIP,
}

/**
 * The signatures each format starts with, relative to the start of the file:
 * - ZIP: `PK\x03\x04` (local file header), or `PK\x05\x06` for an archive
 *   with no entries, which begins directly with the end-of-central-directory
 *   record.
 * - RAR: `Rar!\x1A\x07` — version-agnostic; the byte after the signature
 *   distinguishes RAR4 (0x00) from RAR5 (0x01), which the guest tools handle
 *   without the caller needing to know.
 * - 7Z: `7z\xBC\xAF\x27\x1C`.
 */
private val ZIP_SIGNATURES = listOf(
    byteArrayOf(0x50, 0x4B, 0x03, 0x04), // PK\x03\x04 — local file header
    byteArrayOf(0x50, 0x4B, 0x05, 0x06), // PK\x05\x06 — empty-archive EOCD
)
private val RAR_SIGNATURE = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07) // Rar!\x1A\x07
private val SEVEN_ZIP_SIGNATURE =
    byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C) // 7z\xBC\xAF\x27\x1C

private fun ByteArray.startsWith(prefix: ByteArray): Boolean {
    if (size < prefix.size) return false
    for (i in prefix.indices) {
        if (this[i] != prefix[i]) return false
    }
    return true
}

/**
 * The format [header] starts with, or null when it is not a recognized
 * archive. Pure: never throws, never reads a file — pass the first bytes you
 * have (a stream head, a mapped buffer).
 */
fun detectArchiveFormat(header: ByteArray): ArchiveFormat? {
    if (header.size >= 4 && ZIP_SIGNATURES.any { header.startsWith(it) }) return ArchiveFormat.ZIP
    if (header.size >= 6 && header.startsWith(RAR_SIGNATURE)) return ArchiveFormat.RAR
    if (header.size >= 6 && header.startsWith(SEVEN_ZIP_SIGNATURE)) return ArchiveFormat.SEVEN_ZIP
    return null
}

/**
 * Reads the first bytes of [file] and sniffs them. Throws [IOException] when
 * the file cannot be read: a missing or unreadable file is an error the
 * caller must surface, not a silent "unknown format".
 */
fun detectArchiveFormat(file: File): ArchiveFormat? = run {
    val header = ByteArray(8)
    file.inputStream().use { input ->
        var read = 0
        while (read < header.size) {
            val n = input.read(header, read, header.size - read)
            if (n <= 0) break
            read += n
        }
        detectArchiveFormat(header.copyOf(read))
    }
}