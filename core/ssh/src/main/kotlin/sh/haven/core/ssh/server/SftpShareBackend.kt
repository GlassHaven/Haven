package sh.haven.core.ssh.server

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.system.Os
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

/** SFTPv3 status codes (draft-ietf-secsh-filexfer-02 §7). */
object SftpStatusCodes {
    const val SSH_FX_OK = 0
    const val SSH_FX_EOF = 1
    const val SSH_FX_NO_SUCH_FILE = 2
    const val SSH_FX_PERMISSION_DENIED = 3
    const val SSH_FX_FAILURE = 4
    const val SSH_FX_BAD_MESSAGE = 5
    const val SSH_FX_NO_CONNECTION = 6
    const val SSH_FX_CONNECTION_LOST = 7
    const val SSH_FX_OP_UNSUPPORTED = 8
}

open class SftpStatusException(
    val statusCode: Int,
    override val message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

class SftpNoSuchFileException(message: String) :
    SftpStatusException(SftpStatusCodes.SSH_FX_NO_SUCH_FILE, message)

class SftpPermissionDeniedException(message: String) :
    SftpStatusException(SftpStatusCodes.SSH_FX_PERMISSION_DENIED, message)

class SftpFailureException(message: String, cause: Throwable? = null) :
    SftpStatusException(SftpStatusCodes.SSH_FX_FAILURE, message, cause)

data class SftpShareEntry(
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val modifiedTimeSeconds: Long,
    val permissions: Int = if (isDirectory) 0x41ED else 0x81A4,
) {
    /** POSIX mode bits with S_IFDIR (`0040000`) or S_IFREG (`0100000`) set. */
    val posixMode: Int
        get() {
            val typeBits = if (isDirectory) 0x4000 else 0x8000
            val permBits = permissions and 0x0FFF
            return typeBits or (if (permBits != 0) permBits else if (isDirectory) 0x1ED else 0x1A4)
        }
}

data class SftpFsStats(
    val blockSize: Long = 4096L,
    val totalBytes: Long,
    val freeBytes: Long,
    val availableBytes: Long,
    val readOnly: Boolean,
)

interface SftpRandomAccessReader : Closeable {
    /** Reads up to [length] bytes starting at [offset] into [dest] at [destOffset]. Returns `-1` on EOF. */
    fun readAt(offset: Long, dest: ByteArray, destOffset: Int = 0, length: Int = dest.size - destOffset): Int
    fun stat(): SftpShareEntry
}

interface SftpRandomAccessWriter : Closeable {
    fun writeAt(offset: Long, src: ByteArray, srcOffset: Int = 0, length: Int = src.size - srcOffset)
    fun truncate(size: Long)
    fun stat(): SftpShareEntry
}

/**
 * Isolated virtual root backing a single SFTP share (#1014).
 *
 * All paths entering a backend are virtual paths rooted at `"/"` inside the
 * selected folder; callers cannot address parent directories or links outside
 * the share root.
 */
interface SftpShareBackend {
    val readOnly: Boolean

    /** Returns `false` if the underlying folder or SAF grant was deleted or revoked. */
    fun isAvailable(): Boolean

    /** Human-readable reason when [isAvailable] returns `false`, or `null` when healthy. */
    fun unavailableReason(): String? = if (isAvailable()) null else "Share folder is no longer accessible"

    fun stat(virtualPath: String, followLinks: Boolean = true): SftpShareEntry
    fun listDirectory(virtualPath: String): List<SftpShareEntry>
    fun openRead(virtualPath: String): SftpRandomAccessReader
    fun openWrite(
        virtualPath: String,
        create: Boolean,
        truncate: Boolean,
        append: Boolean,
        exclusive: Boolean,
    ): SftpRandomAccessWriter

    fun mkdir(virtualPath: String)
    fun rmdir(virtualPath: String)
    fun delete(virtualPath: String)
    fun rename(fromVirtualPath: String, toVirtualPath: String, overwrite: Boolean = false)
    fun setModifiedTime(virtualPath: String, mtimeSeconds: Long)
    fun statFs(): SftpFsStats
}

/**
 * Normalizes any SFTP client path into a canonical `"/"`-rooted virtual path
 * (`"/"` or `"/a/b/c"`).
 *
 * Rejects NUL bytes. Lexical `".."` segments at `"/"` clamp to `"/"` (just as
 * `/` in a real chroot resolves `/..` to `/`), so no lexical path can ever step
 * above the share root.
 */
fun normalizeVirtualSftpPath(rawPath: String): String {
    if (rawPath.indexOf('\u0000') >= 0) {
        throw SftpPermissionDeniedException("Invalid NUL byte in path")
    }
    val normalizedSlashes = rawPath.replace('\\', '/').trim().ifEmpty { "/" }
    val stack = ArrayDeque<String>()
    for (segment in normalizedSlashes.split('/')) {
        when (segment) {
            "", "." -> Unit
            ".." -> if (stack.isNotEmpty()) stack.removeLast()
            else -> stack.addLast(segment)
        }
    }
    return if (stack.isEmpty()) "/" else "/" + stack.joinToString("/")
}

/**
 * Chrooted `java.io.File` / `java.nio.file.Path` share backend (#1014).
 *
 * Rejects any intermediate or target symbolic link that resolves outside the
 * canonical root directory, even on `lstat`, `delete`, or `rename`.
 */
class ChrootedFileShareBackend(
    rootDirectory: File,
    override val readOnly: Boolean = true,
) : SftpShareBackend {

    private val rootPath: Path = rootDirectory.canonicalFile.toPath()

    override fun isAvailable(): Boolean = Files.isDirectory(rootPath)

    override fun unavailableReason(): String? =
        if (isAvailable()) null else "Shared folder '${rootPath.fileName}' does not exist or is no longer accessible"

    private fun ensureAvailable() {
        if (!isAvailable()) {
            throw SftpPermissionDeniedException(unavailableReason() ?: "Share unavailable")
        }
    }

    private fun ensureWritable() {
        ensureAvailable()
        if (readOnly) {
            throw SftpPermissionDeniedException("Share is read-only")
        }
    }

    /**
     * Walks [virtualPath] component by component from [rootPath], rejecting any
     * symbolic link whose target escapes [rootPath].
     */
    private fun resolveInsideRoot(virtualPath: String, allowNonExistentLeaf: Boolean = false): Path {
        ensureAvailable()
        val norm = normalizeVirtualSftpPath(virtualPath)
        if (norm == "/") return rootPath

        val segments = norm.removePrefix("/").split('/')
        var current = rootPath
        for ((index, segment) in segments.withIndex()) {
            if (segment.isEmpty() || segment == "." || segment == ".." || segment.contains('/')) {
                throw SftpPermissionDeniedException("Illegal path segment")
            }
            val next = current.resolve(segment).normalize()
            if (!next.startsWith(rootPath)) {
                throw SftpPermissionDeniedException("Path escapes share root")
            }
            val isLeaf = index == segments.lastIndex
            val existsNoFollow = Files.exists(next, LinkOption.NOFOLLOW_LINKS)
            if (!existsNoFollow) {
                if (isLeaf && allowNonExistentLeaf) {
                    return next
                }
                throw SftpNoSuchFileException("No such file: $norm")
            }
            if (Files.isSymbolicLink(next)) {
                // Reject symlinks completely or reject symlinks escaping root:
                // #1014 explicitly states "Reject attempts to escape it through parent paths,
                // links, or rename operations." Rejecting symlinks whose real target is outside
                // rootPath (or broken symlinks pointing outside) enforces strict containment.
                val realTarget = try {
                    next.toRealPath()
                } catch (_: IOException) {
                    throw SftpPermissionDeniedException("Broken or inaccessible symbolic link: $norm")
                }
                if (!realTarget.startsWith(rootPath)) {
                    throw SftpPermissionDeniedException("Symbolic link escapes share root: $norm")
                }
                current = realTarget
            } else {
                current = next
            }
        }
        return current
    }

    private fun entryFor(name: String, path: Path): SftpShareEntry {
        val isDir = Files.isDirectory(path)
        val size = if (isDir) 0L else runCatching { Files.size(path) }.getOrDefault(0L)
        val mtimeSec = runCatching { Files.getLastModifiedTime(path).toMillis() / 1000L }.getOrDefault(0L)
        val writable = !readOnly && Files.isWritable(path)
        val perms = when {
            isDir && writable -> 0b111_101_101 // 0755
            isDir -> 0b101_101_101 // 0555
            writable -> 0b110_100_100 // 0644
            else -> 0b100_100_100 // 0444
        }
        return SftpShareEntry(
            name = name,
            isDirectory = isDir,
            size = size,
            modifiedTimeSeconds = mtimeSec,
            permissions = perms,
        )
    }

    override fun stat(virtualPath: String, followLinks: Boolean): SftpShareEntry {
        val norm = normalizeVirtualSftpPath(virtualPath)
        val resolved = resolveInsideRoot(norm, allowNonExistentLeaf = false)
        val name = if (norm == "/") "/" else norm.substringAfterLast('/')
        return entryFor(name, resolved)
    }

    override fun listDirectory(virtualPath: String): List<SftpShareEntry> {
        val dir = resolveInsideRoot(virtualPath, allowNonExistentLeaf = false)
        if (!Files.isDirectory(dir)) {
            throw SftpNoSuchFileException("Not a directory: $virtualPath")
        }
        val results = mutableListOf<SftpShareEntry>()
        Files.newDirectoryStream(dir).use { stream ->
            for (child in stream) {
                if (Files.isSymbolicLink(child)) {
                    val target = runCatching { child.toRealPath() }.getOrNull()
                    if (target == null || !target.startsWith(rootPath)) {
                        // Hide / refuse escaping symlinks inside listings
                        continue
                    }
                    results += entryFor(child.fileName.toString(), target)
                } else {
                    results += entryFor(child.fileName.toString(), child)
                }
            }
        }
        results.sortBy { it.name }
        return results
    }

    override fun openRead(virtualPath: String): SftpRandomAccessReader {
        val target = resolveInsideRoot(virtualPath, allowNonExistentLeaf = false)
        if (Files.isDirectory(target)) {
            throw SftpFailureException("Cannot open directory for reading: $virtualPath")
        }
        val raf = RandomAccessFile(target.toFile(), "r")
        val displayName = normalizeVirtualSftpPath(virtualPath).substringAfterLast('/').ifEmpty { "/" }
        return object : SftpRandomAccessReader {
            @Synchronized
            override fun readAt(offset: Long, dest: ByteArray, destOffset: Int, length: Int): Int {
                if (length == 0) return 0
                if (offset < 0) throw SftpFailureException("Negative read offset")
                if (offset >= raf.length()) return -1
                raf.seek(offset)
                return raf.read(dest, destOffset, length)
            }

            @Synchronized
            override fun stat(): SftpShareEntry = entryFor(displayName, target)

            @Synchronized
            override fun close() {
                raf.close()
            }
        }
    }

    override fun openWrite(
        virtualPath: String,
        create: Boolean,
        truncate: Boolean,
        append: Boolean,
        exclusive: Boolean,
    ): SftpRandomAccessWriter {
        ensureWritable()
        val norm = normalizeVirtualSftpPath(virtualPath)
        if (norm == "/") throw SftpPermissionDeniedException("Cannot open root directory for writing")
        val target = resolveInsideRoot(norm, allowNonExistentLeaf = create)
        val exists = Files.exists(target, LinkOption.NOFOLLOW_LINKS)
        if (exists && exclusive && create) {
            throw SftpFailureException("File already exists: $norm")
        }
        if (!exists && !create) {
            throw SftpNoSuchFileException("No such file: $norm")
        }
        if (exists && Files.isDirectory(target)) {
            throw SftpFailureException("Cannot open directory for writing: $norm")
        }
        val raf = RandomAccessFile(target.toFile(), "rw")
        try {
            if (exists && truncate) {
                raf.setLength(0L)
            }
        } catch (t: Throwable) {
            runCatching { raf.close() }
            throw SftpFailureException("Failed to truncate $norm", t)
        }
        val displayName = norm.substringAfterLast('/')
        return object : SftpRandomAccessWriter {
            @Synchronized
            override fun writeAt(offset: Long, src: ByteArray, srcOffset: Int, length: Int) {
                if (length == 0) return
                val writePos = if (append) raf.length() else offset
                if (writePos < 0) throw SftpFailureException("Negative write offset")
                raf.seek(writePos)
                raf.write(src, srcOffset, length)
            }

            @Synchronized
            override fun truncate(size: Long) {
                if (size < 0) throw SftpFailureException("Negative truncate length")
                raf.setLength(size)
            }

            @Synchronized
            override fun stat(): SftpShareEntry = entryFor(displayName, target)

            @Synchronized
            override fun close() {
                raf.close()
            }
        }
    }

    override fun mkdir(virtualPath: String) {
        ensureWritable()
        val norm = normalizeVirtualSftpPath(virtualPath)
        if (norm == "/") throw SftpFailureException("Root directory already exists")
        val target = resolveInsideRoot(norm, allowNonExistentLeaf = true)
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw SftpFailureException("Already exists: $norm")
        }
        Files.createDirectory(target)
    }

    override fun rmdir(virtualPath: String) {
        ensureWritable()
        val norm = normalizeVirtualSftpPath(virtualPath)
        if (norm == "/") throw SftpPermissionDeniedException("Cannot remove share root")
        val target = resolveInsideRoot(norm, allowNonExistentLeaf = false)
        if (!Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
            throw SftpFailureException("Not a directory: $norm")
        }
        try {
            Files.delete(target)
        } catch (e: IOException) {
            throw SftpFailureException("Cannot remove directory $norm: ${e.message}", e)
        }
    }

    override fun delete(virtualPath: String) {
        ensureWritable()
        val norm = normalizeVirtualSftpPath(virtualPath)
        if (norm == "/") throw SftpPermissionDeniedException("Cannot remove share root")
        // Verify parent path inside root; refuse to delete escaping symlinks too.
        val parentNorm = norm.substringBeforeLast('/').ifEmpty { "/" }
        val parentPath = resolveInsideRoot(parentNorm, allowNonExistentLeaf = false)
        val leafName = norm.substringAfterLast('/')
        val candidate = parentPath.resolve(leafName).normalize()
        if (!candidate.startsWith(rootPath) || !Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
            throw SftpNoSuchFileException("No such file: $norm")
        }
        if (Files.isSymbolicLink(candidate)) {
            val realTarget = runCatching { candidate.toRealPath() }.getOrNull()
            if (realTarget == null || !realTarget.startsWith(rootPath)) {
                throw SftpPermissionDeniedException("Symbolic link escapes share root: $norm")
            }
        }
        if (Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS)) {
            throw SftpFailureException("Is a directory: $norm")
        }
        Files.delete(candidate)
    }

    override fun rename(fromVirtualPath: String, toVirtualPath: String, overwrite: Boolean) {
        ensureWritable()
        val fromNorm = normalizeVirtualSftpPath(fromVirtualPath)
        val toNorm = normalizeVirtualSftpPath(toVirtualPath)
        if (fromNorm == "/" || toNorm == "/") {
            throw SftpPermissionDeniedException("Cannot rename share root")
        }
        val source = resolveInsideRoot(fromNorm, allowNonExistentLeaf = false)
        val dest = resolveInsideRoot(toNorm, allowNonExistentLeaf = true)
        if (!overwrite && Files.exists(dest, LinkOption.NOFOLLOW_LINKS)) {
            throw SftpFailureException("Destination already exists: $toNorm")
        }
        try {
            if (overwrite) {
                Files.move(source, dest, StandardCopyOption.REPLACE_EXISTING)
            } else {
                Files.move(source, dest)
            }
        } catch (e: IOException) {
            throw SftpFailureException("Rename failed: ${e.message}", e)
        }
    }

    override fun setModifiedTime(virtualPath: String, mtimeSeconds: Long) {
        ensureWritable()
        val target = resolveInsideRoot(virtualPath, allowNonExistentLeaf = false)
        target.toFile().setLastModified(mtimeSeconds * 1000L)
    }

    override fun statFs(): SftpFsStats {
        ensureAvailable()
        val f = rootPath.toFile()
        return SftpFsStats(
            blockSize = 4096L,
            totalBytes = f.totalSpace.coerceAtLeast(0L),
            freeBytes = f.freeSpace.coerceAtLeast(0L),
            availableBytes = f.usableSpace.coerceAtLeast(0L),
            readOnly = readOnly,
        )
    }
}

