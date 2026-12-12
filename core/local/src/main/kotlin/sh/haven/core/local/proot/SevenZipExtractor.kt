package sh.haven.core.local.proot

import org.tukaani.xz.LZMA2InputStream
import org.tukaani.xz.LZMAInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.io.SequenceInputStream
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/**
 * Clean-room 7z reader. Freely-licensable in-APK extraction for the formats
 * 7-Zip writes with methods we can decode from bundled (0BSD xz-java) and JDK
 * primitives: LZMA2, LZMA1, raw Deflate and store/Copy. RAR is out of scope
 * (unRAR is license-restricted). Header-encrypted archives (`-mhe=on`) are
 * detected and reported — [list7zEntries] returns
 * [SevenZipListOutcome.HeaderEncrypted], [extract7zSafely] refuses before
 * writing — and routed to the guest tools by [routeArchive]; 7z has no
 * content encryption, so the header is the only encrypted part there is.
 *
 * Hygiene mirrors [extractZipSafely]: a pre-pass refuses absolute paths and
 * zip-slip (and over-declared sizes) before a single byte is written, entries
 * are streamed under per-entry and total caps, symlinks are never created, and
 * a CRC mismatch deletes the partial file and fails. Blocking I/O — dispatch
 * from the UI thread. The caller extracts into a fresh directory and owns
 * cleanup.
 *
 * Scope limits (rejected with a clear [ZipExtractOutcome.Failure], never a
 * silent mis-decode): folders with more than one coder, complex coders, coder
 * binds, external coders, RAR/PPMD/BZip2/ZSTD/xz/etc. methods, archives whose
 * LZMA2 window would exceed [SEVEN_ZIP_WINDOW_CAP], anti-feature files, and
 * non-zero kStartPos. Timestamps are parsed but not applied (matches
 * [extractZipSafely]).
 */
fun extract7zSafely(
    archive: File,
    targetDir: File,
    limits: ZipExtractLimits = ZipExtractLimits(),
): ZipExtractOutcome {
    if (!archive.isFile) return ZipExtractOutcome.Failure("Archive not found: ${archive.path}")
    val root = targetDir.canonicalFile
    return try {
        RandomAccessFile(archive, "r").use { raf ->
            val model = try {
                parseSevenZip(raf)
            } catch (e: Exception) {
                return@use ZipExtractOutcome.Failure(
                    "Could not read the archive: ${e.message ?: e.javaClass.simpleName}",
                )
            }
            if (model.headerEncrypted) {
                return@use ZipExtractOutcome.Failure(
                    "The archive header is encrypted; native 7z extraction cannot read it",
                )
            }
            prepassSevenZip(model, root, limits)?.let { return@use it }
            if (!targetDir.exists() && !targetDir.mkdirs() && !targetDir.exists()) {
                return@use ZipExtractOutcome.Failure(
                    "Could not create the target directory: ${targetDir.path}",
                )
            }
            writeSevenZip(model, raf, root, limits)
        }
    } catch (e: Exception) {
        ZipExtractOutcome.Failure("Could not read the archive: ${e.message ?: e.javaClass.simpleName}")
    }
}

/** One [list7zEntries] entry, decoded for display. */
data class SevenZipEntryInfo(
    val name: String,
    val size: Long,
    val isDirectory: Boolean,
)

/** What the native reader can do with a 7z archive — the listing outcome and router input. */
sealed interface SevenZipListOutcome {
    /** Parsed; [entries] are the archive's files and directories, in archive order. */
    data class Success(val entries: List<SevenZipEntryInfo>) : SevenZipListOutcome

    /**
     * Header-encrypted (`7z a -mhe=on`): names and sizes live inside the
     * cipher wrapper. 7z has no content encryption, so this is the only
     * encrypted-7z case there is.
     */
    data object HeaderEncrypted : SevenZipListOutcome

    /** Corrupt, unreadable, missing, or unsupported (multi-coder folders, etc.). */
    data class Failure(val reason: String) : SevenZipListOutcome
}

/**
 * List a 7z archive's entries without extracting them — the read-side
 * counterpart of [extract7zSafely], for the archive UI's entry listing and
 * the router's encrypted-header detection.
 *
 * The same caps and refusals apply as extraction (listing is attack surface):
 * a corrupt, over-cap, or unsupported archive is a [SevenZipListOutcome.Failure],
 * never a throw, and a header-encrypted archive is
 * [SevenZipListOutcome.HeaderEncrypted]. Blocking file I/O: dispatch from
 * the UI.
 */
fun list7zEntries(file: File): SevenZipListOutcome {
    if (!file.isFile) return SevenZipListOutcome.Failure("Archive not found: ${file.path}")
    return try {
        RandomAccessFile(file, "r").use { raf ->
            val model = parseSevenZip(raf)
            if (model.headerEncrypted) {
                SevenZipListOutcome.HeaderEncrypted
            } else {
                SevenZipListOutcome.Success(
                    model.entries.map { e ->
                        val size = if (e.folderIndex >= 0) {
                            model.folders[e.folderIndex].substreamSizes.getOrNull(e.subIndex) ?: 0L
                        } else {
                            0L // directories and empty files carry no substream
                        }
                        SevenZipEntryInfo(name = e.name, size = size, isDirectory = e.isDirectory)
                    },
                )
            }
        }
    } catch (e: Exception) {
        SevenZipListOutcome.Failure("Could not read the archive: ${e.message ?: e.javaClass.simpleName}")
    }
}

