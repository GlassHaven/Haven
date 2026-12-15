package sh.haven.core.local.proot

import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.Charset
import java.util.zip.CRC32
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Safety limits for [extractZipSafely]. The defaults are conservative
 * phone-safe values; a caller with a reason (a trusted archive, a bigger
 * disk budget) may raise them. A zip bomb is caught twice: the central
 * directory's declared size is checked before writing, and the actual
 * expanded bytes are counted while streaming, so a lying directory cannot
 * slip a huge entry through.
 */
data class ZipExtractLimits(
    val maxEntryBytes: Long = 1L shl 30, // 1 GiB per entry
    val maxTotalBytes: Long = 4L shl 30, // 4 GiB across the archive
)

/** Outcome of [extractZipSafely]: success with counts, a password prompt, or a refusal the UI can show. */
sealed interface ZipExtractOutcome {
    data class Success(
        val files: Int,
        val directories: Int,
        val bytes: Long,
    ) : ZipExtractOutcome

    /**
     * The archive contains WinZip AES entries and [extractZipSafely] was
     * called without a password: nothing was written. [entries] are the
     * decoded names of the encrypted entries; retry with a password.
     */
    data class NeedsPassword(val entries: List<String>) : ZipExtractOutcome

    data class Failure(val reason: String) : ZipExtractOutcome
}

/**
 * The native zip path of #959 Part B: extract [zip] into [targetDir], which
 * the function creates when missing. RAR and 7z do NOT come through here —
 * they route through the guest tools from [GuestToolCatalog].
 *
 * The archive is parsed by hand from its central directory rather than
 * through `java.util.zip.ZipFile`, because the JDK API exposes neither the
 * general-purpose flags, the compression method, the extra-field bytes, nor
 * the raw name bytes — all of which the extraction hygiene and the listing
 * UI need. Consequences of that choice, pinned by tests:
 * - Sizes and CRC-32 are read from the CENTRAL DIRECTORY only. Local
 *   headers are not trusted: streamed archives (anything `ZipOutputStream`
 *   writes without preset sizes) carry zeroed local fields plus data
 *   descriptors, and tools like zipalign give the local and central
 *   records different extra-field lengths. The entry-data offset therefore
 *   uses the LOCAL header's own name/extra lengths, everything else comes
 *   from the central record.
 * - ZIP64 is supported (end-of-central-directory locator + record, and the
 *   per-entry 0x0001 extended field for sentinel sizes/offsets).
 * - The end-of-central-directory scan is comment-aware: a trailing archive
 *   comment of up to 65535 bytes is skipped by validating the recorded
 *   comment length against the remaining bytes.
 * - Multi-disk (spanned) archives are refused — the first disk's central
 *   directory is not the whole picture, exactly like `ZipFile`.
 * - Metadata caps: the central directory may span at most
 *   [MAX_CENTRAL_DIRECTORY_BYTES] and [MAX_ZIP_ENTRIES] entries, so a
 *   hostile directory cannot exhaust memory before any cap is applied.
 *
 * Hygiene (the #960 acceptance criteria — extraction cannot write outside
 * [targetDir]):
 * - Every entry is canonicalized and must stay inside [targetDir] before
 *   anything is written — a `../` entry refuses the WHOLE archive up front,
 *   writing nothing (the target directory is not even created).
 *   Canonicalization follows symlinks, so an entry whose path resolves
 *   through a pre-existing symlink pointing outside is refused too.
 * - Absolute entry names are refused.
 * - Symlink entries are DETECTED (S_IFLNK in the external attributes'
 *   high 16 bits) but never created as links: they are written as inert
 *   regular files whose content is the link-target string, and nothing can
 *   be written "through" them because a later entry under that path fails
 *   when its parent turns out to be a regular file.
 * - Encrypted entries: WinZip AES (method 99 with a 0x9901 extra field) is
 *   decrypted when [password] is supplied — the password is encoded as
 *   UTF-8 for key derivation. An archive with AES entries and no password
 *   returns [ZipExtractOutcome.NeedsPassword] before anything is written.
 *   Legacy ZipCrypto (the encryption flag on any other method) stays
 *   refused: the native reader does not implement it; route those archives
 *   to the guest tools.
 * - AES entries are verified before their plaintext is trusted: the
 *   ciphertext is streamed to a temp file in the target directory, the
 *   encrypt-then-MAC tag is checked, and only then is the entry decrypted
 *   and expanded (temp file deleted on every path).
 * - Per-entry and total expanded-size caps (see [ZipExtractLimits]). The
 *   declared per-entry size is checked in the pre-pass; the total stays a
 *   STREAMING check, so a cap refusal may leave earlier entries on disk —
 *   the caller extracts into a fresh directory and owns cleanup.
 * - Entries carrying a non-zero CRC-32 in the central directory are
 *   verified after expansion; a zero stored CRC skips verification (some
 *   producers, WinZip AE-2 among them, legitimately store 0).
 *
 * Blocking file I/O: dispatch from the UI. Expected conditions (missing
 * file, corrupt zip, hostile entries) are reported as
 * [ZipExtractOutcome.Failure], not thrown; genuine I/O errors during
 * writing are reported the same way.
 *
 * Entry names are written decoded per [nameEncoding] — the same selector the
 * listing UI offers — so the names in the entry list are the names that land
 * on disk, and the hygiene pre-pass checks exactly the string that is
 * written. The per-entry UTF-8 language-encoding flag still wins over the
 * selector. The default (CP437) reproduces the OEM-era names the selector
 * shows; before [nameEncoding] existed the write path used the parse-time
 * Latin-1 decode instead, which put C1 control characters into extracted
 * filenames for CP437 archives while the listing showed the decoded names.
 */