/**
 * Android Storage Access Framework (`ACTION_OPEN_DOCUMENT_TREE`) share backend (#1014).
 *
 * Resolves virtual paths strictly from [treeUri]'s root `documentId` via
 * [DocumentsContract.buildChildDocumentsUriUsingTree], so a client can never
 * address any document outside the granted folder tree. Monitors persisted URI
 * permissions so if the user revokes folder access in Android Settings,
 * [isAvailable] immediately drops to `false` and active operations abort with
 * [SftpPermissionDeniedException].
 */
class SafTreeShareBackend(
    context: Context,
    private val treeUri: Uri,
    override val readOnly: Boolean = true,
    private val enforcePersistedPermissionCheck: Boolean = true,
) : SftpShareBackend {

    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver
    private val rootDocId: String = DocumentsContract.getTreeDocumentId(treeUri)
    private val docIdCache = ConcurrentHashMap<String, String>().apply { put("/", rootDocId) }

    override fun isAvailable(): Boolean {
        if (enforcePersistedPermissionCheck) {
            val hasGrant = resolver.persistedUriPermissions.any { perm ->
                perm.uri == treeUri && perm.isReadPermission && (readOnly || perm.isWritePermission)
            }
            if (!hasGrant) return false
        }
        return queryEntryByDocId(rootDocId, "/") != null
    }

    override fun unavailableReason(): String? {
        if (enforcePersistedPermissionCheck) {
            val hasGrant = resolver.persistedUriPermissions.any { perm ->
                perm.uri == treeUri && perm.isReadPermission && (readOnly || perm.isWritePermission)
            }
            if (!hasGrant) return "Android revoked permission for the shared folder"
        }
        return if (queryEntryByDocId(rootDocId, "/") == null) {
            "Shared folder was removed or unmounted"
        } else {
            null
        }
    }

    private fun ensureAvailable() {
        val reason = unavailableReason()
        if (reason != null) throw SftpPermissionDeniedException(reason)
    }

    private fun ensureWritable() {
        ensureAvailable()
        if (readOnly) throw SftpPermissionDeniedException("Share is read-only")
    }

    private fun resolveDocId(virtualPath: String): String {
        ensureAvailable()
        val norm = normalizeVirtualSftpPath(virtualPath)
        docIdCache[norm]?.let { cached ->
            if (queryEntryByDocId(cached, norm.substringAfterLast('/').ifEmpty { "/" }) != null) {
                return cached
            }
            docIdCache.remove(norm)
        }
        var currentPath = ""
        var currentDocId = rootDocId
        for (segment in norm.removePrefix("/").split('/')) {
            if (segment.isEmpty()) continue
            currentPath = "$currentPath/$segment"
            val childId = findChildDocId(currentDocId, segment)
                ?: throw SftpNoSuchFileException("No such file: $norm")
            docIdCache[currentPath] = childId
            currentDocId = childId
        }
        return currentDocId
    }

    private fun findChildDocId(parentDocId: String, childName: String): String? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        )
        resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(1) ?: continue
                if (name == childName) return cursor.getString(0)
            }
        }
        return null
    }

    private fun queryEntryByDocId(docId: String, fallbackName: String): SftpShareEntry? {
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        return runCatching {
            resolver.query(docUri, projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val name = if (fallbackName == "/") "/" else (cursor.getString(0) ?: fallbackName)
                val mime = cursor.getString(1)
                val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                val size = if (isDir || cursor.isNull(2)) 0L else cursor.getLong(2)
                val mtimeSec = if (cursor.isNull(3)) 0L else (cursor.getLong(3) / 1000L)
                val perms = when {
                    isDir && !readOnly -> 0b111_101_101
                    isDir -> 0b101_101_101
                    !readOnly -> 0b110_100_100
                    else -> 0b100_100_100
                }
                SftpShareEntry(
                    name = name,
                    isDirectory = isDir,
                    size = size,
                    modifiedTimeSeconds = mtimeSec,
                    permissions = perms,
                )
            }
        }.getOrNull()
    }

    override fun stat(virtualPath: String, followLinks: Boolean): SftpShareEntry {
        val norm = normalizeVirtualSftpPath(virtualPath)
        val docId = resolveDocId(norm)
        return queryEntryByDocId(docId, norm.substringAfterLast('/').ifEmpty { "/" })
            ?: throw SftpNoSuchFileException("No such file: $norm")
    }

    override fun listDirectory(virtualPath: String): List<SftpShareEntry> {
        val norm = normalizeVirtualSftpPath(virtualPath)
        val dirDocId = resolveDocId(norm)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, dirDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        val out = mutableListOf<SftpShareEntry>()
        resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val childDocId = cursor.getString(0) ?: continue
                val name = cursor.getString(1) ?: continue
                val mime = cursor.getString(2)
                val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                val size = if (isDir || cursor.isNull(3)) 0L else cursor.getLong(3)
                val mtimeSec = if (cursor.isNull(4)) 0L else (cursor.getLong(4) / 1000L)
                val childPath = if (norm == "/") "/$name" else "$norm/$name"
                docIdCache[childPath] = childDocId
                val perms = when {
                    isDir && !readOnly -> 0b111_101_101
                    isDir -> 0b101_101_101
                    !readOnly -> 0b110_100_100
                    else -> 0b100_100_100
                }
                out += SftpShareEntry(
                    name = name,
                    isDirectory = isDir,
                    size = size,
                    modifiedTimeSeconds = mtimeSec,
                    permissions = perms,
                )
            }
        }
        out.sortBy { it.name }
        return out
    }

    override fun openRead(virtualPath: String): SftpRandomAccessReader {
        val norm = normalizeVirtualSftpPath(virtualPath)
        val docId = resolveDocId(norm)
        val entry = queryEntryByDocId(docId, norm.substringAfterLast('/'))
            ?: throw SftpNoSuchFileException("No such file: $norm")
        if (entry.isDirectory) throw SftpFailureException("Is a directory: $norm")
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        val pfd: ParcelFileDescriptor = resolver.openFileDescriptor(docUri, "r")
            ?: throw SftpFailureException("Unable to open descriptor for $norm")
        return object : SftpRandomAccessReader {
            @Synchronized
            override fun readAt(offset: Long, dest: ByteArray, destOffset: Int, length: Int): Int {
                if (length == 0) return 0
                val n = try {
                    Os.pread(pfd.fileDescriptor, dest, destOffset, length, offset)
                } catch (e: Exception) {
                    throw SftpFailureException("Read failed on $norm: ${e.message}", e)
                }
                return if (n == 0) -1 else n
            }

            @Synchronized
            override fun stat(): SftpShareEntry =
                queryEntryByDocId(docId, entry.name) ?: entry.copy(size = pfd.statSize.coerceAtLeast(0L))

            @Synchronized
            override fun close() {
                pfd.close()
            }
        }
    }

    override fun openWrite(
        virtualPath: String,
        create: Boolean,
        truncate: Boolean,
        append: Boolean,
        exclusive: Boolean,
    ): SftpRandomAccessWriter {
        ensureWritable()
        val norm = normalizeVirtualSftpPath(virtualPath)
        if (norm == "/") throw SftpPermissionDeniedException("Cannot write to share root")
        val parentNorm = norm.substringBeforeLast('/').ifEmpty { "/" }
        val leafName = norm.substringAfterLast('/')
        val parentDocId = resolveDocId(parentNorm)
        var existingId = findChildDocId(parentDocId, leafName)
        if (existingId != null && exclusive && create) {
            throw SftpFailureException("File already exists: $norm")
        }
        if (existingId == null) {
            if (!create) throw SftpNoSuchFileException("No such file: $norm")
            val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
            val createdUri = DocumentsContract.createDocument(
                resolver,
                parentUri,
                "application/octet-stream",
                leafName,
            ) ?: throw SftpFailureException("Failed to create file: $norm")
            existingId = DocumentsContract.getDocumentId(createdUri)
            docIdCache[norm] = existingId
        }
        val targetDocId = existingId
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, targetDocId)
        val mode = if (truncate) "rwt" else "rw"
        val pfd = resolver.openFileDescriptor(docUri, mode)
            ?: throw SftpFailureException("Unable to open write descriptor for $norm")
        return object : SftpRandomAccessWriter {
            @Synchronized
            override fun writeAt(offset: Long, src: ByteArray, srcOffset: Int, length: Int) {
                if (length == 0) return
                var pos = if (append) pfd.statSize.coerceAtLeast(0L) else offset
                var off = srcOffset
                var rem = length
                while (rem > 0) {
                    val written = try {
                        Os.pwrite(pfd.fileDescriptor, src, off, rem, pos)
                    } catch (e: Exception) {
                        throw SftpFailureException("Write failed on $norm: ${e.message}", e)
                    }
                    if (written <= 0) throw SftpFailureException("Zero-byte write on $norm")
                    pos += written
                    off += written
                    rem -= written
                }
            }

            @Synchronized
            override fun truncate(size: Long) {
                try {
                    Os.ftruncate(pfd.fileDescriptor, size)
                } catch (e: Exception) {
                    throw SftpFailureException("Truncate failed on $norm: ${e.message}", e)
                }
            }

            @Synchronized
            override fun stat(): SftpShareEntry =
                queryEntryByDocId(targetDocId, leafName) ?: SftpShareEntry(
                    name = leafName,
                    isDirectory = false,
                    size = pfd.statSize.coerceAtLeast(0L),
                    modifiedTimeSeconds = System.currentTimeMillis() / 1000L,
                )

            @Synchronized
            override fun close() {
                pfd.close()
            }
        }
    }

    override fun mkdir(virtualPath: String) {
        ensureWritable()
        val norm = normalizeVirtualSftpPath(virtualPath)
        if (norm == "/") throw SftpFailureException("Root directory already exists")
        val parentNorm = norm.substringBeforeLast('/').ifEmpty { "/" }
        val leafName = norm.substringAfterLast('/')
        val parentDocId = resolveDocId(parentNorm)
        if (findChildDocId(parentDocId, leafName) != null) {
            throw SftpFailureException("Already exists: $norm")
        }
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
        val created = DocumentsContract.createDocument(
            resolver,
            parentUri,
            DocumentsContract.Document.MIME_TYPE_DIR,
            leafName,
        ) ?: throw SftpFailureException("Failed to create directory: $norm")
        docIdCache[norm] = DocumentsContract.getDocumentId(created)
    }

    override fun rmdir(virtualPath: String) {
        ensureWritable()
        val norm = normalizeVirtualSftpPath(virtualPath)
        if (norm == "/") throw SftpPermissionDeniedException("Cannot remove share root")
        val entry = stat(norm)
        if (!entry.isDirectory) throw SftpFailureException("Not a directory: $norm")
        if (listDirectory(norm).isNotEmpty()) {
            throw SftpFailureException("Directory is not empty: $norm")
        }
        deleteInternal(norm)
    }

    override fun delete(virtualPath: String) {
        ensureWritable()
        val norm = normalizeVirtualSftpPath(virtualPath)
        if (norm == "/") throw SftpPermissionDeniedException("Cannot remove share root")
        val entry = stat(norm)
        if (entry.isDirectory) throw SftpFailureException("Is a directory: $norm")
        deleteInternal(norm)
    }

    private fun deleteInternal(norm: String) {
        val docId = resolveDocId(norm)
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        val ok = runCatching { DocumentsContract.deleteDocument(resolver, docUri) }.getOrDefault(false)
        invalidatePrefix(norm)
        if (!ok) throw SftpFailureException("Failed to delete $norm")
    }

    override fun rename(fromVirtualPath: String, toVirtualPath: String, overwrite: Boolean) {
        ensureWritable()
        val fromNorm = normalizeVirtualSftpPath(fromVirtualPath)
        val toNorm = normalizeVirtualSftpPath(toVirtualPath)
        if (fromNorm == "/" || toNorm == "/") throw SftpPermissionDeniedException("Cannot rename share root")
        val fromParentNorm = fromNorm.substringBeforeLast('/').ifEmpty { "/" }
        val toParentNorm = toNorm.substringBeforeLast('/').ifEmpty { "/" }
        val toLeaf = toNorm.substringAfterLast('/')
        val fromDocId = resolveDocId(fromNorm)
        val toParentDocId = resolveDocId(toParentNorm)
        val existingDestId = findChildDocId(toParentDocId, toLeaf)
        if (existingDestId != null) {
            if (!overwrite) throw SftpFailureException("Destination already exists: $toNorm")
            val existingUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, existingDestId)
            DocumentsContract.deleteDocument(resolver, existingUri)
            invalidatePrefix(toNorm)
        }
        var currentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, fromDocId)
        if (fromParentNorm != toParentNorm) {
            val fromParentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, resolveDocId(fromParentNorm))
            val toParentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, toParentDocId)
            currentUri = DocumentsContract.moveDocument(resolver, currentUri, fromParentUri, toParentUri)
                ?: throw SftpFailureException("Failed to move $fromNorm to $toParentNorm")
        }
        if (fromNorm.substringAfterLast('/') != toLeaf) {
            currentUri = DocumentsContract.renameDocument(resolver, currentUri, toLeaf)
                ?: throw SftpFailureException("Failed to rename to $toLeaf")
        }
        invalidatePrefix(fromNorm)
        docIdCache[toNorm] = DocumentsContract.getDocumentId(currentUri)
    }

    override fun setModifiedTime(virtualPath: String, mtimeSeconds: Long) {
        // SAF DocumentProvider generally manages COLUMN_LAST_MODIFIED automatically; check existence + write permission.
        ensureWritable()
        resolveDocId(virtualPath)
    }

    override fun statFs(): SftpFsStats {
        ensureAvailable()
        val filesDir = appContext.filesDir
        return SftpFsStats(
            blockSize = 4096L,
            totalBytes = filesDir.totalSpace.coerceAtLeast(0L),
            freeBytes = filesDir.freeSpace.coerceAtLeast(0L),
            availableBytes = filesDir.usableSpace.coerceAtLeast(0L),
            readOnly = readOnly,
        )
    }

    private fun invalidatePrefix(norm: String) {
        docIdCache.keys.removeIf { key -> key == norm || key.startsWith("$norm/") }
    }
}