// region: format constants

private const val SEVEN_ZIP_WINDOW_CAP = 64L shl 20 // 64 MiB — LZMA2 window ceiling
private const val SEVEN_ZIP_METADATA_CAP = 64L shl 20 // 64 MiB — decoded-header ceiling

private val SIG_7Z = byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C)

private class SevenZipFormatException(message: String) : Exception(message)

// endregion

// region: parsed model

private class FolderModel(
    val coderId: ByteArray,
    val coderProps: ByteArray,
    val unpackSize: Long,
    val substreamSizes: List<Long>,
    val substreamCrcs: List<Long?>,
    val packedStart: Long,
    val packedSize: Long,
)

private class EntryModel(
    val name: String,
    val isDirectory: Boolean,
    val isEmptyFile: Boolean,
    val folderIndex: Int, // -1 for directories and empty files
    val subIndex: Int, // index into the folder's substreamSizes; -1 for dirs/empty
)

private class SevenZipModel(
    val folders: List<FolderModel>,
    val entries: List<EntryModel>,
    /**
     * True for a header-encrypted archive (`7z a -mhe=on`): the names, sizes
     * and timestamps live inside the cipher wrapper, so [folders] and
     * [entries] are empty and nothing could be read in the clear.
     */
    val headerEncrypted: Boolean = false,
)

// endregion

// region: binary reader

/** Bounds-checked little-endian reader over a byte array, mirroring the rig's R class. */
private class MetaReader(private val d: ByteArray, private var p: Int = 0) {
    fun pos(): Int = p

    fun remaining(): Int = d.size - p

    fun peek(): Int = if (p < d.size) d[p].toInt() and 0xFF else -1

    fun byte(): Int {
        if (p >= d.size) throw SevenZipFormatException("unexpected end of header data")
        return d[p++].toInt() and 0xFF
    }

    fun expect(wanted: Int) {
        val b = byte()
        if (b != wanted) throw SevenZipFormatException(
            "expected 0x%02x at offset %d, found 0x%02x".format(wanted, p - 1, b),
        )
    }

    fun take(n: Int): ByteArray {
        if (n < 0 || p + n > d.size) throw SevenZipFormatException("unexpected end of header data")
        val out = d.copyOfRange(p, p + n)
        p += n
        return out
    }

    /** UINT64 variable-length integer; continuation bits in the first byte, extra bytes little-endian. */
    fun u64(): Long {
        val b0 = byte().toLong() and 0xFF
        var k = 0
        var m = 0x80
        while (b0 and m.toLong() != 0L) {
            k++
            m = m shr 1
        }
        if (k == 0) return b0
        // k continuation bits; the value's low (8-k) bits live in b0's low bits. k==8 is
        // degenerate (no value bits in b0) and m would be 0, so guard the mask.
        val low = if (k >= 8) 0L else b0 and (m.toLong() - 1L)
        var v = if (k >= 8) 0L else low shl (8 * k)
        for (i in 0 until k) v = v or ((byte().toLong() and 0xFF) shl (8 * i))
        return v
    }

    /** REAL_UINT64 / UINT32 stored as 4- or 8-byte little-endian. */
    fun u32Le(): Long {
        val b = take(4)
        return (b[0].toLong() and 0xFF) or
            ((b[1].toLong() and 0xFF) shl 8) or
            ((b[2].toLong() and 0xFF) shl 16) or
            ((b[3].toLong() and 0xFF) shl 24)
    }
}

/** Bounded window over a region of the archive file; never reads past [remaining]. */
private class RegionStream(
    private val raf: RandomAccessFile,
    private var pos: Long,
    private var remaining: Long,
) : InputStream() {
    override fun read(): Int {
        if (remaining <= 0) return -1
        raf.seek(pos)
        val n = raf.read()
        if (n < 0) return -1
        pos++
        remaining--
        return n
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (remaining <= 0) return -1
        if (len == 0) return 0
        val want = minOf(len.toLong(), remaining).toInt()
        raf.seek(pos)
        val r = raf.read(b, off, want)
        if (r < 0) return -1
        pos += r
        remaining -= r
        return r
    }

    override fun available(): Int = minOf(remaining, Int.MAX_VALUE.toLong()).toInt()
}

// endregion

// region: parse