fun extractZipSafely(
    zip: File,
    targetDir: File,
    limits: ZipExtractLimits = ZipExtractLimits(),
    password: String? = null,
    nameEncoding: ZipNameEncoding = ZipNameEncoding.CP437,
): ZipExtractOutcome {
    if (!zip.isFile) return ZipExtractOutcome.Failure("Archive not found: ${zip.path}")
    val root = try {
        targetDir.canonicalFile
    } catch (e: Exception) {
        return ZipExtractOutcome.Failure("Could not resolve the target directory: ${e.message}")
    }
    val entries = try {
        parseZip(zip)
    } catch (e: Exception) {
        return ZipExtractOutcome.Failure("Could not read the archive: ${e.message}")
    }

    return try {
        // Pre-pass: refuse hostile entries before a single byte is written
        // (and before the target directory is created).
        val aesEntries = ArrayList<String>()
        for (e in entries) {
            // The name that will be WRITTEN, decoded per the caller's selector:
            // the hygiene pre-pass and writeZipEntries must agree on exactly
            // this string, or a refusal could check one name and write another.
            val name = decodeZipNameFor(e.rawName, e.flags, nameEncoding)
            if (name.startsWith("/")) {
                return ZipExtractOutcome.Failure("Refusing to extract \"$name\": absolute paths are not allowed.")
            }
            if (!File(root, name).canonicalFile.toPath().startsWith(root.toPath())) {
                return ZipExtractOutcome.Failure("Refusing to extract \"$name\": it points outside the target directory.")
            }
            if (!e.isDirectory) {
                val encrypted = e.flags and FLAG_ENCRYPTED != 0
                if (encrypted) {
                    if (e.method == METHOD_AES) {
                        if (e.aes == null) {
                            return ZipExtractOutcome.Failure(
                                "Refusing \"$name\": WinZip AES entry without a 0x9901 extra field.",
                            )
                        }
                        aesEntries.add(name)
                    } else {
                        return ZipExtractOutcome.Failure(
                            "Refusing \"$name\": the archive contains legacy ZipCrypto entries, which the native reader does not decrypt.",
                        )
                    }
                }
                if (!encrypted && e.method != METHOD_STORED && e.method != METHOD_DEFLATE) {
                    return ZipExtractOutcome.Failure("Refusing \"$name\": unsupported compression method ${e.method}.")
                }
                if (e.uncompressedSize > limits.maxEntryBytes) {
                    return ZipExtractOutcome.Failure(
                        "Refusing \"$name\": it declares ${e.uncompressedSize} bytes, over the per-entry limit.",
                    )
                }
            }
        }
        if (aesEntries.isNotEmpty() && password == null) {
            return ZipExtractOutcome.NeedsPassword(aesEntries)
        }

        if (!targetDir.exists() && !targetDir.mkdirs() && !targetDir.exists()) {
            return ZipExtractOutcome.Failure("Could not create the target directory: ${targetDir.path}")
        }

        RandomAccessFile(zip, "r").use { raf ->
            writeZipEntries(raf, entries, root, limits, password?.toByteArray(Charsets.UTF_8), nameEncoding)
        }
    } catch (e: Exception) {
        ZipExtractOutcome.Failure("Extraction failed: ${e.message}")
    }
}

// region: listing

/**
 * How to decode entry-name raw bytes for archives that do NOT set the UTF-8
 * language-encoding flag. The choice is display-only — extraction keeps its
 * byte-transparent decoding — and the UI should filter options through
 * [ZipNameEncoding.isSupportedOnThisRuntime]: Android's charset registry
 * carries none of the CJK charsets and no CP437 at all.
 */
enum class ZipNameEncoding(val charsetName: String) {
    /**
     * IBM PC OEM code page, decoded through the hand-rolled table below —
     * always available, because neither the Android nor the JDK charset
     * registry includes CP437.
     */
    CP437("CP437"),

    /** The language-encoding flag's charset; wins over the selector when the flag is set. */
    UTF_8("UTF-8"),

    /** Byte-transparent fallback; always available. */
    ISO_8859_1("ISO-8859-1"),

    GBK("GBK"),
    GB18030("GB18030"),
    SHIFT_JIS("Shift_JIS"),
    EUC_JP("EUC-JP"),
    BIG5("Big5"),
    ;

    /**
     * CP437 is always supported (hand-rolled table); the rest depend on the
     * runtime's charset registry, so a full-charset JVM offers more than a
     * phone does.
     */
    val isSupportedOnThisRuntime: Boolean
        get() = this == CP437 || Charset.isSupported(charsetName)
}

/** What the native reader can do with an entry — a listing badge and router input. */
enum class ZipEntryClassification {
    /** Not encrypted; the native reader extracts it. */
    PLAIN,

    /** WinZip AES (compression method 99); decrypted natively when a password is supplied. */
    AES,

    /**
     * The encryption flag on any method other than 99 — in practice legacy
     * ZipCrypto. Not decryptable natively.
     */
    ZIP_CRYPTO,
}

/** One [listZipEntries] entry, decoded for display. */
data class ZipEntryInfo(
    val name: String,
    val compressedSize: Long,
    val uncompressedSize: Long,
    val method: Int,
    val flags: Int,
    val isDirectory: Boolean,
    val classification: ZipEntryClassification,
)

/**
 * List a zip archive's entries without extracting them — the read-side
 * counterpart of [extractZipSafely], for the archive UI's entry listing,
 * encoding-selector preview, and encrypted-entry badges.
 *
 * Names decode per [nameEncoding]: an entry carrying the UTF-8
 * language-encoding flag always decodes as UTF-8; every other entry decodes
 * with the selected charset (CP437 through the hand-rolled table). An
 * encoding the runtime does not support falls back to ISO-8859-1, so
 * listing never fails on charset availability.
 *
 * The metadata caps apply here too — listing is attack surface — and a
 * corrupt, multi-disk, or over-cap archive throws [ZipFormatException].
 * Blocking file I/O: dispatch from the UI.
 */
