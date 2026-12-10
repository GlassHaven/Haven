package sh.haven.core.local.proot

import java.io.File
import java.util.zip.ZipFile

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

/** Outcome of [extractZipSafely]: success with counts, or a refusal the UI can show. */
sealed interface ZipExtractOutcome {
    data class Success(
        val files: Int,
        val directories: Int,
        val bytes: Long,
    ) : ZipExtractOutcome

    data class Failure(val reason: String) : ZipExtractOutcome
}

/**
 * The native zip path of #959 Part B: extract [zip] into [targetDir], which
 * the function creates when missing. RAR and 7z do NOT come through here —
 * they route through the guest tools from [GuestToolCatalog] (the DFSG 7zip
 * build cannot read RAR at all); this covers plain and encrypted zips, where
 * password handling is the caller's job before invoking the right tool.
 *
 * Hygiene (the #960 acceptance criteria — extraction cannot write outside
 * [targetDir]):
 * - Every entry is canonicalized and must stay inside [targetDir] before
 *   anything is written — a `../` entry refuses the WHOLE archive up front,
 *   writing nothing. Canonicalization follows symlinks, so an entry whose
 *   path resolves through a pre-existing symlink pointing outside is
 *   refused too.
 * - Absolute entry names are refused.
 * - Symlinks are never CREATED: only regular files and directories are
 *   written. `java.util.zip.ZipEntry` exposes no external-attribute API
 *   (neither android.jar nor the JDK), so a symlink entry in the archive
 *   cannot be detected — but it is harmless: it is written as a regular
 *   file whose content is the link target string, and nothing can be
 *   written "through" it because a later entry under that path fails when
 *   its parent turns out to be a regular file.
 * - Per-entry and total expanded-size caps (see [ZipExtractLimits]); a cap
 *   refusal may leave earlier entries on disk — the caller extracts into a
 *   fresh directory and owns cleanup.
 *
 * Blocking file I/O: dispatch from the UI. Expected conditions (missing
 * file, corrupt zip, hostile entries) are reported as
 * [ZipExtractOutcome.Failure], not thrown; genuine I/O errors during
 * writing are reported the same way.
 */
fun extractZipSafely(
    zip: File,
    targetDir: File,
    limits: ZipExtractLimits = ZipExtractLimits(),
): ZipExtractOutcome {
    if (!zip.isFile) return ZipExtractOutcome.Failure("Archive not found: ${zip.path}")
    val root = targetDir.canonicalFile
    val entries = try {
        ZipFile(zip).use { zf -> zf.entries().toList() }
    } catch (e: Exception) {
        return ZipExtractOutcome.Failure("Could not read the archive: ${e.message}")
    }

    return try {
        // Pre-pass: refuse hostile entries before a single byte is written.
        for (entry in entries) {
            val name = entry.name
            if (name.startsWith("/")) {
                return ZipExtractOutcome.Failure("Refusing to extract \"$name\": absolute paths are not allowed.")
            }
            if (!File(root, name).canonicalFile.toPath().startsWith(root.toPath())) {
                return ZipExtractOutcome.Failure("Refusing to extract \"$name\": it points outside the target directory.")
            }
        }

        if (!targetDir.exists() && !targetDir.mkdirs() && !targetDir.exists()) {
            return ZipExtractOutcome.Failure("Could not create the target directory: ${targetDir.path}")
        }

        var files = 0
        var directories = 0
        var bytes = 0L
        ZipFile(zip).use { zf ->
            for (entry in entries) {
                val name = entry.name
                if (name.isBlank()) continue
                val target = File(root, name)
                if (entry.isDirectory) {
                    if (!target.exists() && !target.mkdirs() && !target.exists()) {
                        return ZipExtractOutcome.Failure("Could not create directory \"$name\".")
                    }
                    directories++
                    continue
                }
                if (entry.size > limits.maxEntryBytes) {
                    return ZipExtractOutcome.Failure(
                        "Refusing \"$name\": it declares ${entry.size} bytes, over the per-entry limit.",
                    )
                }
                target.parentFile?.let { parent ->
                    if (!parent.exists() && !parent.mkdirs() && !parent.exists()) {
                        return ZipExtractOutcome.Failure("Could not create the parent directory of \"$name\".")
                    }
                }
                val written = zf.getInputStream(entry).use { input ->
                    var total = 0L
                    val buffer = ByteArray(16 * 1024)
                    target.outputStream().use { out ->
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            total += n
                            if (total > limits.maxEntryBytes) {
                                target.delete()
                                return ZipExtractOutcome.Failure(
                                    "Refusing \"$name\": it exceeds the per-entry limit while expanding.",
                                )
                            }
                            if (bytes + total > limits.maxTotalBytes) {
                                target.delete()
                                return ZipExtractOutcome.Failure(
                                    "Refusing \"$name\": the archive exceeds the total size limit.",
                                )
                            }
                            out.write(buffer, 0, n)
                        }
                    }
                    total
                }
                files++
                bytes += written
            }
        }
        ZipExtractOutcome.Success(files, directories, bytes)
    } catch (e: Exception) {
        ZipExtractOutcome.Failure("Extraction failed: ${e.message}")
    }
}