private fun parseSevenZip(raf: RandomAccessFile): SevenZipModel {
    val fileSize = raf.length()
    if (fileSize < 32) throw SevenZipFormatException("file too small to be a 7z archive")
    val sig = ByteArray(32)
    raf.seek(0)
    raf.readFully(sig)
    if (!sig.copyOfRange(0, 6).contentEquals(SIG_7Z)) {
        throw SevenZipFormatException("not a 7z archive (bad signature)")
    }
    // StartHeader fields are REAL_UINT64 (plain 8-byte LE), not varints.
    val sigR = MetaReader(sig, 12)
    val nextOff = sigR.u64Fixed()
    val nextSize = sigR.u64Fixed()
    val nextCrc = sigR.u32Le()
    if (nextOff < 0 || nextSize < 0 || nextOff > fileSize || nextSize > fileSize ||
        32 + nextOff > fileSize || 32 + nextOff + nextSize > fileSize
    ) {
        throw SevenZipFormatException("header bounds exceed the archive size")
    }
    val blockStart = 32 + nextOff
    val block = ByteArray(nextSize.toInt())
    raf.seek(blockStart)
    raf.readFully(block)
    val crc = CRC32().apply { update(block) }.value
    if (crc != nextCrc) throw SevenZipFormatException("header CRC mismatch (archive corrupt)")

    // Branch on the first header byte: 0x01 plain, 0x17 encoded (LZMA1/etc. blob).
    val headerBytes = when (block[0].toInt() and 0xFF) {
        0x01 -> block
        0x17 -> {
            if (peekHeaderEncryption(block)) {
                // Header-encrypted wrapper: report it instead of decoding —
                // the cipher needs a password this reader does not take.
                return SevenZipModel(emptyList(), emptyList(), headerEncrypted = true)
            }
            decodeEncodedHeader(raf, block)
        }
        else -> throw SevenZipFormatException(
            "unsupported 7z header type 0x%02x".format(block[0].toInt() and 0xFF),
        )
    }
    if (headerBytes[0].toInt() and 0xFF != 0x01) {
        throw SevenZipFormatException("decoded header does not start with kHeader")
    }

    val r = MetaReader(headerBytes, 1)
    var mainStreams: StreamsInfo? = null
    var filesInfo: FilesInfoRaw? = null
    while (r.peek() != -1) {
        when (r.peek()) {
            0x02 -> parseArchiveProperties(r)
            // kAdditionalStreamsInfo / kMainStreamsInfo are section ids followed by a
            // StreamsInfo body; consume the id, then let parseStreamsInfo walk the body.
            0x03 -> {
                r.byte()
                parseStreamsInfo(r) // parse-and-discard
            }
            0x04 -> {
                r.byte()
                mainStreams = parseStreamsInfo(r)
            }
            0x05 -> filesInfo = parseFilesInfo(r)
            0x00 -> {
                r.byte() // kEnd
                break
            }
            else -> throw SevenZipFormatException(
                "unexpected header section 0x%02x".format(r.peek()),
            )
        }
    }
    if (r.remaining() != 0) throw SevenZipFormatException("header walk did not consume all bytes")
    val streams = mainStreams ?: throw SevenZipFormatException("archive has no main streams info")
    val files = filesInfo ?: throw SevenZipFormatException("archive has no files info")
    return resolveModel(streams, files, fileSize)
}

/** MetaReader helper: read a plain (non-varint) 8-byte LE integer, for the signature header. */
private fun MetaReader.u64Fixed(): Long {
    var v = 0L
    for (i in 0 until 8) v = v or ((byte().toLong() and 0xFF) shl (8 * i))
    return v
}

/**
 * The 7z header-encryption cipher coder id, written by 7-Zip for
 * `7z a -mhe=on` archives: a wrapper folder whose coders are this cipher
 * plus the header compressor. 7z has no *content* encryption — 7-Zip
 * refuses `-m=AES256` on entry data (E_INVALIDARG) — so the header is the
 * only part an encrypted 7z hides.
 */
private val SEVEN_ZIP_HEADER_CIPHER_ID = byteArrayOf(0x06, 0xF1.toByte(), 0x07, 0x01)

/**
 * Bounded scan of an encoded-header (0x17) wrapper's StreamsInfo: walk the
 * first folder's coders looking for [SEVEN_ZIP_HEADER_CIPHER_ID]. Deliberately
 * stops at the coders — a multi-coder folder stores bind-pair / packed-stream
 * framing between the last coder and kCodersUnPackSize whose exact layout no
 * fixture pins, and detection never needs those bytes: a cipher is always a
 * coder id, and the wrapper always has a single folder.
 *
 * Never throws — a malformed or unexpected wrapper reports "not detected"
 * and lets the regular parse produce the precise error.
 */