fun listZipEntries(
    file: File,
    nameEncoding: ZipNameEncoding = ZipNameEncoding.CP437,
): List<ZipEntryInfo> = parseZip(file).map { e ->
    val classification = when {
        e.flags and FLAG_ENCRYPTED == 0 -> ZipEntryClassification.PLAIN
        e.method == METHOD_AES -> ZipEntryClassification.AES
        else -> ZipEntryClassification.ZIP_CRYPTO
    }
    ZipEntryInfo(
        name = decodeZipNameFor(raw = e.rawName, flags = e.flags, encoding = nameEncoding),
        compressedSize = e.compressedSize,
        uncompressedSize = e.uncompressedSize,
        method = e.method,
        flags = e.flags,
        isDirectory = e.isDirectory,
        classification = classification,
    )
}

/**
 * CP437 → Unicode, indexed by byte. Android's charset registry has no
 * CP437, so OEM-era names cannot be decoded through `Charset`; this table
 * is the fallback. Cross-checked against the standard code page: glibc and
 * CPython agree on all 256 slots, and re-encoding these characters
 * reproduces bytes 0x00–0xFF exactly.
 */
private val CP437_TABLE: CharArray = charArrayOf(
        '\u0000', '\u0001', '\u0002', '\u0003', '\u0004', '\u0005', '\u0006', '\u0007', '\u0008', '\u0009', '\u000a', '\u000b', '\u000c', '\u000d', '\u000e', '\u000f',
        '\u0010', '\u0011', '\u0012', '\u0013', '\u0014', '\u0015', '\u0016', '\u0017', '\u0018', '\u0019', '\u001a', '\u001b', '\u001c', '\u001d', '\u001e', '\u001f',
        ' ', '!', '\u0022', '#', '\u0024', '%', '&', '\u0027', '(', ')', '*', '+', ',', '-', '.', '/',
        '0', '1', '2', '3', '4', '5', '6', '7', '8', '9', ':', ';', '<', '=', '>', '?',
        '@', 'A', 'B', 'C', 'D', 'E', 'F', 'G', 'H', 'I', 'J', 'K', 'L', 'M', 'N', 'O',
        'P', 'Q', 'R', 'S', 'T', 'U', 'V', 'W', 'X', 'Y', 'Z', '[', '\u005c', ']', '^', '_',
        '`', 'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j', 'k', 'l', 'm', 'n', 'o',
        'p', 'q', 'r', 's', 't', 'u', 'v', 'w', 'x', 'y', 'z', '{', '|', '}', '~', '\u007f',
        'Ç', 'ü', 'é', 'â', 'ä', 'à', 'å', 'ç', 'ê', 'ë', 'è', 'ï', 'î', 'ì', 'Ä', 'Å',
        'É', 'æ', 'Æ', 'ô', 'ö', 'ò', 'û', 'ù', 'ÿ', 'Ö', 'Ü', '¢', '£', '¥', '₧', 'ƒ',
        'á', 'í', 'ó', 'ú', 'ñ', 'Ñ', 'ª', 'º', '¿', '⌐', '¬', '½', '¼', '¡', '«', '»',
        '░', '▒', '▓', '│', '┤', '╡', '╢', '╖', '╕', '╣', '║', '╗', '╝', '╜', '╛', '┐',
        '└', '┴', '┬', '├', '─', '┼', '╞', '╟', '╚', '╔', '╩', '╦', '╠', '═', '╬', '╧',
        '╨', '╤', '╥', '╙', '╘', '╒', '╓', '╫', '╪', '┘', '┌', '█', '▄', '▌', '▐', '▀',
        'α', 'ß', 'Γ', 'π', 'Σ', 'σ', 'µ', 'τ', 'Φ', 'Θ', 'Ω', 'δ', '∞', 'φ', 'ε', '∩',
        '≡', '±', '≥', '≤', '⌠', '⌡', '÷', '≈', '°', '∙', '·', '√', 'ⁿ', '²', '■', '\u00a0',
)

/** Decode a name for listing: the UTF-8 flag wins; else the selected encoding, CP437 hand-rolled. */
private fun decodeZipNameFor(raw: ByteArray, flags: Int, encoding: ZipNameEncoding): String {
    if (flags and FLAG_UTF8_NAME != 0) return String(raw, Charsets.UTF_8)
    if (encoding == ZipNameEncoding.CP437) {
        val chars = CharArray(raw.size)
        for (i in raw.indices) chars[i] = CP437_TABLE[raw[i].toInt() and 0xFF]
        return String(chars)
    }
    if (!encoding.isSupportedOnThisRuntime) return String(raw, Charsets.ISO_8859_1)
    return String(raw, Charset.forName(encoding.charsetName))
}

// endregion

// region: zip model

internal const val METHOD_STORED = 0
internal const val METHOD_DEFLATE = 8

/** WinZip AES marker; the 0x9901 extra field carries the strength, method 99 alone is the listing-level signal. */
internal const val METHOD_AES = 99
internal const val FLAG_ENCRYPTED = 0x0001
internal const val FLAG_UTF8_NAME = 0x0800

/** The WinZip AES extra-field ID carrying the strength and the real compression method. */
internal const val EXTRA_WINZIP_AES = 0x9901

/** PBKDF2 iteration count fixed by the WinZip AES spec. */
internal const val PBKDF2_ITERATIONS = 1000

/**
 * WinZip AES parameters from the 0x9901 extra field.
 *
 * Layout pinned empirically against the committed 7z-26.00 (AE-2)
 * fixtures: size 7, `version` u16 LE (1 = AE-1, 2 = AE-2) ‖ "AE" ‖
 * `strength` u8 (1 = AES-128, 2 = AES-192, 3 = AES-256) ‖ `realMethod`
 * u16 LE (0 = stored, 8 = deflate). The fixtures are AE-2; AE-1 is
 * accepted on the same layout but has no fixture of its own.
 */
internal data class WinZipAesExtra(
    val version: Int,
    val strength: Int,
    val realMethod: Int,
)

/**
 * One central-directory record, parsed. `rawName` keeps the undecoded name
 * bytes so a filename-encoding selector can re-decode them later; `name` is
 * the UTF-8-flag-aware default decoding. Extraction re-decodes `rawName` per
 * the caller's selector (see [extractZipSafely]), so `name` is the parse-time
 * fallback only.
 */
