package sh.haven.app

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Pure naming rules for share intake (#959), kept Android-free so they are
 * unit-testable without Robolectric — same split as ConnectDeepLink and
 * ConnectDeepLinkTest.
 */
object ShareIntakeNames {
    /** Used when the sharing app offers no usable display name. */
    const val FALLBACK_NAME = "shared_file"

    private const val MAX_NAME_LENGTH = 128
    private const val MAX_COLLISION_TRIES = 999

    /**
     * Normalize a display name from a sharing app into something safe as a
     * single path component: keep only the last path segment, strip control
     * characters, trim, map empty / "." / ".." to [FALLBACK_NAME], and cap
     * the length while preserving the extension where one exists.
     */
    fun sanitize(raw: String?): String {
        val lastSegment = raw.orEmpty()
            .substringAfterLast('/')
            .substringAfterLast('\\')
        var name = lastSegment.replace(Regex("[\\p{Cntrl}]"), "").trim()
        if (name.isEmpty() || name == "." || name == "..") return FALLBACK_NAME
        if (name.length > MAX_NAME_LENGTH) {
            val dot = name.lastIndexOf('.')
            // Only treat the tail as an extension when it is a plausible one
            // (not a huge dotless blob and not a leading-dot hidden file).
            if (dot > 0 && name.length - dot <= MAX_NAME_LENGTH / 2) {
                val ext = name.substring(dot)
                name = name.take(MAX_NAME_LENGTH - ext.length) + ext
            } else {
                name = name.take(MAX_NAME_LENGTH)
            }
        }
        return name
    }

    /**
     * Return [desired] when unused, else "base (n)ext" for the first free n
     * (1, 2, ...). The extension is everything after the last dot; a leading
     * dot (".bashrc") is part of the base, not an extension. Gives up after
     * [MAX_COLLISION_TRIES] and returns the last candidate — a residual
     * collision then surfaces as a write error rather than looping forever.
     */
    fun unique(desired: String, taken: (String) -> Boolean): String {
        if (!taken(desired)) return desired
        val dot = desired.lastIndexOf('.')
        val hasExt = dot > 0
        val base = if (hasExt) desired.substring(0, dot) else desired
        val ext = if (hasExt) desired.substring(dot) else ""
        for (n in 1..MAX_COLLISION_TRIES) {
            val candidate = "$base ($n)$ext"
            if (!taken(candidate)) return candidate
        }
        return "$base ($MAX_COLLISION_TRIES)$ext"
    }
}

/**
 * Pure classification rules for zero-copy shared video transcode (#961),
 * kept Android-free so unit tests run on the JVM without Robolectric.
 */
object ShareIntakeVideo {
    private val VIDEO_EXTENSIONS = setOf(
        "mp4", "mkv", "webm", "mov", "avi", "m4v",
        "ts", "mts", "m2ts", "mpg", "mpeg",
        "3gp", "flv", "wmv", "ogv",
    )

    private val EXTENSION_MIME = mapOf(
        "mp4" to "video/mp4",
        "m4v" to "video/mp4",
        "mkv" to "video/x-matroska",
        "webm" to "video/webm",
        "mov" to "video/quicktime",
        "avi" to "video/x-msvideo",
        "ts" to "video/mp2t",
        "mts" to "video/mp2t",
        "m2ts" to "video/mp2t",
        "mpg" to "video/mpeg",
        "mpeg" to "video/mpeg",
        "3gp" to "video/3gpp",
        "flv" to "video/x-flv",
        "wmv" to "video/x-ms-wmv",
        "ogv" to "video/ogg",
    )

    /** True when the MIME type or display-name extension marks a video file. */
    fun isVideo(name: String, mimeType: String?): Boolean {
        val mime = mimeType?.lowercase()?.trim()
        if (mime != null && mime.startsWith("video/")) return true
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in VIDEO_EXTENSIONS
    }

    /** Concrete video MIME type for HTTP Content-Type (never a wildcard). */
    fun contentTypeFor(name: String, mimeType: String?): String {
        val mime = mimeType?.lowercase()?.trim()
        if (mime != null && mime.startsWith("video/") && !mime.contains('*')) return mime
        val ext = name.substringAfterLast('.', "").lowercase()
        return EXTENSION_MIME[ext] ?: "application/octet-stream"
    }

    /**
     * Gate for the loopback bridge path (#961): only single seekable
     * `content://` videos with a known positive byte length skip the pre-copy;
     * anything else falls back to [ShareIntakeCopier].
     */
    fun shouldUseZeroCopyVideoBridge(
        uriCount: Int,
        scheme: String?,
        isVideo: Boolean,
        size: Long,
        seekable: Boolean,
    ): Boolean = uriCount == 1 &&
        scheme.equals("content", ignoreCase = true) &&
        isVideo &&
        size > 0L &&
        seekable
}

/**
 * Copies files shared via ACTION_SEND / SEND_MULTIPLE into the public
 * Downloads directory (#959), where the Files tab shows them immediately —
 * its "Downloads" volume is the same directory LocalFileBackend lists.
 *
 * The write strategy mirrors WaylandSocketHelper's logcat stream: a direct
 * [FileOutputStream] when the app holds All-files access (or runs pre-scoped
 * storage), otherwise a MediaStore.Downloads insert with IS_PENDING held for
 * the duration of the write so other apps never observe a partial file.
 * Unlike the logcat path, an existing name is never overwritten:
 * [ShareIntakeNames.unique] picks the next free "name (n).ext".
 *
 * Limitation: on API 26-28 without All-files access there is no supported
 * write path into public Downloads (MediaStore.Downloads needs API 29), so
 * the direct write is attempted and its failure is reported as a per-file
 * error. The installed base there is negligible for this app.
 */
class ShareIntakeCopier(private val context: Context) {

    data class Result(
        val savedNames: List<String>,
        val errors: List<String>,
        val downloadsDir: String,
    )

    suspend fun import(uris: List<Uri>, declaredMimeType: String?): Result =
        withContext(Dispatchers.IO) {
            val dir = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS,
            )
            val saved = mutableListOf<String>()
            val errors = mutableListOf<String>()
            for (uri in uris) {
                val name = ShareIntakeNames.sanitize(displayNameFor(uri))
                runCatching { importOne(uri, dir, declaredMimeType) }
                    .onSuccess { saved += it }
                    .onFailure { e ->
                        errors += "$name: ${e.message ?: e.javaClass.simpleName}"
                    }
            }
            Result(saved, errors, dir.absolutePath)
        }

    private fun importOne(uri: Uri, dir: File, declaredMimeType: String?): String {
        val resolver = context.contentResolver
        val desired = ShareIntakeNames.sanitize(displayNameFor(uri))
        val mime = resolver.getType(uri) ?: declaredMimeType ?: "application/octet-stream"
        // MediaStore.Downloads needs API 29; below that (or with All-files
        // access) the direct File write applies. The explicit SDK check here
        // is what satisfies lint for the @RequiresApi(29) callee.
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !hasAllFilesAccess()) {
            importViaMediaStore(uri, resolver, desired, mime)
        } else {
            importDirect(uri, resolver, dir, desired)
        }
    }

    /** All-files access (API 30+): direct File writes into public storage. */
    private fun hasAllFilesAccess(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            Environment.isExternalStorageManager()

    private fun importDirect(
        uri: Uri,
        resolver: ContentResolver,
        dir: File,
        desired: String,
    ): String {
        val target = File(
            dir,
            ShareIntakeNames.unique(desired) { File(dir, it).exists() },
        )
        dir.mkdirs()
        try {
            val input = resolver.openInputStream(uri)
                ?: throw IOException("cannot open the shared file")
            input.use { inp ->
                FileOutputStream(target).use { out -> inp.copyTo(out, BUFFER_SIZE) }
            }
            return target.name
        } catch (e: Exception) {
            target.delete()
            throw e
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun importViaMediaStore(
        uri: Uri,
        resolver: ContentResolver,
        desired: String,
        mime: String,
    ): String {
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val finalName = ShareIntakeNames.unique(desired) { mediaStoreNameTaken(resolver, it) }
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, finalName)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val inserted = resolver.insert(collection, values)
            ?: throw IOException("MediaStore refused the insert")
        try {
            val output = resolver.openOutputStream(inserted, "wt")
                ?: throw IOException("cannot open the destination")
            output.use { out ->
                val input = resolver.openInputStream(uri)
                    ?: throw IOException("cannot open the shared file")
                input.use { inp -> inp.copyTo(out, BUFFER_SIZE) }
            }
            resolver.update(
                inserted,
                ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) },
                null,
                null,
            )
        } catch (e: Exception) {
            resolver.delete(inserted, null, null)
            throw e
        }
        return finalName
    }

    /**
     * DISPLAY_NAME within the Downloads collection. The selection deliberately
     * does not match on RELATIVE_PATH: the system may store it with a trailing
     * slash ("Download/"), which would make an equality probe miss rows.
     */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun mediaStoreNameTaken(resolver: ContentResolver, name: String): Boolean {
        resolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Downloads._ID),
            "${MediaStore.Downloads.DISPLAY_NAME} = ?",
            arrayOf(name),
            null,
        )?.use { return it.count > 0 }
        return false
    }

    private fun displayNameFor(uri: Uri): String? {
        runCatching {
            context.contentResolver
                .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c ->
                    if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
                }
        }.getOrNull()?.let { return it }
        return uri.lastPathSegment
    }

    private companion object {
        const val BUFFER_SIZE = 64 * 1024
    }
}