private fun peekHeaderEncryption(block: ByteArray): Boolean {
    val r = MetaReader(block, 1) // skip the 0x17 kEncodedHeader byte
    return try {
        if (r.peek() == 0x06) { // PackInfo — consume through its kEnd
            r.byte()
            r.u64() // packPos
            val numPack = r.u64()
            if (numPack < 1 || numPack > 4) return false // a wrapper has one pack stream
            if (r.peek() == 0x09) { // pack sizes
                r.byte()
                repeat(numPack.toInt()) { r.u64() }
            }
            if (r.peek() == 0x0A) { // pack-stream CRCs
                r.byte()
                parseDigests(r, numPack.toInt())
            }
            r.expect(0x00)
        }
        if (r.peek() != 0x07) return false // UnpackInfo
        r.byte()
        if (r.peek() != 0x0B) return false // kFolder
        r.byte()
        r.u64() // numFolders — only the first folder can hold the wrapper
        if (r.byte() != 0) return false // external coders
        val numCoders = r.u64()
        if (numCoders < 1 || numCoders > 16) return false
        for (i in 0 until numCoders.toInt()) {
            val flags = r.byte()
            val idSize = flags and 0x0F
            if (idSize == 0 || idSize > 16) return false
            val id = r.take(idSize)
            if (flags and 0x10 != 0) return false // complex coder: stop scanning
            if (flags and 0x20 != 0) {
                val propsSize = r.u64()
                if (propsSize < 0 || propsSize > (1 shl 20)) return false
                r.take(propsSize.toInt())
            }
            if (id.contentEquals(SEVEN_ZIP_HEADER_CIPHER_ID)) return true
        }
        false
    } catch (e: Exception) {
        false
    }
}

private fun decodeEncodedHeader(raf: RandomAccessFile, block: ByteArray): ByteArray {
    val r = MetaReader(block, 1) // block[0] == 0x17 (kEncodedHeader), consumed by offset
    val streams = parseStreamsInfo(r)
    val folder = streams.folders.singleOrNull()
        ?: throw SevenZipFormatException("encoded header must have exactly one coder folder")
    val blobSize = streams.packSizes?.singleOrNull()
        ?: throw SevenZipFormatException("encoded header must have exactly one pack stream")
    val blobStart = 32 + streams.packPos
    val unpacked = streams.unpackSizes.singleOrNull() ?: 0L
    if (unpacked > SEVEN_ZIP_METADATA_CAP) {
        throw SevenZipFormatException("archive metadata exceeds the supported size")
    }
    val data = RegionStream(raf, blobStart, blobSize)
    val decoded = decodeCapped(openCoder(folder.id, folder.props, unpacked, data))
    if (decoded.isEmpty() || decoded[0].toInt() and 0xFF != 0x01) {
        throw SevenZipFormatException("decoded header does not start with kHeader")
    }
    if (unpacked != 0L && decoded.size != unpacked.toInt()) {
        throw SevenZipFormatException("decoded header size mismatch")
    }
    return decoded
}

private fun decodeCapped(stream: InputStream): ByteArray {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(1 shl 16)
    while (true) {
        val n = stream.read(buf)
        if (n < 0) break
        if (out.size() + n > SEVEN_ZIP_METADATA_CAP) {
            throw SevenZipFormatException("archive metadata exceeds the supported size")
        }
        out.write(buf, 0, n)
    }
    return out.toByteArray()
}

private fun parseArchiveProperties(r: MetaReader) {
    r.expect(0x02)
    while (true) {
        val type = r.byte()
        if (type == 0) break
        val size = r.u64()
        if (size > r.remaining()) throw SevenZipFormatException("archive property overruns header")
        r.take(size.toInt())
    }
}

private class CoderFolder(val id: ByteArray, val props: ByteArray)

private class StreamsInfo(
    val packPos: Long,
    val packSizes: List<Long>?, // null when the kSize property is absent
    val folders: List<CoderFolder>,
    val unpackSizes: List<Long>, // one per folder (single output stream each)
    val subCounts: List<Long>?, // per folder; null when kNumUnPackStream is absent (=> 1 each)
    val subSizesRaw: List<Long>?, // kSize array; null when absent
    val subCrcDefined: BooleanArray?, // null when the SubStreamsInfo kCRC is absent
    val subCrcValues: List<Long>,
)

/**
 * StreamsInfo is a sequence of optional sections (PackInfo, CodersInfo,
 * SubStreamsInfo) terminated by kEnd. Each sub-structure consumes its own kEnd,
 * so a 0x00 here is the StreamsInfo terminator.
 */