internal class ZipEntryMeta(
    val name: String,
    val rawName: ByteArray,
    val flags: Int,
    val method: Int,
    /** Unsigned 32-bit CRC-32 as stored; 0 means "not stored" (skip verification). */
    val crc: Long,
    val compressedSize: Long,
    val uncompressedSize: Long,
    /** Offset of the entry data, from the LOCAL header's own lengths. */
    val dataStart: Long,
    val isDirectory: Boolean,
    /**
     * S_IFLNK in the high 16 bits of the external attributes. Detection only:
     * the entry is still written as an inert regular file, never a link.
     */
    val isSymlink: Boolean,
    /** 0x9901 parameters for a method-99 entry; null for everything else. */
    val aes: WinZipAesExtra? = null,
)

/** Hard cap on the central directory's span (mirrors the 7z metadata cap). */
internal const val MAX_CENTRAL_DIRECTORY_BYTES = 64L shl 20

/** Hard cap on the entry count, so a dense directory cannot exhaust memory. */
internal const val MAX_ZIP_ENTRIES = 1_000_000

/** A corruption found while parsing; [extractZipSafely] turns it into a Failure. */
internal class ZipFormatException(message: String) : Exception(message)

/** Decode a name: UTF-8 when the language-encoding flag is set, else byte-transparent Latin-1. */
private fun decodeZipName(raw: ByteArray, flags: Int): String =
    if (flags and FLAG_UTF8_NAME != 0) String(raw, Charsets.UTF_8) else String(raw, Charsets.ISO_8859_1)

// endregion

// region: parse

private fun sigAt(raf: RandomAccessFile, off: Long, vararg bytes: Int): Boolean {
    if (off < 0 || off + bytes.size > raf.length()) return false
    val b = ByteArray(bytes.size)
    raf.seek(off)
    raf.readFully(b)
    return b.indices.all { b[it].toInt() and 0xFF == bytes[it] }
}

private fun u16At(raf: RandomAccessFile, off: Long): Int {
    val b = ByteArray(2)
    raf.seek(off)
    raf.readFully(b)
    return (b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8)
}

private fun u32At(raf: RandomAccessFile, off: Long): Long {
    val b = ByteArray(4)
    raf.seek(off)
    raf.readFully(b)
    var v = 0L
    for (i in 3 downTo 0) v = (v shl 8) or (b[i].toLong() and 0xFF)
    return v
}

private fun u64At(raf: RandomAccessFile, off: Long): Long {
    val b = ByteArray(8)
    raf.seek(off)
    raf.readFully(b)
    var v = 0L
    for (i in 7 downTo 0) v = (v shl 8) or (b[i].toLong() and 0xFF)
    return v
}

private fun bytesAt(raf: RandomAccessFile, off: Long, len: Int): ByteArray {
    val b = ByteArray(len)
    raf.seek(off)
    raf.readFully(b)
    return b
}

/**
 * Parse the central directory into entry metadata. Throws [ZipFormatException]
 * on anything corrupt, hostile, or over the metadata caps; the caps are
 * parameters so tests can pin them without multi-megabyte fixtures.
 */
internal fun parseZip(
    file: File,
    maxEntries: Int = MAX_ZIP_ENTRIES,
    maxCdBytes: Long = MAX_CENTRAL_DIRECTORY_BYTES,
): List<ZipEntryMeta> {
    RandomAccessFile(file, "r").use { raf ->
        val length = raf.length()
        if (length < 22) throw ZipFormatException("file too small to be a zip archive")

        // End of central directory: backward scan, comment-aware. The record
        // must END the file once its comment is accounted for.
        var eocd = -1L
        var scan = length - 22
        val floor = maxOf(0L, length - 22 - 65535)
        while (scan >= floor) {
            if (sigAt(raf, scan, 0x50, 0x4b, 0x05, 0x06)) {
                val commentLen = u16At(raf, scan + 20)
                if (scan + 22 + commentLen == length) {
                    eocd = scan
                    break
                }
            }
            scan--
        }
        if (eocd < 0) throw ZipFormatException("no end-of-central-directory record found")

        if (u16At(raf, eocd + 4) != 0 || u16At(raf, eocd + 6) != 0) {
            throw ZipFormatException("multi-disk (spanned) archives are not supported")
        }
        var entriesTotal = u16At(raf, eocd + 10).toLong()
        var cdSize = u32At(raf, eocd + 12)
        var cdOff = u32At(raf, eocd + 16)

        // ZIP64: sentinel fields point at the locator + record.
        val needs64 = cdSize == 0xFFFF_FFFFL || cdOff == 0xFFFF_FFFFL ||
            u16At(raf, eocd + 8) == 0xFFFF || entriesTotal == 0xFFFFL
        if (needs64) {
            val locOff = findZip64Locator(raf, eocd)
                ?: throw ZipFormatException("zip64 archive without a valid end-of-central-directory locator")
            val z64Off = u64At(raf, locOff + 8)
            if (!sigAt(raf, z64Off, 0x50, 0x4b, 0x06, 0x06)) {
                throw ZipFormatException("zip64 end-of-central-directory record missing")
            }
            if (u32At(raf, z64Off + 16) != 0L || u32At(raf, z64Off + 20) != 0L) {
                throw ZipFormatException("multi-disk (spanned) archives are not supported")
            }
            entriesTotal = u64At(raf, z64Off + 32)
            cdSize = u64At(raf, z64Off + 40)
            cdOff = u64At(raf, z64Off + 48)
        }

        if (entriesTotal > maxEntries.toLong()) {
            throw ZipFormatException("archive declares $entriesTotal entries, over the limit of $maxEntries")
        }
        if (cdSize > maxCdBytes) {
            throw ZipFormatException("central directory spans $cdSize bytes, over the metadata limit")
        }
        if (cdOff < 0 || cdOff + cdSize > length) {
            throw ZipFormatException("central directory at $cdOff is out of bounds")
        }

        val out = ArrayList<ZipEntryMeta>()
        var p = cdOff
        val end = cdOff + cdSize
        while (p < end) {
            if (!sigAt(raf, p, 0x50, 0x4b, 0x01, 0x02)) {
                throw ZipFormatException("bad central-directory signature at $p")
            }
            if (p + 46 > end) throw ZipFormatException("truncated central-directory record at $p")
            val flags = u16At(raf, p + 8)
            val method = u16At(raf, p + 10)
            val crc = u32At(raf, p + 16)
            var compressedSize = u32At(raf, p + 20)
            var uncompressedSize = u32At(raf, p + 24)
            val nameLen = u16At(raf, p + 28)
            val extraLen = u16At(raf, p + 30)
            val commentLen = u16At(raf, p + 32)
            val externalAttrs = u32At(raf, p + 38)
            var localOff = u32At(raf, p + 42)
            if (p + 46 + nameLen + extraLen + commentLen > end) {
                throw ZipFormatException("central-directory record at $p runs past the directory end")
            }
            val rawName = bytesAt(raf, p + 46, nameLen)
            val cdExtra = bytesAt(raf, p + 46 + nameLen, extraLen)
            val aesExtra = if (method == METHOD_AES) parseWinZipAesExtra(cdExtra) else null

            // ZIP64 per-entry overrides: each sentinel field is replaced by
            // the matching 0x0001 extra-field value (present in sentinel
            // order: uncompressed, compressed, local offset).
            val needUsize = uncompressedSize == 0xFFFF_FFFFL
            val needCsize = compressedSize == 0xFFFF_FFFFL
            val needLho = localOff == 0xFFFF_FFFFL
            if (needUsize || needCsize || needLho) {
                val z = parseZip64Extra(cdExtra, needUsize, needCsize, needLho)
                    ?: throw ZipFormatException("zip64 extended field missing for a sentinel entry")
                if (needUsize) uncompressedSize = z[0]
                if (needCsize) compressedSize = z[1]
                if (needLho) localOff = z[2]
            }

            // The data offset uses the LOCAL header's own lengths — the
            // central record's extra length may differ (zipalign & co).
            if (localOff < 0 || localOff + 30 > length) {
                throw ZipFormatException("local header at $localOff is out of bounds")
            }
            if (!sigAt(raf, localOff, 0x50, 0x4b, 0x03, 0x04)) {
                throw ZipFormatException("bad local-header signature at $localOff")
            }
            val localNameLen = u16At(raf, localOff + 26)
            val localExtraLen = u16At(raf, localOff + 28)
            val dataStart = localOff + 30 + localNameLen + localExtraLen
            if (dataStart > length) throw ZipFormatException("entry data at $dataStart is out of bounds")
            if (dataStart + compressedSize > length) {
                throw ZipFormatException("entry data ($compressedSize bytes at $dataStart) runs past end of file")
            }

            val name = decodeZipName(rawName, flags)
            val mode = (externalAttrs ushr 16) and 0xF000L
            val isDirectory = name.endsWith("/") || mode == 0x4000L
            out.add(
                ZipEntryMeta(
                    name = name,
                    rawName = rawName,
                    flags = flags,
                    method = method,
                    crc = crc,
                    compressedSize = compressedSize,
                    uncompressedSize = uncompressedSize,
                    dataStart = dataStart,
                    isDirectory = isDirectory,
                    isSymlink = mode == 0xA000L,
                    aes = aesExtra,
                ),
            )
            if (out.size > maxEntries) {
                throw ZipFormatException("entry count exceeds the limit of $maxEntries")
            }
            p += 46 + nameLen + extraLen + commentLen
        }
        if (out.size != entriesTotal.toInt()) {
            throw ZipFormatException("central directory holds ${out.size} records, header declared $entriesTotal")
        }
        return out
    }
}

/**
 * Locate the zip64 end-of-central-directory locator. The standard position
 * is 20 bytes before the regular EOCD; a short backward scan covers writers
 * that pad between the record and the locator.
 */
private fun findZip64Locator(raf: RandomAccessFile, eocd: Long): Long? {
    var off = eocd - 20
    val floor = maxOf(0L, eocd - 20 - 1024)
    while (off >= floor) {
        if (sigAt(raf, off, 0x50, 0x4b, 0x06, 0x07)) return off
        off--
    }
    return null
}

/** Parse the 0x0001 zip64 extended field; null when absent or truncated. */
private fun parseZip64Extra(
    extra: ByteArray,
    needUsize: Boolean,
    needCsize: Boolean,
    needLho: Boolean,
): LongArray? {
    var q = 0
    while (q + 4 <= extra.size) {
        val id = (extra[q].toInt() and 0xFF) or ((extra[q + 1].toInt() and 0xFF) shl 8)
        val size = (extra[q + 2].toInt() and 0xFF) or ((extra[q + 3].toInt() and 0xFF) shl 8)
        if (id == 0x0001) {
            val out = LongArray(3) { -1L }
            var r = q + 4
            fun take(slot: Int, wanted: Boolean) {
                if (!wanted) return
                if (r + 8 > q + 4 + size) throw IllegalArgumentException("zip64 field truncated")
                var v = 0L
                for (i in 7 downTo 0) v = (v shl 8) or (extra[r + i].toLong() and 0xFF)
                out[slot] = v
                r += 8
            }
            return try {
                take(0, needUsize)
                take(1, needCsize)
                take(2, needLho)
                out
            } catch (e: IllegalArgumentException) {
                null
            }
        }
        q += 4 + size
    }
    return null
}

/**
 * Parse the 0x9901 WinZip AES extra field; null when absent, truncated, or
 * malformed (a malformed field is treated as absent — the caller turns a
 * method-99 entry without usable parameters into a refusal). Layout pinned
 * empirically against the committed 7z-26.00 fixtures: size 7, version
 * u16 LE (1 = AE-1, 2 = AE-2) ‖ "AE" ‖ strength u8 (1/2/3 = AES-128/192/256)
 * ‖ real method u16 LE (0 = stored, 8 = deflate).
 */