private fun parseStreamsInfo(r: MetaReader): StreamsInfo {
    var packPos = 0L
    var packSizes: List<Long>? = null
    var folders: List<CoderFolder> = emptyList()
    var unpackSizes: List<Long> = emptyList()
    var subCounts: List<Long>? = null
    var subSizesRaw: List<Long>? = null
    var subCrcDefined: BooleanArray? = null
    var subCrcValues: List<Long> = emptyList()
    while (true) {
        when (r.peek()) {
            0x06 -> {
                r.expect(0x06)
                packPos = r.u64()
                val numPack = r.u64()
                if (r.peek() == 0x09) {
                    r.expect(0x09)
                    packSizes = List(numPack.toInt()) { r.u64() }
                }
                if (r.peek() == 0x0A) { // pack-stream CRCs: consume, do not verify
                    r.expect(0x0A)
                    parseDigests(r, numPack.toInt())
                }
                r.expect(0x00)
            }
            0x07 -> {
                r.expect(0x07)
                r.expect(0x0B) // kFolder
                val numFolders = r.u64().toInt()
                val external = r.byte()
                if (external != 0) throw SevenZipFormatException("external coders are not supported")
                folders = List(numFolders) {
                    val numCoders = r.u64()
                    if (numCoders != 1L) {
                        throw SevenZipFormatException("folders with $numCoders coders are not supported")
                    }
                    val flags = r.byte()
                    val idSize = flags and 0x0F
                    if (idSize == 0 || idSize > 16) {
                        throw SevenZipFormatException("invalid codec id size $idSize")
                    }
                    val id = r.take(idSize)
                    if (flags and 0x10 != 0) {
                        throw SevenZipFormatException("complex coders are not supported")
                    }
                    val props = if (flags and 0x20 != 0) r.take(r.u64().toInt()) else ByteArray(0)
                    // Single non-complex coder: NumOutStreamsTotal == 1, so NumBindPairs == 0
                    // and NumPackedStreams == 1 (neither binds nor packed indices are stored).
                    CoderFolder(id, props)
                }
                r.expect(0x0C) // kCodersUnPackSize (mandatory)
                unpackSizes = List(numFolders) { r.u64() }
                if (r.peek() == 0x0A) { // folder CRCs: consume, do not verify
                    r.expect(0x0A)
                    parseDigests(r, numFolders)
                }
                r.expect(0x00)
            }
            0x08 -> {
                r.expect(0x08)
                if (r.peek() == 0x0D) {
                    r.expect(0x0D)
                    val n = folders.size
                    subCounts = List(n) { r.u64() }
                }
                val counts = subCounts ?: List(folders.size) { 1L }
                val total = counts.sum()
                if (r.peek() == 0x09) {
                    r.expect(0x09)
                    // Sizes of every substream except each folder's last.
                    val n = (total - folders.size).toInt()
                    if (n < 0) throw SevenZipFormatException("inconsistent substream counts")
                    subSizesRaw = List(n) { r.u64() }
                }
                if (r.peek() == 0x0A) {
                    r.expect(0x0A)
                    val digests = parseDigests(r, total.toInt())
                    subCrcDefined = digests.first
                    subCrcValues = digests.second
                }
                r.expect(0x00)
            }
            0x00 -> {
                r.byte() // StreamsInfo kEnd
                return StreamsInfo(
                    packPos, packSizes, folders, unpackSizes,
                    subCounts, subSizesRaw, subCrcDefined, subCrcValues,
                )
            }
            else -> throw SevenZipFormatException(
                "unexpected StreamsInfo section 0x%02x".format(r.peek()),
            )
        }
    }
}

/** Digests framing: AllAreDefined byte, optional MSB-first bitlist, then UINT32 CRCs. */
private fun parseDigests(r: MetaReader, n: Int): Pair<BooleanArray, List<Long>> {
    val allAreDefined = r.byte()
    val defined = BooleanArray(n)
    if (allAreDefined == 0) {
        val data = r.take((n + 7) / 8)
        for (i in 0 until n) {
            defined[i] = data[i / 8].toInt() and (0x80 shr (i % 8)) != 0
        }
    } else {
        for (i in 0 until n) defined[i] = true
    }
    val values = List(defined.count { it }) { r.u32Le() }
    return defined to values
}

private class FilesInfoRaw(
    val numFiles: Long,
    val emptyStream: BooleanArray?,
    val emptyFile: BooleanArray?, // over the empty-stream files
    val names: List<String>?,
    val winAttrs: Array<Long?>?, // per file; null element = attribute undefined
)

private fun parseFilesInfo(r: MetaReader): FilesInfoRaw {
    r.expect(0x05)
    val numFiles = r.u64()
    if (numFiles > Int.MAX_VALUE) throw SevenZipFormatException("too many files")
    var emptyStream: BooleanArray? = null
    var emptyFile: BooleanArray? = null
    var names: List<String>? = null
    var winAttrs: Array<Long?>? = null
    while (true) {
        val type = r.byte()
        if (type == 0) break
        val size = r.u64()
        if (size > r.remaining()) throw SevenZipFormatException("file property overruns header")
        val body = MetaReader(r.take(size.toInt()))
        when (type) {
            0x0E -> emptyStream = parseBitmask(body, numFiles.toInt())
            0x0F -> {
                val es = emptyStream ?: throw SevenZipFormatException(
                    "kEmptyFile before kEmptyStream",
                )
                emptyFile = parseBitmask(body, es.count { it })
            }
            0x10 -> {
                val es = emptyStream ?: throw SevenZipFormatException("kAnti before kEmptyStream")
                val anti = parseBitmask(body, es.count { it })
                if (anti.any { it }) {
                    throw SevenZipFormatException("archive contains anti-feature files (hardlinks?)")
                }
            }
            0x11 -> names = parseNames(body, numFiles.toInt())
            0x12, 0x13, 0x14 -> parseTimeProperty(body, numFiles.toInt()) // consumed; not applied
            0x15 -> winAttrs = parseWinAttributes(body, numFiles.toInt())
            0x16 -> Unit // kComment: body already consumed
            0x18 -> {
                val sp = parseTimeProperty(body, numFiles.toInt())
                if (sp.any { it != 0L }) {
                    throw SevenZipFormatException("archive uses non-zero kStartPos")
                }
            }
            0x19 -> Unit // kDummy padding: body already consumed
            else -> throw SevenZipFormatException(
                "unsupported archive property 0x%02x".format(type),
            )
        }
    }
    return FilesInfoRaw(numFiles, emptyStream, emptyFile, names, winAttrs)
}