private fun parseWinZipAesExtra(extra: ByteArray): WinZipAesExtra? {
    var q = 0
    while (q + 4 <= extra.size) {
        val id = (extra[q].toInt() and 0xFF) or ((extra[q + 1].toInt() and 0xFF) shl 8)
        val size = (extra[q + 2].toInt() and 0xFF) or ((extra[q + 3].toInt() and 0xFF) shl 8)
        if (id == EXTRA_WINZIP_AES) {
            val body = q + 4
            if (size != 7 || body + 7 > extra.size) return null
            val version = (extra[body].toInt() and 0xFF) or ((extra[body + 1].toInt() and 0xFF) shl 8)
            if (version != 1 && version != 2) return null
            if (extra[body + 2] != 0x41.toByte() || extra[body + 3] != 0x45.toByte()) return null
            val strength = extra[body + 4].toInt() and 0xFF
            if (strength < 1 || strength > 3) return null
            val realMethod = (extra[body + 5].toInt() and 0xFF) or ((extra[body + 6].toInt() and 0xFF) shl 8)
            if (realMethod != METHOD_STORED && realMethod != METHOD_DEFLATE) return null
            return WinZipAesExtra(version = version, strength = strength, realMethod = realMethod)
        }
        q += 4 + size
    }
    return null
}

// endregion

// region: write

/** Bounded window over a region of the archive file; never reads past its end. */
private class BoundedRegion(
    private val raf: RandomAccessFile,
    private var pos: Long,
    private var remaining: Long,
) {
    fun read(b: ByteArray, off: Int, len: Int): Int {
        if (remaining <= 0) return -1
        val want = minOf(len.toLong(), remaining).toInt()
        raf.seek(pos)
        val r = raf.read(b, off, want)
        if (r < 0) return -1
        pos += r
        remaining -= r
        return r
    }
}

private fun writeZipEntries(
    raf: RandomAccessFile,
    entries: List<ZipEntryMeta>,
    root: File,
    limits: ZipExtractLimits,
    password: ByteArray?,
    nameEncoding: ZipNameEncoding,
): ZipExtractOutcome {
    var files = 0
    var directories = 0
    var bytes = 0L
    val buf = ByteArray(16 shl 10)
    for (e in entries) {
        // Same decode as the hygiene pre-pass: the string checked up front is
        // the string written here.
        val name = decodeZipNameFor(e.rawName, e.flags, nameEncoding)
        if (name.isBlank()) continue
        val target = File(root, name)
        if (e.isDirectory) {
            if (!target.exists() && !target.mkdirs() && !target.exists()) {
                return ZipExtractOutcome.Failure("Could not create directory \"$name\".")
            }
            directories++
            continue
        }
        target.parentFile?.let { parent ->
            if (!parent.exists() && !parent.mkdirs() && !parent.exists()) {
                return ZipExtractOutcome.Failure("Could not create the parent directory of \"$name\".")
            }
        }
        // Truly empty stored entry: nothing to inflate, nothing to verify.
        // Method-99 entries are excluded: a well-formed AES entry always
        // carries at least the salt + verify + auth overhead, and skipping
        // decryption would bypass authentication.
        if (e.method != METHOD_AES && e.uncompressedSize == 0L && e.compressedSize == 0L) {
            target.outputStream().use { }
            files++
            continue
        }
        val crc = CRC32()
        var written = 0L
        try {
            target.outputStream().use { os ->
                when (e.method) {
                    METHOD_STORED -> {
                        val region = BoundedRegion(raf, e.dataStart, e.compressedSize)
                        while (written < e.compressedSize) {
                            val want = minOf(buf.size.toLong(), e.compressedSize - written).toInt()
                            val n = region.read(buf, 0, want)
                            if (n <= 0) throw ZipFormatException("entry data is truncated")
                            if (written + n > limits.maxEntryBytes) {
                                throw ZipFormatException("exceeds the per-entry limit while expanding")
                            }
                            if (bytes + written + n > limits.maxTotalBytes) {
                                throw ZipFormatException("the archive exceeds the total size limit")
                            }
                            os.write(buf, 0, n)
                            crc.update(buf, 0, n)
                            written += n
                        }
                    }
                    METHOD_DEFLATE -> inflateEntry(raf, e, os, buf, crc, limits, bytes) { w -> written = w }
                    METHOD_AES -> {
                        val aes = e.aes
                            ?: throw ZipFormatException("WinZip AES entry without a 0x9901 extra field")
                        val pw = password
                            ?: throw ZipFormatException("encrypted entry requires a password")
                        decryptAesEntry(raf, e, aes, pw, root, os, buf, crc, limits, bytes) { w -> written = w }
                    }
                    else -> throw ZipFormatException("unsupported compression method ${e.method}")
                }
            }
        } catch (ex: Exception) {
            target.delete()
            return ZipExtractOutcome.Failure(
                "Could not extract \"$name\": ${ex.message ?: ex.javaClass.simpleName}",
            )
        }
        if (written != e.uncompressedSize) {
            target.delete()
            return ZipExtractOutcome.Failure(
                "Could not extract \"$name\": expanded size $written does not match the declared ${e.uncompressedSize}.",
            )
        }
        if (e.crc != 0L && crc.value != e.crc) {
            target.delete()
            return ZipExtractOutcome.Failure("CRC mismatch for \"$name\" (archive corrupt).")
        }
        bytes += written
        files++
    }
    return ZipExtractOutcome.Success(files, directories, bytes)
}

/**
 * Stream one deflate entry into [os], enforcing both caps and updating
 * [crc]. Zip method 8 is RAW deflate (RFC 1951 — the APPNOTE has no zlib
 * wrapper; `ZipOutputStream` and every real producer write it raw), so the
 * inflater runs in nowrap mode — `Inflater(true)`, the same mode
 * SevenZipExtractor uses for its deflate method. [bytesBefore] is what
 * earlier entries already contributed, so the total cap is a streaming
 * check across the whole archive, mirroring the stored path. [onWritten]
 * publishes this entry's running output count.
 */
private fun inflateEntry(
    raf: RandomAccessFile,
    e: ZipEntryMeta,
    os: java.io.OutputStream,
    buf: ByteArray,
    crc: CRC32,
    limits: ZipExtractLimits,
    bytesBefore: Long,
    onWritten: (Long) -> Unit,
) {
    val inflater = Inflater(true)
    val inBuf = ByteArray(buf.size)
    var fed = 0L
    var written = 0L
    var finished = false
    try {
        while (true) {
            if (inflater.finished()) {
                finished = true
                break
            }
            if (inflater.needsInput()) {
                if (fed >= e.compressedSize) break // input exhausted but stream unfinished
                val want = minOf(inBuf.size.toLong(), e.compressedSize - fed).toInt()
                raf.seek(e.dataStart + fed)
                val n = raf.read(inBuf, 0, want)
                if (n <= 0) break
                inflater.setInput(inBuf, 0, n)
                fed += n
            }
            val n = inflater.inflate(buf)
            if (n > 0) {
                if (written + n > limits.maxEntryBytes) {
                    throw ZipFormatException("exceeds the per-entry limit while expanding")
                }
                if (bytesBefore + written + n > limits.maxTotalBytes) {
                    throw ZipFormatException("the archive exceeds the total size limit")
                }
                onWritten(written + n)
                os.write(buf, 0, n)
                crc.update(buf, 0, n)
                written += n
            } else if (inflater.needsDictionary()) {
                throw ZipFormatException("deflate stream needs a preset dictionary")
            } else {
                break
            }
        }
    } finally {
        inflater.end()
    }
    onWritten(written)
    if (!finished) throw ZipFormatException("deflate stream is truncated")
}

// endregion

// region: aes

/**
 * AES-CTR keystream with the WinZip counter convention: a little-endian
 * 128-bit block counter starting at 1 (`01 00 ... 00`), incremented per
 * 16-byte block. javax's `AES/CTR` is big-endian-only, so the keystream is
 * built from ECB blocks encrypted under the entry key and XORed in place.
 */
private class AesCtrDecrypter(key: ByteArray) {
    private val cipher = Cipher.getInstance("AES/ECB/NoPadding")
    private val counter = ByteArray(16)

    init {
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        counter[0] = 1
    }

    /** Decrypt [len] bytes of [b] in place, advancing the counter per block. */
    fun update(b: ByteArray, len: Int) {
        var off = 0
        while (off < len) {
            val ks = cipher.update(counter)
            val blockLen = minOf(16, len - off)
            for (i in 0 until blockLen) {
                b[off + i] = (b[off + i].toInt() xor ks[i].toInt()).toByte()
            }
            var i = 0
            while (i < counter.size) {
                val v = (counter[i].toInt() and 0xFF) + 1
                counter[i] = v.toByte()
                if (v < 0x100) break
                i++
            }
            off += 16
        }
    }
}

/**
 * PBKDF2 (RFC 2898) with HMAC-SHA1, hand-rolled over [Mac] only — no
 * `SecretKeyFactory` password encoding, so the byte semantics (password
 * bytes exactly as supplied; the caller encodes UTF-8) are one tested path
 * on every runtime. [dkLen] bytes of derived key material.
 */
internal fun pbkdf2HmacSha1(
    password: ByteArray,
    salt: ByteArray,
    iterations: Int,
    dkLen: Int,
): ByteArray {
    require(iterations > 0) { "iterations must be positive" }
    require(dkLen > 0) { "dkLen must be positive" }
    val hLen = 20 // SHA-1 digest length
    val blockCount = (dkLen + hLen - 1) / hLen
    val out = ByteArray(dkLen)
    val seed = ByteArray(salt.size + 4)
    System.arraycopy(salt, 0, seed, 0, salt.size)
    var pos = 0
    for (blockIndex in 1..blockCount) {
        seed[salt.size] = (blockIndex ushr 24).toByte()
        seed[salt.size + 1] = (blockIndex ushr 16).toByte()
        seed[salt.size + 2] = (blockIndex ushr 8).toByte()
        seed[salt.size + 3] = blockIndex.toByte()
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(password, "HmacSHA1"))
        var u = mac.doFinal(seed)
        val block = u.copyOf()
        var i = 1
        while (i < iterations) {
            u = mac.doFinal(u)
            for (j in block.indices) block[j] = (block[j].toInt() xor u[j].toInt()).toByte()
            i++
        }
        val take = minOf(hLen, dkLen - pos)
        System.arraycopy(block, 0, out, pos, take)
        pos += take
    }
    return out
}

/**
 * Decrypt one WinZip AES (method 99) entry; the PLAINTEXT goes to [os].
 *
 * Verify-then-commit, in order: the password-verify bytes fail fast on a
 * wrong password (indistinguishable from corrupt encryption metadata, so a
 * probe cannot tell the two apart); the ciphertext is streamed to a temp
 * file under [root] (deleted on every path) and the encrypt-then-MAC tag —
 * HMAC-SHA1(authKey, ciphertext), first 10 bytes — is checked over it; only
 * then is anything written to the real target. Key derivation is
 * PBKDF2-HMAC-SHA1(password, salt, 1000, 2·keyLen + 2) split into
 * encKey ‖ authKey (keyLen bytes each) ‖ pwdVerify (2), pinned empirically
 * against the committed fixtures. [bytesBefore] is what earlier entries
 * already contributed, so the total cap stays a streaming check; [onWritten]
 * publishes this entry's running output count (inflated size for deflate,
 * raw size for stored).
 */