private fun parseBitmask(r: MetaReader, n: Int): BooleanArray {
    val data = r.take((n + 7) / 8)
    return BooleanArray(n) { i -> data[i / 8].toInt() and (0x80 shr (i % 8)) != 0 }
}

private fun parseNames(r: MetaReader, numFiles: Int): List<String> {
    val external = r.byte()
    if (external != 0) r.u64() // DataIndex: external names not supported in practice
    val names = mutableListOf<String>()
    while (r.remaining() > 0) {
        val sb = StringBuilder()
        while (true) {
            val lo = r.byte()
            val hi = r.byte()
            val ch = (hi shl 8) or lo
            if (ch == 0) break
            sb.append(ch.toChar())
        }
        names.add(sb.toString())
    }
    if (names.size != numFiles) {
        throw SevenZipFormatException("name count ${names.size} != file count $numFiles")
    }
    return names
}

/**
 * Time-shaped property (kCTime/kATime/kMTime/kStartPos): AllAreDefined byte,
 * optional bitlist, External byte, optional DataIndex, then one UINT64 per
 * defined item. Returns the per-file values (0 where undefined).
 */
private fun parseTimeProperty(r: MetaReader, numFiles: Int): LongArray {
    val allAreDefined = r.byte()
    val defined = if (allAreDefined == 0) parseBitmask(r, numFiles) else BooleanArray(numFiles) { true }
    val external = r.byte()
    if (external != 0) r.u64()
    val out = LongArray(numFiles)
    for (i in 0 until numFiles) if (defined[i]) out[i] = r.u64Fixed()
    return out
}

/** kWinAttributes: AllAreDefined, optional bitlist, External, optional DataIndex, then UINT32s. */
private fun parseWinAttributes(r: MetaReader, numFiles: Int): Array<Long?> {
    val allAreDefined = r.byte()
    val defined = if (allAreDefined == 0) parseBitmask(r, numFiles) else BooleanArray(numFiles) { true }
    val external = r.byte()
    if (external != 0) r.u64()
    val out = arrayOfNulls<Long>(numFiles)
    for (i in 0 until numFiles) if (defined[i]) out[i] = r.u32Le()
    return out
}

/**
 * The Unix file mode lives in the HIGH 16 bits of the Win32 attribute DWORD:
 * mode16 = (attr >>> 16) & 0xFFFF, and a directory has S_IFDIR (0x4000) in the
 * high nibble. Verified against 7z 26.00 fixtures (dir 0x41FD, files 0x81B4).
 */
private fun isDirectoryAttr(attr: Long): Boolean {
    val mode16 = (attr ushr 16) and 0xFFFF
    return mode16 and 0xF000 == 0x4000L
}