private fun decryptAesEntry(
    raf: RandomAccessFile,
    e: ZipEntryMeta,
    aes: WinZipAesExtra,
    password: ByteArray,
    root: File,
    os: java.io.OutputStream,
    buf: ByteArray,
    crc: CRC32,
    limits: ZipExtractLimits,
    bytesBefore: Long,
    onWritten: (Long) -> Unit,
) {
    val saltLen = when (aes.strength) {
        1 -> 8
        2 -> 12
        else -> 16
    }
    val keyLen = when (aes.strength) {
        1 -> 16
        2 -> 24
        else -> 32
    }
    val overhead = saltLen + 2 + 10
    if (e.compressedSize < overhead) {
        throw ZipFormatException("encrypted entry is shorter than its AES overhead ($overhead bytes)")
    }
    val ctLen = e.compressedSize - overhead
    val salt = bytesAt(raf, e.dataStart, saltLen)
    val storedVerify = bytesAt(raf, e.dataStart + saltLen, 2)
    val storedAuth = bytesAt(raf, e.dataStart + e.compressedSize - 10, 10)

    val dk = pbkdf2HmacSha1(password, salt, PBKDF2_ITERATIONS, 2 * keyLen + 2)
    val encKey = dk.copyOfRange(0, keyLen)
    val authKey = dk.copyOfRange(keyLen, 2 * keyLen)
    val derivedVerify = dk.copyOfRange(2 * keyLen, 2 * keyLen + 2)
    if (!derivedVerify.contentEquals(storedVerify)) {
        throw ZipFormatException("wrong password, or the entry's encryption metadata is corrupt")
    }

    val tmp = File.createTempFile(".haven-aes-", ".tmp", root)
    try {
        val region = BoundedRegion(raf, e.dataStart + saltLen + 2, ctLen)
        tmp.outputStream().use { tos ->
            val copyBuf = ByteArray(buf.size)
            var left = ctLen
            while (left > 0) {
                val want = minOf(copyBuf.size.toLong(), left).toInt()
                val n = region.read(copyBuf, 0, want)
                if (n <= 0) throw ZipFormatException("encrypted entry data is truncated")
                tos.write(copyBuf, 0, n)
                left -= n
            }
        }

        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(authKey, "HmacSHA1"))
        tmp.inputStream().use { fis ->
            val macBuf = ByteArray(64 shl 10)
            while (true) {
                val n = fis.read(macBuf)
                if (n <= 0) break
                mac.update(macBuf, 0, n)
            }
        }
        if (!mac.doFinal().copyOf(10).contentEquals(storedAuth)) {
            throw ZipFormatException("authentication check failed: the entry is corrupt or tampered with")
        }

        val ctr = AesCtrDecrypter(encKey)
        tmp.inputStream().use { ins ->
            when (aes.realMethod) {
                METHOD_DEFLATE ->
                    inflateAesStreamToStream(ins, ctr, os, buf, crc, limits, bytesBefore, ctLen, onWritten)
                else ->
                    copyAesStoredToStream(ins, ctr, os, buf, crc, limits, bytesBefore, ctLen, onWritten)
            }
        }
    } finally {
        tmp.delete()
    }
}

/** AES-stored (real method 0): decrypt the ciphertext stream straight to [os]. */
private fun copyAesStoredToStream(
    ins: java.io.InputStream,
    ctr: AesCtrDecrypter,
    os: java.io.OutputStream,
    buf: ByteArray,
    crc: CRC32,
    limits: ZipExtractLimits,
    bytesBefore: Long,
    ctLen: Long,
    onWritten: (Long) -> Unit,
) {
    var fed = 0L
    var written = 0L
    while (fed < ctLen) {
        val want = minOf(buf.size.toLong(), ctLen - fed).toInt()
        val n = ins.read(buf, 0, want)
        if (n <= 0) throw ZipFormatException("encrypted entry data is truncated")
        ctr.update(buf, n)
        if (written + n > limits.maxEntryBytes) {
            throw ZipFormatException("exceeds the per-entry limit while expanding")
        }
        if (bytesBefore + written + n > limits.maxTotalBytes) {
            throw ZipFormatException("the archive exceeds the total size limit")
        }
        onWritten(written + n)
        os.write(buf, 0, n)
        crc.update(buf, 0, n)
        written += n
        fed += n
    }
    onWritten(written)
}

/**
 * AES-deflate (real method 8): decrypt the ciphertext stream and feed the
 * RAW deflate output to a nowrap inflater, mirroring [inflateEntry]'s caps,
 * CRC and truncation handling. [inBuf] is separate from [buf] because
 * `setInput` keeps the array by reference until the inflater has consumed it.
 */
private fun inflateAesStreamToStream(
    ins: java.io.InputStream,
    ctr: AesCtrDecrypter,
    os: java.io.OutputStream,
    buf: ByteArray,
    crc: CRC32,
    limits: ZipExtractLimits,
    bytesBefore: Long,
    ctLen: Long,
    onWritten: (Long) -> Unit,
) {
    val inflater = Inflater(true)
    val inBuf = ByteArray(buf.size)
    var fed = 0L
    var written = 0L
    var finished = false
    try {
        while (true) {
            if (inflater.finished()) {
                finished = true
                break
            }
            if (inflater.needsInput()) {
                if (fed >= ctLen) break // input exhausted but stream unfinished
                val want = minOf(inBuf.size.toLong(), ctLen - fed).toInt()
                val n = ins.read(inBuf, 0, want)
                if (n <= 0) break
                ctr.update(inBuf, n)
                inflater.setInput(inBuf, 0, n)
                fed += n
            }
            val n = inflater.inflate(buf)
            if (n > 0) {
                if (written + n > limits.maxEntryBytes) {
                    throw ZipFormatException("exceeds the per-entry limit while expanding")
                }
                if (bytesBefore + written + n > limits.maxTotalBytes) {
                    throw ZipFormatException("the archive exceeds the total size limit")
                }
                onWritten(written + n)
                os.write(buf, 0, n)
                crc.update(buf, 0, n)
                written += n
            } else if (inflater.needsDictionary()) {
                throw ZipFormatException("deflate stream needs a preset dictionary")
            } else {
                break
            }
        }
    } finally {
        inflater.end()
    }
    onWritten(written)
    if (!finished) throw ZipFormatException("deflate stream is truncated")
}

// endregion