private fun resolveModel(streams: StreamsInfo, files: FilesInfoRaw, fileSize: Long): SevenZipModel {
    val numFolders = streams.folders.size
    val packSizes = streams.packSizes
        ?: throw SevenZipFormatException("archive is missing pack stream sizes")
    if (packSizes.size != numFolders) {
        throw SevenZipFormatException("pack stream count != folder count")
    }

    // Substream counts: kNumUnPackStream array, or one per folder when absent.
    val counts = streams.subCounts ?: List(numFolders) { 1L }
    if (counts.size != numFolders) throw SevenZipFormatException("substream count array mismatch")
    if (counts.any { it <= 0L }) throw SevenZipFormatException("folder with no substreams")
    val totalSubs = counts.sum()

    // Resolve substream sizes: kSize lists every substream except each folder's
    // last; the last is folderUnpack - sum(listed). Without kSize each folder has
    // one substream whose size is the folder unpack size.
    val folderSubSizes = ArrayList<List<Long>>(numFolders)
    var rawOffset = 0
    for (f in 0 until numFolders) {
        val c = counts[f].toInt()
        val listedCount = if (streams.subSizesRaw != null) c - 1 else 0
        val listed = if (streams.subSizesRaw != null) {
            if (rawOffset + listedCount > streams.subSizesRaw.size) {
                throw SevenZipFormatException("substream size list overruns header")
            }
            streams.subSizesRaw.subList(rawOffset, rawOffset + listedCount).toList()
        } else emptyList()
        rawOffset += listedCount
        val last = streams.unpackSizes[f] - listed.sum()
        if (last < 0) throw SevenZipFormatException("negative substream size")
        val sizes = listed + last
        if (sizes.size != c) throw SevenZipFormatException("substream size count mismatch")
        folderSubSizes.add(sizes)
    }

    // Substream CRCs: Digests spans all folders' substreams; slice per folder.
    val folderCrcs = ArrayList<List<Long?>>(numFolders)
    if (streams.subCrcDefined != null) {
        val global = ArrayList<Long?>(totalSubs.toInt())
        var vi = 0
        for (i in 0 until totalSubs.toInt()) {
            global.add(if (streams.subCrcDefined!![i]) streams.subCrcValues.getOrNull(vi++) else null)
        }
        var gi = 0
        for (f in 0 until numFolders) {
            val c = counts[f].toInt()
            folderCrcs.add((0 until c).map { global[gi + it] })
            gi += c
        }
    } else {
        for (f in 0 until numFolders) folderCrcs.add(List(counts[f].toInt()) { null })
    }

    // Folders consume packed streams sequentially (one each).
    val folders = ArrayList<FolderModel>(numFolders)
    var poolOffset = 0L
    for (f in 0 until numFolders) {
        val packedSize = packSizes[f]
        val packedStart = 32 + streams.packPos + poolOffset
        if (packedStart < 0 || packedSize < 0 || packedStart + packedSize > fileSize) {
            throw SevenZipFormatException("folder pack stream overruns the archive")
        }
        poolOffset += packedSize
        folders.add(
            FolderModel(
                streams.folders[f].id,
                streams.folders[f].props,
                streams.unpackSizes[f],
                folderSubSizes[f],
                folderCrcs[f],
                packedStart,
                packedSize,
            ),
        )
    }

    // Assign entries to folders/substreams strictly sequentially.
    val numFiles = files.numFiles.toInt()
    // A 0-file archive legitimately carries no kName property; any other file
    // count without names is malformed.
    val names: List<String> = files.names ?: if (numFiles > 0) {
        throw SevenZipFormatException("archive has no file names")
    } else {
        emptyList()
    }
    val emptyStream = files.emptyStream ?: BooleanArray(numFiles) { false }
    val emptyStreamIndices = (0 until numFiles).filter { emptyStream[it] }
    val entries = ArrayList<EntryModel>(numFiles)
    var fi = 0
    var si = 0
    var dataFiles = 0
    for (i in 0 until numFiles) {
        val name = names[i]
        if (emptyStream[i]) {
            val esPos = emptyStreamIndices.indexOf(i)
            val isDirAttr = files.winAttrs?.getOrNull(i)?.let { isDirectoryAttr(it) } == true
            val isEmptyFile = files.emptyFile?.getOrNull(esPos) == true
            // Directory attribute wins; otherwise an empty-stream file with the
            // kEmptyFile bit is a 0-byte file; otherwise treat it as a directory.
            val isDir = isDirAttr || !isEmptyFile
            entries.add(EntryModel(name, isDir, !isDir, -1, -1))
        } else {
            if (fi >= numFolders) throw SevenZipFormatException("more data files than folders")
            entries.add(EntryModel(name, false, false, fi, si))
            dataFiles++
            si++
            if (si >= folders[fi].substreamSizes.size) {
                fi++
                si = 0
            }
        }
    }
    if (dataFiles.toLong() != totalSubs) {
        throw SevenZipFormatException("data file count $dataFiles != substream count $totalSubs")
    }
    return SevenZipModel(folders, entries)
}

// endregion

// region: coder dispatch

private fun openCoder(id: ByteArray, props: ByteArray, unpackSize: Long, data: InputStream): InputStream {
    return when {
        id.contentEquals(byteArrayOf(0x21)) -> {
            // LZMA2: self-describing; lc/lp/pb default (lc3/lp0/pb2), window from dictSize.
            LZMA2InputStream(data, computeLzma2Window(unpackSize, props))
        }
        id.contentEquals(byteArrayOf(0x03, 0x01, 0x01)) -> {
            // LZMA1: raw, props out-of-band. Synthesize the 13-byte .lzma-alone header
            // (props byte + dict LE4 + unpacked LE8) in front of the blob (rig-verified).
            if (props.size != 5) throw SevenZipFormatException("LZMA1 coder needs 5 property bytes")
            val header = ByteArray(13)
            header[0] = props[0]
            System.arraycopy(props, 1, header, 1, 4)
            for (i in 0 until 8) header[5 + i] = ((unpackSize ushr (8 * i)) and 0xFF).toByte()
            LZMAInputStream(SequenceInputStream(ByteArrayInputStream(header), data))
        }
        id.contentEquals(byteArrayOf(0x04, 0x01, 0x08)) -> {
            // Deflate: raw deflate, no zlib header, no props byte. Inflater(true) is the
            // raw mode (empirically verified; Inflater() expects a zlib header).
            InflaterInputStream(data, Inflater(true))
        }
        id.contentEquals(byteArrayOf(0x00)) -> {
            // Copy/store: the packed stream is the data.
            data
        }
        else -> throw SevenZipFormatException(
            "unsupported 7z coder %s".format(id.joinToString(" ") { "%02x".format(it) }),
        )
    }
}

/**
 * LZMA2 window. When the folder fits under the cap, its unpack size is always a
 * sufficient window (a match distance is below the bytes produced so far, which
 * is below the folder unpack size). Above the cap, fall back to the coder's dict
 * hint when it is a well-formed even value, else the cap. A too-small window
 * fails gracefully (xz-java raises), never silently corrupts.
 */
private fun computeLzma2Window(unpackSize: Long, props: ByteArray): Int {
    val cap = SEVEN_ZIP_WINDOW_CAP
    val raw = if (unpackSize <= cap) {
        unpackSize
    } else {
        propsHint(props) ?: cap
    }
    return raw.coerceIn(4096L, cap).toInt()
}

private fun propsHint(props: ByteArray): Long? {
    if (props.size != 1) return null
    val p = props[0].toInt() and 0xFF
    if (p > 16 || p % 2 != 0) return null
    return 1L shl (12 + p / 2)
}

// endregion

// region: hygiene + write

private fun prepassSevenZip(
    model: SevenZipModel,
    root: File,
    limits: ZipExtractLimits,
): ZipExtractOutcome.Failure? {
    var total = 0L
    for (e in model.entries) {
        if (e.name.isEmpty()) {
            return ZipExtractOutcome.Failure("Refusing to extract an entry with an empty name.")
        }
        if (e.name.startsWith("/")) {
            return ZipExtractOutcome.Failure(
                "Refusing to extract \"${e.name}\": absolute paths are not allowed.",
            )
        }
        if (!File(root, e.name).canonicalFile.toPath().startsWith(root.toPath())) {
            return ZipExtractOutcome.Failure(
                "Refusing to extract \"${e.name}\": it points outside the target directory.",
            )
        }
        if (e.folderIndex >= 0) {
            val size = model.folders[e.folderIndex].substreamSizes[e.subIndex]
            if (size > limits.maxEntryBytes) {
                return ZipExtractOutcome.Failure(
                    "Refusing to extract \"${e.name}\": it expands to $size bytes, over the " +
                        "${limits.maxEntryBytes} byte per-entry limit.",
                )
            }
            total += size
            if (total > limits.maxTotalBytes) {
                return ZipExtractOutcome.Failure(
                    "Refusing to extract: the archive expands past the " +
                        "${limits.maxTotalBytes} byte total limit.",
                )
            }
        }
    }
    return null
}

private fun writeSevenZip(
    model: SevenZipModel,
    raf: RandomAccessFile,
    root: File,
    limits: ZipExtractLimits,
): ZipExtractOutcome {
    var files = 0
    var directories = 0
    var totalBytes = 0L
    var currentFolder = -1
    var decoder: InputStream? = null
    val buf = ByteArray(16 shl 10)
    try {
        for (e in model.entries) {
            val target = File(root, e.name)
            if (e.isDirectory) {
                if (!target.mkdirs() && !target.isDirectory) {
                    return ZipExtractOutcome.Failure("Could not create directory \"${e.name}\".")
                }
                directories++
                continue
            }
            target.parentFile?.mkdirs()
            if (e.isEmptyFile) {
                target.outputStream().use { } // create a 0-byte file
                files++
                continue
            }
            val folder = model.folders[e.folderIndex]
            if (e.folderIndex != currentFolder) {
                decoder?.close()
                decoder = openCoder(
                    folder.coderId,
                    folder.coderProps,
                    folder.unpackSize,
                    RegionStream(raf, folder.packedStart, folder.packedSize),
                )
                currentFolder = e.folderIndex
            }
            val dec = decoder ?: return ZipExtractOutcome.Failure("internal: no decoder")
            val subSize = folder.substreamSizes[e.subIndex]
            val declaredCrc = folder.substreamCrcs.getOrNull(e.subIndex)
            val crc = CRC32()
            var written = 0L
            try {
                target.outputStream().use { os ->
                    while (written < subSize) {
                        val chunk = minOf(buf.size.toLong(), subSize - written).toInt()
                        val n = dec.read(buf, 0, chunk)
                        if (n <= 0) throw SevenZipFormatException("entry data is truncated")
                        os.write(buf, 0, n)
                        crc.update(buf, 0, n)
                        written += n
                    }
                }
            } catch (ex: Exception) {
                target.delete()
                return ZipExtractOutcome.Failure(
                    "Could not extract \"${e.name}\": ${ex.message ?: ex.javaClass.simpleName}",
                )
            }
            if (written != subSize) {
                target.delete()
                return ZipExtractOutcome.Failure("Could not extract \"${e.name}\": short read.")
            }
            if (declaredCrc != null && crc.value != declaredCrc) {
                target.delete()
                return ZipExtractOutcome.Failure("CRC mismatch for \"${e.name}\" (archive corrupt).")
            }
            totalBytes += written
            files++
        }
        return ZipExtractOutcome.Success(files, directories, totalBytes)
    } finally {
        decoder?.close()
    }
}

// endregion