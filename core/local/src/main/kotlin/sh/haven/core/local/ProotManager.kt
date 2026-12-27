package sh.haven.core.local

import android.content.Context
import android.os.Build
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import sh.haven.core.data.repository.ProotInstallLogRepository
import sh.haven.core.local.proot.Arch
import sh.haven.core.local.proot.CustomBind
import sh.haven.core.local.proot.bindHostPresent
import sh.haven.core.local.proot.DesktopCatalog
import sh.haven.core.local.proot.downloadCleartextFallback
import sh.haven.core.local.proot.downloadViaPlatform
import sh.haven.core.local.proot.DesktopEnvironmentSpec
import sh.haven.core.local.proot.Distro
import sh.haven.core.local.proot.DistroCatalog
import sh.haven.core.local.proot.LaunchSpec
import sh.haven.core.local.proot.MirrorCatalog
import sh.haven.core.local.proot.MirrorRegion
import sh.haven.core.local.proot.OciImageClient
import sh.haven.core.local.proot.OciImageMetadata
import sh.haven.core.local.proot.OciImageRef
import sh.haven.core.local.proot.OciRegistryException
import sh.haven.core.local.proot.PackageFamily
import sh.haven.core.local.proot.PackageOps
import sh.haven.core.local.proot.RootfsFormat
import sh.haven.core.local.proot.RootfsSource
import sh.haven.core.local.proot.detectRootfsPackageFamily
import sh.haven.core.security.CredentialEncryption
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "ProotManager"
private const val PREF_ACTIVE_DISTRO_ID = "active_distro_id"
private const val PREF_MIRROR_REGION = "mirror_region"

/** Proot launch toggles for the local Linux sessions (#300 / #301 / #573). */
private const val PREF_GUEST_ENGINE = "proot_engine"
private const val PREF_REMAP_LOW_PORTS = "remap_low_ports"
private const val PREF_SHARE_STORAGE = "share_storage_with_guest"
private const val PREF_BIND_ANDROID_SYSTEM = "bind_android_system"
private const val PREF_DNS_MODE = "proot_dns_mode"
private const val PREF_DNS_SERVERS = "proot_dns_servers"
private const val PREF_GUEST_USERNAME = "guest_username"

/** Per-distro default login user (#567). Key suffix is the distro id. */
private const val PREF_GUEST_USERNAME_PREFIX = "guest_username_"

/** Per-distro custom bind mounts (#301). Key suffix is the distro id. */
private const val PREF_CUSTOM_BINDS_PREFIX = "custom_binds_"

/** Per-distro network routing configuration (#835). Key suffix is the distro id. */
private const val PREF_ROUTING_PREFIX = "proot_routing_"

/** User-imported distros registry (#284), stored as a JSON array. */
private const val PREF_CUSTOM_DISTROS = "custom_distros_json"

/** One-shot guard for the #262 install-marker backfill. */
private const val PREF_MARKERS_BACKFILLED = "install_markers_backfilled_v1"

/**
 * File written at the rootfs root only after extract + hooks + baseline
 * all succeed. Its presence is what distinguishes a *complete* install
 * from a partial one left by an extract interrupted mid-flight (#262).
 */
internal const val ROOTFS_READY_MARKER = ".haven-rootfs-ready"

/**
 * Marker written when rootfs extraction/bootstrap begins and removed once
 * [ROOTFS_READY_MARKER] commits (#840). Lets [ProotManager.startupInitJob]
 * detect an install killed in the background by Android and surface a
 * resumable Retry banner instead of silently reverting to "install distro first".
 */
internal const val ROOTFS_INSTALLING_MARKER = ".haven-rootfs-installing"

/** Monotonic guest desktop config schema stamp (`root/.haven-desktop-config-version`, #840). */
internal const val DESKTOP_CONFIG_SCHEMA_VERSION = 2

/**
 * Foreign-arch marker (#325): holds the rootfs ABI (an [Arch.abi] value, e.g.
 * `x86_64`) when the rootfs is a different architecture than the host and its
 * binaries must be run through a host-side qemu-user loader. Absent = host-arch
 * rootfs (every install before #325), so its absence keeps the qemu path inert.
 */
internal const val ROOTFS_ARCH_MARKER = ".haven-rootfs-arch"

/**
 * Per-entry tar metadata store (`<rootfs>/.haven-tar-attrs`) written by
 * [ProotManager.extractTarball] and consulted by [ProotManager.exportTarball]
 * (#793). Because Android runs PRoot under the app's single unprivileged UID/GID
 * and requires owner `rwx` on directories for host-side operations, attributes
 * that the host filesystem cannot represent directly — guest `uid`/`gid`,
 * `uname`/`gname`, setuid/setgid/sticky bits (`07000`), read-only directory
 * modes (e.g. `0555`), sub-second PAX `mtime`, PAX extended attributes
 * (`SCHILY.xattr.*`, `LIBARCHIVE.xattr.*`, `RHT.security.*`), and imported hard
 * link groups — are persisted here and re-applied when the rootfs is exported.
 */
internal const val ROOTFS_TAR_ATTRS_FILE = ".haven-tar-attrs"

/** OCI / Docker image config & digest sidecar stored at `<rootfs>/.haven-oci.json` (#863). */
internal const val ROOTFS_OCI_METADATA_FILE = ".haven-oci.json"

internal data class TarEntryAttrs(
    val mode: Int,
    val uid: Long = 0L,
    val gid: Long = 0L,
    val uname: String = "root",
    val gname: String = "root",
    val mtimeSec: Long = 0L,
    val mtimeRaw: String = "",
    val hardlinkGroup: String = "",
    val xattrs: Map<String, String> = emptyMap(),
)

private val INTERNAL_ROOTFS_MARKERS = setOf(
    ROOTFS_READY_MARKER,
    ROOTFS_INSTALLING_MARKER,
    ROOTFS_ARCH_MARKER,
    ROOTFS_TAR_ATTRS_FILE,
    ".l2s",
)

private fun b64EncodeUtf8(s: String): String =
    java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray(Charsets.UTF_8))

private fun b64DecodeUtf8(s: String): String =
    if (s.isEmpty()) "" else String(java.util.Base64.getUrlDecoder().decode(s), Charsets.UTF_8)

private fun b64EncodeLatin1(s: String): String =
    java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray(Charsets.ISO_8859_1))

private fun b64DecodeLatin1(s: String): String =
    if (s.isEmpty()) "" else String(java.util.Base64.getUrlDecoder().decode(s), Charsets.ISO_8859_1)

internal fun saveTarAttrs(rootDir: File, attrs: Map<String, TarEntryAttrs>) {
    val file = File(rootDir, ROOTFS_TAR_ATTRS_FILE)
    runCatching {
        file.bufferedWriter(Charsets.UTF_8).use { out ->
            for ((path, a) in attrs) {
                if (path in INTERNAL_ROOTFS_MARKERS) continue
                val xattrJoined = a.xattrs.entries.joinToString(",") { (k, v) ->
                    "${b64EncodeUtf8(k)}=${b64EncodeLatin1(v)}"
                }
                out.write(
                    buildString {
                        append(b64EncodeUtf8(path)).append('\t')
                        append(a.mode.toString(8)).append('\t')
                        append(a.uid).append('\t')
                        append(a.gid).append('\t')
                        append(b64EncodeUtf8(a.uname)).append('\t')
                        append(b64EncodeUtf8(a.gname)).append('\t')
                        append(a.mtimeSec).append('\t')
                        append(b64EncodeUtf8(a.mtimeRaw)).append('\t')
                        append(b64EncodeUtf8(a.hardlinkGroup)).append('\t')
                        append(xattrJoined).append('\n')
                    },
                )
            }
        }
    }
}

internal fun loadTarAttrs(rootDir: File): MutableMap<String, TarEntryAttrs> {
    val file = File(rootDir, ROOTFS_TAR_ATTRS_FILE)
    val result = LinkedHashMap<String, TarEntryAttrs>()
    if (!file.isFile) return result
    runCatching {
        file.useLines(Charsets.UTF_8) { lines ->
            for (line in lines) {
                if (line.isBlank()) continue
                val parts = line.split('\t')
                if (parts.size < 9) continue
                val path = runCatching { b64DecodeUtf8(parts[0]) }.getOrDefault("")
                if (path.isEmpty()) continue
                val mode = parts[1].toIntOrNull(8) ?: 0b110_100_100
                val uid = parts[2].toLongOrNull() ?: 0L
                val gid = parts[3].toLongOrNull() ?: 0L
                val uname = runCatching { b64DecodeUtf8(parts[4]) }.getOrDefault("root")
                val gname = runCatching { b64DecodeUtf8(parts[5]) }.getOrDefault("root")
                val mtimeSec = parts[6].toLongOrNull() ?: 0L
                val mtimeRaw = runCatching { b64DecodeUtf8(parts[7]) }.getOrDefault("")
                val hardlinkGroup = runCatching { b64DecodeUtf8(parts[8]) }.getOrDefault("")
                val xattrs = LinkedHashMap<String, String>()
                if (parts.size >= 10 && parts[9].isNotEmpty()) {
                    for (pair in parts[9].split(',')) {
                        val eq = pair.indexOf('=')
                        if (eq > 0) {
                            val k = runCatching { b64DecodeUtf8(pair.substring(0, eq)) }.getOrDefault("")
                            val v = runCatching { b64DecodeLatin1(pair.substring(eq + 1)) }.getOrDefault("")
                            if (k.isNotEmpty()) xattrs[k] = v
                        }
                    }
                }
                result[path] = TarEntryAttrs(
                    mode = mode,
                    uid = uid,
                    gid = gid,
                    uname = uname,
                    gname = gname,
                    mtimeSec = mtimeSec,
                    mtimeRaw = mtimeRaw,
                    hardlinkGroup = hardlinkGroup,
                    xattrs = xattrs,
                )
            }
        }
    }
    return result
}

internal fun posixPermissionsFromMode(mode: Int): Set<java.nio.file.attribute.PosixFilePermission> {
    val set = java.util.EnumSet.noneOf(java.nio.file.attribute.PosixFilePermission::class.java)
    if ((mode and 0b100_000_000) != 0) set.add(java.nio.file.attribute.PosixFilePermission.OWNER_READ)
    if ((mode and 0b010_000_000) != 0) set.add(java.nio.file.attribute.PosixFilePermission.OWNER_WRITE)
    if ((mode and 0b001_000_000) != 0) set.add(java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE)
    if ((mode and 0b000_100_000) != 0) set.add(java.nio.file.attribute.PosixFilePermission.GROUP_READ)
    if ((mode and 0b000_010_000) != 0) set.add(java.nio.file.attribute.PosixFilePermission.GROUP_WRITE)
    if ((mode and 0b000_001_000) != 0) set.add(java.nio.file.attribute.PosixFilePermission.GROUP_EXECUTE)
    if ((mode and 0b000_000_100) != 0) set.add(java.nio.file.attribute.PosixFilePermission.OTHERS_READ)
    if ((mode and 0b000_000_010) != 0) set.add(java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE)
    if ((mode and 0b000_000_001) != 0) set.add(java.nio.file.attribute.PosixFilePermission.OTHERS_EXECUTE)
    return set
}

internal fun modeFromPosixPermissions(perms: Set<java.nio.file.attribute.PosixFilePermission>): Int {
    var m = 0
    if (java.nio.file.attribute.PosixFilePermission.OWNER_READ in perms) m = m or 0b100_000_000
    if (java.nio.file.attribute.PosixFilePermission.OWNER_WRITE in perms) m = m or 0b010_000_000
    if (java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE in perms) m = m or 0b001_000_000
    if (java.nio.file.attribute.PosixFilePermission.GROUP_READ in perms) m = m or 0b000_100_000
    if (java.nio.file.attribute.PosixFilePermission.GROUP_WRITE in perms) m = m or 0b000_010_000
    if (java.nio.file.attribute.PosixFilePermission.GROUP_EXECUTE in perms) m = m or 0b000_001_000
    if (java.nio.file.attribute.PosixFilePermission.OTHERS_READ in perms) m = m or 0b000_000_100
    if (java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE in perms) m = m or 0b000_000_010
    if (java.nio.file.attribute.PosixFilePermission.OTHERS_EXECUTE in perms) m = m or 0b000_000_001
    return m
}

internal fun applyPosixMode(file: File, mode: Int) {
    runCatching {
        java.nio.file.Files.setPosixFilePermissions(
            file.toPath(),
            posixPermissionsFromMode(mode and 0b111_111_111),
        )
    }
    try {
        android.system.Os.chmod(file.absolutePath, mode and 0xFFF)
    } catch (_: Throwable) {
    }
}

internal fun readPosixMode(file: File, fallback: Int): Int {
    try {
        val st = android.system.Os.lstat(file.absolutePath)
        if (st != null && st.st_mode != 0) {
            return st.st_mode and 0xFFF
        }
    } catch (_: Throwable) {
    }
    return runCatching {
        val perms = java.nio.file.Files.getPosixFilePermissions(
            file.toPath(),
            java.nio.file.LinkOption.NOFOLLOW_LINKS,
        )
        modeFromPosixPermissions(perms)
    }.getOrDefault(fallback and 0xFFF)
}

internal fun applyLastModifiedMillis(file: File, mtimeMillis: Long) {
    if (mtimeMillis <= 0L) return
    runCatching {
        java.nio.file.Files.setLastModifiedTime(
            file.toPath(),
            java.nio.file.attribute.FileTime.fromMillis(mtimeMillis),
        )
    }.onFailure {
        runCatching { file.setLastModified(mtimeMillis) }
    }
}

/**
 * Whether the extracted rootfs *files* are present (busybox `bin/sh`).
 * Necessary but not sufficient for a usable install — an extract killed
 * partway can have `bin/sh` and little else, so callers that need a
 * usable rootfs want [isRootfsComplete] instead.
 */
internal fun rootfsFilesPresent(rootfsDir: File): Boolean =
    (
        java.nio.file.Files.exists(
            File(rootfsDir, "bin/sh").toPath(),
            java.nio.file.LinkOption.NOFOLLOW_LINKS,
        ) || java.nio.file.Files.exists(
            File(rootfsDir, "usr/bin/sh").toPath(),
            java.nio.file.LinkOption.NOFOLLOW_LINKS,
        )
        ) && (
        !java.nio.file.Files.exists(
            File(rootfsDir, "usr/bin/apt").toPath(),
            java.nio.file.LinkOption.NOFOLLOW_LINKS,
        ) || java.nio.file.Files.exists(
            File(rootfsDir, "usr/share/dpkg/cputable").toPath(),
            java.nio.file.LinkOption.NOFOLLOW_LINKS,
        )
        )

/**
 * Whether [rootfsDir] holds a *complete* install: files present AND the
 * [ROOTFS_READY_MARKER] written at the end of a successful install. An
 * install interrupted before the marker (app killed mid-extract) or a
 * PAX-truncated Debian/Ubuntu extract missing `/usr/share/dpkg/cputable`
 * (#721) reads as incomplete and is re-run cleanly rather than mistaken
 * for ready (#262).
 */
internal fun isRootfsComplete(rootfsDir: File): Boolean =
    rootfsFilesPresent(rootfsDir) && File(rootfsDir, ROOTFS_READY_MARKER).exists()

/**
 * Delete [root] and everything under it, even when in-proot package
 * scripts left directories read-only.
 *
 * Plain [File.deleteRecursively] can't unlink a file whose parent
 * directory lacks the write bit — e.g. Arch's `ca-certificates`
 * /`update-ca-trust` makes `etc/ca-certificates/extracted/cadir/`
 * mode 0555. That trapped a broken rootfs forever and broke the next
 * install (#174). So restore owner rwx on every directory first;
 * removing a file needs write on its *parent* dir, not on the file.
 *
 * `walkTopDown()` does not follow symlinks, so we never chmod or
 * descend through links pointing outside the rootfs; the delete pass
 * unlinks symlinks without following them.
 */
internal fun forceDeleteRecursively(root: File): Boolean {
    val path = root.toPath()
    // A symlink (even a dangling one): unlink the link itself and never follow
    // it — otherwise both the chmod pass and the delete would operate on
    // whatever it points at, which a rootfs link can aim outside the tree.
    // Kotlin's own walkTopDown()/deleteRecursively() follow directory symlinks
    // (isDirectory/listFiles resolve the link), so we recurse by hand.
    // (security-review #22)
    if (java.nio.file.Files.isSymbolicLink(path)) return root.delete()
    if (!root.exists()) return true
    if (root.isDirectory) {
        // Unlinking a child needs write+exec on the parent dir; some rootfs
        // dirs ship 0555 (#174 — Arch's update-ca-trust), so restore owner rwx
        // before recursing.
        root.setReadable(true, false)
        root.setExecutable(true, false)
        root.setWritable(true, false)
        root.listFiles()?.forEach { forceDeleteRecursively(it) }
    }
    return root.delete()
}

/**
 * True if [child] resolves to a location inside [base] (or is [base] itself).
 * Uses canonical paths so it also catches `..` traversal and symlinks that
 * escape the tree — the extraction guard against zip-slip. (security-review #21)
 */
internal fun isWithinDir(base: File, child: File): Boolean {
    val basePath = base.canonicalPath
    val childPath = child.canonicalPath
    return childPath == basePath || childPath.startsWith(basePath + File.separator)
}

/**
 * Clear whatever is at [outFile] if it's the wrong type for the tar entry
 * about to be written there (a directory where a file is wanted, or vice
 * versa). A malformed or duplicate tar entry can reuse a path with a
 * different type than what's already there — without this, `mkdirs()` /
 * `FileOutputStream` silently no-op or throw on the stale type instead of
 * letting the new entry win.
 */
internal fun clearPathIfWrongType(outFile: File, entryIsDir: Boolean) {
    if (outFile.exists() && outFile.isDirectory != entryIsDir) {
        if (outFile.isDirectory) outFile.deleteRecursively() else outFile.delete()
    }
}

/**
 * Apply tar `--strip-components=N` to a hard-link entry's link target (#328).
 *
 * A tar hard-link target is an archive-relative path that includes the same
 * leading components as entry names, so it must be stripped identically.
 * Without this, every hard link in a wrapped tarball (stripComponents=1 — the
 * shape of every proot-distro import) resolved to a nonexistent path and the
 * linked file was silently missing from the extracted rootfs. Pure so the
 * strip rule is unit-testable next to [clearPathIfWrongType].
 */
internal fun resolveTarLinkTarget(linkTarget: String, stripComponents: Int): String =
    if (stripComponents > 0) {
        linkTarget.split('/').drop(stripComponents).joinToString("/")
    } else {
        linkTarget
    }

/**
 * Flatten proot link2symlink artifacts in an extracted rootfs (#328).
 *
 * A rootfs BUILT under a proot (Termux proot-distro, or a Haven guest) has
 * every hard link dpkg ever made rewritten by `--link2symlink` into
 * `name -> .l2s.nameNNNN [-> chain] -> payload`, where the symlink target is
 * an ABSOLUTE path of the build system (e.g. `/data/data/com.termux/...`).
 * Tar that tree and import it here and those links resolve to nothing — or
 * to another app's private storage. The payload sits either in the same
 * directory as the link (sibling rule) or — for a rootfs built under a
 * Haven guest with `PROOT_L2S_DIR` — in the rootfs-top `.l2s/` directory,
 * so: resolve by target basename in both places, follow `.l2s.` chains, and
 * materialize a real copy in place of the link. Dangling links (payload
 * never made it into the archive) are left as-is — dpkg unlinks and
 * rewrites its `-old` backups, device-verified harmless. A leftover
 * top-level `.l2s/` is deleted afterwards so stale payloads don't ship
 * into the fresh install (the runtime recreates it on demand).
 * Returns the number of links materialized. Pure-JVM so it unit-tests next
 * to [clearPathIfWrongType].
 */
internal fun resolveL2sPayload(root: File, link: File): File? {
    val targetName = try {
        java.nio.file.Files.readSymbolicLink(link.toPath()).fileName?.toString()
    } catch (_: Exception) {
        null
    } ?: return null
    if (!targetName.startsWith(".l2s.")) return null
    val l2sDir = File(root, ".l2s")
    fun resolveChain(baseDir: File?, name: String): File? {
        if (baseDir == null) return null
        var candidate = File(baseDir, name)
        var hops = 0
        while (java.nio.file.Files.isSymbolicLink(candidate.toPath()) && hops++ < 8) {
            val next = try {
                java.nio.file.Files.readSymbolicLink(candidate.toPath()).fileName?.toString()
            } catch (_: Exception) {
                null
            } ?: break
            candidate = File(candidate.parentFile, next)
        }
        return candidate.takeIf { it.isFile && !java.nio.file.Files.isSymbolicLink(it.toPath()) }
    }
    return resolveChain(link.parentFile, targetName) ?: resolveChain(l2sDir, targetName)
}

internal fun flattenL2sLinks(
    root: File,
    recordedAttrs: MutableMap<String, TarEntryAttrs>? = null,
): Int {
    var fixed = 0
    val links = mutableListOf<File>()
    root.walkTopDown()
        .onEnter { !java.nio.file.Files.isSymbolicLink(it.toPath()) }
        .forEach { f ->
            val p = f.toPath()
            if (!java.nio.file.Files.isSymbolicLink(p)) return@forEach
            val targetName = try {
                java.nio.file.Files.readSymbolicLink(p).fileName?.toString()
            } catch (_: Exception) {
                null
            }
            if (targetName?.startsWith(".l2s.") == true) links.add(f)
        }
    val l2sDir = File(root, ".l2s")
    for (link in links) {
        val payload = resolveL2sPayload(root, link)
        if (payload != null) {
            val relLink = runCatching { link.relativeTo(root).invariantSeparatorsPath }.getOrDefault("")
            val relPayload = runCatching { payload.relativeTo(root).invariantSeparatorsPath }.getOrDefault("")
            val payloadAttrs = if (relPayload.isNotEmpty()) recordedAttrs?.get(relPayload) else null
            val perms = try {
                java.nio.file.Files.getPosixFilePermissions(payload.toPath())
            } catch (_: Exception) {
                null
            }
            val payloadMtime = payload.lastModified()
            link.delete()
            payload.copyTo(link)
            if (payloadAttrs != null) {
                applyPosixMode(link, payloadAttrs.mode)
            } else if (perms != null) {
                try {
                    java.nio.file.Files.setPosixFilePermissions(link.toPath(), perms)
                } catch (_: Exception) {}
            }
            applyLastModifiedMillis(link, payloadMtime)
            if (recordedAttrs != null && relLink.isNotEmpty() && relPayload.isNotEmpty()) {
                val base = payloadAttrs ?: recordedAttrs[relLink] ?: TarEntryAttrs(
                    mode = readPosixMode(link, 0b110_100_100),
                    mtimeSec = payloadMtime / 1000L,
                )
                recordedAttrs[relLink] = base.copy(hardlinkGroup = "l2s:$relPayload")
            }
            fixed++
        }
    }
    if (l2sDir.isDirectory) l2sDir.deleteRecursively()
    return fixed
}

/**
 * Return the subset of [binaries] (rootfs-relative paths like
 * `usr/bin/xfwm4`) that are missing under [rootfs].
 *
 * A desktop whose primary `verifyBinary` is present can still be
 * unstartable: when a package install half-completes it can leave the
 * components the desktop's start command actually launches (the window
 * manager, panel, …) uninstalled. Checking only one binary then reports
 * "installed" for a desktop that renders nothing (#254). Pure +
 * filesystem-only so the post-install gate is unit-testable over a temp
 * rootfs.
 */
internal fun missingDesktopBinaries(rootfs: File, binaries: List<String>): List<String> =
    binaries.filterNot { File(rootfs, it).exists() }

/**
 * Packages to actually remove when uninstalling one desktop, given the
 * package lists of the *other* desktops still installed on the same distro.
 * A package another installed desktop also declares is retained — removing
 * it would delete a binary that desktop's install-detection relies on and
 * corrupt its state (#368: Custom-X11 and Native-X11 both ship `xterm`, and
 * every VNC desktop ships `tigervnc`, so a naive `apk del <full list>` broke
 * a sibling and set off the uninstall loop). Pure set arithmetic so it is
 * unit-testable without a guest.
 */
internal fun desktopPackagesToRemove(
    targetPackages: List<String>,
    otherInstalledPackages: Collection<List<String>>,
): List<String> {
    val retained = otherInstalledPackages.flatten().toSet()
    return targetPackages.filterNot { it in retained }
}

/**
 * Stateful parser that extracts human-readable step labels and `[0.0, 1.0]`
 * progress fractions from `pacman`, `apt-get`, `apk`, and `xbps-install`
 * stdout lines during desktop package installation (#814).
 */
internal class PackageInstallProgressTracker {
    var totalPackages: Int = 0
        private set
    private var downloadedCount: Int = 0
    private var installedCount: Int = 0
    private val seenPacmanDownloads = HashSet<String>()

    fun onLine(rawLine: String): Pair<String, Float?>? {
        val line = rawLine.trim()
        if (line.isEmpty()) return null

        // 1. Explicit `(i/N) ...` prefix (apk: `(12/45) Installing foo (1.0)`,
        //    pacman TTY/hooks: `(12/85) installing foo`, `(1/4) Arming...`)
        FRACTION_PREFIX_REGEX.matchEntire(line)?.let { m ->
            val cur = m.groupValues[1].toIntOrNull() ?: return@let
            val tot = m.groupValues[2].toIntOrNull()?.takeIf { it > 0 } ?: return@let
            val rest = m.groupValues[3].trim()
            val lower = rest.lowercase()
            return when {
                lower.startsWith("installing ") || lower.startsWith("upgrading ") || lower.startsWith("reinstalling ") -> {
                    val isApk = rest.startsWith("Installing ") || rest.startsWith("Upgrading ")
                    val pkg = rest.substringAfter(' ').substringBefore(' ').removeSuffix("...").trim()
                    val frac = if (isApk) {
                        (cur.toFloat() / tot.toFloat()).coerceIn(0.05f, 0.98f)
                    } else {
                        (0.50f + 0.45f * (cur.toFloat() / tot.toFloat())).coerceIn(0.50f, 0.95f)
                    }
                    "Installing $pkg ($cur/$tot)..." to frac
                }
                else -> null
            }
        }

        // 2. Pacman & bootstrap output lines
        if (line.startsWith(":: Initializing pacman keyring")) {
            return "Initializing pacman keyring..." to 0.01f
        }
        if (line.startsWith(":: Populating Arch Linux keyring")) {
            return "Populating Arch Linux keyring..." to 0.02f
        }
        if (line.startsWith(":: Synchronizing package databases")) {
            return "Synchronizing package databases..." to 0.02f
        }
        if (line.startsWith(":: Starting full system upgrade")) {
            return "Starting system upgrade..." to 0.04f
        }
        PACMAN_PACKAGES_HEADER_REGEX.find(line)?.let { m ->
            val count = m.groupValues[1].toIntOrNull() ?: 0
            if (count > 0) {
                totalPackages = count
                downloadedCount = 0
                installedCount = 0
                seenPacmanDownloads.clear()
                return "Resolving $count packages..." to 0.05f
            }
        }
        if (line.startsWith(":: Retrieving packages")) {
            return "Downloading packages..." to 0.08f
        }
        if (rawLine.startsWith(" ") && line.endsWith(" downloading...")) {
            val pkg = line.removeSuffix(" downloading...").trim().removeSuffix(".sig")
            // libalpm downloads `<pkg>.pkg.tar.zst` and `<pkg>.pkg.tar.zst.sig`
            // as separate payloads, and pacman's `clean_filename()` strips both
            // at `.pkg` so each package emits `" <pkg> downloading..."` twice
            // (#840). Deduplicate per transaction so the counter advances 1..N.
            if (!seenPacmanDownloads.add(pkg)) return null
            downloadedCount = seenPacmanDownloads.size
            val shownCount = if (totalPackages > 0) downloadedCount.coerceAtMost(totalPackages) else downloadedCount
            val frac = if (totalPackages > 0) {
                (0.08f + 0.42f * (shownCount.toFloat() / totalPackages).coerceAtMost(1f))
            } else {
                null
            }
            val suffix = if (totalPackages > 0) " ($shownCount/$totalPackages)" else ""
            return "Downloading $pkg$suffix..." to frac
        }
        if (line.startsWith("installing ") || line.startsWith("upgrading ") || line.startsWith("reinstalling ")) {
            val pkg = line.substringAfter(' ').removeSuffix("...").trim()
            installedCount++
            val shownCount = if (totalPackages > 0) installedCount.coerceAtMost(totalPackages) else installedCount
            val frac = if (totalPackages > 0) {
                (0.50f + 0.45f * (shownCount.toFloat() / totalPackages).coerceAtMost(1f))
            } else {
                null
            }
            val suffix = if (totalPackages > 0) " ($shownCount/$totalPackages)" else ""
            return "Installing $pkg$suffix..." to frac
        }
        if (line.startsWith(":: Running post-transaction hooks")) {
            return "Running post-install hooks..." to 0.96f
        }

        // 3. APT (`apt-get`) output lines
        APT_SUMMARY_REGEX.find(line)?.let { m ->
            val upg = m.groupValues[1].toIntOrNull() ?: 0
            val newly = m.groupValues[2].toIntOrNull() ?: 0
            val sum = upg + newly
            if (sum > 0) {
                totalPackages = sum
                downloadedCount = 0
                installedCount = 0
                seenPacmanDownloads.clear()
                return "Downloading $sum packages..." to 0.05f
            }
        }
        APT_GET_REGEX.find(line)?.let { m ->
            val idx = m.groupValues[1].toIntOrNull() ?: 0
            val pkg = m.groupValues[2]
            if (idx > downloadedCount) downloadedCount = idx
            val frac = if (totalPackages > 0) {
                (0.05f + 0.45f * (downloadedCount.toFloat() / totalPackages).coerceAtMost(1f))
            } else {
                null
            }
            val suffix = if (totalPackages > 0) " ($downloadedCount/$totalPackages)" else ""
            return "Downloading $pkg$suffix..." to frac
        }
        if (line.startsWith("Unpacking ")) {
            val pkg = line.removePrefix("Unpacking ").substringBefore(' ').substringBefore(':').trim()
            installedCount++
            val frac = if (totalPackages > 0) {
                (0.50f + 0.25f * (installedCount.toFloat() / totalPackages).coerceAtMost(1f))
            } else {
                null
            }
            val suffix = if (totalPackages > 0) " ($installedCount/$totalPackages)" else ""
            return "Unpacking $pkg$suffix..." to frac
        }
        if (line.startsWith("Setting up ")) {
            val pkg = line.removePrefix("Setting up ").substringBefore(' ').substringBefore(':').trim()
            return "Setting up $pkg..." to 0.85f
        }

        // 4. XBPS (`xbps-install`) output lines
        if (line.contains("[*] Downloading binary packages")) {
            return "Downloading packages..." to 0.10f
        }
        if (line.contains("[*] Verifying package integrity")) {
            return "Verifying package integrity..." to 0.45f
        }
        if (line.contains("[*] Unpacking packages")) {
            return "Unpacking packages..." to 0.65f
        }
        if (line.contains("[*] Configuring unpacked packages")) {
            return "Configuring packages..." to 0.85f
        }
        if (line.startsWith("extracting /var/cache/xbps/")) {
            return "Bootstrapping ${line.substringAfterLast('/')}..." to null
        }
        if (line.startsWith("Generating locales")) {
            return "Generating locales..." to null
        }

        return null
    }

    companion object {
        private val FRACTION_PREFIX_REGEX = Regex("""^\((\d+)/(\d+)\)\s+(.+)$""")
        private val PACMAN_PACKAGES_HEADER_REGEX = Regex("""^Packages?\s+\((\d+)\)""")
        private val APT_SUMMARY_REGEX = Regex("""(\d+)\s+upgraded,\s+(\d+)\s+newly installed""")
        private val APT_GET_REGEX = Regex("""^Get:(\d+)\s+\S+\s+\S+\s+(?:(?:amd64|arm64|armhf|i386|all)\s+)?(\S+)""")
    }
}

/**
 * Manages the PRoot binary and Alpine Linux rootfs.
 *
 * PRoot is bundled as libproot.so in jniLibs (extracted to nativeLibraryDir
 * by Android, executable on Android 14+).
 *
 * The Alpine rootfs is downloaded on first use (~3MB compressed) and
 * extracted to filesDir/proot/rootfs/alpine/.
 */
@Singleton
class ProotManager constructor(
    private val context: Context,
    private val installLogRepository: ProotInstallLogRepository,
) {
    @Volatile
    private var shizukuBridgeServer: ShizukuBridgeServer? = null

    @Inject
    constructor(
        @ApplicationContext context: Context,
        installLogRepository: ProotInstallLogRepository,
        shizukuBridgeServer: ShizukuBridgeServer,
    ) : this(context, installLogRepository) {
        this.shizukuBridgeServer = shizukuBridgeServer
    }
    /**
     * Which phase of the OS install pipeline the state belongs to.
     * Used by [SetupState.Error] to attribute failures, so the UI
     * can render a "Bootstrap hook: void-xbps-bootstrap" chip
     * instead of an anonymous "Installation failed". The five
     * phases correspond 1:1 to the steps in [installRootfs].
     */
    enum class Phase {
        RootfsDownload,
        RootfsExtract,
        BootstrapHook,
        Baseline,
    }

    sealed class SetupState {
        data object NotInstalled : SetupState()
        data class Downloading(val progress: Int) : SetupState()
        data object Extracting : SetupState()
        /**
         * Post-extract setup — running distro post-extract hooks
         * (locale-gen on Arch, ca-cert refresh on Void) and the
         * baseline-package install (pacman -Sy / apt-get install
         * tmux etc.). Distinct from [Extracting] so the UI doesn't
         * mislabel the slow distro-prep phase as "extraction".
         */
        data class Initializing(
            val step: String,
            val progress: Float? = null,
        ) : SetupState()
        data object Ready : SetupState()
        /**
         * Failure attributed to a specific [Phase]. [logTail] is the
         * last ~1500 chars of the failing command's output — empty
         * for failures that aren't shell-exec related (e.g. network
         * error during download). The UI renders [phase] as a chip
         * and [logTail] in a scroll box.
         */
        data class Error(
            val phase: Phase,
            val message: String,
            val logTail: String = "",
        ) : SetupState()
    }

    private val _state = MutableStateFlow<SetupState>(SetupState.NotInstalled)
    val state: StateFlow<SetupState> = _state.asStateFlow()

    /**
     * Bumped whenever installed distros, custom distros, active distro, or
     * installed desktop markers change (#840), so Compose UI reading
     * [installedDistros] / [availableDistros] / [availableForeignDistros] /
     * [installedDesktops] recomposes reliably under Strong Skipping.
     */
    private val _catalogRev = MutableStateFlow(0)
    val catalogRev: StateFlow<Int> = _catalogRev.asStateFlow()

    private fun bumpCatalogRev() {
        _catalogRev.update { it + 1 }
    }

    private val prefs by lazy {
        context.getSharedPreferences("proot-manager", Context.MODE_PRIVATE)
    }

    internal val appContextForTests: Context get() = context
    internal val prootBaseDir: File get() = File(context.filesDir, "proot")
    internal val appCacheDir: File get() = context.cacheDir

    @Volatile
    private var ociContainerManagerInitialized = false

    /** Supervised OCI container & `docker-compose.yml` engine (#863). */
    val ociContainerManager: OciContainerManager by lazy {
        ociContainerManagerInitialized = true
        OciContainerManager(context, this)
    }

    /** `SO_PEERCRED`-authenticated Unix socket bridge for in-guest `docker` / `haven-docker` (#863). */
    val ociBridgeServer: OciBridgeServer by lazy {
        OciBridgeServer(context, ociContainerManager)
    }

    private val _activeDistroId = MutableStateFlow(
        prefs.getString(PREF_ACTIVE_DISTRO_ID, null) ?: DistroCatalog.DEFAULT_ID,
    )

    /**
     * Currently-active distro id. Backed by SharedPreferences so
     * the user's choice survives app restarts. Defaults to
     * [DistroCatalog.DEFAULT_ID] (Alpine 3.21) on fresh installs.
     */
    val activeDistroIdFlow: StateFlow<String> = _activeDistroId.asStateFlow()
    val activeDistroId: String
        get() = _activeDistroId.value

    /**
     * Set the active distro. The id must resolve in [DistroCatalog].
     * Persists immediately; subsequent calls to [activeRootfsDir] /
     * [installRootfs] / DE operations route to the new distro.
     *
     * Setting this to a distro that has no rootfs installed yet is
     * fine — the next [installRootfs] call will download it.
     */
    fun setActiveDistroId(id: String, preserveErrorState: Boolean = false) {
        require(DistroCatalog.lookup(id) != null) { "Unknown distro id: $id" }
        val changed = id != _activeDistroId.value
        if (changed) {
            prefs.edit().putString(PREF_ACTIVE_DISTRO_ID, id).apply()
            _activeDistroId.value = id
        }
        // Re-evaluate ready state even when id == _activeDistroId.value (e.g.
        // after an install finishes or startupInitJob completes), unless an
        // install is currently in flight or we are reverting activeDistroId
        // while preserving an Error banner (#840).
        val inFlight = _state.value is SetupState.Downloading ||
            _state.value is SetupState.Extracting ||
            _state.value is SetupState.Initializing
        if (!inFlight && !(preserveErrorState && _state.value is SetupState.Error)) {
            _state.value = if (isReady) SetupState.Ready else SetupState.NotInstalled
        }
        bumpCatalogRev()
        if (changed) {
            Log.d(TAG, "Active distro switched to $id")
        }
    }

    /** The active [Distro] looked up from [DistroCatalog]. */
    val activeDistro: Distro
        get() = DistroCatalog.lookup(activeDistroId)
            ?: error("Unknown distro id: $activeDistroId")

    // --- Package mirror region (#263 / issue #162) ---

    private val _mirrorRegion = MutableStateFlow(
        prefs.getString(PREF_MIRROR_REGION, null)
            ?.let { runCatching { MirrorRegion.valueOf(it) }.getOrNull() }
            ?: MirrorRegion.DEFAULT,
    )

    /**
     * Selected package-mirror region. Applied to a rootfs at install time
     * (in [runPostExtractSetup], before the baseline + DE installs) and
     * re-applied to every installed distro when changed via
     * [setMirrorRegion], so a Settings change takes effect without a
     * reinstall. [MirrorRegion.DEFAULT] keeps each distro's shipped CDN.
     */
    val mirrorRegionFlow: StateFlow<MirrorRegion> = _mirrorRegion.asStateFlow()
    val mirrorRegion: MirrorRegion get() = _mirrorRegion.value

    /**
     * Ensure [distroId]'s repository mirror config under [rootfsDir] reflects
     * [mirrorRegion] (and migrates any retired default hosts such as Arch
     * `x86_64`'s `mirror.rackspace.com`, #840). Idempotent no-op once applied
     * and leaves custom user mirror URLs untouched.
     */
    fun applyMirrorConfig(rootfsDir: File, distroId: String = activeDistroId): List<String> =
        MirrorCatalog.apply(rootfsDir, distroId, _mirrorRegion.value)

    /**
     * Change the package-mirror region. Persists the choice and rewrites
     * the repo config of every already-installed distro in place (cheap
     * local file edits; idempotent). Future installs pick it up in
     * [runPostExtractSetup].
     */
    fun setMirrorRegion(region: MirrorRegion) {
        if (region == _mirrorRegion.value) return
        prefs.edit().putString(PREF_MIRROR_REGION, region.name).apply()
        _mirrorRegion.value = region
        for (distro in installedDistros) {
            val changed = MirrorCatalog.apply(rootfsDirFor(distro.id), distro.id, region)
            if (changed.isNotEmpty()) {
                Log.d(TAG, "Mirror region $region applied to ${distro.id}: $changed")
            }
        }
    }

    // --- Local-session proot launch toggles (#300 / #301) ---

    private val _remapLowPorts = MutableStateFlow(prefs.getBoolean(PREF_REMAP_LOW_PORTS, false))

    /**
     * #300: when on, interactive proot launches add proot's `-p` flag, which
     * shifts any privileged (<1024) `bind()` up by +2000 so guest services
     * can listen on what looks like a low port (e.g. `:80` is reachable at
     * `:2080`) despite Android forbidding the app uid from binding <1024.
     * Outbound connections to non-localhost are left untouched. Default off
     * (it remaps *every* privileged bind, including a guest sshd's `:22`).
     */
    val remapLowPortsFlow: StateFlow<Boolean> = _remapLowPorts.asStateFlow()
    val remapLowPorts: Boolean get() = _remapLowPorts.value

    fun setRemapLowPorts(enabled: Boolean) {
        if (enabled == _remapLowPorts.value) return
        prefs.edit().putBoolean(PREF_REMAP_LOW_PORTS, enabled).apply()
        _remapLowPorts.value = enabled
    }

    private val _shareStorageWithGuest = MutableStateFlow(prefs.getBoolean(PREF_SHARE_STORAGE, true))

    /**
     * #301: when off, the local proot shell no longer binds `/storage` and
     * the active Android user's emulated storage (`/storage/emulated/<user>`)
     * into the guest, so the guest can't see the user's photos/downloads.
     * Default on (preserves the original behaviour where the guest reaches
     * shared files via `/storage` and `/sdcard`).
     */
    val shareStorageWithGuestFlow: StateFlow<Boolean> = _shareStorageWithGuest.asStateFlow()
    val shareStorageWithGuest: Boolean get() = _shareStorageWithGuest.value

    fun setShareStorageWithGuest(enabled: Boolean) {
        if (enabled == _shareStorageWithGuest.value) return
        prefs.edit().putBoolean(PREF_SHARE_STORAGE, enabled).apply()
        _shareStorageWithGuest.value = enabled
    }

    /**
     * Container engine backing local arm64 Linux shells, one-shot commands, and
     * VNC/Wayland desktops (#573). Defaults to [PROOT]; when [CHROOT_NG] is
     * selected on an `arm64-v8a` host and no PRoot-only option (`--qemu`,
     * `--net-policy`, `-p` port remap) is active, Haven launches `libchrootng.so`
     * (in-process seccomp `RET_TRAP -> SIGSYS`, ptrace-free).
     */
    enum class GuestEngine(val id: String) {
        PROOT("proot"),
        CHROOT_NG("chroot-ng");

        companion object {
            fun fromId(raw: String?): GuestEngine =
                entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: PROOT
        }
    }

    private val _guestEngine = MutableStateFlow(GuestEngine.fromId(prefs.getString(PREF_GUEST_ENGINE, null)))
    val guestEngineFlow: StateFlow<GuestEngine> = _guestEngine.asStateFlow()
    val guestEngine: GuestEngine get() = _guestEngine.value

    fun setGuestEngine(engine: GuestEngine) {
        if (engine == _guestEngine.value) return
        prefs.edit().putString(PREF_GUEST_ENGINE, engine.id).apply()
        _guestEngine.value = engine
    }

    private val _bindAndroidSystem = MutableStateFlow(prefs.getBoolean(PREF_BIND_ANDROID_SYSTEM, false))

    /**
     * #304 (part 2): when on, the proot launches also bind Android's own system
     * partitions ([androidSystemPaths]) into the guest at the same paths, so guest
     * software can run Android's native binaries — e.g. `/system/bin/getprop`, which
     * dynamically links via `/system/bin/linker64` → `/apex` and reads
     * `/linkerconfig/ld.config.txt`. Default **off**: these partitions expose device
     * and vendor internals, and their layout/SELinux labels vary by device and OS
     * version, so it's opt-in. The partitions are kernel-mounted read-only, so the
     * bind can't modify them regardless.
     */
    val bindAndroidSystemFlow: StateFlow<Boolean> = _bindAndroidSystem.asStateFlow()
    val bindAndroidSystem: Boolean get() = _bindAndroidSystem.value

    fun setBindAndroidSystem(enabled: Boolean) {
        if (enabled == _bindAndroidSystem.value) return
        prefs.edit().putBoolean(PREF_BIND_ANDROID_SYSTEM, enabled).apply()
        _bindAndroidSystem.value = enabled
    }

    private val _dnsMode = MutableStateFlow(ProotDnsMode.fromId(prefs.getString(PREF_DNS_MODE, null)))

    /**
     * #446: which resolvers go into the guest's `/etc/resolv.conf`. Android has none,
     * so Haven writes the file; it used to hardcode public servers, which fails
     * *silently* wherever outbound port 53 is restricted to the network's own resolver
     * — package installs simply hang. Defaults to [ProotDnsMode.SYSTEM], the only
     * choice that works on every network.
     */
    val dnsModeFlow: StateFlow<ProotDnsMode> = _dnsMode.asStateFlow()
    val dnsMode: ProotDnsMode get() = _dnsMode.value

    fun setDnsMode(mode: ProotDnsMode) {
        if (mode == _dnsMode.value) return
        prefs.edit().putString(PREF_DNS_MODE, mode.id).apply()
        _dnsMode.value = mode
    }

    private val _dnsServers = MutableStateFlow(prefs.getString(PREF_DNS_SERVERS, "").orEmpty())

    /** Custom nameservers (comma/space separated IP literals) used when [dnsMode] is CUSTOM. */
    val dnsServersFlow: StateFlow<String> = _dnsServers.asStateFlow()
    val dnsServers: String get() = _dnsServers.value

    fun setDnsServers(servers: String) {
        val trimmed = servers.trim()
        if (trimmed == _dnsServers.value) return
        prefs.edit().putString(PREF_DNS_SERVERS, trimmed).apply()
        _dnsServers.value = trimmed
    }

    /**
     * In-guest identity for interactive PRoot shell and desktop launches (#718).
     * When [isRoot] is true, PRoot passes `-0` (fake_id0 root emulation).
     * When [isRoot] is false, PRoot passes `-i <uid>:<gid>` (e.g. `-i 1000:1000`),
     * which still activates fake_id0 in PRoot so setuid binaries (`/usr/bin/sudo`)
     * elevate to `uid=0(root)` while normal user processes (`makepkg`, browsers,
     * desktop sessions) run unprivileged as [username].
     */
    data class GuestUserSpec(
        val username: String,
        val uid: Int,
        val gid: Int,
        val home: String,
    ) {
        val isRoot: Boolean get() = uid == 0
        val prootIdentityFlag: String get() = if (isRoot) "-0" else "-i $uid:$gid"
        val prootLongIdentityArg: String get() = if (isRoot) "--root-id" else "--change-id=$uid:$gid"

        companion object {
            val ROOT = GuestUserSpec(username = "root", uid = 0, gid = 0, home = "/root")
        }
    }

    private val _guestUsername = MutableStateFlow(
        sanitizeGuestUsername(prefs.getString(PREF_GUEST_USERNAME, "").orEmpty()),
    )

    /**
     * Non-root guest username for PRoot shell and desktop sessions (#718).
     * Empty string means run as `root` (`-0`, the historical default).
     */
    val guestUsernameFlow: StateFlow<String> = _guestUsername.asStateFlow()
    val guestUsername: String get() = _guestUsername.value

    fun setGuestUsername(raw: String) {
        val clean = sanitizeGuestUsername(raw)
        if (clean == _guestUsername.value) return
        prefs.edit().putString(PREF_GUEST_USERNAME, clean).apply()
        _guestUsername.value = clean
    }

    private val _guestUserRev = MutableStateFlow(0)
    /** Bumped whenever any distro's default login user changes (#567). */
    val guestUserRev: StateFlow<Int> = _guestUserRev.asStateFlow()

    /**
     * Default non-root login username for [distroId] (#567), or `""` for `root`.
     *
     * When an explicit per-distro key (`guest_username_<distroId>`) is stored, its
     * sanitized value wins — including `""` (`root`), so one distro can explicitly
     * stay `root` even when a legacy global [PREF_GUEST_USERNAME] exists. Otherwise
     * falls back to the global [guestUsername] (#718) so existing single-setting
     * upgrades keep their configured user without migration.
     */
    fun guestUsernameFor(distroId: String): String {
        val key = "$PREF_GUEST_USERNAME_PREFIX$distroId"
        if (prefs.contains(key)) {
            return sanitizeGuestUsername(prefs.getString(key, "").orEmpty())
        }
        return _guestUsername.value
    }

    /** True when [distroId] has an explicit per-distro login user override (#567). */
    fun hasGuestUsernameOverride(distroId: String): Boolean =
        prefs.contains("$PREF_GUEST_USERNAME_PREFIX$distroId")

    /** Set the default login user for [distroId] (#567). `"root"` or blank stores `""` (`root`). */
    fun setGuestUsernameFor(distroId: String, raw: String) {
        val clean = sanitizeGuestUsername(raw)
        val key = "$PREF_GUEST_USERNAME_PREFIX$distroId"
        if (prefs.contains(key) && sanitizeGuestUsername(prefs.getString(key, "").orEmpty()) == clean) return
        prefs.edit().putString(key, clean).apply()
        _guestUserRev.value++
    }

    /** Remove [distroId]'s explicit login user override so it inherits the default (#567). */
    fun clearGuestUsernameFor(distroId: String) {
        val key = "$PREF_GUEST_USERNAME_PREFIX$distroId"
        if (!prefs.contains(key)) return
        prefs.edit().remove(key).apply()
        _guestUserRev.value++
    }

    /**
     * Provision the configured login user for [distroId] inside [rootfsDir] if non-empty,
     * returning the [GuestUserSpec] to launch PRoot with (#718, #567).
     */
    @JvmOverloads
    fun ensureGuestUser(rootfsDir: File, distroId: String = activeDistroId): GuestUserSpec =
        provisionGuestUser(rootfsDir, guestUsernameFor(distroId))

    private val dnsProxyBridge = ProotDnsProxyBridge()

    /**
     * Write `etc/resolv.conf` under [rootfsDir] from the current DNS setting, returning
     * the servers used. Called on every guest launch as well as at install time, so
     * changing the setting takes effect without reinstalling the distro.
     */
    @JvmOverloads
    fun applyResolvConf(rootfsDir: File, distroId: String = activeDistroId): List<String> {
        val proxyActive = ProotRouting.resolveActiveProxyEndpoint(
            config = routingConfig(distroId),
            cacheDir = context.cacheDir,
            tunnelStarter = tunnelSocksStarter,
        ) != null
        return ProotDns.write(rootfsDir, context, dnsMode, dnsServers, proxyActive = proxyActive)
    }

    /**
     * Android system partitions exposed by [bindAndroidSystem]. `/apex` carries the
     * dynamic linker (`/system/bin/linker64` → `/apex/com.android.runtime/bin/linker64`)
     * and the runtime libs; the rest carry the binaries and their libraries. Only
     * those readable on this device are bound (proot errors on a missing source).
     *
     * The last entry is the linker's generated config, bound as a **file**. The
     * directory `/linkerconfig` cannot be bound: the app's SELinux domain can't stat
     * it, so proot refuses with `can't sanitize binding "/linkerconfig": Permission
     * denied` — but the file *inside* it reads fine, and binding that is enough.
     * Without it every Android binary run in the guest opens with "failed to find
     * generated linker configuration from /linkerconfig/ld.config.txt" (#384).
     *
     * Device-verified (OnePlus 13, Android 16): with the file bound the warning is
     * gone and getprop/toybox/`cmd package` behave exactly as before — the real
     * config changes nothing else, it just stops the linker complaining.
     */
    private val androidSystemPaths = listOf(
        "/system", "/vendor", "/apex", "/product", "/system_ext", "/odm",
        "/linkerconfig/ld.config.txt",
    )

    /**
     * proot bind args exposing Android's system partitions (#304 part 2), or an empty
     * array when the toggle is off. [longForm] selects `--bind=P` vs `-b P` to match
     * each launch path's arg style. Bound at the same path in the guest (guests have
     * no `/system` etc., so nothing is shadowed).
     */
    fun androidSystemBindArgs(longForm: Boolean): Array<String> {
        if (!bindAndroidSystem) return emptyArray()
        return androidSystemPaths
            .filter(::bindableFromAppDomain)
            .flatMap { if (longForm) listOf("--bind=$it") else listOf("-b", it) }
            .toTypedArray()
    }

    /**
     * True when proot can bind [path] from this app's SELinux domain.
     *
     * `exists()` stats the path, and that is NOT enough here: the app may not stat
     * `/linkerconfig/ld.config.txt` (stat is denied) even though it reads it perfectly
     * well, so an exists()-only filter drops the one bind that silences the linker
     * warning (#384). Accept a path that is either stat-able or readable.
     */
    private fun bindableFromAppDomain(path: String): Boolean =
        File(path).let { it.exists() || it.canRead() }

    // --- Per-distro custom bind mounts (#301) ---

    private val _customBindsRev = MutableStateFlow(0)

    /**
     * Bumped whenever any distro's custom binds change, so the Manage UI
     * (which reads [customBinds] imperatively, keyed by distro id) recomposes.
     */
    val customBindsRev: StateFlow<Int> = _customBindsRev.asStateFlow()

    /**
     * Extra user-defined bind mounts for [distroId] (#301) — absolute Android
     * paths exposed inside that distro's guest, in addition to the fixed
     * system binds. Read at every proot launch (interactive shell, desktop,
     * one-shot command) so a path the user adds is reachable everywhere the
     * distro runs. Empty by default.
     */
    fun customBinds(distroId: String): List<CustomBind> =
        (prefs.getString("$PREF_CUSTOM_BINDS_PREFIX$distroId", "") ?: "")
            .split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { CustomBind.parse(it) }

    /** Replace the custom binds for [distroId]. Persists immediately. */
    fun setCustomBinds(distroId: String, binds: List<CustomBind>) {
        val joined = binds
            .map { it.spec().trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
        prefs.edit().putString("$PREF_CUSTOM_BINDS_PREFIX$distroId", joined).apply()
        _customBindsRev.value++
    }

    // --- Per-distro network routing (#835) ---

    private val _routingRev = MutableStateFlow(0)

    /** Bumped whenever any distro's routing configuration changes. */
    val routingRev: StateFlow<Int> = _routingRev.asStateFlow()

    /**
     * Optional callback wired by `:app` (`HavenApp`) to acquire a saved Haven tunnel on
     * demand and return its localhost SOCKS5 port when a distro uses
     * [ProotRoutingMode.HAVEN_TUNNEL].
     */
    @Volatile
    var tunnelSocksStarter: ((String) -> Int?)? = null

    /** Read the network routing configuration for [distroId] (#835). */
    fun routingConfig(distroId: String): ProotRoutingConfig =
        ProotRoutingConfig.decode(prefs.getString("$PREF_ROUTING_PREFIX$distroId", null))

    /** Save [config] for [distroId] (or remove the key when equal to default). */
    fun setRoutingConfig(distroId: String, config: ProotRoutingConfig) {
        val editor = prefs.edit()
        if (config.isDefault) {
            editor.remove("$PREF_ROUTING_PREFIX$distroId")
        } else {
            editor.putString("$PREF_ROUTING_PREFIX$distroId", config.encode())
        }
        editor.apply()
        _routingRev.value++
    }

    /** Reset [distroId]'s routing configuration back to [ProotRoutingConfig.DEFAULT]. */
    fun clearRoutingConfig(distroId: String) {
        setRoutingConfig(distroId, ProotRoutingConfig.DEFAULT)
    }

    /**
     * Custom binds for [distroId] as proot short-form args (`-b spec …`).
     * Binds whose Android host path no longer exists are dropped (#760) —
     * passing them through only makes proot warn on every launch while the
     * mount silently no-ops. The drop is logged so a bind that quietly stopped
     * working is at least traceable; the Manage UI shows the stale ones.
     */
    fun customBindShortArgs(distroId: String): List<String> =
        validCustomBinds(distroId).flatMap { listOf("-b", it.spec()) }

    /**
     * Active Android user's primary shared storage path (e.g. `/storage/emulated/0`
     * on the primary profile, or `/storage/emulated/11` on Android user 11, #825).
     */
    fun userEmulatedStoragePath(): String =
        resolveUserEmulatedStoragePath(
            envExternalStoragePath = runCatching {
                android.os.Environment.getExternalStorageDirectory()?.absolutePath
            }.getOrNull(),
            filesDirPath = runCatching { context.filesDir.absolutePath }.getOrNull(),
            uid = runCatching { android.system.Os.getuid() }.getOrNull(),
        )

    /**
     * Shared-storage binds as proot short-form args (`-b spec …`), or empty when
     * the user has opted out ([shareStorageWithGuest], default on). Binds Android's
     * `/storage` plus a `/sdcard` alias (#256) pointing at the current Android
     * user's emulated storage (#825) so the guest reaches the user's files; needs
     * Haven's storage permission for content to actually show.
     *
     * Centralised here because EVERY proot launch path that should expose storage
     * must add the identical binds — the interactive shell had them but the desktop
     * launchers didn't, so files showed in the terminal but the desktop file
     * manager saw an empty `/sdcard` (#420).
     */
    fun storageBindShortArgs(): List<String> =
        buildStorageBindArgs(
            shareStorageWithGuest = shareStorageWithGuest,
            longForm = false,
            emulatedStoragePath = userEmulatedStoragePath(),
        )

    /** Shared-storage binds as proot long-form args (`--bind=spec`); see [storageBindShortArgs]. */
    fun storageBindLongArgs(): List<String> =
        buildStorageBindArgs(
            shareStorageWithGuest = shareStorageWithGuest,
            longForm = true,
            emulatedStoragePath = userEmulatedStoragePath(),
        )

    /** Custom binds for [distroId] as proot long-form args (`--bind=spec`); see [customBindShortArgs] for the #760 drop. */
    fun customBindLongArgs(distroId: String): List<String> =
        validCustomBinds(distroId).map { "--bind=${it.spec()}" }

    /**
     * [customBinds] minus the ones whose Android host path is gone (#760).
     * The dropped binds are logged once per launch so a mount that silently
     * stopped working (the usual cause: a path under Android's random
     * `/data/app/~~<random>/` install dir, which changes on every update) can
     * be found in logcat; the Manage UI surfaces them too.
     */
    private fun validCustomBinds(distroId: String): List<CustomBind> {
        val all = customBinds(distroId)
        val (keep, drop) = all.partition { bindHostPresent(it.host) }
        if (drop.isNotEmpty()) {
            Log.w(TAG, "dropping ${drop.size} custom bind(s) for $distroId whose host path is gone: " +
                drop.joinToString("; ") { it.spec() })
        }
        return keep
    }

    /**
     * Distros that are installed on this device — derived from the
     * filesystem rather than persisted state, so it's robust to
     * marker-file drift. A rootfs counts as installed only when it is
     * *complete* (see [isRootfsComplete]): a partial extract left by an
     * interrupted install does not qualify, so the picker offers it for
     * (re)install and [reconcileActiveDistro] won't fall back to it.
     */
    val installedDistros: List<Distro>
        get() = DistroCatalog.all.filter { isRootfsComplete(rootfsDirFor(it.id)) }

    /**
     * Catalog entries the user could install: arch-compatible, not
     * already installed. Used by the distro picker's
     * "+ Add another distro" affordance.
     */
    val availableDistros: List<Distro>
        get() {
            val arch = Arch.current() ?: return emptyList()
            val installed = installedDistros.map { it.id }.toSet()
            return DistroCatalog.all.filter { distro ->
                distro.id !in installed && distro.rootfsSources.containsKey(arch)
            }
        }

    /**
     * Foreign-arch catalog installs the picker can offer (#325 UX): a
     * (distro, arch) pair for every catalog rootfs of a NON-host arch whose
     * qemu-user loader is bundled in this build and which is not already
     * completely installed. Installed through the import path under
     * [foreignDistroId] — which auto-detects the arch and arms qemu at
     * launch — so this is discovery only, no new mechanism.
     *
     * Filters against [installedDistros] (complete rootfses with
     * [ROOTFS_READY_MARKER]) rather than `DistroCatalog.all` so a foreign
     * install whose post-extract hooks failed still appears in the picker
     * for retry instead of vanishing from both lists (#840).
     */
    val availableForeignDistros: List<Pair<Distro, Arch>>
        get() {
            val host = Arch.current() ?: return emptyList()
            val installed = installedDistros.map { it.id }.toSet()
            return availableForeignDistrosFor(host, installed, ::qemuLoaderAvailable)
        }

    internal fun availableForeignDistrosFor(
        host: Arch,
        installedIds: Set<String>,
        loaderAvailable: (Arch) -> Boolean,
    ): List<Pair<Distro, Arch>> =
        DistroCatalog.builtins.flatMap { distro ->
            distro.rootfsSources.keys
                .filter { it != host && loaderAvailable(it) }
                .filter { foreignDistroId(distro, it) !in installedIds }
                .map { distro to it }
        }

    /** Import id a foreign-arch catalog install registers under (e.g. "debian-x86_64"). */
    fun foreignDistroId(distro: Distro, arch: Arch): String = "${distro.id}-${arch.slug}"

    /**
     * Resolve the rootfs directory for a specific distro id.
     *
     * For the default Alpine distro, falls back to the legacy
     * `proot/rootfs/alpine/` path if [migrateLegacyAlpineDir] could
     * not perform the rename — keeps existing installs working
     * even when the migration is blocked.
     */
    fun rootfsDirFor(distroId: String): File {
        val expected = File(context.filesDir, "proot/rootfs/$distroId")
        if (distroId == DistroCatalog.DEFAULT_ID && !expected.exists()) {
            val legacy = File(context.filesDir, "proot/rootfs/alpine")
            if (legacy.exists()) return legacy
        }
        return expected
    }

    /** Rootfs directory for the active distro. */
    val activeRootfsDir: File
        get() = rootfsDirFor(activeDistroId)

    /**
     * The rootfs ABI of [distroId] when it is FOREIGN to the host — i.e. its
     * binaries need qemu-user translation — or null for a host-arch rootfs
     * (#325). Read from [ROOTFS_ARCH_MARKER]; an absent/blank/unknown marker,
     * or one that names the host arch, returns null so the qemu path stays off.
     */
    fun foreignRootfsArch(distroId: String): Arch? {
        val abi = runCatching {
            File(rootfsDirFor(distroId), ROOTFS_ARCH_MARKER).readText().trim()
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        val arch = Arch.entries.firstOrNull { it.abi == abi } ?: return null
        return arch.takeIf { it != Arch.current() }
    }

    /**
     * qemu-user loader jniLib basename for [arch]. Underscores, not qemu's
     * canonical `qemu-x86_64` hyphen, so the APK packager reliably extracts
     * the `lib<name>.so` to nativeLibraryDir (cf. `libproot_loader.so`).
     */
    private fun qemuLoaderName(arch: Arch): String = when (arch) {
        Arch.X86_64 -> "qemu_x86_64"
        Arch.AARCH64 -> "qemu_aarch64"
        Arch.ARM -> "qemu_arm"
    }

    /**
     * proot options that route foreign-arch execs through a bundled qemu-user
     * loader (#325). Empty unless [distroId] carries a foreign-arch marker AND
     * the matching loader is bundled at `nativeLibraryDir/lib<qemu-arch>.so`.
     *
     * `--qemu` takes an absolute HOST path — proot resolves it host-side
     * (cli/proot.c `handle_option_q`) and execs it in place of every foreign
     * ELF, so nativeLibraryDir (the one path our uid may exec from — app data
     * is `noexec`) is passed directly; no bind needed. `-q` also auto-binds
     * host `/` at `/host-rootfs` inside the guest, which qemu's own exec needs.
     */
    internal fun qemuUserArgs(distroId: String): List<String> {
        val arch = foreignRootfsArch(distroId) ?: return emptyList()
        val loader = qemuLoaderFile(arch)
        if (!loader.canExecute()) return emptyList()
        return listOf("--qemu=${loader.absolutePath}")
    }

    /**
     * Host directory where proot's link2symlink extension parks hard-link
     * payloads for [distroId] — guest-visible as `/.l2s`.
     *
     * Without it the payload lands next to the link *source*, so deleting
     * the source's directory (a temp dir, most famously Nix/libgit2's
     * tarball-cache flow, discussion #536) destroys data other referents
     * still need, leaving them dangling.
     *
     * Deliberately INSIDE the rootfs: chains must be reachable in both the
     * guest and host namespaces, and the dir is deleted with the distro.
     */
    fun l2sDirFor(distroId: String): File =
        File(rootfsDirFor(distroId), ".l2s").apply { mkdirs() }

    /**
     * The `PROOT_L2S_DIR` env value for [distroId]: the GUEST path of
     * [l2sDirFor] (which this ensures exists host-side). A guest path —
     * not the host path — because the extension writes it into chain
     * symlink *content*, and only guest-absolute content can be
     * dereferenced by proot's in-guest canonicalizer (device-verified:
     * host-absolute symlink targets fail every open() through a stub
     * with ENOENT on Android, while the extension's host-side walks
     * translate guest content back via translate_path).
     */
    fun l2sEnvValue(distroId: String): String {
        l2sDirFor(distroId)
        return "/.l2s"
    }

    private fun qemuLoaderFile(arch: Arch): File =
        File(context.applicationInfo.nativeLibraryDir, "lib${qemuLoaderName(arch)}.so")

    /** True when this build bundles an executable qemu-user loader for [arch]. */
    fun qemuLoaderAvailable(arch: Arch): Boolean = qemuLoaderFile(arch).canExecute()

    /**
     * Host dir for rasterized guest app icons. cacheDir is bound into the guest
     * at `/tmp` (see the proot `--bind` below), so a PNG written here by an
     * in-guest rasterizer is also readable app-side off disk. Used by
     * [GuestAppScanner] to turn SVG `.desktop` icons into decodable PNGs.
     */
    val iconCacheDir: File
        get() = File(context.cacheDir, "guest-app-icons")

    /**
     * Back-compat alias for [activeRootfsDir]. Kept for callers
     * that have not yet migrated to the distro-aware API.
     */
    @Deprecated(
        "Use activeRootfsDir or rootfsDirFor(distroId).",
        ReplaceWith("activeRootfsDir"),
    )
    internal val rootfsDir: File
        get() = activeRootfsDir

    val isRootfsInstalled: Boolean
        get() = isRootfsInstalledFor(activeDistroId)

    /**
     * Whether [distroId]'s rootfs is a *complete* install, independent of
     * the active distro — lets a LOCAL profile target a specific distro's
     * shell (`ConnectionProfile.prootDistroId`) without switching the
     * active one. Requires the [ROOTFS_READY_MARKER] (#262), so a rootfs
     * left half-extracted by an interrupted install reads as not-installed
     * and is re-run rather than treated as ready.
     */
    fun isRootfsInstalledFor(distroId: String): Boolean =
        isRootfsComplete(rootfsDirFor(distroId))

    val prootBinary: String?
        get() {
            val nativeDir = context.applicationInfo.nativeLibraryDir
            val proot = File(nativeDir, "libproot.so")
            return if (proot.canExecute()) proot.absolutePath else null
        }

    val chrootNgBinary: String?
        get() {
            val nativeDir = context.applicationInfo.nativeLibraryDir
            val bin = File(nativeDir, "libchrootng.so")
            return if (bin.canExecute()) bin.absolutePath else null
        }

    val isChrootNgAvailable: Boolean
        get() = chrootNgBinary != null

    val isReady: Boolean
        get() = prootBinary != null && isRootfsInstalled

    val hasAnyDesktopInstalled: Boolean
        get() = installedDesktops.isNotEmpty()

    fun isDesktopInstalled(de: DesktopEnvironment): Boolean =
        de in installedDesktops &&
            File(activeRootfsDir, de.verifyBinary).exists() &&
            // Self-heal a marked-but-broken desktop (#254): if the marker
            // says installed and verifyBinary exists but a start-command
            // component is missing (a half-completed install), report NOT
            // installed so setupDesktop re-runs the package step and the
            // post-install gate then either repairs it or fails clearly,
            // rather than launching a desktop that renders a blank screen.
            missingDesktopBinaries(activeRootfsDir, de.extraBinaries).isEmpty()

    /** Compat alias — true if any DE is installed. */
    val isDesktopInstalled: Boolean
        get() = hasAnyDesktopInstalled

    /**
     * Legacy desktop-environment enum. Each entry exposes a
     * stable [id] and a parallel [spec] in [DesktopCatalog] — new
     * internals route through the spec (see DesktopManager); UI
     * call-sites still consume the enum until Phase 2 introduces a
     * distro picker.
     */
    enum class DesktopEnvironment(
        val id: String,
        val label: String,
        val packages: String,
        val verifyBinary: String,
        val startCommands: String,
        val sizeEstimate: String,
        /**
         * Binaries beyond [verifyBinary] that this DE's [startCommands]
         * launch and so must exist for it to actually render (#254).
         * Rootfs-relative paths. Checked by the post-install gate so a
         * half-installed desktop fails loudly instead of "installing"
         * and then showing a blank screen. Left empty for DEs whose
         * single [verifyBinary] is a sufficient liveness proxy (e.g. the
         * nested-Wayland compositors, whose render path is shim/wayvnc-
         * dependent rather than a fixed binary set).
         */
        val extraBinaries: List<String> = emptyList(),
        val isWayland: Boolean = false,
        val isNative: Boolean = false,
        /** Hidden DEs are not shown in the Desktop Manager UI. */
        val hidden: Boolean = false,
    ) {
        OPENBOX(
            id = "openbox",
            label = "Openbox (VNC)",
            packages = "tigervnc openbox xterm xsetroot font-noto",
            verifyBinary = "usr/bin/openbox",
            startCommands = "xsetroot -solid '#2e3440'; openbox & xterm &",
            sizeEstimate = "~10MB",
            extraBinaries = listOf("usr/bin/xterm", "usr/bin/xsetroot"),
        ),
        XFCE4(
            id = "xfce4",
            label = "Xfce4 (VNC)",
            packages = "tigervnc xfce4 xfce4-terminal dbus-x11 font-noto",
            verifyBinary = "usr/bin/startxfce4",
            startCommands = "xfwm4 & xfce4-panel & xfdesktop &",
            sizeEstimate = "~100MB",
            extraBinaries = listOf("usr/bin/xfwm4", "usr/bin/xfce4-panel", "usr/bin/xfdesktop"),
        ),
        // User-defined X11 session (#361): startCommands stays empty here —
        // DesktopManager substitutes UserPreferencesRepository.customDesktopCommand
        // at launch. Packages are only the X server + dbus glue + xterm; the
        // user installs their own WM/DE in the distro.
        CUSTOM_X11(
            id = "custom-x11",
            label = "Custom command (X11)",
            packages = "tigervnc dbus-x11 xterm font-noto",
            verifyBinary = "usr/bin/xterm",
            startCommands = "",
            sizeEstimate = "~15MB",
        ),
        WAYLAND_NATIVE(
            id = "labwc-native",
            label = "Native Wayland",
            packages = "foot font-noto font-awesome adwaita-icon-theme " +
                "xkeyboard-config xwayland mesa-dri-gallium mesa-gbm mesa-gl " +
                "waybar fuzzel xfce4-terminal thunar mousepad htop dbus-x11",
            verifyBinary = "usr/bin/foot",
            startCommands = "",
            sizeEstimate = "~80MB",
            isWayland = true,
            isNative = true,
        ),
        // Native X11 (#268): same JNI labwc bridge + GPU + Xwayland as
        // WAYLAND_NATIVE, but DesktopManager.startNativeCompositor autostarts
        // an X terminal so the user lands in an X11 session — X apps reach the
        // native surface with no VNC. isNative/isWayland match labwc-native so
        // it routes through startNativeCompositor + the DesktopTab.Wayland viewer.
        X11_NATIVE(
            id = "x11-native",
            label = "Native X11 (GPU)",
            packages = "xterm xwayland mesa-dri-gallium mesa-gl mesa-demos " +
                "xkeyboard-config font-noto",
            verifyBinary = "usr/bin/xterm",
            startCommands = "",
            sizeEstimate = "~45MB",
            isWayland = true,
            isNative = true,
        ),

        // Phase 4 nested wlroots compositors — run inside the rootfs on
        // wlroots' headless backend and surface via wayvnc on the same
        // VNC port a Xvnc desktop would. `isWayland = true` so callers
        // that route around the X11 startup script (e.g. setupDesktop's
        // xstartup writer) treat them like the labwc native path. Unlike
        // labwc, these are NOT `isNative` — they live entirely inside
        // the rootfs with no JNI bridge.
        //
        // [packages] mirrors the APK list for backwards-compat with
        // call-sites that still consult the legacy string; the
        // authoritative per-family lists live on the parallel
        // [DesktopEnvironmentSpec.packagesPerFamily].
        SWAY(
            id = "sway",
            label = "Sway (nested Wayland)",
            packages = "sway wayvnc foot xkeyboard-config font-noto",
            verifyBinary = "usr/bin/sway",
            startCommands = "",
            sizeEstimate = "~60MB",
            extraBinaries = listOf("usr/bin/swaybg", "usr/bin/wayvnc", "usr/bin/foot"),
            isWayland = true,
        ),
        HYPRLAND(
            id = "hyprland",
            label = "Hyprland (nested Wayland)",
            packages = "hyprland wayvnc foot xkeyboard-config font-noto",
            verifyBinary = "usr/bin/Hyprland",
            startCommands = "",
            sizeEstimate = "~90MB",
            isWayland = true,
        ),
        NIRI(
            id = "niri",
            label = "Niri (nested Wayland, scrolling tile)",
            packages = "niri wayvnc foot noto-fonts",
            verifyBinary = "usr/bin/niri",
            startCommands = "",
            sizeEstimate = "~70MB",
            isWayland = true,
        ),
        // Cage single-app kiosk — de-risk scaffold for the "app windows"
        // feature. Same nested-Wayland launch path; pins the app to foot
        // for now (compositorCmd = "cage -- foot" in DesktopCatalog.CAGE).
        CAGE(
            id = "cage",
            label = "Cage (single-app kiosk)",
            packages = "cage wayvnc foot noto-fonts",
            verifyBinary = "usr/bin/cage",
            startCommands = "",
            sizeEstimate = "~30MB",
            isWayland = true,
        );

        /**
         * Look up the parallel [DesktopEnvironmentSpec] in
         * [DesktopCatalog]. Each enum [id] is guaranteed to
         * resolve — the catalog is the source of truth.
         */
        val spec: DesktopEnvironmentSpec
            get() = DesktopCatalog.lookup(id)
                ?: error("No spec registered for DE id=$id")
    }

    enum class DesktopAddon(
        val label: String,
        val description: String,
        val packages: String,
        val sizeEstimate: String,
    ) {
        PANEL(
            label = "Panel",
            description = "Taskbar with clock and app launcher",
            packages = "waybar fuzzel dbus font-awesome font-noto adwaita-icon-theme",
            sizeEstimate = "~40MB",
        ),
        FILE_MANAGER(
            label = "File Manager",
            description = "Graphical file browser",
            packages = "thunar",
            sizeEstimate = "~10MB",
        ),
        APPS(
            label = "Desktop Apps",
            description = "Text editor, image viewer, media player",
            packages = "mousepad imv mpv",
            sizeEstimate = "~15MB",
        ),
        STARTER_PACK(
            label = "Starter Pack",
            description = "Panel + file manager + editor + terminal + browser + calculator",
            packages = "waybar fuzzel dbus thunar mousepad foot firefox gnome-calculator imv font-noto-emoji adwaita-icon-theme font-awesome",
            sizeEstimate = "~120MB",
        ),
    }

    /** Which add-ons are installed (persisted as a file in the rootfs). */
    val installedAddons: Set<DesktopAddon>
        get() {
            val marker = File(activeRootfsDir, "root/.haven-addons")
            if (!marker.exists()) return emptySet()
            return try {
                marker.readText().trim().lines().mapNotNull { line ->
                    try { DesktopAddon.valueOf(line) } catch (_: Exception) { null }
                }.toSet()
            } catch (_: Exception) { emptySet() }
        }

    /** Stored VNC password for desktop viewer (encrypted at rest via Tink/Android Keystore). */
    var storedVncPassword: String?
        get() {
            val file = File(activeRootfsDir, "root/.haven-vnc-password")
            if (!file.exists()) return null
            val stored = file.readText().trim().ifEmpty { return null }
            return try {
                CredentialEncryption.decrypt(context, stored)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to decrypt VNC password, treating as legacy plaintext", e)
                stored
            }
        }
        set(value) {
            val file = File(activeRootfsDir, "root/.haven-vnc-password")
            if (value != null) {
                file.writeText(CredentialEncryption.encrypt(context, value))
            } else {
                file.delete()
            }
        }

    /** All installed DEs on the active distro — verifyBinary on filesystem. */
    val installedDesktops: Set<DesktopEnvironment>
        get() = installedDesktopsFor(activeDistroId)

    /**
     * Installed DEs for a *specific* distro, detected from that distro's
     * own rootfs rather than the active one. Lets callers report which
     * desktops are installed on every distro without switching the active
     * distro first. Returns empty if the distro's rootfs isn't present.
     */
    fun installedDesktopsFor(distroId: String): Set<DesktopEnvironment> {
        val rootfs = rootfsDirFor(distroId)
        val hasShell = java.nio.file.Files.exists(
            File(rootfs, "bin/sh").toPath(),
            java.nio.file.LinkOption.NOFOLLOW_LINKS,
        ) || java.nio.file.Files.exists(
            File(rootfs, "usr/bin/sh").toPath(),
            java.nio.file.LinkOption.NOFOLLOW_LINKS,
        )
        if (!hasShell) {
            return emptySet()
        }
        return installedDesktopsInRootfs(rootfs)
    }

    /** Compat alias — returns the first installed DE. */
    val installedDesktop: DesktopEnvironment?
        get() = installedDesktops.firstOrNull()

    /**
     * Which phase of the DE install pipeline the state belongs to.
     * Used by [DesktopSetupState.Error] to attribute failures so the
     * UI can distinguish "package install failed" (mirror flake,
     * xbps nested-chroot INSTALL script) from "VNC config failed"
     * (xstartup write, vncpasswd) from "marker file failed".
     */
    enum class DePhase {
        Packages,
        VncConfig,
        Marker,
    }

    sealed class DesktopSetupState {
        data object Idle : DesktopSetupState()
        /**
         * [de] is the desktop this work belongs to, or null when it belongs to
         * none of them (add-on installs). Without it the Manage screen could
         * only ask "is *something* installing", so starting one desktop
         * replaced every other desktop's controls with a spinner — they all
         * looked like they had been started too (#502).
         */
        data class Installing(
            val step: String,
            val de: DesktopEnvironment? = null,
            val progress: Float? = null,
        ) : DesktopSetupState()
        data object Complete : DesktopSetupState()
        /**
         * Failure attributed to a specific [DePhase]. [logTail] is
         * the last ~1500 chars of the failing command's output. The
         * UI renders [phase] as a chip and [logTail] in a scroll
         * box, so the user/maintainer can see which layer failed
         * without reading source.
         */
        data class Error(
            val phase: DePhase,
            val message: String,
            val logTail: String = "",
        ) : DesktopSetupState()
    }

    private val _desktopState = MutableStateFlow<DesktopSetupState>(DesktopSetupState.Idle)
    val desktopState: StateFlow<DesktopSetupState> = _desktopState.asStateFlow()

    private val initScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Distro id of the most recent failed [installRootfs] or [importRootfs]
     * attempt (#840), so [retry] targets the failed distro even when the UI
     * reverted [activeDistroId] back to an already-ready fallback distro.
     */
    @Volatile
    private var lastFailedDistroId: String? = null

    private val installJobLock = Any()
    @Volatile
    private var activeInstallJob: Job? = null

    /**
     * Run a long-lived distro install/import/retry on [ProotManager]'s
     * singleton scope so navigating away from DesktopManagerScreen mid-install
     * (e.g. during a multi-minute QEMU `pacman -Syu`) does not cancel it (#840).
     *
     * Single-flight: double-tapping Download previously launched two concurrent
     * coroutines writing and renaming the same `<slug>-import.tar.part` file,
     * causing the second attempt to fail with a missing `.part` error (#840).
     */
    fun launchInstall(block: suspend () -> Unit): Job {
        val jobToStart: Job
        synchronized(installJobLock) {
            val existing = activeInstallJob
            if (existing != null && existing.isActive) {
                Log.d(TAG, "launchInstall: ignoring duplicate request while an install is active")
                return existing
            }
            lateinit var job: Job
            job = initScope.launch(start = CoroutineStart.LAZY) {
                try {
                    block()
                } finally {
                    synchronized(installJobLock) {
                        if (activeInstallJob === job) {
                            activeInstallJob = null
                        }
                    }
                }
            }
            activeInstallJob = job
            jobToStart = job
        }
        jobToStart.start()
        return jobToStart
    }

    // Register imported distros (#284) FIRST: reconcileActiveDistro and the
    // ready check below resolve the active distro through DistroCatalog, so a
    // custom distro that was active must be known before they run. Offloaded
    // onto Dispatchers.IO so cold-start injection never blocks on filesystem
    // directory scans, marker backfill, or cacheDir writes.
    internal val startupInitJob: Job = initScope.launch {
        loadCustomDistros()
        migrateLegacyAlpineDir()
        backfillInstallMarkers()
        val preReconcileActiveId = _activeDistroId.value
        val interrupted = findInterruptedInstallDistro(preReconcileActiveId)
        if (interrupted != null && installedDistros.isEmpty()) {
            // Keep the interrupted distro selected when no completed distro
            // exists yet, so Desktop Manager shows e.g. "Arch Linux (x86_64)"
            // with a resumable Retry banner instead of silently reverting to
            // "Alpine Linux 3.21 · install distro first" (#840).
            if (_activeDistroId.value != interrupted.id) {
                prefs.edit().putString(PREF_ACTIVE_DISTRO_ID, interrupted.id).apply()
                _activeDistroId.value = interrupted.id
            }
        } else {
            reconcileActiveDistro()
        }
        writeDeviceModelInfo()
        if (interrupted != null) {
            lastFailedDistroId = interrupted.id
            val phase = if (rootfsFilesPresent(rootfsDirFor(interrupted.id))) {
                Phase.BootstrapHook
            } else {
                Phase.RootfsExtract
            }
            _state.value = SetupState.Error(
                phase = phase,
                message = "Setup of ${interrupted.label} was interrupted before completion. " +
                    "Tap Retry to resume.",
                logTail = "",
            )
        } else {
            _state.value = if (isReady) SetupState.Ready else SetupState.NotInstalled
        }
        bumpCatalogRev()
    }

    private fun findInterruptedInstallDistro(preferredId: String): Distro? {
        val backfilled = prefs.getBoolean(PREF_MARKERS_BACKFILLED, false)
        fun isInterrupted(distro: Distro): Boolean {
            val dir = rootfsDirFor(distro.id)
            if (!dir.isDirectory || File(dir, ROOTFS_READY_MARKER).exists()) return false
            return File(dir, ROOTFS_INSTALLING_MARKER).exists() ||
                (backfilled && rootfsFilesPresent(dir))
        }
        DistroCatalog.lookup(preferredId)?.takeIf(::isInterrupted)?.let { return it }
        return DistroCatalog.all.firstOrNull(::isInterrupted)
    }

    /**
     * Seed `/tmp/sysinfo/model` with this device's model so neofetch/fastfetch
     * show a real "Host:" line instead of blank (#304). Every proot launch path
     * binds cacheDir→/tmp, so writing it once here surfaces it in every guest,
     * every distro. neofetch reads /tmp/sysinfo/model as its final get_model
     * fallback — under proot on Android the DMI and devicetree branches it tries
     * first are empty (no DMI) or SELinux-unreadable (devicetree), so this is the
     * branch that actually fires. Best-effort; a failure just leaves Host blank.
     */
    private fun writeDeviceModelInfo() {
        try {
            val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
            val model = Build.MODEL?.trim().orEmpty()
            if (model.isEmpty()) return
            val host = if (manufacturer.isEmpty() || model.startsWith(manufacturer, ignoreCase = true)) {
                model
            } else {
                "$manufacturer $model"
            }
            val dir = File(context.cacheDir, "sysinfo").apply { mkdirs() }
            File(dir, "model").writeText("$host\n")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to write device model info: ${e.message}")
        }
    }

    /**
     * proot bind spec that surfaces the seeded device model at the devicetree
     * path fastfetch reads for its "Host:" line (`/sys/firmware/devicetree/base/model`)
     * — or null if [writeDeviceModelInfo] didn't produce the file. neofetch already
     * gets the model from `/tmp/sysinfo/model` directly; this extends coverage to
     * fastfetch, which reads DMI/devicetree only. proot overlays our host file onto
     * the (SELinux-unreadable) real node exactly like the `/proc/.loadavg` binds, so
     * the real node's permissions don't matter. Bind AFTER `/sys` so it shadows it.
     */
    fun deviceModelDevicetreeBind(): String? {
        val f = File(context.cacheDir, "sysinfo/model")
        return if (f.exists()) "${f.absolutePath}:/sys/firmware/devicetree/base/model" else null
    }

    /**
     * Static guest CLI helper (`libhaven-shizuku.so`) compiled from
     * `haven_shizuku.c` (#837), or null when native libs are absent (e.g. JVM
     * unit tests).
     */
    val shizukuGuestBinary: String?
        get() {
            val libDir = context.applicationInfo?.nativeLibraryDir ?: return null
            val f = File(libDir, "libhaven-shizuku.so")
            return if (f.isFile && f.canExecute()) f.absolutePath else null
        }

    /**
     * PRoot bind arguments mounting `libhaven-shizuku.so` at
     * `/usr/local/bin/shizuku` and `/usr/local/bin/rish` inside [rootfsDir] and
     * ensuring [ShizukuBridgeServer] is listening at `/tmp/.haven-shizuku.sock`
     * (#837).
     */
    fun shizukuGuestBindArgs(rootfsDir: File, longForm: Boolean = false): Array<String> {
        val helper = shizukuGuestBinary ?: return emptyArray()
        shizukuBridgeServer?.ensureStarted()
        runCatching {
            val binDir = File(rootfsDir, "usr/local/bin")
            binDir.mkdirs()
            for (name in listOf("shizuku", "rish")) {
                val placeholder = File(binDir, name)
                if (!placeholder.exists()) {
                    placeholder.createNewFile()
                    applyPosixMode(placeholder, 0b111_101_101)
                }
            }
        }
        val specs = listOf(
            "$helper:/usr/local/bin/shizuku",
            "$helper:/usr/local/bin/rish",
        )
        return if (longForm) {
            specs.map { "--bind=$it" }.toTypedArray()
        } else {
            specs.flatMap { listOf("-b", it) }.toTypedArray()
        }
    }

    /**
     * Static guest CLI helper (`libhaven-oci.so`) compiled from `haven_oci.c` (#863),
     * or null when native libs are absent (e.g. JVM unit tests).
     */
    val ociGuestBinary: String?
        get() {
            val libDir = context.applicationInfo?.nativeLibraryDir ?: return null
            val f = File(libDir, "libhaven-oci.so")
            return if (f.isFile && f.canExecute()) f.absolutePath else null
        }

    /**
     * PRoot / `chroot-ng` bind arguments mounting `libhaven-oci.so` at
     * `/usr/local/bin/haven-docker` (and `/usr/local/bin/docker` + `/usr/local/bin/docker-compose`
     * unless a non-empty user script already occupies that path) inside [rootfsDir],
     * while ensuring [OciBridgeServer] is listening at `/tmp/.haven-oci.sock` (#863).
     */
    fun ociGuestBindArgs(rootfsDir: File, longForm: Boolean = false): Array<String> {
        val helper = ociGuestBinary ?: return emptyArray()
        ociBridgeServer.ensureStarted()
        val bindTargets = ArrayList<String>(3)
        runCatching {
            val binDir = File(rootfsDir, "usr/local/bin")
            binDir.mkdirs()
            for (name in listOf("haven-docker", "docker", "docker-compose")) {
                val target = File(binDir, name)
                if (name != "haven-docker" && target.isFile && target.length() > 0L) {
                    // Respect a user-installed wrapper/script in /usr/local/bin.
                    continue
                }
                if (!target.exists()) {
                    target.createNewFile()
                    applyPosixMode(target, 0b111_101_101)
                }
                bindTargets.add("/usr/local/bin/$name")
            }
        }
        if (bindTargets.isEmpty()) return emptyArray()
        val specs = bindTargets.map { "$helper:$it" }
        return if (longForm) {
            specs.map { "--bind=$it" }.toTypedArray()
        } else {
            specs.flatMap { listOf("-b", it) }.toTypedArray()
        }
    }

    // --- User-imported distros (#284) ---

    /**
     * Load persisted custom distros and register them with [DistroCatalog]
     * so every `lookup`/`all` caller sees them. Tolerant of a malformed
     * entry (skips it) rather than failing the whole manager init.
     */
    private fun loadCustomDistros() {
        val raw = prefs.getString(PREF_CUSTOM_DISTROS, null)
        val parsed = if (raw != null) {
            runCatching {
                val arr = org.json.JSONArray(raw)
                (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    val id = o.optString("id").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    val family = runCatching { PackageFamily.valueOf(o.optString("family")) }.getOrNull()
                        ?: return@mapNotNull null
                    DistroCatalog.customDistro(
                        id = id,
                        label = o.optString("label", id),
                        family = family,
                        sizeMb = o.optInt("sizeMb", 0),
                    )
                }
            }.getOrElse {
                Log.w(TAG, "Failed to parse custom distros: ${it.message}")
                emptyList()
            }
        } else {
            emptyList()
        }
        val knownIds = parsed.map { it.id }.toHashSet()
        // Reconstruct any foreign-arch catalog rootfs directory (`<builtin>-<arch>`,
        // e.g. `archlinux-x86_64`) found on disk even if the process was killed
        // before `persistCustomDistros` ran (#840).
        val discoveredForeign = File(context.filesDir, "proot/rootfs").listFiles()
            ?.filter { dir ->
                dir.isDirectory && dir.name !in knownIds && (
                    rootfsFilesPresent(dir) ||
                        File(dir, ROOTFS_INSTALLING_MARKER).exists() ||
                        File(dir, ROOTFS_READY_MARKER).exists()
                    )
            }
            ?.mapNotNull { dir ->
                val (parent, arch) = DistroCatalog.foreignCatalogSpec(dir.name) ?: return@mapNotNull null
                DistroCatalog.customDistro(
                    id = dir.name,
                    label = "${parent.label} (${arch.slug})",
                    family = parent.family,
                    sizeMb = parent.sizeEstimateMb,
                )
            }
            .orEmpty()
        val combined = parsed + discoveredForeign
        DistroCatalog.registerCustomDistros(combined)
        if (combined.isNotEmpty()) Log.d(TAG, "Registered ${combined.size} custom distro(s): ${combined.map { it.id }}")
    }

    /** Persist the current custom-distro set and re-register it. */
    private fun persistCustomDistros(distros: List<Distro>) {
        val arr = org.json.JSONArray()
        for (d in distros) {
            arr.put(
                org.json.JSONObject().apply {
                    put("id", d.id)
                    put("label", d.label)
                    put("family", d.family.name)
                    put("sizeMb", d.sizeEstimateMb)
                },
            )
        }
        prefs.edit().putString(PREF_CUSTOM_DISTROS, arr.toString()).apply()
        DistroCatalog.registerCustomDistros(distros)
        bumpCatalogRev()
    }

    /** Custom (user-imported) distros currently registered. */
    private val customDistros: List<Distro>
        get() = DistroCatalog.all.filter { !DistroCatalog.isBuiltin(it.id) }

    /**
     * Import an already-built rootfs tarball as a new distro (#284) — the
     * "bring your own rootfs" path. [source] is an http(s) URL or a local
     * file path. The tarball is extracted to `proot/rootfs/<id>` in **raw
     * mode** (no baseline packages, no distro hooks): the rootfs is used
     * exactly as shipped. [family] still routes PackageOps so later package
     * installs work.
     *
     * Drives the same [_state] progress (Downloading → Extracting → Ready /
     * Error) as [installRootfs], so the existing Manage UI and
     * `inspect_proot.osSetupState` MCP polling cover imports unchanged.
     *
     * [expectedSha256] is optional — verified when given (the user can pin
     * a published checksum), skipped otherwise (it's the user's own rootfs).
     * [stripComponents] defaults to auto: extract is retried with strip=1 if
     * the tarball turns out to wrap its files in a single top-level dir
     * (the proot-distro convention).
     */
    suspend fun importRootfs(
        id: String,
        label: String,
        family: PackageFamily,
        source: String,
        format: RootfsFormat,
        stripComponents: Int = 0,
        expectedSha256: String? = null,
    ) {
        val slug = id.trim()
        require(slug.matches(Regex("[a-z0-9][a-z0-9._-]*"))) {
            "Distro id must be a slug (lowercase letters, digits, ., _, -): got '$id'"
        }

        val installStartedAt = System.currentTimeMillis()
        var currentPhase: Phase = Phase.RootfsDownload
        val targetDir = File(context.filesDir, "proot/rootfs/$slug")
        val foreignSpec = DistroCatalog.foreignCatalogSpec(slug)
        try {
            // #840: When retrying an incomplete catalog foreign-arch install
            // (e.g. `archlinux-x86_64` whose post-extract `pacman -Syu` hook
            // failed mid-way), reuse the already-extracted rootfs in place
            // instead of re-downloading the tarball and wiping `/var/cache`
            // or user files inside the rootfs.
            if (expectedSha256 != null && foreignSpec != null && canResumeExtractedRootfs(targetDir, foreignSpec.second)) {
                Log.i(TAG, "[import $slug] resuming post-extract setup on existing incomplete rootfs")
                withContext(Dispatchers.IO) {
                    runCatching { File(targetDir, ROOTFS_INSTALLING_MARKER).writeText("installing\n") }
                    applyResolvConf(targetDir)
                    seedRootHome(targetDir)
                    runCatching { File(targetDir, ROOTFS_ARCH_MARKER).writeText("${foreignSpec.second.abi}\n") }
                }
                val sizeMb = runCatching { (folderSize(targetDir) / (1024 * 1024)).toInt() }.getOrDefault(0)
                val distro = DistroCatalog.customDistro(slug, label.ifBlank { slug }, family, sizeMb).also { custom ->
                    persistCustomDistros((customDistros.filter { it.id != slug }) + custom)
                }
                setActiveDistroId(slug)
                installLogRepository.logEvent(
                    distroId = slug,
                    phase = "RootfsExtract",
                    exit = 0,
                    ok = true,
                    message = "Reusing existing extracted rootfs at ${targetDir.absolutePath}",
                )
                if (!runPostExtractSetup(distro, installStartedAt)) return
                return
            }

            // Register foreign-arch catalog distros before downloading so the
            // Desktop Manager header and foreground notification show e.g.
            // "Arch Linux (x86_64)" instead of the previous/default distro
            // (Alpine) during the download (#840). `installedDistros` still
            // requires ROOTFS_READY_MARKER, so this does not mark it installed.
            if (foreignSpec != null) {
                val pending = DistroCatalog.customDistro(
                    slug,
                    label.ifBlank { slug },
                    family,
                    foreignSpec.first.sizeEstimateMb,
                )
                persistCustomDistros((customDistros.filter { it.id != slug }) + pending)
                setActiveDistroId(slug)
            }

            _state.value = SetupState.Downloading(0)
            installLogRepository.logEvent(distroId = slug, phase = "RootfsDownload", message = "Import: $source")

            // Obtain the tarball: download a URL, or use a local file as-is.
            // See [ImportSource] for why file:// and content:// are handled
            // rather than falling through to File(source) (#560).
            val tarball: File
            val resolved = ImportSource.of(source)
            if (resolved is ImportSource.Unsupported) {
                throw IllegalArgumentException(resolved.reason)
            }
            val isUrl = resolved is ImportSource.Remote
            var reusedVerifiedCache = false
            if (isUrl) {
                tarball = File(context.cacheDir, "$slug-import.tar")
                reusedVerifiedCache = withContext(Dispatchers.IO) { isCachedTarballValid(tarball, expectedSha256) }
                if (!reusedVerifiedCache) {
                    withContext(Dispatchers.IO) {
                        try {
                            downloadViaPlatform(source, tarball) { pct -> _state.value = SetupState.Downloading(pct) }
                        } catch (e: java.io.IOException) {
                            // A user-typed http:// mirror (e.g. a self-hosted LAN
                            // rootfs server) is blocked by Haven's app-wide
                            // cleartext policy (#284) — the declarative
                            // network-security-config can only allowlist literal
                            // domains, not arbitrary private-network IPs. This
                            // ONE explicit, user-typed URL is the informed
                            // consent; fall back to a raw-socket GET, which isn't
                            // intercepted by the platform's cleartext check
                            // (that check lives in HttpURLConnection/OkHttp, not
                            // java.net.Socket). Never used for https:// — those
                            // don't hit this exception.
                            if (source.startsWith("http://") && e.message?.contains("Cleartext", ignoreCase = true) == true) {
                                Log.i(TAG, "[import $slug] cleartext blocked by platform policy, retrying via raw socket")
                                downloadCleartextFallback(source, tarball) { pct -> _state.value = SetupState.Downloading(pct) }
                            } else {
                                throw e
                            }
                        }
                    }
                } else {
                    Log.i(TAG, "[import $slug] reusing sha256-verified cached tarball (${tarball.length()} bytes)")
                }
            } else {
                val path = (resolved as ImportSource.LocalFile).path
                tarball = File(path)
                if (!tarball.isFile) throw IllegalArgumentException("Local rootfs not found: $path")
            }

                if (expectedSha256 != null && !reusedVerifiedCache) {
                    withContext(Dispatchers.IO) {
                        val actual = fileSha256Hex(tarball)
                        if (!actual.equals(expectedSha256.trim(), ignoreCase = true)) {
                            if (isUrl) {
                                tarball.delete()
                                File(tarball.parentFile, "${tarball.name}.part").delete()
                            }
                            throw SecurityException("Rootfs checksum mismatch — expected $expectedSha256 but got $actual.")
                        }
                    }
                }

            currentPhase = Phase.RootfsExtract
            _state.value = SetupState.Extracting
            withContext(Dispatchers.IO) {
                if (targetDir.exists()) {
                    forceDeleteRecursively(targetDir)
                }
                targetDir.mkdirs()
                runCatching { File(targetDir, ROOTFS_INSTALLING_MARKER).writeText("installing\n") }
                // Try the requested strip first; on a bin/sh-not-found failure
                // with strip=0, retry with strip=1 (proot-distro tarballs wrap
                // the rootfs in a single top-level dir). Saves the user from
                // having to know their tarball's layout.
                try {
                    extractTarball(tarball, targetDir, RootfsSource(url = "", sha256 = "", format = format, stripComponents = stripComponents))
                } catch (e: RuntimeException) {
                    if (stripComponents == 0 && (e.message?.contains("bin/sh not found") == true)) {
                        Log.d(TAG, "[import $slug] strip=0 had no bin/sh — retrying with strip=1")
                        forceDeleteRecursively(targetDir)
                        targetDir.mkdirs()
                        runCatching { File(targetDir, ROOTFS_INSTALLING_MARKER).writeText("installing\n") }
                        extractTarball(tarball, targetDir, RootfsSource(url = "", sha256 = "", format = format, stripComponents = 1))
                    } else {
                        throw e
                    }
                }

                applyResolvConf(targetDir)
                seedRootHome(targetDir)

                // #325: record the rootfs ELF arch so a foreign-arch import
                // launches through the bundled qemu-user loader. Best-effort:
                // no marker (or a host-arch value) keeps the qemu path inert.
                detectRootfsArch(targetDir)?.let { arch ->
                    runCatching { File(targetDir, ROOTFS_ARCH_MARKER).writeText("${arch.abi}\n") }
                    if (arch != Arch.current()) {
                        Log.i(TAG, "[import $slug] foreign-arch rootfs (${arch.abi}) — will run under qemu-user")
                        installLogRepository.logEvent(
                            distroId = slug, phase = "RootfsExtract",
                            message = "Foreign-arch rootfs (${arch.abi}): runs under qemu-user emulation",
                        )
                    }
                }
            }

            // Register the distro in customDistros (unless restoring into a
            // built-in catalog id, #793) and switch activeDistroId so any
            // post-extract hooks + baseline package install (for pinned
            // foreign-arch catalog distros like `archlinux-x86_64`, #718)
            // execute against the newly extracted rootfs before
            // ROOTFS_READY_MARKER is written. Raw user-imported tarballs complete
            // immediately without running package managers.
            val sizeMb = runCatching { (folderSize(targetDir) / (1024 * 1024)).toInt() }.getOrDefault(0)
            val isBuiltin = DistroCatalog.isBuiltin(slug)
            val distro = if (isBuiltin) {
                DistroCatalog.lookup(slug)!!
            } else {
                DistroCatalog.customDistro(slug, label.ifBlank { slug }, family, sizeMb).also { custom ->
                    persistCustomDistros((customDistros.filter { it.id != slug }) + custom)
                }
            }
            setActiveDistroId(slug)

            if (!isBuiltin && expectedSha256 != null && (distro.postExtractHooks.isNotEmpty() || distro.baselinePackages.isNotEmpty())) {
                installLogRepository.logEvent(
                    distroId = slug,
                    phase = "RootfsExtract",
                    exit = 0,
                    ok = true,
                    message = "Extracted to ${targetDir.absolutePath}",
                )
                if (!runPostExtractSetup(distro, installStartedAt)) return
                return
            }

            runCatching { File(targetDir, ROOTFS_READY_MARKER).writeText("ready\n") }
                .onFailure { Log.w(TAG, "import marker write failed for $slug: ${it.message}") }
            runCatching { File(targetDir, ROOTFS_INSTALLING_MARKER).delete() }
            cleanupCachedRootfsArchives(slug)

            lastFailedDistroId = null
            _state.value = SetupState.Ready
            bumpCatalogRev()
            installLogRepository.logEvent(
                distroId = slug, phase = "Ready", exit = 0, ok = true,
                message = "Imported rootfs ($sizeMb MB, ${System.currentTimeMillis() - installStartedAt}ms)",
            )
            Log.d(TAG, "[import $slug] complete ($sizeMb MB)")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            lastFailedDistroId = slug
            Log.e(TAG, "[import $currentPhase] failed", e)
            installLogRepository.logEvent(distroId = slug, phase = currentPhase.name, ok = false, message = e.message ?: "Import failed")
            _state.value = SetupState.Error(phase = currentPhase, message = e.message ?: "Import failed", logTail = "")
        }
    }

    /** Read persisted OCI image metadata for [distroId], if it was pulled from an OCI/Docker registry (#863). */
    fun readOciMetadata(distroId: String): OciImageMetadata? {
        val metaFile = File(rootfsDirFor(distroId), ROOTFS_OCI_METADATA_FILE)
        if (!metaFile.isFile) return null
        return runCatching { OciImageMetadata.fromJson(metaFile.readText(Charsets.UTF_8)) }.getOrNull()
    }

    /**
     * Commit a staged rootfs assembled by [sh.haven.core.local.proot.OciDockerfileBuilder]
     * into `proot/rootfs/<slug>`, writing `.haven-oci.json`, `/etc/profile.d/haven-oci-env.sh`,
     * `/etc/resolv.conf`, foreign-arch marker, and custom distro catalog registration (#863).
     */
    internal suspend fun commitBuiltOciRootfs(
        stagedRootfsDir: File,
        slug: String,
        displayLabel: String,
        metadata: OciImageMetadata,
        makeActive: Boolean = false,
        familyOverride: PackageFamily? = null,
    ): File {
        if (!hasGuestShell(stagedRootfsDir)) {
            throw sh.haven.core.local.proot.OciBuildException(
                "Built image '${metadata.imageRef}' contains no /bin/sh or /usr/bin/sh; Haven guest environments require a POSIX shell.",
            )
        }
        val targetDir = File(context.filesDir, "proot/rootfs/$slug")
        if (targetDir.exists()) {
            forceDeleteRecursively(targetDir)
        }
        targetDir.parentFile?.mkdirs()
        if (!stagedRootfsDir.renameTo(targetDir)) {
            stagedRootfsDir.copyRecursively(targetDir, overwrite = true)
            forceDeleteRecursively(stagedRootfsDir)
        }

        runCatching {
            File(targetDir, ROOTFS_OCI_METADATA_FILE).writeText(metadata.toJson(), Charsets.UTF_8)
        }
        val envScript = metadata.renderProfileEnvScript()
        if (envScript.isNotEmpty()) {
            runCatching {
                val profileDir = File(targetDir, "etc/profile.d")
                if (!java.nio.file.Files.isSymbolicLink(profileDir.toPath())) {
                    profileDir.mkdirs()
                    val envFile = File(profileDir, "haven-oci-env.sh")
                    envFile.writeText(envScript, Charsets.UTF_8)
                    applyPosixMode(envFile, 0b110_100_100)
                }
            }
        }
        applyResolvConf(targetDir, slug)
        seedRootHome(targetDir)
        detectRootfsArch(targetDir)?.let { arch ->
            runCatching { File(targetDir, ROOTFS_ARCH_MARKER).writeText("${arch.abi}\n") }
        }

        val detectedFamily = familyOverride ?: detectRootfsPackageFamily(targetDir)
        val sizeMb = runCatching { (folderSize(targetDir) / (1024 * 1024)).toInt() }.getOrDefault(0)
        if (!DistroCatalog.isBuiltin(slug)) {
            val custom = DistroCatalog.customDistro(slug, displayLabel, detectedFamily, sizeMb)
            persistCustomDistros((customDistros.filter { it.id != slug }) + custom)
        }
        runCatching { File(targetDir, ROOTFS_READY_MARKER).writeText("ready\n") }
        runCatching { File(targetDir, ROOTFS_INSTALLING_MARKER).delete() }

        if (makeActive) {
            setActiveDistroId(slug)
        } else {
            bumpCatalogRev()
        }
        installLogRepository.logEvent(
            distroId = slug,
            phase = "Ready",
            exit = 0,
            ok = true,
            message = "Built local Dockerfile image ${metadata.imageRef} ($sizeMb MB)",
        )
        return targetDir
    }

    /**
     * Pull an OCI / Docker container image directly from a v2 registry (`ubuntu:24.04`,
     * `ghcr.io/owner/repo:tag`, `alpine@sha256:...`) and extract its ordered layers
     * (applying `.wh.<name>` and `.wh..wh..opq` whiteouts) into a Haven guest rootfs (#863).
     *
     * Requires no container daemon or user namespaces. Foreign-arch images (e.g. `linux/amd64`
     * on `arm64`) are marked with [ROOTFS_ARCH_MARKER] so they run transparently under
     * Haven's bundled `qemu-user` loader (#325).
     */
    suspend fun pullOciRootfs(
        imageReference: String,
        id: String? = null,
        label: String? = null,
        familyOverride: PackageFamily? = null,
        archOverride: Arch? = null,
        allowForeignArchFallback: Boolean = true,
        ociClient: OciImageClient = OciImageClient(),
    ) {
        val ref = OciImageRef.parse(imageReference)
        val slug = id?.trim()?.takeIf { it.isNotEmpty() } ?: ref.suggestedDistroSlug()
        require(slug.matches(Regex("[a-z0-9][a-z0-9._-]*"))) {
            "Distro id must be a slug (lowercase letters, digits, ., _, -): got '$slug'"
        }
        val displayLabel = label?.trim()?.takeIf { it.isNotEmpty() } ?: ref.suggestedLabel()
        val targetArch = archOverride ?: Arch.current() ?: Arch.AARCH64

        val installStartedAt = System.currentTimeMillis()
        var currentPhase: Phase = Phase.RootfsDownload
        val targetDir = File(context.filesDir, "proot/rootfs/$slug")
        val blobCacheDir = File(context.cacheDir, "oci-blobs")

        try {
            _state.value = SetupState.Downloading(0)
            installLogRepository.logEvent(
                distroId = slug,
                phase = "RootfsDownload",
                message = "OCI pull: ${ref.canonicalDisplay()} (${targetArch.slug})",
            )

            val (resolved, pulledLayers) = withContext(Dispatchers.IO) {
                ociClient.resolveAndDownloadLayers(
                    ref = ref,
                    targetArch = targetArch,
                    cacheDir = blobCacheDir,
                    allowForeignArchFallback = allowForeignArchFallback,
                ) { pct ->
                    _state.value = SetupState.Downloading(pct)
                }
            }

            currentPhase = Phase.RootfsExtract
            _state.value = SetupState.Extracting
            val detectedFamily = withContext(Dispatchers.IO) {
                if (targetDir.exists()) {
                    forceDeleteRecursively(targetDir)
                }
                targetDir.mkdirs()
                runCatching { File(targetDir, ROOTFS_INSTALLING_MARKER).writeText("installing\n") }

                for (layer in pulledLayers) {
                    extractTarball(
                        tarball = layer.file,
                        destDir = targetDir,
                        source = RootfsSource(
                            url = "",
                            sha256 = "",
                            format = layer.descriptor.format,
                            stripComponents = 0,
                        ),
                        applyOciWhiteouts = true,
                        requireBinSh = false,
                    )
                }

                if (!hasGuestShell(targetDir)) {
                    throw OciRegistryException(
                        "Image '${ref.canonicalDisplay()}' contains no /bin/sh or /usr/bin/sh " +
                            "(scratch / distroless container); Haven guest environments require a POSIX shell.",
                    )
                }

                runCatching {
                    File(targetDir, ROOTFS_OCI_METADATA_FILE)
                        .writeText(resolved.metadata.toJson(), Charsets.UTF_8)
                }
                val envScript = resolved.metadata.renderProfileEnvScript()
                if (envScript.isNotEmpty()) {
                    runCatching {
                        val profileDir = File(targetDir, "etc/profile.d")
                        if (!java.nio.file.Files.isSymbolicLink(profileDir.toPath())) {
                            profileDir.mkdirs()
                            val envFile = File(profileDir, "haven-oci-env.sh")
                            envFile.writeText(envScript, Charsets.UTF_8)
                            applyPosixMode(envFile, 0b110_100_100)
                        }
                    }
                }

                applyResolvConf(targetDir)
                seedRootHome(targetDir)

                detectRootfsArch(targetDir)?.let { arch ->
                    runCatching { File(targetDir, ROOTFS_ARCH_MARKER).writeText("${arch.abi}\n") }
                    if (arch != Arch.current()) {
                        Log.i(TAG, "[oci $slug] foreign-arch rootfs (${arch.abi}) — will run under qemu-user")
                        installLogRepository.logEvent(
                            distroId = slug,
                            phase = "RootfsExtract",
                            message = "Foreign-arch OCI image (${arch.abi}): runs under qemu-user emulation",
                        )
                    }
                }

                pulledLayers.forEach { runCatching { it.file.delete() } }
                familyOverride ?: detectRootfsPackageFamily(targetDir)
            }

            val sizeMb = runCatching { (folderSize(targetDir) / (1024 * 1024)).toInt() }.getOrDefault(0)
            val isBuiltin = DistroCatalog.isBuiltin(slug)
            if (!isBuiltin) {
                val custom = DistroCatalog.customDistro(slug, displayLabel, detectedFamily, sizeMb)
                persistCustomDistros((customDistros.filter { it.id != slug }) + custom)
            }
            setActiveDistroId(slug)

            runCatching { File(targetDir, ROOTFS_READY_MARKER).writeText("ready\n") }
                .onFailure { Log.w(TAG, "oci ready marker write failed for $slug: ${it.message}") }
            runCatching { File(targetDir, ROOTFS_INSTALLING_MARKER).delete() }

            lastFailedDistroId = null
            _state.value = SetupState.Ready
            bumpCatalogRev()
            installLogRepository.logEvent(
                distroId = slug,
                phase = "Ready",
                exit = 0,
                ok = true,
                message = "Pulled OCI image ${ref.canonicalDisplay()} (${pulledLayers.size} layers, $sizeMb MB, ${System.currentTimeMillis() - installStartedAt}ms)",
            )
            Log.d(TAG, "[oci $slug] complete (${ref.canonicalDisplay()}, $sizeMb MB)")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            lastFailedDistroId = slug
            Log.e(TAG, "[oci $currentPhase] failed", e)
            installLogRepository.logEvent(
                distroId = slug,
                phase = currentPhase.name,
                ok = false,
                message = e.message ?: "OCI pull failed",
            )
            _state.value = SetupState.Error(
                phase = currentPhase,
                message = e.message ?: "OCI pull failed",
                logTail = "",
            )
        }
    }

    /**
     * Install or resume a foreign-arch catalog distro (e.g. `archlinux-x86_64`,
     * #325 / #840) via [importRootfs] using its pinned catalog [RootfsSource].
     */
    suspend fun installForeignCatalogDistro(distro: Distro, arch: Arch) {
        val source = distro.rootfsSources[arch]
            ?: throw IllegalStateException("${distro.label} has no rootfs for $arch — supported: ${distro.rootfsSources.keys}")
        importRootfs(
            id = foreignDistroId(distro, arch),
            label = "${distro.label} (${arch.slug})",
            family = distro.family,
            source = source.url,
            format = source.format,
            stripComponents = source.stripComponents,
            expectedSha256 = source.sha256,
        )
    }

    private fun fileSha256Hex(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buf = ByteArray(8192)
            var n: Int
            while (input.read(buf).also { n = it } != -1) {
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun isCachedTarballValid(tarball: File, expectedSha256: String?): Boolean {
        if (expectedSha256.isNullOrBlank() || !tarball.isFile || tarball.length() <= 0L) return false
        return runCatching { fileSha256Hex(tarball).equals(expectedSha256.trim(), ignoreCase = true) }.getOrDefault(false)
    }

    private fun cleanupCachedRootfsArchives(distroId: String) {
        listOf(
            "${distroId}-rootfs.tar",
            "${distroId}-rootfs.tar.part",
            "${distroId}-import.tar",
            "${distroId}-import.tar.part",
        ).forEach { name ->
            runCatching { File(context.cacheDir, name).delete() }
        }
    }

    private fun canResumeExtractedRootfs(targetDir: File, expectedForeignArch: Arch?): Boolean {
        if (!rootfsFilesPresent(targetDir) || File(targetDir, ROOTFS_READY_MARKER).exists()) return false
        val markerAbi = runCatching { File(targetDir, ROOTFS_ARCH_MARKER).readText().trim() }.getOrNull().orEmpty()
        return if (expectedForeignArch != null) {
            val actualAbi = markerAbi.ifEmpty { detectRootfsArch(targetDir)?.abi.orEmpty() }
            actualAbi == expectedForeignArch.abi
        } else {
            markerAbi.isEmpty() || markerAbi == Arch.current()?.abi
        }
    }

    /** Summary statistics returned by [exportTarball] and [exportRootfs] (#793). */
    data class ExportStats(
        val fileCount: Int,
        val dirCount: Int,
        val symlinkCount: Int,
        val hardlinkCount: Int,
        val bytesWritten: Long,
    )

    /**
     * Export [distroId]'s rootfs directly from the Android host filesystem as a
     * POSIX.1-2001 PAX/ustar archive with all filesystem attributes preserved
     * (#793). Does not spawn PRoot or any guest process, so a distro whose
     * guest `/bin/sh` or `libc` was broken by a failed package upgrade can still
     * be backed up and rescued.
     */
    suspend fun exportRootfs(
        distroId: String,
        rawOut: java.io.OutputStream,
        gzip: Boolean = true,
    ): ExportStats = withContext(Dispatchers.IO) {
        val dir = rootfsDirFor(distroId)
        require(dir.isDirectory) { "Rootfs directory not found for '$distroId': ${dir.absolutePath}" }
        val startedAt = System.currentTimeMillis()
        installLogRepository.logEvent(
            distroId = distroId,
            phase = "RootfsExport",
            message = "Starting rootfs export (gzip=$gzip)",
        )
        val stats = exportTarball(dir, rawOut, gzip = gzip)
        installLogRepository.logEvent(
            distroId = distroId,
            phase = "RootfsExport",
            exit = 0,
            ok = true,
            message = "Exported ${stats.fileCount} files, ${stats.dirCount} dirs, " +
                "${stats.symlinkCount} symlinks, ${stats.hardlinkCount} hardlinks " +
                "(${stats.bytesWritten} bytes in ${System.currentTimeMillis() - startedAt}ms)",
        )
        stats
    }

    /** Export [distroId]'s rootfs to [destFile] on the host filesystem (#793). */
    suspend fun exportRootfsToFile(
        distroId: String,
        destFile: File,
        gzip: Boolean = !destFile.name.endsWith(".tar", ignoreCase = true),
    ): ExportStats = withContext(Dispatchers.IO) {
        destFile.parentFile?.mkdirs()
        FileOutputStream(destFile).use { fos ->
            exportRootfs(distroId = distroId, rawOut = fos, gzip = gzip)
        }
    }

    private fun folderSize(dir: File): Long =
        dir.walkTopDown()
            .onEnter { !java.nio.file.Files.isSymbolicLink(it.toPath()) }
            .filter { it.isFile && !java.nio.file.Files.isSymbolicLink(it.toPath()) }
            .map { it.length() }
            .sum()

    /** [Arch] from an ELF header's e_machine, or null if not a known ELF. */
    private fun elfArch(file: File): Arch? {
        val b = ByteArray(20)
        val n = runCatching { file.inputStream().use { it.read(b) } }.getOrDefault(-1)
        if (n < 20 || b[0] != 0x7F.toByte() || b[1] != 'E'.code.toByte() ||
            b[2] != 'L'.code.toByte() || b[3] != 'F'.code.toByte()
        ) return null
        // e_machine, little-endian u16 at offset 18 (all supported arches are LE).
        return when ((b[19].toInt() and 0xFF shl 8) or (b[18].toInt() and 0xFF)) {
            0x3E -> Arch.X86_64
            0xB7 -> Arch.AARCH64
            0x28 -> Arch.ARM
            else -> null
        }
    }

    /**
     * Best-effort ELF arch of an extracted rootfs (#325), from the first
     * recognisable ELF among a few well-known binaries. Symlinks (Alpine's
     * `bin/sh` → `/bin/busybox`) are resolved WITHIN the rootfs — an absolute
     * target must not escape to the host filesystem. Null when nothing
     * readable is found; callers treat that as "assume host arch".
     */
    internal fun detectRootfsArch(rootfsDir: File): Arch? {
        for (rel in listOf("bin/busybox", "usr/bin/env", "bin/ls", "bin/sh", "usr/bin/sh")) {
            val f = resolveGuestPathWithinRootfs(rootfsDir, rel) ?: continue
            if (f.isFile) elfArch(f)?.let { return it }
        }
        return null
    }

    /**
     * Resolve [rel] within [rootfsDir], following up to 6 symlinks inside the guest root
     * so absolute guest links like `bin -> /usr/bin` stay confined to [rootfsDir] (#863).
     */
    internal fun resolveGuestPathWithinRootfs(rootfsDir: File, rel: String): File? {
        var f = File(rootfsDir, rel)
        var hops = 0
        while (hops++ < 6 && java.nio.file.Files.isSymbolicLink(f.toPath())) {
            val target = java.nio.file.Files.readSymbolicLink(f.toPath()).toString()
            f = if (target.startsWith("/")) {
                File(rootfsDir, target.trimStart('/'))
            } else {
                File(f.parentFile, target)
            }
            if (!isWithinDir(rootfsDir, f)) return null
        }
        return if (isWithinDir(rootfsDir, f)) f else null
    }

    internal fun hasGuestShell(rootfsDir: File): Boolean {
        for (candidate in listOf("bin/sh", "usr/bin/sh", "bin/bash", "usr/bin/bash", "bin/ash")) {
            val direct = File(rootfsDir, candidate).toPath()
            if (java.nio.file.Files.exists(direct, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                return true
            }
            val resolved = resolveGuestPathWithinRootfs(rootfsDir, candidate)
            if (resolved != null && java.nio.file.Files.exists(resolved.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                return true
            }
        }
        return false
    }

    /**
     * One-shot backfill for installs predating the rootfs completion
     * marker (#262). Before the marker, a rootfs counted as installed the
     * instant `bin/sh` appeared, so an extract interrupted partway (app
     * backgrounded / process killed mid-install) left a partial tree that
     * read as complete forever. Now [installRootfs] writes
     * [ROOTFS_READY_MARKER] only after extract + hooks + baseline all
     * succeed, and [isRootfsComplete] requires it.
     *
     * This runs exactly once (guarded by [PREF_MARKERS_BACKFILLED]): any
     * rootfs already on disk at upgrade time is assumed complete and gets
     * a marker. After that, a missing marker reliably means "partial /
     * never finished", because only the success path writes it.
     */
    private fun backfillInstallMarkers() {
        if (prefs.getBoolean(PREF_MARKERS_BACKFILLED, false)) return
        for (distro in DistroCatalog.all) {
            val dir = rootfsDirFor(distro.id)
            if (rootfsFilesPresent(dir) &&
                !File(dir, ROOTFS_READY_MARKER).exists() &&
                !File(dir, ROOTFS_INSTALLING_MARKER).exists()
            ) {
                runCatching { File(dir, ROOTFS_READY_MARKER).writeText("legacy\n") }
                    .onFailure { Log.w(TAG, "Backfill marker failed for ${distro.id}: ${it.message}") }
            }
        }
        prefs.edit().putBoolean(PREF_MARKERS_BACKFILLED, true).apply()
    }

    /**
     * If the persisted active distro id points at a rootfs that
     * isn't installed (e.g. a previous addDistro failed mid-flight
     * and the revert-to-previous didn't fire), fall back to the
     * first installed distro — or to the default if none are
     * installed. Keeps users out of an "active but missing" hole
     * where the local shell silently falls back to Android shell.
     */
    private fun reconcileActiveDistro() {
        val current = _activeDistroId.value
        val currentInstalled = installedDistros.any { it.id == current }
        if (currentInstalled) return
        val fallback = installedDistros.firstOrNull()?.id ?: DistroCatalog.DEFAULT_ID
        if (fallback != current) {
            prefs.edit().putString(PREF_ACTIVE_DISTRO_ID, fallback).apply()
            _activeDistroId.value = fallback
            Log.d(TAG, "Active distro $current has no rootfs; falling back to $fallback")
        }
    }

    /**
     * One-shot migration for installs predating issue #162: rename
     * `proot/rootfs/alpine/ → proot/rootfs/alpine-3.21/` so the
     * directory layout matches the new distro-id scheme. No-op if
     * the legacy directory doesn't exist, or if the target already
     * exists, or if the legacy directory isn't a real rootfs
     * (bin/sh missing). If the rename fails for any reason the
     * fallback in [rootfsDirFor] keeps the legacy path usable.
     */
    private fun migrateLegacyAlpineDir() {
        val legacy = File(context.filesDir, "proot/rootfs/alpine")
        val target = File(context.filesDir, "proot/rootfs/${DistroCatalog.DEFAULT_ID}")
        if (!legacy.exists() || target.exists()) return
        val binSh = File(legacy, "bin/sh").toPath()
        if (!java.nio.file.Files.exists(binSh, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
        try {
            target.parentFile?.mkdirs()
            if (legacy.renameTo(target)) {
                Log.d(TAG, "Migrated legacy rootfs: alpine/ → ${DistroCatalog.DEFAULT_ID}/")
            } else {
                Log.w(TAG, "Legacy rootfs rename failed; falling back to alpine/ path")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Legacy rootfs migration failed: ${e.message}")
        }
    }

    /**
     * Download and extract the rootfs for the active distro.
     * Safe to call if already installed — returns immediately.
     */
    suspend fun installRootfs() {
        if (isRootfsInstalled) {
            _state.value = SetupState.Ready
            return
        }

        // Track which phase is active so the outer catch can attribute
        // any thrown exception to the right step. Mutates as we move
        // through download → extract → hooks → baseline.
        var currentPhase: Phase = Phase.RootfsDownload
        val installStartedAt = System.currentTimeMillis()
        val distro = activeDistro
        val targetDir = File(context.filesDir, "proot/rootfs/${distro.id}")
        try {
            // #840: If a previous built-in install extracted cleanly and then
            // failed during post-extract hooks, resume post-extract setup on
            // the existing rootfs instead of re-downloading and overwriting it.
            if (canResumeExtractedRootfs(targetDir, expectedForeignArch = null)) {
                Log.i(TAG, "[install ${distro.id}] resuming post-extract setup on existing incomplete rootfs")
                withContext(Dispatchers.IO) {
                    runCatching { File(targetDir, ROOTFS_INSTALLING_MARKER).writeText("installing\n") }
                    applyResolvConf(targetDir)
                    seedRootHome(targetDir)
                }
                installLogRepository.logEvent(
                    distroId = distro.id,
                    phase = "RootfsExtract",
                    exit = 0,
                    ok = true,
                    message = "Reusing existing extracted rootfs at ${targetDir.absolutePath}",
                )
                if (!runPostExtractSetup(distro, installStartedAt)) return
                return
            }

            _state.value = SetupState.Downloading(0)

            installLogRepository.logEvent(
                distroId = distro.id,
                phase = "RootfsDownload",
                message = "Starting download",
            )
            val arch = Arch.current()
                ?: throw IllegalStateException("Unsupported ABI: ${android.os.Build.SUPPORTED_ABIS.toList()}")
            val source = distro.rootfsSources[arch]
                ?: throw IllegalStateException(
                    "${distro.label} has no rootfs for $arch — supported: ${distro.rootfsSources.keys}"
                )
            val url = source.url
            val expectedSha256 = source.sha256
            val tarball = File(context.cacheDir, "${distro.id}-rootfs.tar")

            val reusedVerifiedCache = withContext(Dispatchers.IO) { isCachedTarballValid(tarball, expectedSha256) }
            if (!reusedVerifiedCache) {
                // Download (with .part byte-range resumption on retry, #840)
                withContext(Dispatchers.IO) {
                    Log.d(TAG, "[download ${distro.id}] start url=$url")
                    downloadViaPlatform(url, tarball) { pct ->
                        _state.value = SetupState.Downloading(pct)
                    }
                    Log.d(TAG, "[download ${distro.id}] done bytes=${tarball.length()}")
                }

                // Verify SHA-256 checksum
                withContext(Dispatchers.IO) {
                    val actualSha256 = fileSha256Hex(tarball)
                    if (actualSha256 != expectedSha256) {
                        tarball.delete()
                        File(tarball.parentFile, "${tarball.name}.part").delete()
                        throw SecurityException(
                            "Rootfs checksum mismatch — expected $expectedSha256 but got $actualSha256. " +
                                "Download deleted. This may indicate a corrupted download or tampered file."
                        )
                    }
                    Log.d(TAG, "[download ${distro.id}] sha256-ok $actualSha256")
                }
            } else {
                Log.i(TAG, "[download ${distro.id}] reusing sha256-verified cached tarball (${tarball.length()} bytes)")
            }

            installLogRepository.logEvent(
                distroId = distro.id,
                phase = "RootfsDownload",
                exit = 0,
                ok = true,
                message = "Download + sha256 OK (${tarball.length()} bytes)",
            )

            // Extract
            currentPhase = Phase.RootfsExtract
            _state.value = SetupState.Extracting
            installLogRepository.logEvent(
                distroId = distro.id,
                phase = "RootfsExtract",
                message = "Starting extract",
            )
            withContext(Dispatchers.IO) {
                // Clear any stale completion marker before (re-)extracting,
                // so the rootfs can't read as complete until this install
                // finishes (#262).
                File(targetDir, ROOTFS_READY_MARKER).delete()
                targetDir.mkdirs()
                runCatching { File(targetDir, ROOTFS_INSTALLING_MARKER).writeText("installing\n") }
                Log.d(TAG, "[extract ${distro.id}] start")
                extractTarball(tarball, targetDir, source)
                Log.d(TAG, "[extract ${distro.id}] done dir=${targetDir.absolutePath}")

                // Android has no /etc/resolv.conf, so write one from the user's DNS
                // setting (#446) rather than hardcoding public resolvers.
                val dnsServers = applyResolvConf(targetDir)
                Log.d(TAG, "[extract ${distro.id}] wrote resolv.conf: $dnsServers")

                // Drop a generic shell profile and a welcome README into
                // /root/. These are vendor-neutral — they explain what the
                // environment is, how to install tools, and how the "phone
                // is the point of presence, remote machines are the compute"
                // pattern composes with Haven's SSH primitives. No vendor
                // CLIs, no cloned repositories, no hardcoded hosts.
                seedRootHome(targetDir)
            }

            // Run distro-specific post-extract hooks before baseline:
            // locale-gen on Arch, ca-cert refresh on Void, etc. The
            // state.value advance to Initializing so the UI doesn't
            // keep saying "Extracting rootfs…" through a multi-minute
            // setup phase that has nothing to do with extraction.
            //
            // Hooks are now HARD-FAIL: a non-zero exit aborts the
            // install with Phase.BootstrapHook attribution. Previous
            // behaviour was silent-continue, which hid Void's three-
            // step xbps bootstrap fragility until a much later DE
            // install failed with a downstream symptom. The user
            // sees the hook id (e.g. "void-xbps-bootstrap") in the
            // error chip and the log tail of the failing script.
            installLogRepository.logEvent(
                distroId = distro.id,
                phase = "RootfsExtract",
                exit = 0,
                ok = true,
                message = "Extracted to ${targetDir.absolutePath}",
            )

            // Post-extract setup (hooks + baseline) — factored out so
            // `retry()` can re-run just these phases when the user
            // hits Retry on a BootstrapHook or Baseline error chip.
            // Hooks are required to be idempotent (RootfsHook.idempotent
            // defaults to true; documented contract). On hook failure,
            // SetupState.Error is set and we return early.
            if (!runPostExtractSetup(distro, installStartedAt)) return
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            lastFailedDistroId = distro.id
            Log.e(TAG, "[install ${currentPhase}] failed", e)
            installLogRepository.logEvent(
                distroId = distro.id,
                phase = currentPhase.name,
                ok = false,
                message = e.message ?: "Installation failed",
            )
            _state.value = SetupState.Error(
                phase = currentPhase,
                message = e.message ?: "Installation failed",
                logTail = "",
            )
        }
    }

    /**
     * Run all post-extract bootstrap hooks, then the baseline package
     * install. Sets [_state] to [SetupState.Ready] on success, or
     * [SetupState.Error] on hook failure. Returns true if everything
     * succeeded, false if any hook failed (caller in [installRootfs]
     * uses this to return early so the outer catch doesn't fire).
     *
     * Idempotent contract: every hook is required to be safe to re-
     * run, so [retry] can call this method again after a failure
     * without wiping the rootfs. Hooks that aren't idempotent should
     * set [sh.haven.core.local.proot.RootfsHook.idempotent] = false
     * and the UI's retry path will offer Wipe & retry instead.
     */
    private suspend fun runPostExtractSetup(distro: Distro, installStartedAt: Long): Boolean {
        // Apply the selected package-mirror region BEFORE hooks + baseline
        // so every network fetch in this install (and later DE installs)
        // uses the chosen mirror. No-op when region is DEFAULT or the
        // distro has no mirror config. (#263 / issue #162.)
        val rewritten = MirrorCatalog.apply(rootfsDirFor(distro.id), distro.id, _mirrorRegion.value)
        if (rewritten.isNotEmpty()) {
            Log.d(TAG, "[mirror ${distro.id}] region=${_mirrorRegion.value} rewrote $rewritten")
        }

        for (hook in distro.postExtractHooks) {
            _state.value = SetupState.Initializing(hook.id)
            Log.d(TAG, "[hook ${hook.id}] start")
            installLogRepository.logEvent(
                distroId = distro.id,
                phase = "BootstrapHook:${hook.id}",
                message = "Starting hook",
            )
            val hookTracker = PackageInstallProgressTracker()
            val (output, code) = runCommandInProot(
                hook.command,
                onLine = { line ->
                    hookTracker.onLine(line)?.let { (step, progress) ->
                        _state.value = SetupState.Initializing(
                            step = "${hook.id}: $step",
                            progress = progress,
                        )
                    }
                },
            )
            if (code == 0) {
                Log.d(TAG, "[hook ${hook.id}] ok bytes=${output.length}")
                installLogRepository.logEvent(
                    distroId = distro.id,
                    phase = "BootstrapHook:${hook.id}",
                    exit = 0,
                    ok = true,
                )
            } else {
                Log.w(TAG, "[hook ${hook.id}] exit=$code tail=${output.takeLast(1500)}")
                installLogRepository.logEvent(
                    distroId = distro.id,
                    phase = "BootstrapHook:${hook.id}",
                    exit = code,
                    ok = false,
                    message = "Hook failed (exit $code)",
                    logTail = output.takeLast(1500),
                )
                lastFailedDistroId = distro.id
                _state.value = SetupState.Error(
                    phase = Phase.BootstrapHook,
                    message = "Bootstrap hook '${hook.id}' failed (exit $code). " +
                        "This is usually a transient network issue (mirror down, " +
                        "stale package DB) — tap Retry. If it persists, the distro " +
                        "tarball may need a rebuild.",
                    logTail = output.takeLast(1500),
                )
                return false
            }
        }

        // Install a minimal baseline of packages so the environment is
        // immediately usable: bash (readline + .inputrc), curl +
        // ca-certificates (for the user to follow install instructions
        // over HTTPS), and openssh-client (for the remote-compute
        // composition pattern documented in /root/README.md). Best-
        // effort — if network is unavailable the rootfs is still fully
        // usable with busybox and the user can run `apk add` later.
        _state.value = SetupState.Initializing("baseline packages")
        installLogRepository.logEvent(
            distroId = distro.id,
            phase = "Baseline",
            message = "Installing baseline packages: ${distro.baselinePackages.joinToString(" ")}",
        )
        installBaseline()

        // Commit the install: write the completion marker only now that
        // extract + hooks + baseline have all succeeded. isRootfsComplete
        // requires this, so an install interrupted before this point reads
        // as not-installed and re-runs cleanly instead of being mistaken
        // for ready (#262).
        runCatching { File(rootfsDirFor(distro.id), ROOTFS_READY_MARKER).writeText("ready\n") }
            .onFailure { Log.w(TAG, "Failed to write rootfs ready marker for ${distro.id}: ${it.message}") }
        runCatching { File(rootfsDirFor(distro.id), ROOTFS_INSTALLING_MARKER).delete() }
        cleanupCachedRootfsArchives(distro.id)

        lastFailedDistroId = null
        _state.value = SetupState.Ready
        bumpCatalogRev()
        installLogRepository.logEvent(
            distroId = distro.id,
            phase = "Ready",
            exit = 0,
            ok = true,
            message = "Rootfs install complete (${System.currentTimeMillis() - installStartedAt}ms total)",
        )
        return true
    }

    /**
     * Retry the failed phase of the most recent install attempt.
     *
     * Behaviour by phase:
     *  - [Phase.RootfsDownload], [Phase.RootfsExtract] — wipes an incomplete
     *    half-extracted tree if `bin/sh` never landed, then re-runs the
     *    appropriate native ([installRootfs]) or foreign-arch
     *    ([installForeignCatalogDistro]) install while reusing any
     *    SHA-256-verified cached tarball (#840).
     *  - [Phase.BootstrapHook], [Phase.Baseline] — the rootfs is on
     *    disk, hooks are idempotent (see [RootfsHook.idempotent] —
     *    every shipped hook today qualifies). Re-runs hooks + baseline
     *    without touching the rootfs files or cached packages.
     *
     * No-op if current state isn't Error (already Ready, or in-flight).
     * Issue #162 Phase 3d, #840.
     */
    suspend fun retry() {
        val err = _state.value as? SetupState.Error ?: return
        val targetId = lastFailedDistroId ?: activeDistro.id
        setActiveDistroId(targetId)
        val distro = activeDistro
        val foreignSpec = DistroCatalog.foreignCatalogSpec(distro.id)
        when (err.phase) {
            Phase.RootfsDownload, Phase.RootfsExtract -> {
                Log.d(TAG, "[retry] reinstall $targetId for phase=${err.phase}")
                if (!rootfsFilesPresent(rootfsDirFor(distro.id))) {
                    deleteDistro(distro.id)
                }
                if (foreignSpec != null) {
                    installForeignCatalogDistro(foreignSpec.first, foreignSpec.second)
                } else {
                    setActiveDistroId(distro.id)
                    installRootfs()
                }
            }
            Phase.BootstrapHook, Phase.Baseline -> {
                // Files-present (not isRootfsComplete): a hook/baseline
                // failure leaves the extracted rootfs on disk but no
                // completion marker, so re-run just the idempotent
                // post-extract setup, which writes the marker on success.
                if (!rootfsFilesPresent(activeRootfsDir)) {
                    Log.d(TAG, "[retry] rootfs missing for $targetId; falling through to full install")
                    if (foreignSpec != null) {
                        installForeignCatalogDistro(foreignSpec.first, foreignSpec.second)
                    } else {
                        installRootfs()
                    }
                    return
                }
                Log.d(TAG, "[retry] re-running post-extract setup for $targetId phase=${err.phase}")
                val started = System.currentTimeMillis()
                runPostExtractSetup(distro, started)
            }
        }
    }

    /**
     * Extract a tar.gz / tar.xz file to a directory using Java
     * streams. Implements minimal POSIX tar parsing (512-byte
     * headers, ustar format) and honours [RootfsSource.format] +
     * [RootfsSource.stripComponents].
     *
     * stripComponents removes the leading N path components from
     * each entry name, matching `tar --strip-components=N`. Used
     * for tarballs that wrap the rootfs in a top-level directory
     * (e.g. proot-distro's `debian-bookworm-aarch64/`).
     */
    // internal for the #546 and #793 importer/exporter regression tests (same module).
    internal fun extractTarball(
        tarball: File,
        destDir: File,
        source: RootfsSource,
        applyOciWhiteouts: Boolean = false,
        requireBinSh: Boolean = true,
    ) {
        destDir.mkdirs()
        var fileCount = 0
        var symlinkCount = 0
        // Directory modes and mtimes are applied AFTER all files are written
        // (deferred), so a read-only dir in the tar can't block writing its
        // contents (#328) and file creation inside a dir doesn't clobber the
        // directory's mtime (#793).
        val deferredDirs = ArrayList<Triple<File, Int, Long>>()
        val recordedAttrs = loadTarAttrs(destDir)
        val writtenInCurrentLayer = if (applyOciWhiteouts) HashSet<String>() else null

        val rawInput = tarball.inputStream().buffered()
        val decompressed: java.io.InputStream = when (source.format) {
            RootfsFormat.TAR -> rawInput
            RootfsFormat.TAR_GZ -> java.util.zip.GZIPInputStream(rawInput)
            RootfsFormat.TAR_XZ -> org.tukaani.xz.XZInputStream(rawInput)
            RootfsFormat.TAR_ZSTD -> error(
                "TAR_ZSTD support not yet wired — add a zstd decoder dep to core/local first.",
            )
        }
        decompressed.use { gzIn ->
            val header = ByteArray(512)
            var pendingLongName: String? = null
            var pendingLongLink: String? = null
            var pendingPax: Map<String, String> = emptyMap()
            var globalPax: Map<String, String> = emptyMap()

            while (true) {
                val headerRead = readFully(gzIn, header)
                if (headerRead < 512) break
                if (header.all { it == 0.toByte() }) break

                val name = extractString(header, 0, 100)
                if (name.isEmpty() && pendingLongName == null && pendingPax["path"] == null) break

                val modeStr = extractString(header, 100, 8)
                val typeFlag = header[156]
                val headerSize = parseTarNumeric(header, 124, 12)

                // POSIX.1-2001 PAX extended header ('x' = next entry, 'g' = global).
                // Must be handled BEFORE nameMarksDir/entryIsDir so a PAX header whose
                // 100-byte ustar name happens to truncate on '/' (e.g. `.../PaxHeaders/`
                // in proot-distro's Debian 13 trixie tarball) is never mistaken for a
                // directory entry whose payload goes unread (#721).
                if (typeFlag == 'x'.code.toByte() || typeFlag == 'g'.code.toByte()) {
                    val paxBytes = ByteArray(headerSize.toInt())
                    readFully(gzIn, paxBytes)
                    skipToBlock(gzIn, headerSize)
                    val parsed = parsePaxExtendedHeader(paxBytes)
                    if (typeFlag == 'g'.code.toByte()) {
                        globalPax = globalPax + parsed
                    } else {
                        pendingPax = pendingPax + parsed
                        parsed["path"]?.takeIf { it.isNotEmpty() }?.let { pendingLongName = it }
                        parsed["linkpath"]?.takeIf { it.isNotEmpty() }?.let { pendingLongLink = it }
                    }
                    continue
                }

                // GNU long name: type 'L' means the data is a long filename
                // for the NEXT entry
                if (typeFlag == 'L'.code.toByte()) {
                    val nameBytes = ByteArray(headerSize.toInt())
                    readFully(gzIn, nameBytes)
                    skipToBlock(gzIn, headerSize)
                    pendingLongName = String(nameBytes, Charsets.UTF_8).trimEnd('\u0000')
                    continue // next header is the actual entry
                }
                // GNU long LINK target: type 'K' — same shape as 'L' but for
                // the next entry's symlink/hardlink target. Without this a
                // >100-char target is silently TRUNCATED to the 100-byte
                // header field — e.g. every Termux proot-distro absolute link
                // path (/data/data/com.termux/.../installed-rootfs/...),
                // which is how #328's l2s chains dodged the import flattening.
                if (typeFlag == 'K'.code.toByte()) {
                    val linkBytes = ByteArray(headerSize.toInt())
                    readFully(gzIn, linkBytes)
                    skipToBlock(gzIn, headerSize)
                    pendingLongLink = String(linkBytes, Charsets.UTF_8).trimEnd('\u0000')
                    continue // next header is the actual entry
                }

                val effectivePax = if (globalPax.isEmpty()) pendingPax else (globalPax + pendingPax)
                pendingPax = emptyMap()

                val size = effectivePax["size"]?.toLongOrNull() ?: headerSize
                val linkTarget = pendingLongLink ?: extractString(header, 157, 100)
                pendingLongLink = null

                // Resolve final name
                val rawEntryName = pendingLongName ?: run {
                    val prefix = extractString(header, 345, 155)
                    if (prefix.isNotEmpty()) "$prefix/$name" else name
                }
                pendingLongName = null

                // Some producers write directory entries as `dir/.` (and
                // even regular-file entries that can only be directories).
                // Writing through such a name resolves to the existing
                // directory and dies with EISDIR mid-import (#546) —
                // collapse the trailing `/` or `/.` here, before
                // strip-components or anything touches the path.
                val (collapsedName, nameMarksDir) = TarEntryNames.normalize(rawEntryName)

                // Apply tar --strip-components=N: drop the first N
                // path components. If the entry has fewer than N
                // components left after stripping it's a no-op (the
                // wrapper-dir itself becomes the empty string, which
                // we skip).
                val entryName = if (source.stripComponents > 0) {
                    val parts = collapsedName.trimEnd('/').split('/').drop(source.stripComponents)
                    if (parts.isEmpty()) {
                        // Wrapper directory itself — skip header data
                        skipEntryData(gzIn, size)
                        continue
                    }
                    parts.joinToString("/")
                } else {
                    collapsedName
                }
                if (entryName.isEmpty() || entryName == ROOTFS_TAR_ATTRS_FILE) {
                    skipEntryData(gzIn, size)
                    continue
                }

                val outFile = File(destDir, entryName)
                // Zip-slip guard: reject any entry whose resolved path escapes
                // the install dir — via `..` traversal or by writing through a
                // symlink that points outside. A malicious imported rootfs could
                // otherwise clobber Haven's own files. (security-review #21)
                if (!isWithinDir(destDir, outFile)) {
                    Log.w(TAG, "Rejecting rootfs tar entry escaping the install dir: $entryName")
                    skipEntryData(gzIn, size)
                    continue
                }
                if (applyOciWhiteouts && handleOciWhiteoutEntry(
                        destDir = destDir,
                        outFile = outFile,
                        writtenInCurrentLayer = writtenInCurrentLayer!!,
                        recordedAttrs = recordedAttrs,
                    )
                ) {
                    skipEntryData(gzIn, size)
                    continue
                }
                writtenInCurrentLayer?.let { markWrittenInCurrentLayer(entryName, it) }
                val entryIsDir = typeFlag == '5'.code.toByte() || nameMarksDir
                clearPathIfWrongType(outFile, entryIsDir = entryIsDir)

                val defaultMode = if (entryIsDir) 0b111_101_101 else 0b110_100_100
                val parsedMode = (
                    effectivePax["mode"]?.trim()?.toIntOrNull(8)
                        ?: modeStr.trim().toIntOrNull(8)
                        ?: defaultMode
                    ) and 0xFFF
                val uid = effectivePax["uid"]?.toLongOrNull() ?: parseTarNumeric(header, 108, 8)
                val gid = effectivePax["gid"]?.toLongOrNull() ?: parseTarNumeric(header, 116, 8)
                val uname = effectivePax["uname"]?.takeIf { it.isNotEmpty() }
                    ?: extractString(header, 265, 32).ifEmpty { "root" }
                val gname = effectivePax["gname"]?.takeIf { it.isNotEmpty() }
                    ?: extractString(header, 297, 32).ifEmpty { "root" }
                val headerMtimeSec = parseTarNumeric(header, 136, 12)
                val paxMtimeRaw = effectivePax["mtime"].orEmpty()
                val mtimeMillis = parsePaxMtimeMillis(paxMtimeRaw, headerMtimeSec)
                val mtimeSec = if (mtimeMillis > 0L) mtimeMillis / 1000L else headerMtimeSec
                val xattrs = effectivePax.filterKeys { k ->
                    k.startsWith("SCHILY.xattr.") ||
                        k.startsWith("LIBARCHIVE.xattr.") ||
                        k.startsWith("RHT.security.")
                }

                recordedAttrs[entryName] = TarEntryAttrs(
                    mode = parsedMode,
                    uid = uid,
                    gid = gid,
                    uname = uname,
                    gname = gname,
                    mtimeSec = mtimeSec,
                    mtimeRaw = paxMtimeRaw,
                    xattrs = xattrs,
                )

                when {
                    entryIsDir -> {
                        // A trailing `/` or `/.` marks a directory even when
                        // the typeflag says regular file (#546). Consume the
                        // entry data: normally 0, but a producer that sets a
                        // size on a dir entry would otherwise leave it to be
                        // misread as the next header.
                        outFile.mkdirs()
                        deferredDirs.add(Triple(outFile, parsedMode, mtimeMillis))
                        skipEntryData(gzIn, size)
                    }
                    typeFlag == '2'.code.toByte() -> {
                        // Symlink
                        outFile.parentFile?.mkdirs()
                        try {
                            outFile.delete()
                            java.nio.file.Files.createSymbolicLink(
                                outFile.toPath(),
                                java.nio.file.Paths.get(linkTarget),
                            )
                            symlinkCount++
                        } catch (e: Exception) {
                            Log.w(TAG, "Symlink failed: $entryName -> $linkTarget: ${e.message}")
                        }
                        skipEntryData(gzIn, size)
                    }
                    typeFlag == '1'.code.toByte() -> {
                        // Hard link — copy small files, or create a relative symlink
                        // for large multicall binaries (>= 1 MB, e.g. Ubuntu 26.04's
                        // 11 MB /usr/bin/coreutils with 114 hard links under
                        // /usr/lib/cargo/bin/coreutils/*, which would otherwise
                        // bloat the extracted rootfs by 1.25 GB).
                        // The tar's link target is an unstripped archive path, so
                        // apply the same --strip-components as entry names (#328).
                        outFile.parentFile?.mkdirs()
                        try {
                            val strippedTarget = resolveTarLinkTarget(linkTarget, source.stripComponents)
                            val targetFile = File(destDir, strippedTarget)
                            val targetAttrs = recordedAttrs[strippedTarget]
                            val hlGroup = targetAttrs?.hardlinkGroup?.takeIf { it.isNotEmpty() }
                                ?: "hl:$strippedTarget"
                            if (targetAttrs != null && targetAttrs.hardlinkGroup.isEmpty()) {
                                recordedAttrs[strippedTarget] = targetAttrs.copy(hardlinkGroup = hlGroup)
                            }
                            val effectiveAttrs = (targetAttrs ?: recordedAttrs[entryName]!!).copy(
                                hardlinkGroup = hlGroup,
                            )
                            recordedAttrs[entryName] = effectiveAttrs
                            if (targetFile.exists()) {
                                val linkedAsSymlink = if (targetFile.length() >= 1_048_576L) {
                                    runCatching {
                                        val parentPath = outFile.parentFile?.toPath() ?: destDir.toPath()
                                        outFile.delete()
                                        val relTarget = parentPath.relativize(targetFile.toPath())
                                        java.nio.file.Files.createSymbolicLink(outFile.toPath(), relTarget)
                                        symlinkCount++
                                        true
                                    }.getOrDefault(false)
                                } else {
                                    false
                                }
                                if (!linkedAsSymlink) {
                                    targetFile.copyTo(outFile, overwrite = true)
                                    // Restore the entry's mode and mtime (#328, #793).
                                    applyPosixMode(outFile, effectiveAttrs.mode)
                                    val targetMtime = if (effectiveAttrs.mtimeSec > 0L) {
                                        parsePaxMtimeMillis(effectiveAttrs.mtimeRaw, effectiveAttrs.mtimeSec)
                                    } else {
                                        targetFile.lastModified()
                                    }
                                    applyLastModifiedMillis(outFile, targetMtime)
                                    fileCount++
                                }
                            } else {
                                Log.w(TAG, "Hard link target missing: $entryName -> $strippedTarget")
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Hard link failed: $entryName -> $linkTarget: ${e.message}")
                        }
                        skipEntryData(gzIn, size)
                    }
                    typeFlag == '0'.code.toByte() || typeFlag == 0.toByte() -> {
                        // Regular file
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { fos ->
                            var remaining = size
                            val copyBuf = ByteArray(8192)
                            while (remaining > 0) {
                                val toRead = minOf(remaining.toInt(), copyBuf.size)
                                val n = gzIn.read(copyBuf, 0, toRead)
                                if (n <= 0) break
                                fos.write(copyBuf, 0, n)
                                remaining -= n
                            }
                        }
                        // Restore the tar entry's mode and mtime (#328, #793).
                        applyPosixMode(outFile, parsedMode)
                        applyLastModifiedMillis(outFile, mtimeMillis)
                        skipToBlock(gzIn, size)
                        fileCount++
                    }
                    else -> {
                        // Skip unknown types (but still consume data)
                        skipEntryData(gzIn, size)
                    }
                }
            }
        }

        Log.d(TAG, "Extracted $fileCount files, $symlinkCount symlinks to ${destDir.absolutePath}")

        val l2sFixed = flattenL2sLinks(destDir, recordedAttrs)
        if (l2sFixed > 0) {
            Log.i(TAG, "Flattened $l2sFixed link2symlink artifacts from a proot-built rootfs (#328)")
        }

        // Apply directory modes and mtimes now that all files and l2s links are
        // written. Deepest-first is safe (chmod needs only ownership, not parent
        // write). Owner rwx is always OR'd in on the host disk so the app uid can
        // operate inside read-only dirs like Alpine's 0555 `proc/` (#325, #328);
        // the exact original mode (e.g. 0555, 01777) is preserved in
        // `.haven-tar-attrs` for export (#793).
        for ((dir, mode, mtimeMillis) in deferredDirs.asReversed()) {
            applyPosixMode(dir, mode or 0b111_000_000)
            applyLastModifiedMillis(dir, mtimeMillis)
        }

        saveTarAttrs(destDir, recordedAttrs)

        if (requireBinSh && !hasGuestShell(destDir)) {
            val binDir = File(destDir, "bin")
            val binContents = if (binDir.isDirectory) binDir.list()?.toList() else null
            throw RuntimeException(
                "Extracted $fileCount files, $symlinkCount symlinks but bin/sh not found. " +
                    "bin/ contents: $binContents"
            )
        }
    }

    private fun markWrittenInCurrentLayer(entryName: String, written: MutableSet<String>) {
        written.add(entryName)
        var slash = entryName.indexOf('/')
        while (slash > 0) {
            written.add(entryName.substring(0, slash))
            slash = entryName.indexOf('/', slash + 1)
        }
    }

    /**
     * Apply OCI Image Spec v1 `.wh.<name>` and `.wh..wh..opq` layer whiteout markers (#863).
     * Returns `true` when [outFile] is a `.wh.*` marker so the caller skips writing the marker itself.
     */
    private fun handleOciWhiteoutEntry(
        destDir: File,
        outFile: File,
        writtenInCurrentLayer: Set<String>,
        recordedAttrs: MutableMap<String, TarEntryAttrs>,
    ): Boolean {
        val baseName = outFile.name
        if (!baseName.startsWith(".wh.")) return false

        val parentDir = outFile.parentFile ?: destDir
        if (!isWithinDir(destDir, parentDir)) return true

        if (baseName == ".wh..wh..opq") {
            if (parentDir.isDirectory && !java.nio.file.Files.isSymbolicLink(parentDir.toPath())) {
                val parentRel = if (parentDir == destDir) "" else parentDir.relativeTo(destDir).invariantSeparatorsPath
                for (child in parentDir.listFiles().orEmpty()) {
                    if (parentDir == destDir && (child.name in INTERNAL_ROOTFS_MARKERS || child.name == ROOTFS_OCI_METADATA_FILE)) {
                        continue
                    }
                    val childRel = if (parentRel.isEmpty()) child.name else "$parentRel/${child.name}"
                    purgeWhiteoutVictim(destDir, child, childRel, writtenInCurrentLayer, recordedAttrs)
                }
            }
            return true
        }

        if (baseName.startsWith(".wh..wh.")) {
            // Ignore legacy AUFS metadata markers such as `.wh..wh..plnk`.
            return true
        }

        val targetName = baseName.removePrefix(".wh.")
        if (targetName.isEmpty() || targetName == "." || targetName == ".." || targetName.contains('/')) {
            return true
        }
        if (parentDir == destDir && (targetName in INTERNAL_ROOTFS_MARKERS || targetName == ROOTFS_OCI_METADATA_FILE)) {
            return true
        }
        val victim = File(parentDir, targetName)
        if (!isWithinDir(destDir, victim)) return true
        val victimRel = victim.relativeTo(destDir).invariantSeparatorsPath
        purgeWhiteoutVictim(destDir, victim, victimRel, writtenInCurrentLayer, recordedAttrs)
        return true
    }

    private fun purgeWhiteoutVictim(
        destDir: File,
        victim: File,
        victimRel: String,
        writtenInCurrentLayer: Set<String>,
        recordedAttrs: MutableMap<String, TarEntryAttrs>,
    ) {
        if (!isWithinDir(destDir, victim)) return
        val existsNoFollow = java.nio.file.Files.exists(victim.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
        if (!existsNoFollow) {
            removeAttrsUnder(victimRel, writtenInCurrentLayer, recordedAttrs)
            return
        }

        val isRealDir = victim.isDirectory && !java.nio.file.Files.isSymbolicLink(victim.toPath())
        val prefix = "$victimRel/"
        val hasCurrentLayerDescendants = writtenInCurrentLayer.any { it.startsWith(prefix) }

        if (victimRel in writtenInCurrentLayer || hasCurrentLayerDescendants) {
            if (isRealDir) {
                for (child in victim.listFiles().orEmpty()) {
                    purgeWhiteoutVictim(destDir, child, "$victimRel/${child.name}", writtenInCurrentLayer, recordedAttrs)
                }
            }
            return
        }

        forceDeleteRecursively(victim)
        removeAttrsUnder(victimRel, writtenInCurrentLayer, recordedAttrs)
    }

    private fun removeAttrsUnder(
        victimRel: String,
        writtenInCurrentLayer: Set<String>,
        recordedAttrs: MutableMap<String, TarEntryAttrs>,
    ) {
        val prefix = "$victimRel/"
        val iter = recordedAttrs.keys.iterator()
        while (iter.hasNext()) {
            val k = iter.next()
            if ((k == victimRel || k.startsWith(prefix)) && k !in writtenInCurrentLayer) {
                iter.remove()
            }
        }
    }

    /**
     * Export [rootDir] as a POSIX.1-2001 PAX/ustar archive with all filesystem
     * attributes preserved (#793):
     * - File modes (including `07000` setuid/setgid/sticky bits and read-only
     *   directory modes like `0555`),
     * - Modification timestamps (including sub-second PAX `mtime`),
     * - Ownership (`uid`, `gid`, `uname`, `gname`),
     * - Symbolic links (including >100-byte targets via PAX `linkpath`),
     * - Hard links (imported tar hard links, PRoot `.l2s.` `link2symlink`
     *   chains in `/.l2s` or sibling dirs, and host inode hard links),
     * - Extended attributes (`SCHILY.xattr.*`, `LIBARCHIVE.xattr.*`, `RHT.security.*`).
     *
     * Runs entirely on the Android host in Kotlin without spawning `proot` or
     * any guest binary, so a user can back up or rescue a rootfs even if a
     * broken package upgrade corrupted `/bin/sh` or `libc`.
     */
    internal fun exportTarball(
        rootDir: File,
        rawOut: java.io.OutputStream,
        gzip: Boolean = true,
    ): ExportStats {
        require(rootDir.isDirectory) { "Rootfs directory does not exist: ${rootDir.absolutePath}" }
        val savedAttrs = loadTarAttrs(rootDir)
        val homeOwners = parseRootfsHomeOwners(rootDir)

        val entries = ArrayList<Pair<String, File>>()
        rootDir.walkTopDown()
            .onEnter { dir ->
                if (dir == rootDir) {
                    true
                } else {
                    !java.nio.file.Files.isSymbolicLink(dir.toPath()) &&
                        dir.name !in INTERNAL_ROOTFS_MARKERS
                }
            }
            .forEach { f ->
                if (f == rootDir) return@forEach
                val rel = f.relativeTo(rootDir).invariantSeparatorsPath
                val topComponent = rel.substringBefore('/')
                if (topComponent in INTERNAL_ROOTFS_MARKERS) return@forEach
                entries.add(rel to f)
            }
        entries.sortBy { it.first }

        // Pre-scan live PRoot `.l2s.` symlinks so their underlying payload files
        // are materialized onto the first referrer as a regular file ('0') and
        // onto subsequent referrers as tar hard links ('1'), while skipping raw
        // `.l2s.*` payload files themselves.
        val l2sPayloadByLinkRel = HashMap<String, File>()
        val consumedL2sPayloads = HashSet<String>()
        for ((rel, f) in entries) {
            if (java.nio.file.Files.isSymbolicLink(f.toPath())) {
                val payload = resolveL2sPayload(rootDir, f)
                if (payload != null) {
                    l2sPayloadByLinkRel[rel] = payload
                    runCatching { payload.canonicalPath }.getOrNull()?.let { consumedL2sPayloads.add(it) }
                }
            }
        }

        var fileCount = 0
        var dirCount = 0
        var symlinkCount = 0
        var hardlinkCount = 0
        var rawBytesWritten = 0L

        val countingOut = object : java.io.FilterOutputStream(rawOut) {
            override fun write(b: Int) {
                out.write(b)
                rawBytesWritten++
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                out.write(b, off, len)
                rawBytesWritten += len
            }
        }
        val gzOut = if (gzip) java.util.zip.GZIPOutputStream(countingOut) else null
        val tarOut: java.io.OutputStream = (gzOut ?: countingOut).buffered()

        val emittedHardlinkFirstPath = HashMap<String, String>()
        val copyBuf = ByteArray(8192)

        for ((relPath, file) in entries) {
            val path = file.toPath()
            val isSymlink = java.nio.file.Files.isSymbolicLink(path)
            if (!isSymlink) {
                val canon = runCatching { file.canonicalPath }.getOrNull()
                if (canon != null && canon in consumedL2sPayloads) continue
            }

            val l2sPayload = l2sPayloadByLinkRel[relPath]
            if (l2sPayload != null) {
                val groupKey = "l2s:${runCatching { l2sPayload.canonicalPath }.getOrDefault(l2sPayload.absolutePath)}"
                val firstRelPath = emittedHardlinkFirstPath[groupKey]
                val attrs = mergeExportEntryAttrs(
                    relPath = relPath,
                    file = l2sPayload,
                    isDir = false,
                    isSymlink = false,
                    savedAttrs = savedAttrs,
                    homeOwners = homeOwners,
                )
                if (firstRelPath == null) {
                    emittedHardlinkFirstPath[groupKey] = relPath
                    writeTarEntry(
                        tarOut = tarOut,
                        entryName = relPath,
                        typeFlag = '0'.code.toByte(),
                        size = l2sPayload.length(),
                        linkTarget = "",
                        attrs = attrs,
                        payloadFile = l2sPayload,
                        copyBuf = copyBuf,
                    )
                    fileCount++
                } else {
                    writeTarEntry(
                        tarOut = tarOut,
                        entryName = relPath,
                        typeFlag = '1'.code.toByte(),
                        size = 0L,
                        linkTarget = firstRelPath,
                        attrs = attrs,
                        payloadFile = null,
                        copyBuf = copyBuf,
                    )
                    hardlinkCount++
                }
                continue
            }

            if (isSymlink) {
                // Check if this symlink was created by extractTarball's >= 1 MB
                // multicall binary hardlink optimization (`hl:<target>`).
                val saved = savedAttrs[relPath]
                if (saved != null && saved.hardlinkGroup.startsWith("hl:")) {
                    val resolvedTarget = runCatching { path.toRealPath().toFile() }.getOrNull()
                    if (resolvedTarget != null && resolvedTarget.isFile && isWithinDir(rootDir, resolvedTarget)) {
                        val firstRelPath = emittedHardlinkFirstPath[saved.hardlinkGroup]
                        val attrs = mergeExportEntryAttrs(
                            relPath = relPath,
                            file = resolvedTarget,
                            isDir = false,
                            isSymlink = false,
                            savedAttrs = savedAttrs,
                            homeOwners = homeOwners,
                        )
                        if (firstRelPath == null) {
                            emittedHardlinkFirstPath[saved.hardlinkGroup] = relPath
                            writeTarEntry(
                                tarOut = tarOut,
                                entryName = relPath,
                                typeFlag = '0'.code.toByte(),
                                size = resolvedTarget.length(),
                                linkTarget = "",
                                attrs = attrs,
                                payloadFile = resolvedTarget,
                                copyBuf = copyBuf,
                            )
                            fileCount++
                        } else {
                            writeTarEntry(
                                tarOut = tarOut,
                                entryName = relPath,
                                typeFlag = '1'.code.toByte(),
                                size = 0L,
                                linkTarget = firstRelPath,
                                attrs = attrs,
                                payloadFile = null,
                                copyBuf = copyBuf,
                            )
                            hardlinkCount++
                        }
                        continue
                    }
                }

                val linkTarget = runCatching { java.nio.file.Files.readSymbolicLink(path).toString() }.getOrDefault("")
                val attrs = mergeExportEntryAttrs(
                    relPath = relPath,
                    file = file,
                    isDir = false,
                    isSymlink = true,
                    savedAttrs = savedAttrs,
                    homeOwners = homeOwners,
                )
                writeTarEntry(
                    tarOut = tarOut,
                    entryName = relPath,
                    typeFlag = '2'.code.toByte(),
                    size = 0L,
                    linkTarget = linkTarget,
                    attrs = attrs,
                    payloadFile = null,
                    copyBuf = copyBuf,
                )
                symlinkCount++
                continue
            }

            if (file.isDirectory) {
                val attrs = mergeExportEntryAttrs(
                    relPath = relPath,
                    file = file,
                    isDir = true,
                    isSymlink = false,
                    savedAttrs = savedAttrs,
                    homeOwners = homeOwners,
                )
                writeTarEntry(
                    tarOut = tarOut,
                    entryName = "$relPath/",
                    typeFlag = '5'.code.toByte(),
                    size = 0L,
                    linkTarget = "",
                    attrs = attrs,
                    payloadFile = null,
                    copyBuf = copyBuf,
                )
                dirCount++
                continue
            }

            if (file.isFile) {
                val attrs = mergeExportEntryAttrs(
                    relPath = relPath,
                    file = file,
                    isDir = false,
                    isSymlink = false,
                    savedAttrs = savedAttrs,
                    homeOwners = homeOwners,
                )
                val diskMtimeSec = file.lastModified() / 1000L
                val groupKey = attrs.hardlinkGroup.takeIf {
                    it.isNotEmpty() && (attrs.mtimeSec == 0L || attrs.mtimeSec == diskMtimeSec)
                } ?: readOsInodeHardlinkGroup(file)
                val firstRelPath = if (groupKey != null) emittedHardlinkFirstPath[groupKey] else null
                if (groupKey != null && firstRelPath != null) {
                    writeTarEntry(
                        tarOut = tarOut,
                        entryName = relPath,
                        typeFlag = '1'.code.toByte(),
                        size = 0L,
                        linkTarget = firstRelPath,
                        attrs = attrs,
                        payloadFile = null,
                        copyBuf = copyBuf,
                    )
                    hardlinkCount++
                } else {
                    if (groupKey != null) {
                        emittedHardlinkFirstPath[groupKey] = relPath
                    }
                    writeTarEntry(
                        tarOut = tarOut,
                        entryName = relPath,
                        typeFlag = '0'.code.toByte(),
                        size = file.length(),
                        linkTarget = "",
                        attrs = attrs,
                        payloadFile = file,
                        copyBuf = copyBuf,
                    )
                    fileCount++
                }
            }
        }

        // Two 512-byte zero blocks mark the end of a POSIX tar archive.
        tarOut.write(ByteArray(1024))
        tarOut.flush()
        gzOut?.finish()
        countingOut.flush()

        return ExportStats(
            fileCount = fileCount,
            dirCount = dirCount,
            symlinkCount = symlinkCount,
            hardlinkCount = hardlinkCount,
            bytesWritten = rawBytesWritten,
        )
    }

    private fun parseRootfsHomeOwners(rootDir: File): Map<String, TarEntryAttrs> {
        val passwdFile = File(rootDir, "etc/passwd")
        if (!passwdFile.isFile) return emptyMap()
        val groupNamesByGid = HashMap<Long, String>()
        val groupFile = File(rootDir, "etc/group")
        if (groupFile.isFile) {
            runCatching {
                groupFile.forEachLine { line ->
                    val parts = line.split(':')
                    if (parts.size >= 3) {
                        val gid = parts[2].toLongOrNull()
                        if (gid != null) groupNamesByGid[gid] = parts[0]
                    }
                }
            }
        }
        val owners = HashMap<String, TarEntryAttrs>()
        runCatching {
            passwdFile.forEachLine { line ->
                val parts = line.split(':')
                if (parts.size >= 6) {
                    val user = parts[0]
                    val uid = parts[2].toLongOrNull() ?: return@forEachLine
                    val gid = parts[3].toLongOrNull() ?: uid
                    val home = parts[5].trimStart('/')
                    if (home.startsWith("home/") && home.length > 5) {
                        val gname = groupNamesByGid[gid] ?: user
                        owners[home] = TarEntryAttrs(
                            mode = 0b111_101_101,
                            uid = uid,
                            gid = gid,
                            uname = user,
                            gname = gname,
                        )
                    }
                }
            }
        }
        return owners
    }

    private fun mergeExportEntryAttrs(
        relPath: String,
        file: File,
        isDir: Boolean,
        isSymlink: Boolean,
        savedAttrs: Map<String, TarEntryAttrs>,
        homeOwners: Map<String, TarEntryAttrs>,
    ): TarEntryAttrs {
        val saved = savedAttrs[relPath]
        val defaultMode = when {
            isSymlink -> 0b111_111_111
            isDir -> 0b111_101_101
            else -> 0b110_100_100
        }
        val liveMode = if (isSymlink) {
            saved?.mode ?: defaultMode
        } else {
            readPosixMode(file, saved?.mode ?: defaultMode)
        }
        val effectiveMode = when {
            isSymlink -> saved?.mode ?: defaultMode
            isDir -> {
                // extractTarball ORs 0700 into directory modes on host disk so
                // the app uid can always traverse/modify files inside read-only
                // dirs like 0555 `proc/`. If group/other bits still match the
                // saved tar mode, restore the original owner + special bits.
                if (saved != null && (liveMode and 0b000_111_111) == (saved.mode and 0b000_111_111)) {
                    saved.mode and 0xFFF
                } else {
                    val specialBits = (saved?.mode ?: 0) and 0b111_000_000_000
                    (specialBits or (liveMode and 0xFFF)) and 0xFFF
                }
            }
            else -> {
                val specialBits = (saved?.mode ?: 0) and 0b111_000_000_000
                (specialBits or (liveMode and 0xFFF)) and 0xFFF
            }
        }

        val diskMtimeMillis = if (isSymlink) {
            runCatching {
                java.nio.file.Files.getLastModifiedTime(
                    file.toPath(),
                    java.nio.file.LinkOption.NOFOLLOW_LINKS,
                ).toMillis()
            }.getOrDefault(0L)
        } else {
            file.lastModified()
        }
        val diskMtimeSec = if (diskMtimeMillis > 0L) diskMtimeMillis / 1000L else (saved?.mtimeSec ?: 0L)
        val effectiveMtimeSec = if (saved != null && (diskMtimeSec == 0L || diskMtimeSec == saved.mtimeSec)) {
            saved.mtimeSec
        } else {
            diskMtimeSec
        }
        val effectiveMtimeRaw = if (saved != null && saved.mtimeRaw.isNotEmpty() && effectiveMtimeSec == saved.mtimeSec) {
            saved.mtimeRaw
        } else {
            ""
        }

        if (saved != null) {
            return saved.copy(
                mode = effectiveMode,
                mtimeSec = effectiveMtimeSec,
                mtimeRaw = effectiveMtimeRaw,
            )
        }

        val homeOwner = homeOwners.entries.firstOrNull { (homePrefix, _) ->
            relPath == homePrefix || relPath.startsWith("$homePrefix/")
        }?.value
        return TarEntryAttrs(
            mode = effectiveMode,
            uid = homeOwner?.uid ?: 0L,
            gid = homeOwner?.gid ?: 0L,
            uname = homeOwner?.uname ?: "root",
            gname = homeOwner?.gname ?: "root",
            mtimeSec = effectiveMtimeSec,
            mtimeRaw = effectiveMtimeRaw,
        )
    }

    private fun readOsInodeHardlinkGroup(file: File): String? = runCatching {
        val map = java.nio.file.Files.readAttributes(
            file.toPath(),
            "unix:dev,ino,nlink",
            java.nio.file.LinkOption.NOFOLLOW_LINKS,
        )
        val nlink = (map["nlink"] as? Number)?.toInt() ?: 1
        if (nlink > 1) {
            val dev = (map["dev"] as? Number)?.toLong() ?: 0L
            val ino = (map["ino"] as? Number)?.toLong() ?: 0L
            if (ino != 0L) "ino:$dev:$ino" else null
        } else {
            null
        }
    }.getOrNull()

    private fun writeTarEntry(
        tarOut: java.io.OutputStream,
        entryName: String,
        typeFlag: Byte,
        size: Long,
        linkTarget: String,
        attrs: TarEntryAttrs,
        payloadFile: File?,
        copyBuf: ByteArray,
    ) {
        val paxRecords = java.io.ByteArrayOutputStream()
        val nameBytes = entryName.toByteArray(Charsets.UTF_8)
        val linkBytes = linkTarget.toByteArray(Charsets.UTF_8)
        val unameBytes = attrs.uname.toByteArray(Charsets.UTF_8)
        val gnameBytes = attrs.gname.toByteArray(Charsets.UTF_8)

        val (ustarName, ustarPrefix, needsPaxPath) = splitUstarPath(entryName, nameBytes)
        if (needsPaxPath) {
            paxRecords.write(buildPaxRecord("path", nameBytes))
        }
        if (linkBytes.size > 100 || linkTarget.any { it.code > 0x7F }) {
            paxRecords.write(buildPaxRecord("linkpath", linkBytes))
        }
        if (size > 0b111_111_111_111_111_111_111_111_111_111_111L) { // > 077777777777 (8 GiB - 1)
            paxRecords.write(buildPaxRecord("size", size.toString().toByteArray(Charsets.US_ASCII)))
        }
        if (attrs.uid > 0b111_111_111_111_111_111_111L) { // > 07777777
            paxRecords.write(buildPaxRecord("uid", attrs.uid.toString().toByteArray(Charsets.US_ASCII)))
        }
        if (attrs.gid > 0b111_111_111_111_111_111_111L) {
            paxRecords.write(buildPaxRecord("gid", attrs.gid.toString().toByteArray(Charsets.US_ASCII)))
        }
        if (unameBytes.size > 31 || attrs.uname.any { it.code > 0x7F }) {
            paxRecords.write(buildPaxRecord("uname", unameBytes))
        }
        if (gnameBytes.size > 31 || attrs.gname.any { it.code > 0x7F }) {
            paxRecords.write(buildPaxRecord("gname", gnameBytes))
        }
        if (attrs.mtimeRaw.isNotEmpty()) {
            paxRecords.write(buildPaxRecord("mtime", attrs.mtimeRaw.toByteArray(Charsets.US_ASCII)))
        }
        for ((k, v) in attrs.xattrs) {
            val charset = if (k.startsWith("SCHILY.xattr.") || k.startsWith("RHT.security.")) {
                Charsets.ISO_8859_1
            } else {
                Charsets.UTF_8
            }
            paxRecords.write(buildPaxRecord(k, v.toByteArray(charset)))
        }

        if (paxRecords.size() > 0) {
            val paxBytes = paxRecords.toByteArray()
            val paxHeaderName = ("PaxHeader/${entryName.trimEnd('/').substringAfterLast('/')}")
                .take(99)
            val paxHeader = buildUstarHeader(
                name = paxHeaderName,
                prefix = "",
                mode = 0b110_100_100,
                uid = 0L,
                gid = 0L,
                size = paxBytes.size.toLong(),
                mtimeSec = attrs.mtimeSec,
                typeFlag = 'x'.code.toByte(),
                linkName = "",
                uname = "root",
                gname = "root",
            )
            tarOut.write(paxHeader)
            tarOut.write(paxBytes)
            writeBlockPadding(tarOut, paxBytes.size.toLong())
        }

        val header = buildUstarHeader(
            name = ustarName,
            prefix = ustarPrefix,
            mode = attrs.mode and 0xFFF,
            uid = attrs.uid.coerceIn(0L, 0b111_111_111_111_111_111_111L),
            gid = attrs.gid.coerceIn(0L, 0b111_111_111_111_111_111_111L),
            size = if (payloadFile != null) size else 0L,
            mtimeSec = attrs.mtimeSec.coerceAtLeast(0L),
            typeFlag = typeFlag,
            linkName = linkTarget,
            uname = attrs.uname,
            gname = attrs.gname,
        )
        tarOut.write(header)

        if (payloadFile != null && size > 0L) {
            var written = 0L
            payloadFile.inputStream().use { fis ->
                while (written < size) {
                    val toRead = minOf((size - written).toInt(), copyBuf.size)
                    val n = fis.read(copyBuf, 0, toRead)
                    if (n <= 0) break
                    tarOut.write(copyBuf, 0, n)
                    written += n
                }
            }
            while (written < size) {
                val pad = minOf((size - written).toInt(), copyBuf.size)
                copyBuf.fill(0, 0, pad)
                tarOut.write(copyBuf, 0, pad)
                written += pad
            }
            writeBlockPadding(tarOut, size)
        }
    }

    private fun splitUstarPath(entryName: String, nameBytes: ByteArray): Triple<String, String, Boolean> {
        val isAscii = entryName.all { it.code in 1..0x7F }
        if (isAscii && nameBytes.size <= 100) {
            return Triple(entryName, "", false)
        }
        if (isAscii && nameBytes.size <= 255) {
            val slashIdx = entryName.indexOf('/', startIndex = (entryName.length - 100).coerceAtLeast(1))
            if (slashIdx in 1..155) {
                val prefix = entryName.substring(0, slashIdx)
                val suffix = entryName.substring(slashIdx + 1)
                if (suffix.isNotEmpty() && suffix.length <= 100) {
                    return Triple(suffix, prefix, false)
                }
            }
        }
        val truncated = String(nameBytes, 0, minOf(nameBytes.size, 100), Charsets.US_ASCII)
        return Triple(truncated, "", true)
    }

    private fun buildUstarHeader(
        name: String,
        prefix: String,
        mode: Int,
        uid: Long,
        gid: Long,
        size: Long,
        mtimeSec: Long,
        typeFlag: Byte,
        linkName: String,
        uname: String,
        gname: String,
    ): ByteArray {
        val b = ByteArray(512)
        writeAsciiField(b, 0, 100, name)
        writeAsciiField(b, 100, 8, "%07o".format(mode and 0xFFF))
        writeAsciiField(b, 108, 8, "%07o".format(uid and 0b111_111_111_111_111_111_111L))
        writeAsciiField(b, 116, 8, "%07o".format(gid and 0b111_111_111_111_111_111_111L))
        writeAsciiField(b, 124, 12, "%011o".format(size.coerceAtMost(0b111_111_111_111_111_111_111_111_111_111_111L)))
        writeAsciiField(b, 136, 12, "%011o".format(mtimeSec.coerceAtLeast(0L)))
        b[156] = typeFlag
        if (linkName.isNotEmpty()) {
            writeAsciiField(b, 157, 100, linkName)
        }
        // POSIX ustar magic ("ustar\0") + version ("00")
        writeAsciiField(b, 257, 6, "ustar")
        b[263] = '0'.code.toByte()
        b[264] = '0'.code.toByte()
        writeAsciiField(b, 265, 32, uname)
        writeAsciiField(b, 297, 32, gname)
        writeAsciiField(b, 329, 8, "0000000")
        writeAsciiField(b, 337, 8, "0000000")
        if (prefix.isNotEmpty()) {
            writeAsciiField(b, 345, 155, prefix)
        }
        for (i in 148 until 156) b[i] = ' '.code.toByte()
        var sum = 0L
        for (byte in b) sum += (byte.toInt() and 0xFF).toLong()
        val chk = "%06o".format(sum).toByteArray(Charsets.US_ASCII)
        chk.copyInto(b, 148, 0, minOf(chk.size, 6))
        b[154] = 0
        b[155] = ' '.code.toByte()
        return b
    }

    private fun writeAsciiField(buf: ByteArray, offset: Int, length: Int, value: String) {
        val bytes = value.toByteArray(Charsets.US_ASCII)
        val n = minOf(bytes.size, length)
        bytes.copyInto(buf, offset, 0, n)
    }

    private fun writeBlockPadding(out: java.io.OutputStream, dataSize: Long) {
        val remainder = ((512 - (dataSize % 512)) % 512).toInt()
        if (remainder > 0) {
            out.write(ByteArray(remainder))
        }
    }

    private fun buildPaxRecord(key: String, valueBytes: ByteArray): ByteArray {
        val keyBytes = key.toByteArray(Charsets.UTF_8)
        val bodyLen = keyBytes.size + 1 + valueBytes.size + 1
        var totalLen = bodyLen + 3
        while (totalLen.toString().length + 1 + bodyLen != totalLen) {
            totalLen = totalLen.toString().length + 1 + bodyLen
        }
        val prefixBytes = "$totalLen ".toByteArray(Charsets.US_ASCII)
        val out = ByteArray(totalLen)
        prefixBytes.copyInto(out, 0)
        keyBytes.copyInto(out, prefixBytes.size)
        out[prefixBytes.size + keyBytes.size] = '='.code.toByte()
        valueBytes.copyInto(out, prefixBytes.size + keyBytes.size + 1)
        out[out.size - 1] = '\n'.code.toByte()
        return out
    }

    private fun parseTarNumeric(buf: ByteArray, offset: Int, length: Int): Long {
        if (length <= 0 || offset + length > buf.size) return 0L
        val first = buf[offset].toInt() and 0xFF
        if ((first and 0x80) != 0) {
            var v = (first and 0x7F).toLong()
            for (i in (offset + 1) until (offset + length)) {
                v = (v shl 8) or (buf[i].toInt() and 0xFF).toLong()
            }
            return v
        }
        val s = extractString(buf, offset, length).trim()
        return if (s.isEmpty()) 0L else runCatching { s.toLong(8) }.getOrDefault(0L)
    }

    private fun parsePaxMtimeMillis(paxMtime: String, fallbackSec: Long): Long {
        if (paxMtime.isNotEmpty()) {
            val dot = paxMtime.indexOf('.')
            if (dot < 0) {
                paxMtime.trim().toLongOrNull()?.let { return it * 1000L }
            } else {
                val sec = paxMtime.substring(0, dot).trim().toLongOrNull()
                val fracStr = paxMtime.substring(dot + 1).trim().take(3).padEnd(3, '0')
                val millis = fracStr.toLongOrNull() ?: 0L
                if (sec != null) return sec * 1000L + millis
            }
        }
        return if (fallbackSec > 0L) fallbackSec * 1000L else 0L
    }

    private fun readFully(input: java.io.InputStream, buf: ByteArray): Int {
        var total = 0
        while (total < buf.size) {
            val n = input.read(buf, total, buf.size - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    private fun extractString(buf: ByteArray, offset: Int, length: Int): String {
        var end = offset + length
        for (i in offset until offset + length) {
            if (buf[i] == 0.toByte()) { end = i; break }
        }
        return String(buf, offset, end - offset, Charsets.US_ASCII).trim()
    }

    /** Skip remaining bytes in the current tar block (blocks are 512-byte aligned). */
    private fun skipToBlock(input: java.io.InputStream, dataSize: Long) {
        val remainder = (512 - (dataSize % 512)) % 512
        if (remainder > 0) {
            val skip = ByteArray(remainder.toInt())
            readFully(input, skip)
        }
    }

    /** Consume [dataSize] payload bytes plus any 512-byte block padding (#721). */
    private fun skipEntryData(input: java.io.InputStream, dataSize: Long) {
        if (dataSize <= 0L) return
        var remaining = dataSize
        val skipBuf = ByteArray(8192)
        while (remaining > 0) {
            val toRead = minOf(remaining.toInt(), skipBuf.size)
            val n = input.read(skipBuf, 0, toRead)
            if (n <= 0) break
            remaining -= n
        }
        skipToBlock(input, dataSize)
    }

    /**
     * Seed a freshly-extracted rootfs with Haven's vendor-neutral
     * defaults:
     *
     *  - `/root/.profile`     — interactive shell defaults + rexec helper
     *  - `/root/README.md`    — welcome doc explaining the environment
     *  - `/root/.inputrc`     — readline config (honoured once bash is installed)
     *  - `/root/.ssh/`        — empty directory with 0700 permissions
     *  - `/etc/profile.d/haven.sh` — universal PATH for any future user
     *
     * All files are only written if they don't already exist, so
     * future rootfs refreshes never clobber user edits.
     */
    private fun seedRootHome(rootfsDir: File) {
        val rootHome = File(rootfsDir, "root").apply { mkdirs() }
        val rootAssets = mapOf(
            "proot/root/profile" to ".profile",
            "proot/root/README.md" to "README.md",
            "proot/root/inputrc" to ".inputrc",
        )
        for ((assetPath, targetName) in rootAssets) {
            copyAssetIfAbsent(assetPath, File(rootHome, targetName), "/root/$targetName")
        }

        // Create /root/.ssh with owner-only permissions so the user
        // doesn't have to remember chmod 700 before putting keys here.
        val sshDir = File(rootHome, ".ssh")
        if (!sshDir.exists()) {
            try {
                sshDir.mkdirs()
                // Java File API can't fully express 0700, so use the
                // POSIX chmod syscall from android.system.Os
                try {
                    android.system.Os.chmod(sshDir.absolutePath, 0b111_000_000) // 0700
                } catch (_: Throwable) {
                    // Fall back to best-effort via File API
                    sshDir.setReadable(true, true)
                    sshDir.setWritable(true, true)
                    sshDir.setExecutable(true, true)
                    sshDir.setReadable(false, false)
                    sshDir.setWritable(false, false)
                    sshDir.setExecutable(false, false)
                }
                Log.d(TAG, "Created /root/.ssh (0700)")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to create /root/.ssh: ${e.message}")
            }
        }

        // /etc/profile.d/haven.sh — system-wide snippet for any shell
        // account that ever gets created in this rootfs
        val profileD = File(rootfsDir, "etc/profile.d").apply { mkdirs() }
        copyAssetIfAbsent(
            "proot/etc/profile.d/haven.sh",
            File(profileD, "haven.sh"),
            "/etc/profile.d/haven.sh",
        )

        // /usr/local/bin/fakeroot — PATH shim preferring fakeroot-tcp: the
        // distro default (sysv) needs SysV IPC, which Android lacks (#375).
        val localBin = File(rootfsDir, "usr/local/bin").apply { mkdirs() }
        val fakerootShim = File(localBin, "fakeroot")
        copyAssetIfAbsent(
            "proot/usr/local/bin/fakeroot",
            fakerootShim,
            "/usr/local/bin/fakeroot",
        )
        if (fakerootShim.exists()) {
            try {
                android.system.Os.chmod(fakerootShim.absolutePath, 0b111_101_101) // 0755
            } catch (_: Throwable) {
                fakerootShim.setExecutable(true, false)
            }
        }

        ensureAptSandboxConfig(rootfsDir)
    }

    /** Copy an asset into [target] unless [target] already exists. Best-effort. */
    private fun copyAssetIfAbsent(assetPath: String, target: File, displayPath: String) {
        if (target.exists()) {
            Log.d(TAG, "Preserving existing $displayPath")
            return
        }
        try {
            target.parentFile?.mkdirs()
            context.assets.open(assetPath).use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            Log.d(TAG, "Seeded $displayPath from $assetPath")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to seed $displayPath: ${e.message}")
        }
    }

    /**
     * Install a minimal baseline of packages into the fresh rootfs.
     * Best-effort — if network or mirrors are unavailable the rootfs
     * is still fully usable with just the busybox utilities Alpine's
     * minirootfs ships. Failure here never fails the overall install.
     *
     * The baseline is deliberately tiny: just enough for an interactive
     * session and to follow the SSH setup instructions in the README.
     * Everything else (git, vim, compilers, language runtimes) is the
     * user's choice and stays an explicit `apk add` away.
     *
     * tmux is the one exception: when the user picks a session manager
     * in Settings (default NONE), the local-session launcher needs the
     * binary to be present, otherwise it falls back to a plain shell
     * and the "survives Haven restarts" promise is silently broken.
     * tmux is ~250KB, so the cost of bundling it is negligible.
     */
    private suspend fun installBaseline() {
        val distro = activeDistro
        try {
            val ops = PackageOps.forFamily(distro.family)
            val install = ops.installCmd(distro.baselinePackages)
            val localeHook = if ("locales" in distro.baselinePackages) {
                " && if [ -f /etc/locale.gen ] && command -v locale-gen >/dev/null 2>&1; then " +
                    "sed -i -E 's/#[[:space:]]?(en_US.UTF-8[[:space:]]+UTF-8)/\\1/g' /etc/locale.gen && locale-gen; fi"
            } else ""
            // Don't pre-truncate with `| tail -N` — that hides the
            // actual error line on a failed install. Kotlin-side
            // takeLast() keeps the log size bounded. Stream lines into
            // PackageInstallProgressTracker so emulated baseline syncs
            // (Arch keyring + glibc/gcc-libs) report live progress (#831).
            val baselineTracker = PackageInstallProgressTracker()
            val (output, code) = runCommandInProot(
                "(${ops.updateCmd()}) 2>&1 && ($install$localeHook) 2>&1",
                onLine = { line ->
                    baselineTracker.onLine(line)?.let { (step, progress) ->
                        _state.value = SetupState.Initializing(
                            step = step,
                            progress = progress,
                        )
                    }
                },
            )
            if (code == 0) {
                Log.d(TAG, "[baseline ${distro.id}] ok pkgs=${distro.baselinePackages.size}")
                installLogRepository.logEvent(
                    distroId = distro.id,
                    phase = "Baseline",
                    exit = 0,
                    ok = true,
                    message = "Installed ${distro.baselinePackages.size} packages",
                )
            } else {
                Log.w(TAG, "[baseline ${distro.id}] exit=$code tail=${output.takeLast(1500)}")
                installLogRepository.logEvent(
                    distroId = distro.id,
                    phase = "Baseline",
                    exit = code,
                    ok = false,
                    message = "Baseline install failed (exit $code) — non-fatal, rootfs is usable",
                    logTail = output.takeLast(1500),
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "[baseline ${distro.id}] threw (non-fatal): ${e.message}")
            installLogRepository.logEvent(
                distroId = distro.id,
                phase = "Baseline",
                ok = false,
                message = "Baseline install threw: ${e.message}",
            )
        }
    }

    /**
     * Run a command inside the PRoot rootfs (non-interactive).
     * Returns (stdout+stderr, exitCode). When [onLine] is provided and
     * [timeoutMs] is null, each line of combined output is streamed to
     * [onLine] as it arrives (#814).
     */
    /**
     * Optional test seam for [runCommandInProot] so JVM unit tests can exercise
     * post-extract hooks and retry flows without `spyk(ProotManager)` JVMTI
     * retransformation of this class (#840).
     */
    internal var commandRunnerOverride: (suspend (String, Long?, ((String) -> Unit)?) -> Pair<String, Int>)? = null

    suspend fun runCommandInProot(
        command: String,
        timeoutMs: Long? = null,
        onLine: ((String) -> Unit)? = null,
    ): Pair<String, Int> {
        commandRunnerOverride?.let { return it(command, timeoutMs, onLine) }
        return runCommandInRootfs(
            rootfsDir = activeRootfsDir,
            command = command,
            distroId = activeDistroId,
            timeoutMs = timeoutMs,
            onLine = onLine,
        )
    }

    suspend fun runCommandInRootfs(
        rootfsDir: File,
        command: String,
        distroId: String = activeDistroId,
        guestUser: GuestUserSpec = GuestUserSpec.ROOT,
        workdir: String = guestUser.home,
        extraBinds: List<CustomBind> = emptyList(),
        extraEnv: Map<String, String> = emptyMap(),
        loginShell: Boolean = true,
        remapLowPortsOverride: Boolean = false,
        timeoutMs: Long? = null,
        onLine: ((String) -> Unit)? = null,
    ): Pair<String, Int> {
        return withContext(Dispatchers.IO) {
            val process = startCommandInRootfs(
                rootfsDir = rootfsDir,
                command = command,
                distroId = distroId,
                guestUser = guestUser,
                workdir = workdir,
                extraBinds = extraBinds,
                extraEnv = extraEnv,
                loginShell = loginShell,
                remapLowPortsOverride = remapLowPortsOverride,
            )
            if (timeoutMs == null) {
                val output = if (onLine == null) {
                    process.inputStream.bufferedReader().readText()
                } else {
                    val sb = StringBuilder()
                    process.inputStream.bufferedReader().forEachLine { line ->
                        sb.append(line).append('\n')
                        onLine(line)
                    }
                    sb.toString()
                }
                Pair(output, process.waitFor())
            } else {
                val run = readProcessBounded(process, timeoutMs)
                if (run.timedOut) {
                    Log.w(
                        TAG,
                        "Guest command exceeded ${timeoutMs}ms and was killed: " +
                            "${command.substringBefore(' ')} (${command.length} chars)",
                    )
                }
                Pair(run.output, run.exitCode)
            }
        }
    }

    /**
     * Ensure a writable host dir to overlay at the guest's `/dev/shm`. Android's
     * `/dev` (bound into the guest) is read-only and has no `shm`, so POSIX
     * shared memory (`shm_open`) fails for Mono/.NET, Chromium, PostgreSQL, etc.
     * cacheDir-backed and world-rwx so the fake-root guest process can use it.
     * Returns the absolute host path to bind at `/dev/shm`.
     */
    fun ensureDevShm(): String {
        val d = File(context.cacheDir, "devshm")
        if (!d.exists()) d.mkdirs()
        d.setReadable(true, false)
        d.setWritable(true, false)
        d.setExecutable(true, false)
        return d.absolutePath
    }

    /**
     * Ensure an owner-only (`0700`) host runtime directory for `chroot-ng` (#573).
     *
     * `chroot-ng` validates that its `$TMPDIR` (used for synthesized `/dev/shm`,
     * private `/proc` views, and the `--shared-proc` broker socket) is mode `0700`
     * owned by the invoking UID; Android's `cacheDir` defaults to `0771`, which
     * `chroot-ng` refuses. Placing `cng-tmp` under `filesDir` with explicit `0700`
     * permissions keeps it isolated from guest `/tmp` (`cacheDir`).
     */
    fun ensureChrootNgTmpDir(): File {
        val dir = File(context.filesDir, "cng-tmp")
        if (!dir.exists()) dir.mkdirs()
        dir.setReadable(false, false)
        dir.setWritable(false, false)
        dir.setExecutable(false, false)
        dir.setReadable(true, true)
        dir.setWritable(true, true)
        dir.setExecutable(true, true)
        applyPosixMode(dir, 0b111_000_000)
        return dir
    }

    /**
     * Return the executable `libchrootng.so` path when [guestEngine] is
     * [GuestEngine.CHROOT_NG] and no PRoot-only feature (`--qemu`, `--net-policy`,
     * or `-p` port remap) is active for [distroId]; otherwise `null` so the caller
     * falls back to `libproot.so` (#573).
     */
    fun resolveChrootNgBinaryIfEligible(
        distroId: String = activeDistroId,
        hasNetPolicy: Boolean,
        allowPortRemapFallback: Boolean = true,
    ): String? {
        if (guestEngine != GuestEngine.CHROOT_NG) return null
        val bin = chrootNgBinary ?: return null
        if (allowPortRemapFallback && remapLowPorts) return null
        if (hasNetPolicy) return null
        if (qemuUserArgs(distroId).isNotEmpty()) return null
        return bin
    }

    /**
     * Bind value that masks the guest's `/sys/fs/selinux` with an empty dir,
     * i.e. `"<host>:/sys/fs/selinux"`.
     *
     * Android runs SELinux **enforcing**, so binding the real `/sys` into the
     * guest exposes `/sys/fs/selinux/enforce=1`. That makes guest coreutils
     * believe SELinux is active, so `cp -Z` / `mkdir -Z` / `restorecon` in
     * package maintainer scripts try to set a security context and *fail*
     * (proot can't `setxattr security.selinux`). Under `set -e` that aborts
     * the script — e.g. openssh-server's postinst dies before writing
     * `/etc/ssh/sshd_config` (#283). The one-shot install path already overlays
     * this empty dir; the interactive shell/desktop paths must too.
     */
    fun selinuxMaskBind(rootfsDir: File): String {
        val empty = File(rootfsDir, "sys/.empty").apply { mkdirs() }
        return "${empty.absolutePath}:/sys/fs/selinux"
    }

    /**
     * Write minimal fake `/proc` files into `<rootfs>/proc/.<name>` and return
     * the PRoot bind arguments overlaying them onto `/proc/<name>` (#780).
     *
     * Must be placed AFTER `-b /proc` / `--bind=/proc` so the file binds shadow
     * the directory bind.
     */
    fun fakeProcBindArgs(rootfsDir: File, longForm: Boolean = false): Array<String> =
        ensureFakeProcBindArgs(rootfsDir, longForm)

    /**
     * Environment variable assignments (`KEY` to `VALUE`) for routing guest traffic
     * in [distroId] (#792, #835). Honours per-distro [routingConfig] (`follow_tunnel`,
     * `direct`, `haven_tunnel`, `socks5`, `http`) and writes `/etc/proxychains-haven.conf`
     * when `useProxychains` is enabled.
     */
    fun guestTunnelEnvVars(distroId: String = activeDistroId): Map<String, String> {
        val cfg = routingConfig(distroId)
        val rootfs = runCatching { rootfsDirFor(distroId) }.getOrNull()
        return ProotRouting.resolveEnv(
            config = cfg,
            cacheDir = context.cacheDir,
            rootfsDir = rootfs,
            tunnelStarter = tunnelSocksStarter,
        )
    }

    /**
     * PRoot `--net-policy=<spec>` CLI argument for [distroId] (#838), combining
     * fail-closed proxy enforcement (`lockdown` + `allow=`) with custom `ip:port`
     * DNS port-53 redirection (`dns=`). Empty when neither applies.
     */
    fun netPolicyArgs(distroId: String = activeDistroId): List<String> {
        val cfg = routingConfig(distroId)
        val dnsSpecs = ProotDns.customPortRedirectSpecs(dnsMode, dnsServers)
        val activeProxy = ProotRouting.resolveActiveProxyEndpoint(
            config = cfg,
            cacheDir = context.cacheDir,
            tunnelStarter = tunnelSocksStarter,
        )
        val bridgeListeners = if (activeProxy != null) {
            val upstreams = ProotDns.proxyUpstreamEndpoints(dnsMode, dnsServers) {
                ProotDns.systemNameservers(context)
            }
            runCatching { dnsProxyBridge.ensureStarted(activeProxy, upstreams) }.getOrNull()
        } else {
            null
        }
        val spec = ProotRouting.buildNetPolicySpec(
            config = cfg,
            cacheDir = context.cacheDir,
            dnsRedirectSpecs = dnsSpecs,
            dnsProxyIpv4Spec = bridgeListeners?.ipv4Spec,
            dnsProxyIpv6Spec = bridgeListeners?.ipv6Spec,
            tunnelStarter = tunnelSocksStarter,
        ) ?: return emptyList()
        return listOf("--net-policy=$spec")
    }

    /**
     * Build and start a PRoot process running [command] in the active
     * rootfs, with combined stdout+stderr on the returned Process's
     * inputStream. Callers that need to stream output incrementally (a
     * long apt install surfaced through an async MCP job) read the stream
     * themselves; [runCommandInProot] is the read-to-completion wrapper.
     */
    fun startCommandInProot(command: String): Process =
        startCommandInProot(command, GuestUserSpec.ROOT)

    fun startCommandInProot(command: String, guestUser: GuestUserSpec): Process =
        startCommandInRootfs(
            rootfsDir = activeRootfsDir,
            command = command,
            distroId = activeDistroId,
            guestUser = guestUser,
            workdir = guestUser.home,
        )

    /**
     * Resolve an OCI / `Dockerfile` / Compose `USER` specification (`username`, `uid`,
     * `username:group`, or `uid:gid`) against `<rootfsDir>/etc/passwd` and `/etc/group`
     * without clobbering existing system accounts (`nginx`, `postgres`, `node`), falling
     * back to [provisionGuestUser] only when a named non-root user does not yet exist (#863).
     */
    fun resolveGuestUserInRootfs(rootfsDir: File, rawUserSpec: String): GuestUserSpec {
        val trimmed = rawUserSpec.trim()
        if (trimmed.isEmpty() || trimmed == "root" || trimmed == "0" || trimmed == "0:0") {
            return GuestUserSpec.ROOT
        }
        val userPart = trimmed.substringBefore(':').trim()
        val groupPart = trimmed.substringAfter(':', "").trim().takeIf { it.isNotEmpty() }

        val passwdLines = File(rootfsDir, "etc/passwd").takeIf { it.isFile }
            ?.let { runCatching { it.readLines(Charsets.UTF_8) }.getOrNull() }
            .orEmpty()
        val groupLines = File(rootfsDir, "etc/group").takeIf { it.isFile }
            ?.let { runCatching { it.readLines(Charsets.UTF_8) }.getOrNull() }
            .orEmpty()

        fun resolveExplicitGid(rawGroup: String?): Int? {
            if (rawGroup == null) return null
            rawGroup.toIntOrNull()?.let { return it }
            for (line in groupLines) {
                val parts = line.split(':')
                if (parts.size >= 3 && parts[0] == rawGroup) {
                    parts[2].toIntOrNull()?.let { return it }
                }
            }
            return null
        }

        val explicitGid = resolveExplicitGid(groupPart)
        val numericUid = userPart.toIntOrNull()
        if (numericUid != null) {
            if (numericUid == 0 && (explicitGid == null || explicitGid == 0)) return GuestUserSpec.ROOT
            for (line in passwdLines) {
                val parts = line.split(':')
                if (parts.size >= 6 && parts[2].toIntOrNull() == numericUid) {
                    val gid = explicitGid ?: parts[3].toIntOrNull() ?: numericUid
                    return GuestUserSpec(
                        username = parts[0].ifEmpty { "uid$numericUid" },
                        uid = numericUid,
                        gid = gid,
                        home = parts[5].ifEmpty { "/" },
                    )
                }
            }
            return GuestUserSpec(
                username = "uid$numericUid",
                uid = numericUid,
                gid = explicitGid ?: numericUid,
                home = "/",
            )
        }

        for (line in passwdLines) {
            val parts = line.split(':')
            if (parts.size >= 6 && parts[0] == userPart) {
                val uid = parts[2].toIntOrNull() ?: 1000
                val gid = explicitGid ?: parts[3].toIntOrNull() ?: uid
                if (uid == 0 && gid == 0) return GuestUserSpec.ROOT
                return GuestUserSpec(
                    username = userPart,
                    uid = uid,
                    gid = gid,
                    home = parts[5].ifEmpty { "/" },
                )
            }
        }
        return provisionGuestUser(rootfsDir, userPart)
    }

    fun startCommandInRootfs(
        rootfsDir: File,
        command: String,
        distroId: String = activeDistroId,
        guestUser: GuestUserSpec = GuestUserSpec.ROOT,
        workdir: String = guestUser.home,
        extraBinds: List<CustomBind> = emptyList(),
        extraEnv: Map<String, String> = emptyMap(),
        loginShell: Boolean = true,
        remapLowPortsOverride: Boolean = false,
        sandboxIsolation: Boolean = false,
        netPolicyOverride: List<String>? = null,
        isolatedTmpDir: File? = null,
    ): Process {
        val prootBin = prootBinary ?: throw IllegalStateException("PRoot not available")
        applyResolvConf(rootfsDir, distroId)
        applyMirrorConfig(rootfsDir, distroId)
        ensureAptSandboxConfig(rootfsDir)
        val routingCfg = routingConfig(distroId)
        val tunnelEnv = if (netPolicyOverride != null) emptyMap() else guestTunnelEnvVars(distroId)
        val effectiveCommand = if (netPolicyOverride != null) {
            command
        } else {
            ProotRouting.wrapShellCommandIfNeeded(
                rootfsDir = rootfsDir,
                config = routingCfg,
                env = tunnelEnv,
                command = command,
            )
        }
        val netPolicy = netPolicyOverride ?: netPolicyArgs(distroId)
        val sysSelinuxMask = selinuxMaskBind(rootfsDir)
        val usePortRemap = remapLowPortsOverride || remapLowPorts
        val chrootNgBin = if (remapLowPortsOverride || sandboxIsolation || netPolicyOverride != null) {
            null
        } else {
            resolveChrootNgBinaryIfEligible(
                distroId = distroId,
                hasNetPolicy = netPolicy.isNotEmpty(),
                allowPortRemapFallback = false,
            )
        }
        val extraBindLong = extraBinds
            .filter { bindHostPresent(it.host) }
            .map { "--bind=${it.spec()}" }
        val shellFlag = if (loginShell) "-lc" else "-c"
        val effectiveWorkdir = workdir.ifBlank { guestUser.home }
        val tmpHostPath = (isolatedTmpDir ?: context.cacheDir).apply { mkdirs() }.absolutePath

        val baseEnvMap = LinkedHashMap<String, String>().apply {
            put("HOME", guestUser.home)
            put("USER", guestUser.username)
            put("LOGNAME", guestUser.username)
            put("LANG", "C.UTF-8")
            put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
            put("TERM", "xterm-256color")
            put("TMPDIR", "/tmp")
            if (!sandboxIsolation) {
                put(ShizukuBridgeProtocol.SOCKET_ENV_VAR, ShizukuBridgeProtocol.GUEST_SOCKET_PATH)
                put(OciBridgeProtocol.SOCKET_ENV_VAR, OciBridgeProtocol.GUEST_SOCKET_PATH)
                put(OciBridgeProtocol.DISTRO_ENV_VAR, distroId)
            }
            for (entry in PROOT_SANDBOX_ENV) {
                val eq = entry.indexOf('=')
                if (eq > 0) put(entry.substring(0, eq), entry.substring(eq + 1))
            }
            tunnelEnv.forEach { (k, v) -> put(k, v) }
            extraEnv.forEach { (k, v) -> put(k, v) }
        }
        val envPairs = baseEnvMap.map { (k, v) -> "$k=$v" }

        if (chrootNgBin != null) {
            val inv = buildChrootNgCommand(
                chrootNgBinary = chrootNgBin,
                rootfsDir = rootfsDir,
                guestUser = guestUser,
                workdir = effectiveWorkdir,
                rawBindSpecs = buildList {
                    add("/sys:/sys")
                    add(sysSelinuxMask)
                    add("$tmpHostPath:/tmp")
                    addAll(shizukuGuestBindArgs(rootfsDir, longForm = true))
                    addAll(ociGuestBindArgs(rootfsDir, longForm = true))
                    deviceModelDevicetreeBind()?.let(::add)
                    addAll(androidSystemBindArgs(longForm = true))
                    addAll(storageBindLongArgs())
                    addAll(customBindLongArgs(distroId))
                    addAll(extraBindLong)
                },
                guestEnv = envPairs,
                programAndArgs = listOf("/bin/sh", shellFlag, effectiveCommand),
                cngTmpDir = ensureChrootNgTmpDir(),
            )
            return ProcessBuilder(inv.args).apply {
                environment().apply {
                    inv.hostEnv.forEach { (k, v) -> put(k, v) }
                }
                redirectErrorStream(true)
            }.start()
        }

        val loaderPath = File(context.applicationInfo.nativeLibraryDir, "libproot_loader.so").absolutePath
        val rootfsPath = rootfsDir.absolutePath
        val devShm = ensureDevShm()
        val hostExposureBinds = if (sandboxIsolation) {
            emptyArray()
        } else {
            buildList {
                addAll(shizukuGuestBindArgs(rootfsDir, longForm = true))
                addAll(ociGuestBindArgs(rootfsDir, longForm = true))
                deviceModelDevicetreeBind()?.let { add("--bind=$it") }
                addAll(androidSystemBindArgs(longForm = true))
                addAll(storageBindLongArgs())
                addAll(customBindLongArgs(distroId))
            }.toTypedArray()
        }
        val args = mutableListOf(
            prootBin,
            "-L",
            "--kernel-release=6.2.1",
            "--link2symlink",
            "--sysvipc",
            "--kill-on-exit",
            *qemuUserArgs(distroId).toTypedArray(),
            *netPolicy.toTypedArray(),
            *(if (usePortRemap) arrayOf("-p") else emptyArray()),
            "--rootfs=$rootfsPath",
            guestUser.prootLongIdentityArg,
            "--cwd=$effectiveWorkdir",
            "--bind=/dev",
            "--bind=/dev/urandom:/dev/random",
            "--bind=$devShm:/dev/shm",
            "--bind=/proc",
            "--bind=/proc/self/fd:/dev/fd",
            "--bind=/proc/self/fd/0:/dev/stdin",
            "--bind=/proc/self/fd/1:/dev/stdout",
            "--bind=/proc/self/fd/2:/dev/stderr",
            "--bind=/sys",
            *fakeProcBindArgs(rootfsDir, longForm = true),
            "--bind=$sysSelinuxMask",
            "--bind=$tmpHostPath:/tmp",
            *hostExposureBinds,
            *extraBindLong.toTypedArray(),
            "/usr/bin/env", "-i",
            *(envPairs + listOf("/bin/sh", shellFlag, effectiveCommand)).toTypedArray(),
        )
        return ProcessBuilder(args).apply {
            environment().apply {
                put("PROOT_TMP_DIR", context.cacheDir.absolutePath)
                put("PROOT_LOADER", loaderPath)
                put("PROOT_L2S_DIR", l2sEnvValue(distroId))
            }
            redirectErrorStream(true)
        }.start()
    }

    /**
     * Ensure the guest has the tools an agent needs to screenshot a
     * desktop and enumerate its windows: `xdotool` (window list +
     * geometry) and ImageMagick's `import` (root capture).
     *
     * Installed on demand the first time a capture is requested rather
     * than baked into every desktop's package list — adding packages to
     * an already-installed DE silently no-ops because the install marker
     * short-circuits setupDesktop. A presence check + targeted install is
     * the reliable path. Returns (ready, detail) where detail is a short
     * human-readable status (or the install-failure tail).
     */
    suspend fun ensureCaptureTools(): Pair<Boolean, String> {
        val probeCmd =
            "command -v xdotool >/dev/null 2>&1 && command -v import >/dev/null 2>&1 && echo HAVE || echo MISSING"
        val (probe, _) = runCommandInProot(probeCmd)
        if (probe.contains("HAVE")) return true to "capture tools already present"

        val family = activeDistro.family
        val ops = PackageOps.forFamily(family)
        // Void packages ImageMagick with a capital name; everyone else
        // ships lowercase `imagemagick`.
        val imagemagick = if (family == PackageFamily.XBPS) "ImageMagick" else "imagemagick"
        val pkgs = listOf("xdotool", imagemagick)
        val (installOut, _) = runCommandInProot("${ops.updateCmd()} && ${ops.installCmd(pkgs)}")
        val (recheck, _) = runCommandInProot(probeCmd)
        return if (recheck.contains("HAVE")) {
            true to "installed ${pkgs.joinToString(" ")}"
        } else {
            false to "capture-tool install failed: ${installOut.takeLast(800)}"
        }
    }

    /**
     * Ensure `grim` — the wlroots screencopy screenshotter — is present, for
     * capturing nested-Wayland desktops (Sway / Hyprland / niri / cage). The
     * wayland counterpart to [ensureCaptureTools]' X11 ImageMagick: those
     * desktops have no X display, but grim grabs frames straight from the
     * compositor over wlr-screencopy (the same path wayvnc falls back to).
     * grim is packaged as "grim" on every supported family. Probe-then-
     * install like [ensureCaptureTools]; returns (ready, detail).
     */
    suspend fun ensureWaylandCaptureTools(): Pair<Boolean, String> {
        val probeCmd = "command -v grim >/dev/null 2>&1 && echo HAVE || echo MISSING"
        val (probe, _) = runCommandInProot(probeCmd)
        if (probe.contains("HAVE")) return true to "grim already present"

        val ops = PackageOps.forFamily(activeDistro.family)
        val (installOut, _) = runCommandInProot("${ops.updateCmd()} && ${ops.installCmd(listOf("grim"))}")
        val (recheck, _) = runCommandInProot(probeCmd)
        return if (recheck.contains("HAVE")) {
            true to "installed grim"
        } else {
            false to "grim install failed: ${installOut.takeLast(800)}"
        }
    }

    /**
     * Ensure the headless render tools used by the `view_file` MCP tool are
     * present — `rsvg-convert` (SVG→PNG) and/or `pdftoppm` (PDF→PNG). Only the
     * binaries in [needed] are probed and, if missing, installed. Mirrors
     * [ensureCaptureTools]; returns (ready, detail). Package names differ per
     * family, so if a binary is still absent after the install attempt the
     * caller gets an honest failure rather than a silent miss. `kicad-cli` is
     * NOT handled here — it ships with KiCad and is too heavy to auto-install.
     */
    suspend fun ensureRenderTools(needed: List<String>): Pair<Boolean, String> {
        if (needed.isEmpty()) return true to "no render tools needed"
        val probeCmd = buildString {
            append("for b in ${needed.joinToString(" ")}; do ")
            append("command -v \$b >/dev/null 2>&1 || { echo MISSING; exit 0; }; ")
            append("done; echo HAVE")
        }
        val (probe, _) = runCommandInProot(probeCmd)
        if (probe.contains("HAVE")) return true to "render tools already present"

        val family = activeDistro.family
        fun pkgFor(bin: String): String? = when (bin) {
            "rsvg-convert" -> when (family) {
                PackageFamily.APT -> "librsvg2-bin"
                PackageFamily.PACMAN -> "librsvg"
                PackageFamily.XBPS -> "librsvg-utils"
                PackageFamily.APK -> "rsvg-convert"
                PackageFamily.NIX -> null
            }
            "pdftoppm" -> when (family) {
                PackageFamily.PACMAN -> "poppler"
                PackageFamily.APT, PackageFamily.XBPS, PackageFamily.APK -> "poppler-utils"
                PackageFamily.NIX -> null
            }
            else -> null
        }
        val pkgs = needed.mapNotNull { pkgFor(it) }.distinct()
        if (pkgs.isEmpty()) {
            return false to "no known package mapping for ${needed.joinToString(" ")} on $family"
        }
        val ops = PackageOps.forFamily(family)
        val (installOut, _) = runCommandInProot("${ops.updateCmd()} && ${ops.installCmd(pkgs)}")
        val (recheck, _) = runCommandInProot(probeCmd)
        return if (recheck.contains("HAVE")) {
            true to "installed ${pkgs.joinToString(" ")}"
        } else {
            false to "render-tool install failed (need ${needed.joinToString(" ")}): ${installOut.takeLast(600)}"
        }
    }

    /**
     * Run `update && install` inside the proot, and if the install
     * fails with the family's stale-package-DB signature, run a
     * full system upgrade once and retry the install. Self-repair
     * for the long-tail case where the rootfs tarball is from a
     * snapshot whose package names / dependency chains have moved
     * on in the live repos (e.g. Arch renamed libstdc++ → gcc-libs
     * weeks after the proot-distro tarball was built; subsequent
     * `pacman -S xfce4` fails until `pacman -Syu` realigns
     * everything).
     */
    private suspend fun runInstallWithSelfRepair(
        ops: PackageOps,
        pkgs: List<String>,
        de: DesktopEnvironment? = null,
    ): Pair<String, Int> {
        val prefix = de?.label?.let { "$it: " } ?: ""
        val tracker = PackageInstallProgressTracker()
        val onLine: (String) -> Unit = { line ->
            tracker.onLine(line)?.let { (step, progress) ->
                _desktopState.value = DesktopSetupState.Installing(
                    step = "$prefix$step",
                    de = de,
                    progress = progress,
                )
            }
        }
        val installCmd = "${ops.updateCmd()} && ${ops.installCmd(pkgs)}"
        val (output, code) = runCommandInProot(installCmd, onLine = onLine)
        if (code == 0 || !ops.looksLikeStaleDb(output)) {
            return Pair(output, code)
        }
        Log.d(TAG, "Install hit stale-DB symptom; auto-upgrading and retrying")
        _desktopState.value = DesktopSetupState.Installing(
            "Refreshing package database (one-time upgrade)…",
            de,
        )
        val upgradeTracker = PackageInstallProgressTracker()
        val (upgOut, upgCode) = runCommandInProot(
            ops.upgradeCmd(),
            onLine = { line ->
                upgradeTracker.onLine(line)?.let { (step, progress) ->
                    _desktopState.value = DesktopSetupState.Installing(
                        step = "${prefix}Upgrading base system: $step",
                        de = de,
                        progress = progress,
                    )
                }
            },
        )
        Log.d(TAG, "Auto-upgrade exit=$upgCode tail=${upgOut.takeLast(300)}")
        val retryTracker = PackageInstallProgressTracker()
        return runCommandInProot(
            installCmd,
            onLine = { line ->
                retryTracker.onLine(line)?.let { (step, progress) ->
                    _desktopState.value = DesktopSetupState.Installing(
                        step = "$prefix$step",
                        de = de,
                        progress = progress,
                    )
                }
            },
        )
    }

    /**
     * Install X11 + VNC + Xfce4 desktop inside the PRoot rootfs.
     */
    suspend fun setupDesktop(vncPassword: String, de: DesktopEnvironment = DesktopEnvironment.XFCE4) {
        try {
            // Ensure rootfs is installed first. If it failed, the
            // root cause already lives in _state as SetupState.Error
            // with a Phase. Don't shadow it with a vague DE-level
            // error — keep the OS-layer attribution visible so the
            // user sees "Bootstrap hook void-xbps-bootstrap failed"
            // rather than the misleading "Rootfs install failed"
            // under a Desktop installation banner.
            if (!isRootfsInstalled) {
                installRootfs()
                if (_state.value is SetupState.Error) {
                    _desktopState.value = DesktopSetupState.Idle
                    return
                }
            }

            // Install if this DE is not yet installed
            val needsInstall = !isDesktopInstalled(de)
            if (needsInstall) {
                _desktopState.value = DesktopSetupState.Installing(
                    "Installing ${de.label} (${de.sizeEstimate} download)...",
                    de,
                )

            val distro = activeDistro
            val ops = PackageOps.forFamily(distro.family)
            val pkgs = de.spec.packagesPerFamily[distro.family]
                ?: error("${de.spec.id} has no package list for ${distro.family} — supported: ${de.spec.packagesPerFamily.keys}")
            installLogRepository.logEvent(
                distroId = distro.id,
                phase = "DePackage:${de.spec.id}",
                deId = de.spec.id,
                message = "Installing ${de.label}: ${pkgs.joinToString(" ")}",
            )
            val (installOutput, installExit) = runInstallWithSelfRepair(ops, pkgs, de)
            Log.d(TAG, "[de-package ${de.spec.id}] family=${distro.family} exit=$installExit tail=${installOutput.takeLast(1500)}")

            // Check if key binaries were installed — package managers may
            // return non-zero for non-fatal trigger errors (gtk icon cache,
            // fontscale, etc.). For marker-based DEs, fall back to the
            // family-specific success heuristic on stdout.
            val checkInstalled = if (de.verifyBinary.startsWith("root/.haven-")) {
                ops.installSucceeded(installOutput)
            } else {
                File(activeRootfsDir, de.verifyBinary).exists()
            }
            if (!checkInstalled) {
                // If the failure looks like a transient mirror sync
                // issue, surface a clearer "try again later" message
                // rather than dumping raw apt/pacman tail at the
                // user. Self-repair will have already retried once
                // with a forced DB refresh, so a remaining failure
                // means the mirror is genuinely out of sync — usually
                // resolves itself within minutes.
                val message = if (ops.looksLikeStaleDb(installOutput)) {
                    "Distro mirror is mid-sync (a package version listed in the " +
                        "index isn't on disk yet). Wait a few minutes and tap " +
                        "Install again — usually self-resolves."
                } else {
                    "Package install failed for ${de.label} on ${distro.label}."
                }
                installLogRepository.logEvent(
                    distroId = distro.id,
                    phase = "DePackage:${de.spec.id}",
                    deId = de.spec.id,
                    exit = installExit,
                    ok = false,
                    message = message,
                    logTail = installOutput.takeLast(1500),
                )
                _desktopState.value = DesktopSetupState.Error(
                    phase = DePhase.Packages,
                    message = message,
                    logTail = installOutput.takeLast(1500),
                )
                return
            }

            // A present verifyBinary is necessary but not sufficient: a
            // half-completed package install can leave the components the
            // start command launches (window manager, panel, …) missing,
            // so the desktop "installs" then renders a blank screen (#254).
            // Reject that loudly, naming what's missing, instead of writing
            // the installed marker for a broken desktop.
            val missingComponents = missingDesktopBinaries(activeRootfsDir, de.extraBinaries)
            if (missingComponents.isNotEmpty()) {
                val names = missingComponents.joinToString(", ") { it.substringAfterLast('/') }
                val message = "${de.label} installed ${de.verifyBinary.substringAfterLast('/')} " +
                    "but these components are missing: $names. The package install may have been " +
                    "interrupted — tap Install again to resume from cached packages."
                installLogRepository.logEvent(
                    distroId = distro.id,
                    phase = "DePackage:${de.spec.id}",
                    deId = de.spec.id,
                    exit = installExit,
                    ok = false,
                    message = message,
                    logTail = installOutput.takeLast(1500),
                )
                _desktopState.value = DesktopSetupState.Error(
                    phase = DePhase.Packages,
                    message = message,
                    logTail = installOutput.takeLast(1500),
                )
                return
            }
            installLogRepository.logEvent(
                distroId = distro.id,
                phase = "DePackage:${de.spec.id}",
                deId = de.spec.id,
                exit = installExit,
                ok = true,
                message = "Packages installed",
            )

            Log.d(TAG, "${de.label} packages installed")
            // The "installed" markers (.haven-desktop list + per-DE marker)
            // are written at the END of setupDesktop, after config succeeds —
            // NOT here — so installedDesktops/list_desktop_environments don't
            // report this DE while config still runs or if config later fails.
            // (state-reporting lag fix)
            }

            if (de.spec.launch is LaunchSpec.X11Vnc) {
                _desktopState.value = DesktopSetupState.Installing("Configuring VNC...", de)

                // Write VNC password — use a temp file to avoid leaking
                // the password in process arguments (visible in /proc)
                runCommandInProot("mkdir -p /root/.vnc")
                if (vncPassword.isNotEmpty()) {
                    val tmpPwd = File(activeRootfsDir, "root/.vnc/.pwd_tmp")
                    try {
                        tmpPwd.writeText(vncPassword)
                    } finally { /* deleted below after use */ }
                    val (pwdOut, pwdExit) = runCommandInProot(
                        "vncpasswd -f < /root/.vnc/.pwd_tmp > /root/.vnc/passwd && chmod 600 /root/.vnc/passwd; rm -f /root/.vnc/.pwd_tmp"
                    )
                    tmpPwd.delete() // also delete from host side
                    Log.d(TAG, "vncpasswd exit=$pwdExit output=$pwdOut")
                    val passwdFile = File(activeRootfsDir, "root/.vnc/passwd")
                    Log.d(TAG, "passwd file exists=${passwdFile.exists()} size=${passwdFile.length()}")
                    // Store encrypted for the VNC viewer to use on subsequent starts
                    storedVncPassword = vncPassword
                } else {
                    // No password — remove any existing passwd file and stored VNC secret so server + viewer agree on None
                    File(activeRootfsDir, "root/.vnc/passwd").delete()
                    File(activeRootfsDir, "root/.haven-vnc-password").delete()
                    storedVncPassword = null
                    Log.d(TAG, "No VNC password set, using SecurityTypes None")
                }

                // Write xstartup
                runCommandInProot("""cat > /root/.vnc/xstartup << 'XEOF'
#!/bin/sh
unset SESSION_MANAGER
unset DBUS_SESSION_BUS_ADDRESS
exec startxfce4
XEOF
chmod +x /root/.vnc/xstartup""")
            }

            // Seed minimum-viable config files (Phase 4 nested wlroots
            // compositors need at least a headless output declaration to
            // render anything). Write-if-absent so user edits survive a
            // re-install, and mirror `root/...` entries into a configured
            // non-root guest user's `$HOME/...` (#718, #840) so Sway/Hyprland/niri
            // read the headless config instead of `/etc/sway/config` (which
            // leaves HEADLESS-1 DPMS-off on wlroots 0.19+).
            val guestUser = ensureGuestUser(activeRootfsDir, activeDistroId)
            for ((relPath, content) in de.spec.configSeed) {
                for (seedPath in configSeedPathsForGuestUser(relPath, guestUser)) {
                    val target = File(activeRootfsDir, seedPath)
                    if (target.exists()) {
                        Log.d(TAG, "[de-config ${de.spec.id}] keeping existing $seedPath")
                        continue
                    }
                    target.parentFile?.mkdirs()
                    target.writeText(content)
                    Log.d(TAG, "[de-config ${de.spec.id}] seeded $seedPath (${content.length} bytes)")
                }
            }

            // Nested-Wayland DEs (Sway / Hyprland / Niri) need the
            // wayvnc capture-fallback shim staged in the rootfs so the
            // launch script's LD_PRELOAD picks it up. The shim blocks
            // ext-image-copy-capture-v1 from wayvnc so it falls back to
            // zwlr_screencopy, which the wlroots headless backend
            // actually advertises buffer formats for. Overwrite on each
            // install so a Haven update can ship a newer shim without
            // user intervention.
            if (de.spec.launch is LaunchSpec.NestedWayland) {
                stageWayvncShim(de)

                // Seed fuzzel + foot configs and a small .desktop set so
                // the auto-launched fuzzel picker has something to show
                // on first connect. labwc-native uses writeDesktopConfigs
                // for the same purpose; the nested-Wayland flow doesn't
                // call that path because it pulls in waybar / labwc-menu
                // bits that don't apply.
                writeNestedWaylandFuzzelConfig()

                // Replace a too-old packaged wayvnc with a pinned source
                // build (#473). Debian trixie's 0.9.1 SIGSEGVs on roughly
                // one app-window launch in three and upstream will not fix
                // an old version; 0.10.1 does not. The script gates itself
                // on the installed version, so this is a sub-second no-op
                // wherever the distro already ships >= 0.10 — but it is a
                // multi-minute compile where it doesn't, hence its own
                // progress step rather than silence.
                //
                // Deliberately non-fatal: if the build fails the guest is
                // left with the distro's wayvnc, which is exactly what it
                // would have had anyway. A desktop that mostly works beats
                // an install marked failed.
                stageWayvncBuildScript()
        stageQemu11BuildScript()
                _desktopState.value = DesktopSetupState.Installing("Checking wayvnc version...", de)
                // Bounded, unlike the rest: this compiles wayvnc from source
                // and is the one step a reporter watched sit at "Checking
                // wayvnc version..." with nothing running in the guest behind
                // it (#503). It is already best-effort — a failure leaves the
                // distro's own wayvnc in place — so a bound costs nothing that
                // waiting forever was buying.
                val (wayvncOut, wayvncExit) =
                    runCommandInProot(wayvncBuildCommand, timeoutMs = WAYVNC_BUILD_TIMEOUT_MS)
                if (wayvncExit != 0) {
                    Log.w(
                        TAG,
                        "[wayvnc-build] failed (exit $wayvncExit) — " +
                            "keeping the packaged wayvnc: ${wayvncOut.takeLast(500)}",
                    )
                    installLogRepository.logEvent(
                        distroId = activeDistro.id,
                        phase = "DeConfig:${de.spec.id}",
                        deId = de.spec.id,
                        exit = wayvncExit,
                        ok = false,
                        message = if (wayvncExit == -1) {
                            "wayvnc source build exceeded ${WAYVNC_BUILD_TIMEOUT_MS / 60_000} " +
                                "minutes and was stopped; using the distro's wayvnc"
                        } else {
                            "wayvnc source build failed; using the distro's wayvnc"
                        },
                    )
                } else {
                    Log.d(TAG, "[wayvnc-build] ${wayvncOut.trim().takeLast(300)}")
                }
            }

            Log.d(TAG, "[de-config ${de.spec.id}] complete")
            // Flag the DE installed only now that packages AND config both
            // succeeded — this is the authoritative signal installedDesktopsFor
            // reads, so the catalog never reports a DE that's still installing
            // (apt may have unpacked its binary) or one whose config failed.
            File(activeRootfsDir, "root").mkdirs()
            File(activeRootfsDir, "root/.haven-desktop")
                .writeText((installedDesktops + de).joinToString("\n") { it.name })
            File(activeRootfsDir, "root/.haven-desktop-config-version")
                .writeText("$DESKTOP_CONFIG_SCHEMA_VERSION\n")
            if (de.verifyBinary.startsWith("root/.haven-")) {
                File(activeRootfsDir, de.verifyBinary).writeText(de.name)
            }
            bumpCatalogRev()
            installLogRepository.logEvent(
                distroId = activeDistro.id,
                phase = "DeConfig:${de.spec.id}",
                deId = de.spec.id,
                exit = 0,
                ok = true,
                message = "${de.label} setup complete",
            )
            _desktopState.value = DesktopSetupState.Complete
        } catch (e: Exception) {
            Log.e(TAG, "[de-setup ${de.spec.id}] failed", e)
            installLogRepository.logEvent(
                distroId = activeDistro.id,
                phase = "DeConfig:${de.spec.id}",
                deId = de.spec.id,
                ok = false,
                message = e.message ?: "Setup failed",
            )
            _desktopState.value = DesktopSetupState.Error(
                phase = DePhase.VncConfig,
                message = e.message ?: "Setup failed",
                logTail = "",
            )
        }
    }

    /**
     * Install optional desktop add-ons (panel, file manager, etc.) into the PRoot rootfs.
     * Packages are installed via apk and config files are written for labwc integration.
     */
    suspend fun installAddons(addons: Set<DesktopAddon>) {
        if (addons.isEmpty()) {
            // Remove addons marker and configs if user unchecked everything
            File(activeRootfsDir, "root/.haven-addons").delete()
            return
        }

        try {
            _desktopState.value = DesktopSetupState.Installing("Installing desktop features...")

            val ops = PackageOps.forFamily(activeDistro.family)
            val packages = addons.flatMap { it.packages.split(" ").filter { p -> p.isNotBlank() } }
            val (installOutput, installExit) = runInstallWithSelfRepair(ops, packages)
            Log.d(TAG, "addon install exit=$installExit output(last 300)=${installOutput.takeLast(300)}")

            writeDesktopConfigs()

            // Write marker
            File(activeRootfsDir, "root/.haven-addons")
                .writeText(addons.joinToString("\n") { it.name })
            Log.d(TAG, "Desktop addons installed: ${addons.map { it.name }}")

            _desktopState.value = DesktopSetupState.Complete
        } catch (e: Exception) {
            Log.e(TAG, "[addon-install] failed", e)
            _desktopState.value = DesktopSetupState.Error(
                phase = DePhase.Packages,
                message = e.message ?: "Addon install failed",
                logTail = "",
            )
        }
    }

    /**
     * Uninstall a desktop environment from the PRoot rootfs.
     * Removes packages and updates the marker file.
     */
    /**
     * Re-seed a DE's [configSeed] files when the on-disk copy is missing
     * OR still carries a superseded Haven default (matched by
     * [DesktopEnvironmentSpec.legacyConfigMarkers]). Called at launch so
     * a config fix reaches existing installs whose write-if-absent config
     * would otherwise stay frozen — without clobbering user edits, since
     * a config that no longer contains a legacy marker is left alone.
     * No-op for DEs with an empty configSeed.
     */
    /**
     * Copy the wayvnc capture-fallback shim from APK assets into the rootfs,
     * overwriting any existing copy. Called both at install time and on every
     * desktop start (via [migrateDesktopConfigs]) so a Haven update that ships
     * a newer/fixed shim reaches existing installs without a reinstall — e.g.
     * the v5.43.8 musl-compat rebuild (#162): the install-time copy alone left
     * the old glibc-fortify shim in place on Alpine, where it failed to
     * relocate `__fprintf_chk`.
     */
    /**
     * Resolve the Android asset ABI (`arm64-v8a`, `x86_64`, `armeabi-v7a`) matching
     * [rootfsDir]'s ELF architecture when foreign (#718), falling back to the host's
     * [Build.SUPPORTED_ABIS]. Without this, an `x86_64` rootfs running under `qemu-user`
     * on an ARM64 phone had the `arm64-v8a` `libhaven_wayvnc_shim.so` staged into its
     * `LD_PRELOAD`, which the `x86_64` dynamic linker cannot load.
     */
    private fun guestAbiFor(rootfsDir: File): String? {
        val markerAbi = runCatching {
            File(rootfsDir, ROOTFS_ARCH_MARKER).readText().trim()
        }.getOrNull()?.takeIf { it.isNotEmpty() }
        val rootfsArch = markerAbi?.let { abi -> Arch.entries.firstOrNull { it.abi == abi } }
            ?: detectRootfsArch(rootfsDir)
        rootfsArch?.abi?.let { abi ->
            if (abi == "arm64-v8a" || abi == "x86_64" || abi == "armeabi-v7a") return abi
        }
        return (android.os.Build.SUPPORTED_ABIS ?: emptyArray()).firstOrNull {
            it == "arm64-v8a" || it == "x86_64" || it == "armeabi-v7a"
        }
    }

    private fun stageWayvncShim(de: DesktopEnvironment) {
        if (de.spec.launch !is LaunchSpec.NestedWayland) return
        val abi = guestAbiFor(activeRootfsDir)
        if (abi == null) {
            Log.w(TAG, "[de-config ${de.spec.id}] no wayvnc shim asset for ABI ${android.os.Build.SUPPORTED_ABIS?.toList().orEmpty()}")
            return
        }
        val asset = "wayvnc-shim/$abi/libhaven_wayvnc_shim.so"
        val target = File(activeRootfsDir, "usr/local/lib/haven/libhaven_wayvnc_shim.so")
        target.parentFile?.mkdirs()
        try {
            context.assets.open(asset).use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            target.setReadable(true, false)
            Log.d(TAG, "[de-config ${de.spec.id}] staged wayvnc shim from $asset (${target.length()} bytes)")
        } catch (e: Exception) {
            Log.w(TAG, "[de-config ${de.spec.id}] failed to stage wayvnc shim: ${e.message}")
        }
    }

    /**
     * Stage the haven-usb guest artifacts into the active rootfs:
     *  - `/usr/local/bin/haven-usb-probe`        (Slice-2 reachability probe)
     *  - `/usr/local/bin/haven-usb-serial`       (CDC-ACM serial<->PTY bridge)
     *  - `/usr/local/lib/haven/libhaven_usb.so`  (Slice-3 LD_PRELOAD/DllMap shim)
     *  - `/usr/local/bin/haven-hidraw-test`      (Slice-3 verification harness)
     *
     * Re-copies on every call so an app update refreshes them. Returns the
     * in-guest path of the probe (the Slice-2 entry point), or null if no asset
     * exists for this ABI. World-readable + executable so the fake-root guest
     * process can run them.
     */
    fun stageHavenUsbArtifacts(): String? {
        val abi = guestAbiFor(activeRootfsDir)
            ?: run { Log.w(TAG, "[haven-usb] no artifact for ABI ${android.os.Build.SUPPORTED_ABIS.toList()}"); return null }

        fun copy(assetRel: String, target: File, executable: Boolean): Boolean = try {
            target.parentFile?.mkdirs()
            context.assets.open("haven-usb/$abi/$assetRel").use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            target.setReadable(true, false)
            if (executable) target.setExecutable(true, false)
            Log.d(TAG, "[haven-usb] staged $assetRel (${target.length()} bytes)")
            true
        } catch (e: Exception) {
            Log.w(TAG, "[haven-usb] failed to stage $assetRel: ${e.message}")
            false
        }

        val probeOk = copy("haven-usb-probe", File(activeRootfsDir, "usr/local/bin/haven-usb-probe"), true)
        copy("haven-usb-serial", File(activeRootfsDir, "usr/local/bin/haven-usb-serial"), true)
        copy("libhaven_usb.so", File(activeRootfsDir, "usr/local/lib/haven/libhaven_usb.so"), false)
        copy("haven-hidraw-test", File(activeRootfsDir, "usr/local/bin/haven-hidraw-test"), true)
        return if (probeOk) "/usr/local/bin/haven-usb-probe" else null
    }

    /**
     * Stage the venus windowed-GL fix assets into the active rootfs:
     *  - /usr/local/share/haven/mesa-venus-fix/mesa-venus-gl.patch
     *  - /usr/local/share/haven/mesa-venus-fix/venus-vtest-coherency.patch
     *  - /usr/local/share/haven/mesa-venus-fix/build.sh
     *
     * These let the guest build a patched Mesa (libgallium + libEGL + the venus
     * ICD libvulkan_virtio) once per distro so windowed zink+venus GL both
     * PRESENTS over the wl_shm cage (platform_wayland.c routing → kopper sw-WSI)
     * and stops flickering: the per-frame UBO re-issued through the command
     * stream (zink), and — for geometry-animating scenes the UBO fix can't reach
     * — a guest CPU cache writeback of mapped host-visible memory before each
     * venus submit (the ICD patch), because venus host-visible memory isn't
     * reliably GPU-visible over vtest. Device-verified (project_virgl_cage_gpu_accel
     * R5/R6: static scenes 0% flat vs ~42%; jellyfish 24/24 vs 5/24 frames).
     * ABI-independent text; re-copied on every desktop start so an app update
     * refreshes the patch/script. The built+cached `.so` and `preload` under
     * /usr/local/lib/haven/mesa-venus-fix/ are NOT assets and are preserved.
     * Built only when explicitly triggered ([mesaVenusFixBuildCommand]); never
     * on the launch hot path. gpuPassthroughEnv LD_PRELOADs the cache if present.
     */
    fun stageMesaVenusFix() {
        val destDir = File(activeRootfsDir, "usr/local/share/haven/mesa-venus-fix")
        fun copy(name: String) = try {
            val target = File(destDir, name)
            target.parentFile?.mkdirs()
            context.assets.open("mesa-venus-fix/$name").use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            target.setReadable(true, false)
            Log.d(TAG, "[mesa-venus-fix] staged $name (${target.length()} bytes)")
        } catch (e: Exception) {
            Log.w(TAG, "[mesa-venus-fix] failed to stage $name: ${e.message}")
        }
        copy("mesa-venus-gl.patch")
        copy("venus-vtest-coherency.patch")
        copy("build.sh")
    }

    /** In-guest command that builds + caches the patched zink (idempotent, slow — ~20-40 min, needs network). */
    val mesaVenusFixBuildCommand: String get() = "sh /usr/local/share/haven/mesa-venus-fix/build.sh"

    /**
     * Stage the wayvnc-from-source build script into the active rootfs at
     * /usr/local/share/haven/wayvnc-build/build.sh.
     *
     * Why (#473): Debian trixie pins wayvnc 0.9.1, which SIGSEGVs on roughly
     * one app-window launch in three, and upstream declined to fix an old
     * version. 0.10.1 fixes it (8/8 launches, 0 SIGSEGV, device-measured).
     * The fix is packaged only in Debian forky/sid and Arch, and apt-pinning a
     * moving testing archive onto a user's stable guest is not something to do
     * for a display-server bug — so the three pinned tags are built instead.
     *
     * Text asset, ABI-independent; re-copied on every install so an app update
     * ships a newer pin without a reinstall. The script itself is the gate: it
     * exits without building when wayvnc is already >= 0.10, so distros that
     * ship a fixed version (Arch) and any future stable pay nothing.
     */
    fun stageWayvncBuildScript() {
        val target = File(activeRootfsDir, "usr/local/share/haven/wayvnc-build/build.sh")
        try {
            target.parentFile?.mkdirs()
            context.assets.open("wayvnc-build/build.sh").use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            target.setReadable(true, false)
            Log.d(TAG, "[wayvnc-build] staged build.sh (${target.length()} bytes)")
        } catch (e: Exception) {
            Log.w(TAG, "[wayvnc-build] failed to stage build.sh: ${e.message}")
        }
    }

    /**
     * In-guest command that builds wayvnc 0.10.1 from pinned source when the
     * distro's own is too old. Idempotent and self-gating — a no-op in well
     * under a second on a guest that already has >= 0.10.
     */
    val wayvncBuildCommand: String get() = "sh /usr/local/share/haven/wayvnc-build/build.sh"

    /**
     * Stage the QEMU 11.1.3 + virglrenderer (Venus socket bridge) build assets
     * into the active rootfs at `/usr/local/share/haven/qemu11-build/` (#829).
     */
    fun stageQemu11BuildScript() {
        val destDir = File(activeRootfsDir, "usr/local/share/haven/qemu11-build")
        fun copy(name: String) = try {
            destDir.mkdirs()
            val target = File(destDir, name)
            context.assets.open("qemu11-build/$name").use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            target.setReadable(true, false)
            Log.d(TAG, "[qemu11-build] staged $name (${target.length()} bytes)")
        } catch (e: Exception) {
            Log.w(TAG, "[qemu11-build] failed to stage $name: ${e.message}")
        }
        copy("build.sh")
        copy("qemu-egl-surfaceless.patch")
    }

    /** In-guest command that builds QEMU 11.1.3 + virglrenderer into `/opt/qemu11` (#829). */
    val qemu11BuildCommand: String get() = "sh /usr/local/share/haven/qemu11-build/build.sh"

    /** Absolute in-guest path of the LD_PRELOAD list written by [mesaVenusFixBuildCommand]. */
    val mesaVenusFixPreloadPath: String get() = "/usr/local/lib/haven/mesa-venus-fix/preload"

    /** Absolute in-guest path of the LD_PRELOAD/DllMap shim staged by [stageHavenUsbArtifacts]. */
    val havenUsbShimGuestPath: String get() = "/usr/local/lib/haven/libhaven_usb.so"

    /** Absolute in-guest path of the CDC-ACM serial<->PTY bridge staged by [stageHavenUsbArtifacts]. */
    val havenUsbSerialGuestPath: String get() = "/usr/local/bin/haven-usb-serial"

    /**
     * Stage the GPS guest helper into the active rootfs at
     * /usr/local/bin/haven-gps. Text asset, ABI-independent; re-copied on
     * every attach (the stageHavenUsbArtifacts idiom) so an app update
     * refreshes it. Returns the in-guest path, or null if there is no active
     * rootfs — the bridge itself doesn't depend on staging.
     */
    fun stageHavenGpsArtifacts(): String? {
        // Only stage into a rootfs that exists; activeRootfsDir is computed
        // and may point at an uninstalled distro's (not-yet-created) dir.
        if (!activeRootfsDir.isDirectory) {
            Log.w(TAG, "[haven-gps] no active rootfs; helper not staged")
            return null
        }
        val target = File(activeRootfsDir, "usr/local/bin/haven-gps")
        return try {
            target.parentFile?.mkdirs()
            context.assets.open("haven-gps/haven-gps").use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            target.setReadable(true, false)
            target.setExecutable(true, false)
            Log.d(TAG, "[haven-gps] staged haven-gps (${target.length()} bytes)")
            "/usr/local/bin/haven-gps"
        } catch (e: Exception) {
            Log.w(TAG, "[haven-gps] failed to stage haven-gps: ${e.message}")
            null
        }
    }

    /** Absolute in-guest path of the NMEA→PTY helper staged by [stageHavenGpsArtifacts]. */
    val havenGpsHelperGuestPath: String get() = "/usr/local/bin/haven-gps"

    /**
     * Stage the guest notification helper into the active rootfs at
     * /usr/local/bin/haven-notify (#851). Text asset, ABI-independent;
     * re-copied on every attach/session start (the stageHavenGpsArtifacts
     * idiom) so an app update refreshes it. Returns the in-guest path, or null
     * if there is no active rootfs — the bridge itself doesn't depend on staging.
     */
    fun stageHavenNotifyArtifacts(): String? {
        if (!activeRootfsDir.isDirectory) {
            Log.w(TAG, "[haven-notify] no active rootfs; helper not staged")
            return null
        }
        val target = File(activeRootfsDir, "usr/local/bin/haven-notify")
        return try {
            target.parentFile?.mkdirs()
            context.assets.open("haven-notify/haven-notify").use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            target.setReadable(true, false)
            target.setExecutable(true, false)
            Log.d(TAG, "[haven-notify] staged haven-notify (${target.length()} bytes)")
            "/usr/local/bin/haven-notify"
        } catch (e: Exception) {
            Log.w(TAG, "[haven-notify] failed to stage haven-notify: ${e.message}")
            null
        }
    }

    /** Absolute in-guest path of the notification helper staged by [stageHavenNotifyArtifacts]. */
    val havenNotifyHelperGuestPath: String get() = "/usr/local/bin/haven-notify"

    fun migrateDesktopConfigs(de: DesktopEnvironment) {
        // Refresh the shim on every start so an app update's newer shim
        // replaces a stale one in an existing rootfs (#162).
        stageWayvncShim(de)
        // Refresh the venus GL coherency-fix assets too (patch + build script);
        // the built .so cache under the same dir is preserved.
        stageMesaVenusFix()
        // Keep the wayvnc build script current too, so an app update ships a
        // newer pin to an existing rootfs (#473). Staging only — this method
        // runs on every desktop start and is not suspending, and the build is
        // minutes long on a guest that needs it. An existing install therefore
        // keeps its old wayvnc until the DE is reinstalled or the user runs
        // the staged script themselves.
        stageWayvncBuildScript()
        stageQemu11BuildScript()
        val guestUser = ensureGuestUser(activeRootfsDir, activeDistroId)
        val homeDirs = buildList {
            add(File(activeRootfsDir, "root"))
            if (!guestUser.isRoot) {
                add(File(activeRootfsDir, guestUser.home.trimStart('/')))
            }
        }
        for (homeDir in homeDirs) {
            File(homeDir, ".cache").mkdirs()
            File(homeDir, ".config").mkdirs()
        }
        for ((relPath, content) in de.spec.configSeed) {
            for (seedPath in configSeedPathsForGuestUser(relPath, guestUser)) {
                val target = File(activeRootfsDir, seedPath)
                val existing = if (target.exists()) {
                    runCatching { target.readText() }.getOrNull()
                } else null
                if (existing == content) continue
                val staleHavenSwayDefault = de == DesktopEnvironment.SWAY &&
                    existing != null &&
                    existing.startsWith("# Haven nested-wayland default config") &&
                    (!existing.contains("output HEADLESS-1 dpms on") || !existing.contains("1280x720@60Hz"))
                val migrate = existing != null &&
                    (staleHavenSwayDefault || de.spec.legacyConfigMarkers.any { existing.contains(it) })
                if (existing == null || migrate) {
                    target.parentFile?.mkdirs()
                    target.writeText(content)
                    Log.d(
                        TAG,
                        "[de-config ${de.spec.id}] ${if (migrate) "migrated" else "seeded"} " +
                            "$seedPath (${content.length} bytes)",
                    )
                }
            }
        }
        if (de.spec.launch is LaunchSpec.NestedWayland) {
            for (homeDir in homeDirs) {
                val fuzzelFile = File(homeDir, ".config/fuzzel/fuzzel.ini")
                if (fuzzelFile.exists() &&
                    runCatching { fuzzelFile.readText().contains("launch-prefix=") }.getOrDefault(false)
                ) {
                    fuzzelFile.delete()
                }
            }
            writeNestedWaylandFuzzelConfig(overwriteExisting = false)
        }
        runCatching {
            val stamp = File(activeRootfsDir, "root/.haven-desktop-config-version")
            stamp.parentFile?.mkdirs()
            stamp.writeText("$DESKTOP_CONFIG_SCHEMA_VERSION\n")
        }
    }

    private fun configSeedPathsForGuestUser(relPath: String, guestUser: GuestUserSpec): List<String> =
        if (!guestUser.isRoot && relPath.startsWith("root/")) {
            listOf(relPath, "${guestUser.home.trimStart('/')}/${relPath.removePrefix("root/")}")
        } else {
            listOf(relPath)
        }

    suspend fun uninstallDesktop(de: DesktopEnvironment) {
        try {
            _desktopState.value = DesktopSetupState.Installing("Removing ${de.label}...", de)
            val distro = activeDistro
            val ops = PackageOps.forFamily(distro.family)
            val pkgs = de.spec.packagesPerFamily[distro.family]
                ?: error("${de.spec.id} has no package list for ${distro.family}")
            // Snapshot the other installed desktops BEFORE removing anything:
            // once a shared package is gone the detection binary check flips
            // the sibling to "uninstalled", so both this retain-set and the
            // marker rewrite must be computed from the pre-removal state. (#368)
            val others = installedDesktops - de
            val toRemove = desktopPackagesToRemove(
                targetPackages = pkgs,
                otherInstalledPackages = others.map { it.spec.packagesPerFamily[distro.family] ?: emptyList() },
            )
            if (toRemove.isNotEmpty()) {
                val (output, exit) = runCommandInProot(ops.removeCmd(toRemove))
                Log.d(TAG, "remove ${de.label}: removing $toRemove exit=$exit output(last 300)=${output.takeLast(300)}")
            } else {
                Log.d(TAG, "remove ${de.label}: all packages shared with ${others.map { it.name }}, none removed")
            }

            val marker = File(activeRootfsDir, "root/.haven-desktop")
            marker.parentFile?.mkdirs()
            if (others.isEmpty()) {
                // Keep an empty marker file (`""`) rather than deleting it (#718):
                // [installedDesktopsInRootfs] treats a missing marker as a legacy
                // pre-marker rootfs and falls back to binary probing (`usr/bin/xterm`,
                // etc.), which falsely marks uninstalled desktops as installed whenever
                // a shared binary like `xterm` remains on disk.
                marker.writeText("")
            } else {
                marker.writeText(others.joinToString("\n") { it.name })
            }
            // Remove DE-specific marker file
            if (de.verifyBinary.startsWith("root/.haven-")) {
                File(activeRootfsDir, de.verifyBinary).delete()
            }
            bumpCatalogRev()
            Log.d(TAG, "${de.label} uninstalled, remaining: ${others.map { it.name }}")
            _desktopState.value = DesktopSetupState.Complete
        } catch (e: Exception) {
            Log.e(TAG, "[de-uninstall ${de.spec.id}] failed", e)
            _desktopState.value = DesktopSetupState.Error(
                phase = DePhase.Packages,
                message = e.message ?: "Uninstall failed",
                logTail = "",
            )
        }
    }

    /** Write mobile-optimized config files for waybar, fuzzel, and labwc menu. */
    /**
     * Configs the Phase-4 nested-Wayland compositors (Sway / Hyprland /
     * Niri) need so the auto-launched `fuzzel` picker has visible
     * entries on first connect. Distinct from the labwc-native
     * [writeDesktopConfigs] path: no waybar, no labwc menu, no
     * `launch-prefix=/usr/local/bin/launch` (that script doesn't exist
     * in the rootfs and would crash the picker on a selection).
     *
     * Always-on entries: foot (terminal), htop. Conditional entries:
     * thunar, mousepad, imv-wayland, mpv if those binaries are
     * present in the rootfs at config time.
     */
    private fun writeNestedWaylandFuzzelConfig(overwriteExisting: Boolean = true) {
        val rootfsDir = activeRootfsDir
        val guestUser = ensureGuestUser(rootfsDir, activeDistroId)
        val homeDirs = buildList {
            add(File(rootfsDir, "root"))
            if (!guestUser.isRoot) {
                add(File(rootfsDir, guestUser.home.trimStart('/')))
            }
        }

        val fuzzelIni = """
            |[main]
            |font=Noto Sans:size=14
            |width=30
            |lines=12
            |prompt=>
            |layer=overlay
            """.trimMargin()
        val footIni = """
            |[main]
            |font=monospace:size=11
            |pad=2x2
            |
            |[csd]
            |preferred=none
            """.trimMargin()

        for (homeDir in homeDirs) {
            File(homeDir, ".cache").mkdirs()
            // fuzzel — large enough text for VNC at 1280x720; no
            // launch-prefix because the labwc /usr/local/bin/launch hook
            // isn't shipped (would crash on every selection).
            val fuzzelFile = File(homeDir, ".config/fuzzel/fuzzel.ini")
            if (overwriteExisting || !fuzzelFile.exists()) {
                fuzzelFile.parentFile?.mkdirs()
                fuzzelFile.writeText(fuzzelIni)
            }
            // foot — borderless, mobile-friendly font size.
            val footFile = File(homeDir, ".config/foot/foot.ini")
            if (overwriteExisting || !footFile.exists()) {
                footFile.parentFile?.mkdirs()
                footFile.writeText(footIni)
            }
        }

        // .desktop entries — write to both user and system dirs so
        // fuzzel finds them regardless of $XDG_DATA_HOME / $XDG_DATA_DIRS.
        val userAppsDirs = homeDirs.map { File(it, ".local/share/applications").apply { mkdirs() } }
        val sysAppsDir = File(rootfsDir, "usr/share/applications").apply { mkdirs() }
        val entries = mutableMapOf(
            "foot.desktop" to """
                |[Desktop Entry]
                |Name=Terminal
                |Exec=foot
                |Icon=utilities-terminal
                |Type=Application
                |Categories=System;TerminalEmulator;
                """.trimMargin(),
            "htop.desktop" to """
                |[Desktop Entry]
                |Name=System Monitor
                |Exec=foot -e htop
                |Icon=utilities-system-monitor
                |Type=Application
                |Categories=System;Monitor;
                """.trimMargin(),
        )
        data class AppEntry(val file: String, val binary: String, val content: String)
        val conditional = listOf(
            AppEntry("thunar.desktop", "usr/bin/thunar", """
                |[Desktop Entry]
                |Name=File Manager
                |Exec=thunar
                |Icon=system-file-manager
                |Type=Application
                |Categories=System;FileManager;
                """.trimMargin()),
            AppEntry("mousepad.desktop", "usr/bin/mousepad", """
                |[Desktop Entry]
                |Name=Text Editor
                |Exec=mousepad
                |Icon=accessories-text-editor
                |Type=Application
                |Categories=Utility;TextEditor;
                """.trimMargin()),
            AppEntry("imv.desktop", "usr/bin/imv-wayland", """
                |[Desktop Entry]
                |Name=Image Viewer
                |Exec=imv-wayland
                |Icon=image-x-generic
                |Type=Application
                |Categories=Graphics;Viewer;
                """.trimMargin()),
            AppEntry("mpv.desktop", "usr/bin/mpv", """
                |[Desktop Entry]
                |Name=Media Player
                |Exec=mpv --player-operation-mode=pseudo-gui
                |Icon=multimedia-video-player
                |Type=Application
                |Categories=AudioVideo;Video;
                """.trimMargin()),
        )
        for (app in conditional) {
            if (File(rootfsDir, app.binary).exists()) entries[app.file] = app.content
        }
        for ((name, content) in entries) {
            userAppsDirs.forEach { dir -> File(dir, name).writeText(content) }
            File(sysAppsDir, name).writeText(content)
        }
        Log.d(TAG, "Seeded fuzzel + ${entries.size} .desktop entries for nested-Wayland")
    }

    private fun writeDesktopConfigs() {
        val rootfsDir = activeRootfsDir
        val root = File(rootfsDir, "root")

        // waybar config — Xfce-style panel with quick-launch buttons and system info
        File(root, ".config/waybar").mkdirs()
        File(root, ".config/waybar/config").writeText(
            """
            |{
            |    "layer": "top",
            |    "position": "bottom",
            |    "height": 26,
            |    "spacing": 0,
            |    "modules-left": [
            |        "custom/apps",
            |        "custom/terminal",
            |        "custom/files",
            |        "custom/editor"
            |    ],
            |    "modules-center": [],
            |    "modules-right": [
            |        "cpu",
            |        "memory",
            |        "clock"
            |    ],
            |    "custom/apps": {
            |        "format": "Apps",
            |        "on-click": "fuzzel"
            |    },
            |    "custom/terminal": {
            |        "format": "Terminal",
            |        "on-click": "xfce4-terminal || foot"
            |    },
            |    "custom/files": {
            |        "format": "Files",
            |        "on-click": "thunar || foot -e ls"
            |    },
            |    "custom/editor": {
            |        "format": "Edit",
            |        "on-click": "mousepad"
            |    },
            |    "cpu": {
            |        "format": "CPU {usage}%",
            |        "interval": 5,
            |        "tooltip": true
            |    },
            |    "memory": {
            |        "format": "RAM {percentage}%",
            |        "interval": 5,
            |        "tooltip-format": "{used:0.1f}G / {total:0.1f}G"
            |    },
            |    "clock": {
            |        "format": "{:%H:%M}",
            |        "format-alt": "{:%a %d %b %H:%M}",
            |        "tooltip-format": "<tt>{calendar}</tt>"
            |    }
            |}
            """.trimMargin()
        )
        File(root, ".config/waybar/style.css").writeText(
            """
            |* {
            |    font-family: "Noto Sans", sans-serif;
            |    font-size: 13px;
            |    min-height: 0;
            |}
            |window#waybar {
            |    background-color: rgba(43, 48, 59, 0.95);
            |    color: #d8dee9;
            |    border-top: 1px solid rgba(100, 114, 125, 0.4);
            |}
            |button {
            |    border: none;
            |    border-radius: 0;
            |}
            |button:hover {
            |    background: rgba(255, 255, 255, 0.1);
            |}
            |#custom-apps {
            |    padding: 0 8px;
            |    font-weight: bold;
            |    background-color: rgba(94, 129, 172, 0.3);
            |    border-right: 1px solid rgba(100, 114, 125, 0.3);
            |}
            |#custom-apps:hover {
            |    background-color: rgba(94, 129, 172, 0.5);
            |}
            |#custom-terminal, #custom-files, #custom-editor {
            |    padding: 0 12px;
            |}
            |#cpu, #memory {
            |    padding: 0 10px;
            |    color: #a3be8c;
            |}
            |#memory {
            |    color: #ebcb8b;
            |}
            |#clock {
            |    padding: 0 8px;
            |    font-weight: bold;
            |}
            """.trimMargin()
        )

        // fuzzel config — large font for touch
        File(root, ".config/fuzzel").mkdirs()
        File(root, ".config/fuzzel/fuzzel.ini").writeText(
            """
            |[main]
            |font=Noto Sans:size=11
            |width=30
            |lines=15
            |prompt=>
            |layer=overlay
            |launch-prefix=/usr/local/bin/launch
            """.trimMargin()
        )

        // foot terminal config — no title bar (SSD wastes space on mobile)
        File(root, ".config/foot").mkdirs()
        File(root, ".config/foot/foot.ini").writeText(
            """
            |[main]
            |font=monospace:size=11
            |pad=2x2
            |
            |[csd]
            |preferred=none
            """.trimMargin()
        )

        writeLabwcMenu()

        // .desktop files so fuzzel has something to show.
        // Write to both user and system dirs — fuzzel may not resolve
        // $HOME inside dbus-run-session depending on environment.
        val appsDir = File(root, ".local/share/applications").apply { mkdirs() }
        val sysAppsDir = File(rootfsDir, "usr/share/applications").apply { mkdirs() }
        // Always-available entries
        val desktopEntries = mutableMapOf(
            "foot.desktop" to """
                |[Desktop Entry]
                |Name=Terminal
                |Exec=foot
                |Icon=utilities-terminal
                |Type=Application
                |Categories=System;TerminalEmulator;
                """.trimMargin(),
            "htop.desktop" to """
                |[Desktop Entry]
                |Name=System Monitor
                |Exec=foot -e htop
                |Icon=utilities-system-monitor
                |Type=Application
                |Categories=System;Monitor;
                """.trimMargin(),
        )

        // Conditional entries — only written if the binary exists
        data class AppEntry(val file: String, val binary: String, val content: String)
        val conditionalApps = listOf(
            AppEntry("thunar.desktop", "usr/bin/thunar", """
                |[Desktop Entry]
                |Name=File Manager
                |Exec=thunar
                |Icon=system-file-manager
                |Type=Application
                |Categories=System;FileManager;
                """.trimMargin()),
            AppEntry("mousepad.desktop", "usr/bin/mousepad", """
                |[Desktop Entry]
                |Name=Text Editor
                |Exec=mousepad
                |Icon=accessories-text-editor
                |Type=Application
                |Categories=Utility;TextEditor;
                """.trimMargin()),
            AppEntry("imv.desktop", "usr/bin/imv-wayland", """
                |[Desktop Entry]
                |Name=Image Viewer
                |Exec=imv-wayland
                |Icon=image-x-generic
                |Type=Application
                |Categories=Graphics;Viewer;
                |MimeType=image/png;image/jpeg;image/gif;image/bmp;image/webp;
                """.trimMargin()),
            AppEntry("mpv.desktop", "usr/bin/mpv", """
                |[Desktop Entry]
                |Name=Media Player
                |Exec=mpv --player-operation-mode=pseudo-gui
                |Icon=multimedia-video-player
                |Type=Application
                |Categories=AudioVideo;Video;
                |MimeType=video/mp4;video/webm;audio/mp3;audio/ogg;
                """.trimMargin()),
        )
        for (app in conditionalApps) {
            if (File(rootfsDir, app.binary).exists()) {
                desktopEntries[app.file] = app.content
            }
        }

        for ((name, content) in desktopEntries) {
            File(appsDir, name).writeText(content)
            File(sysAppsDir, name).writeText(content)
        }

        Log.d(TAG, "Desktop config files written")
    }

    /** Write labwc right-click desktop menu. References apps that may or may not be installed. */
    private fun writeLabwcMenu() {
        val labwcDir = File(activeRootfsDir, "root/.config/labwc")
        labwcDir.mkdirs()
        File(labwcDir, "menu.xml").writeText(
            """
            |<?xml version="1.0" ?>
            |<openbox_menu>
            |  <menu id="root-menu" label="">
            |    <item label="Terminal"><action name="Execute" command="foot"/></item>
            |    <item label="File Manager"><action name="Execute" command="thunar"/></item>
            |    <separator />
            |    <item label="Apps"><action name="Execute" command="fuzzel"/></item>
            |  </menu>
            |</openbox_menu>
            """.trimMargin()
        )
    }

    fun resetDesktopState() {
        _desktopState.value = DesktopSetupState.Idle
    }

    /**
     * Delete the rootfs to free space. Also cleans up any pre-issue-#162
     * legacy `alpine/` directory if the migration was skipped.
     */
    fun deleteRootfs() {
        if (!forceDeleteRecursively(activeRootfsDir)) {
            Log.w(TAG, "deleteRootfs: could not fully remove ${activeRootfsDir.absolutePath}")
        }
        // Belt-and-braces: if the legacy alpine/ dir was never renamed
        // (rare migration failure path), free it too.
        if (activeDistroId == DistroCatalog.DEFAULT_ID) {
            forceDeleteRecursively(File(context.filesDir, "proot/rootfs/alpine"))
        }
        _state.value = SetupState.NotInstalled
        bumpCatalogRev()
    }

    /**
     * Delete a specific distro's rootfs by id. If the deleted distro
     * was active, switches active to the first remaining installed
     * distro (or DEFAULT_ID if none remain) and re-evaluates ready
     * state. Used by the distro picker's per-row delete button —
     * the recovery path for a broken-state install.
     */
    fun deleteDistro(distroId: String) {
        if (ociContainerManagerInitialized) {
            runCatching { ociContainerManager.stopContainersForDistro(distroId) }
        }
        val dir = rootfsDirFor(distroId)
        if (!forceDeleteRecursively(dir)) {
            Log.w(TAG, "deleteDistro: could not fully remove ${dir.absolutePath}")
        }
        // Belt-and-braces: nuke the legacy alpine/ path if we were
        // asked to delete the default distro and it still exists
        // there too (one-off migration edge case).
        if (distroId == DistroCatalog.DEFAULT_ID) {
            forceDeleteRecursively(File(context.filesDir, "proot/rootfs/alpine"))
        }
        // #284: a user-imported distro is gone for good once deleted (no
        // pinned source to re-install from), so drop it from the registry
        // too — otherwise it lingers as a phantom catalog entry.
        if (!DistroCatalog.isBuiltin(distroId)) {
            persistCustomDistros(customDistros.filter { it.id != distroId })
        }
        clearGuestUsernameFor(distroId)
        if (activeDistroId == distroId) {
            reconcileActiveDistro()
        }
        _state.value = if (isReady) SetupState.Ready else SetupState.NotInstalled
        bumpCatalogRev()
        Log.d(TAG, "Deleted distro: $distroId")
    }

    companion object {
        private val GUEST_USERNAME_REGEX = Regex("^[a-z_][a-z0-9_-]{0,30}$")

        /**
         * Detect installed desktops in [rootfs] using `root/.haven-desktop` when
         * present, falling back to binary probing only for legacy rootfses that
         * predate the marker file (#718). An existing empty marker file (`""`)
         * means zero desktops are installed.
         */
        internal fun installedDesktopsInRootfs(rootfs: File): Set<DesktopEnvironment> {
            val markedNames = File(rootfs, "root/.haven-desktop").takeIf { it.exists() }
                ?.readText()?.lineSequence()
                ?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
            return DesktopEnvironment.entries.filter { de ->
                val binaryPresent = File(rootfs, de.verifyBinary).exists()
                if (markedNames != null) de.name in markedNames && binaryPresent else binaryPresent
            }.toSet()
        }

        /**
         * Normalize a POSIX username for non-root guest mode (#718).
         * Returns `""` (meaning `root`) if [raw] is blank, `"root"`, or does not
         * match `[a-z_][a-z0-9_-]{0,30}`.
         */
        fun sanitizeGuestUsername(raw: String): String {
            val clean = raw.trim().lowercase()
            if (clean.isEmpty() || clean == "root") return ""
            return if (GUEST_USERNAME_REGEX.matches(clean)) clean else ""
        }

        /**
         * Parse POSIX.1-2001 PAX extended header records (`"%d %s=%s\n"`) into
         * a keyword-to-value map (#721).
         */
        internal fun parsePaxExtendedHeader(data: ByteArray): Map<String, String> {
            val result = LinkedHashMap<String, String>()
            var pos = 0
            while (pos < data.size) {
                if (data[pos] == 0.toByte()) break
                var spaceIdx = pos
                while (spaceIdx < data.size && data[spaceIdx] != ' '.code.toByte()) {
                    spaceIdx++
                }
                if (spaceIdx >= data.size) break
                val lenStr = String(data, pos, spaceIdx - pos, Charsets.US_ASCII).trim()
                val recordLen = lenStr.toIntOrNull()
                val recordEnd = if (
                    recordLen != null &&
                    recordLen > (spaceIdx - pos + 1) &&
                    pos + recordLen <= data.size
                ) {
                    pos + recordLen
                } else {
                    var nl = spaceIdx + 1
                    while (nl < data.size && data[nl] != '\n'.code.toByte()) nl++
                    if (nl < data.size) nl + 1 else data.size
                }
                val payloadEnd = if (
                    recordEnd > spaceIdx + 1 &&
                    data[recordEnd - 1] == '\n'.code.toByte()
                ) {
                    recordEnd - 1
                } else {
                    recordEnd
                }
                var eqPos = spaceIdx + 1
                while (eqPos < payloadEnd && data[eqPos] != '='.code.toByte()) {
                    eqPos++
                }
                if (eqPos > spaceIdx + 1 && eqPos < payloadEnd) {
                    val key = String(data, spaceIdx + 1, eqPos - (spaceIdx + 1), Charsets.UTF_8)
                    val valueCharset = if (
                        key.startsWith("SCHILY.xattr.") || key.startsWith("RHT.security.")
                    ) {
                        Charsets.ISO_8859_1
                    } else {
                        Charsets.UTF_8
                    }
                    val value = String(data, eqPos + 1, payloadEnd - (eqPos + 1), valueCharset)
                    result[key] = value
                }
                pos = recordEnd
            }
            return result
        }

        /**
         * Sandbox environment overrides injected into PRoot shells, commands, and
         * desktop sessions (#718, #780, #827):
         * - `GLYCIN_DISABLE_SANDBOX=i-know-the-risks`: disables gdk-pixbuf2/glycin's
         *   `bwrap --unshare-all --seccomp` SVG loader inside PRoot (#718).
         * - `ELECTRON_DISABLE_SANDBOX=1`: disables Chromium/Electron user-namespace/SUID
         *   sandbox inside PRoot (#780).
         * - `MOZ_DISABLE_*_SANDBOX=1`: disables Mozilla's seccomp-bpf child-process
         *   sandboxes (`Content`, `GMP`, `RDD`, `Socket`, `Utility`), which SIGSEGV
         *   immediately under `qemu-user` foreign-arch emulation (e.g. `archlinux-x86_64`
         *   in Sway) and fail when `LD_PRELOAD` shims are active (#827).
         */
        val PROOT_SANDBOX_ENV: List<String> = listOf(
            "GLYCIN_DISABLE_SANDBOX=i-know-the-risks",
            "ELECTRON_DISABLE_SANDBOX=1",
            "MOZ_DISABLE_CONTENT_SANDBOX=1",
            "MOZ_DISABLE_GMP_SANDBOX=1",
            "MOZ_DISABLE_RDD_SANDBOX=1",
            "MOZ_DISABLE_SOCKET_PROCESS_SANDBOX=1",
            "MOZ_DISABLE_UTILITY_SANDBOX=1",
        )

        /**
         * Disable apt's `_apt` privilege-drop sandbox inside [rootfsDir] (#721).
         * Under PRoot on Android (especially secondary users / Work Profiles where
         * host UID >= 65536, or non-root guest sessions), apt's `DropPrivileges()`
         * in `/usr/lib/apt/methods/http` is unnecessary and can fail on UID/GID
         * verification. Writing `APT::Sandbox::User "root";` into
         * `/etc/apt/apt.conf.d/99haven-nosandbox` tells apt to run its fetcher
         * methods without switching UIDs. No-op on non-APT rootfses.
         */
        fun ensureAptSandboxConfig(rootfsDir: File) {
            ensureGuestMachineId(rootfsDir)
            ensureSandboxProfileHook(rootfsDir)
            ensureTunnelGuestHelper(rootfsDir)
            val aptConfD = File(rootfsDir, "etc/apt/apt.conf.d")
            if (!aptConfD.isDirectory) return
            val confFile = File(aptConfD, "99haven-nosandbox")
            val content = "APT::Sandbox::User \"root\";\n"
            if (!confFile.exists() || runCatching { confFile.readText() }.getOrNull() != content) {
                runCatching {
                    confFile.setWritable(true, true)
                    confFile.writeText(content)
                }
            }
        }

        /**
         * Ensure `/etc/machine-id` contains a valid 32-hex-character ID inside [rootfsDir] (#827).
         * Container and PRoot rootfs tarballs ship an empty or missing `/etc/machine-id`,
         * which causes D-Bus auto-launch inside GTK/Mozilla apps to fail with
         * `Cannot spawn a message bus without a machine-id`.
         */
        fun ensureGuestMachineId(rootfsDir: File) {
            if (!File(rootfsDir, "etc").isDirectory &&
                !File(rootfsDir, "bin").exists() &&
                !File(rootfsDir, "usr").exists()
            ) {
                return
            }
            runCatching {
                val etcDir = File(rootfsDir, "etc").apply { mkdirs() }
                val machineIdFile = File(etcDir, "machine-id")
                val existing = if (machineIdFile.isFile) {
                    runCatching { machineIdFile.readText().trim() }.getOrDefault("")
                } else {
                    ""
                }
                val isValidHex32 = existing.length == 32 &&
                    existing.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
                if (!isValidHex32) {
                    val generated = java.util.UUID.randomUUID().toString().replace("-", "").lowercase() + "\n"
                    machineIdFile.setWritable(true, true)
                    machineIdFile.writeText(generated)
                }
            }
        }

        /**
         * Ensure `/etc/profile.d/haven-sandbox.sh` exists in [rootfsDir] (#827) so
         * already-installed distros inherit [PROOT_SANDBOX_ENV] even across `su -` or
         * `sudo -i` login shells that clear inherited environment variables.
         */
        fun ensureSandboxProfileHook(rootfsDir: File) {
            if (!File(rootfsDir, "bin").exists() && !File(rootfsDir, "usr").exists()) return
            runCatching {
                val profileD = File(rootfsDir, "etc/profile.d").apply { mkdirs() }
                val hook = File(profileD, "haven-sandbox.sh")
                val hookContent = buildString {
                    appendLine("# Haven PRoot sandbox environment hook (#718, #780, #827).")
                    for (entry in PROOT_SANDBOX_ENV) {
                        val key = entry.substringBefore('=')
                        val value = entry.substringAfter('=')
                        appendLine("export $key=\"\${$key:-$value}\"")
                    }
                }
                if (!hook.exists() || runCatching { hook.readText() }.getOrNull() != hookContent) {
                    hook.writeText(hookContent)
                }
            }
        }

        /**
         * Ensure `/usr/local/bin/with-tunnel` (`0755`) and `/etc/profile.d/haven-tunnel.sh`
         * exist in [rootfsDir] (#792) so PRoot guests can route any command through
         * an active Haven tunnel (`with-tunnel curl ...`) or auto-inherit `ALL_PROXY`
         * when guest auto-proxy is enabled in `Settings -> Tunnels`.
         */
        fun ensureTunnelGuestHelper(rootfsDir: File) {
            if (!File(rootfsDir, "bin").exists() && !File(rootfsDir, "usr").exists()) return
            runCatching {
                val localBin = File(rootfsDir, "usr/local/bin").apply { mkdirs() }
                val withTunnel = File(localBin, "with-tunnel")
                val script = """
                    #!/bin/sh
                    # Run a command routed through the active Haven tunnel's localhost SOCKS5
                    # proxy (#792). Inside a local QEMU VM (SLIRP), use 10.0.2.2:<port>.
                    if [ ! -s /tmp/.haven_tunnel_socks5 ]; then
                        echo "with-tunnel: no active Haven tunnel SOCKS5 proxy (/tmp/.haven_tunnel_socks5 not found)." >&2
                        echo "Connect a tunnel in Haven (Settings -> Tunnels) first." >&2
                        exit 1
                    fi
                    _socks="$(cat /tmp/.haven_tunnel_socks5)"
                    export HAVEN_TUNNEL_SOCKS5="${'$'}_socks"
                    export ALL_PROXY="socks5h://${'$'}_socks"
                    export all_proxy="socks5h://${'$'}_socks"
                    export HTTP_PROXY="socks5h://${'$'}_socks"
                    export http_proxy="socks5h://${'$'}_socks"
                    export HTTPS_PROXY="socks5h://${'$'}_socks"
                    export https_proxy="socks5h://${'$'}_socks"
                    exec "${'$'}@"
                """.trimIndent() + "\n"
                if (!withTunnel.exists() || runCatching { withTunnel.readText() }.getOrNull() != script) {
                    withTunnel.writeText(script)
                    try {
                        android.system.Os.chmod(withTunnel.absolutePath, 0b111_101_101) // 0755
                    } catch (_: Throwable) {
                        withTunnel.setExecutable(true, false)
                    }
                }

                val profileD = File(rootfsDir, "etc/profile.d").apply { mkdirs() }
                val profileHook = File(profileD, "haven-tunnel.sh")
                val hookContent = """
                    # Haven tunnel environment hook for local PRoot Linux (#792, #835).
                    if [ "${'$'}{HAVEN_PROOT_ROUTING_MODE:-follow_tunnel}" = "follow_tunnel" ] && [ -s /tmp/.haven_tunnel_socks5 ]; then
                        export HAVEN_TUNNEL_SOCKS5="${'$'}(cat /tmp/.haven_tunnel_socks5 2>/dev/null)"
                        if [ -f /tmp/.haven_tunnel_auto_proxy ]; then
                            export ALL_PROXY="socks5h://${'$'}HAVEN_TUNNEL_SOCKS5"
                            export all_proxy="socks5h://${'$'}HAVEN_TUNNEL_SOCKS5"
                            export HTTP_PROXY="socks5h://${'$'}HAVEN_TUNNEL_SOCKS5"
                            export http_proxy="socks5h://${'$'}HAVEN_TUNNEL_SOCKS5"
                            export HTTPS_PROXY="socks5h://${'$'}HAVEN_TUNNEL_SOCKS5"
                            export https_proxy="socks5h://${'$'}HAVEN_TUNNEL_SOCKS5"
                        fi
                    fi
                """.trimIndent() + "\n"
                if (!profileHook.exists() || runCatching { profileHook.readText() }.getOrNull() != hookContent) {
                    profileHook.writeText(hookContent)
                }
            }
        }

        private fun copyMissingRecursively(src: File, dst: File) {
            if (java.nio.file.Files.isSymbolicLink(src.toPath())) return
            if (src.isDirectory) {
                if (!dst.exists()) dst.mkdirs()
                if (!dst.isDirectory) return
                src.listFiles()?.forEach { child ->
                    copyMissingRecursively(child, File(dst, child.name))
                }
            } else if (src.isFile && !dst.exists()) {
                dst.parentFile?.mkdirs()
                src.copyTo(dst, overwrite = false)
            }
        }

        /**
         * Ensure [rawUsername] (uid 1000 / gid 1000) is provisioned in [rootfsDir]'s
         * `/etc/passwd`, `/etc/group`, `/etc/shadow`, `/etc/sudoers.d/<user>`,
         * `/etc/pam.d/su`, and `/home/<user>` so PRoot can launch sessions with
         * `-i 1000:1000` and elevate via `sudo` or `su` (#718, #721).
         * Pure file manipulation on the host side — no guest process spawn required
         * and safe to call before every PRoot launch.
         */
        fun provisionGuestUser(
            rootfsDir: File,
            rawUsername: String,
            homeOverride: String? = null,
        ): GuestUserSpec {
            if (!rootfsDir.isDirectory) return GuestUserSpec.ROOT
            ensureAptSandboxConfig(rootfsDir)
            val username = sanitizeGuestUsername(rawUsername)
            if (username.isEmpty()) return GuestUserSpec.ROOT

            val uid = 1000
            val gid = 1000
            val normalizedOverride = homeOverride
                ?.trim()
                ?.trimStart('/')
                ?.trimEnd('/')
                ?.takeIf { it.isNotEmpty() }
            val homeRel = normalizedOverride ?: "home/$username"
            val homeGuest = "/$homeRel"
            val homeDir = File(rootfsDir, homeRel).apply { mkdirs() }

            // Seed default configs from /root into /home/<user> if missing so X11/Wayland
            // desktops find their seeded .config and .vnc files when launched as non-root.
            // Merge recursively without overwriting existing user files so desktops
            // installed after the user's home was created (e.g. Sway after Xfce4) still
            // populate their default config (#827).
            val rootHome = File(rootfsDir, "root")
            if (homeRel != "root") {
                for (sub in listOf(".config", ".vnc")) {
                    val src = File(rootHome, sub)
                    val dst = File(homeDir, sub)
                    if (src.exists()) {
                        runCatching { copyMissingRecursively(src, dst) }
                    }
                }
            }

            val shell = if (File(rootfsDir, "bin/bash").exists() || File(rootfsDir, "usr/bin/bash").exists()) {
                "/bin/bash"
            } else {
                "/bin/sh"
            }

            val etcDir = File(rootfsDir, "etc").apply { mkdirs() }

            val passwdFile = File(etcDir, "passwd")
            val passwdLines = if (passwdFile.exists()) passwdFile.readLines().toMutableList() else mutableListOf()
            val passwdEntry = "$username:x:$uid:$gid:Haven user:$homeGuest:$shell"
            val existingPasswdIdx = passwdLines.indexOfFirst { it.startsWith("$username:") || it.contains(":$uid:$gid:") }
            if (existingPasswdIdx >= 0) {
                if (passwdLines[existingPasswdIdx] != passwdEntry) {
                    passwdLines[existingPasswdIdx] = passwdEntry
                    runCatching {
                        passwdFile.setWritable(true, true)
                        passwdFile.writeText(passwdLines.joinToString("\n") + "\n")
                    }
                }
            } else {
                passwdLines.add(passwdEntry)
                runCatching {
                    passwdFile.setWritable(true, true)
                    passwdFile.writeText(passwdLines.joinToString("\n") + "\n")
                }
            }

            val groupFile = File(etcDir, "group")
            val groupLines = if (groupFile.exists()) groupFile.readLines().toMutableList() else mutableListOf()
            if (groupLines.none { it.startsWith("$username:") || it.contains(":x:$gid:") }) {
                groupLines.add("$username:x:$gid:")
                runCatching {
                    groupFile.setWritable(true, true)
                    groupFile.writeText(groupLines.joinToString("\n") + "\n")
                }
            }

            val shadowFile = File(etcDir, "shadow")
            if (shadowFile.exists()) {
                val shadowLines = shadowFile.readLines().toMutableList()
                var shadowModified = false
                if (shadowLines.none { it.startsWith("$username:") }) {
                    shadowLines.add("$username::19000:0:99999:7:::")
                    shadowModified = true
                }
                // Unlock root's shadow entry (`root::...`) so non-PAM `su`
                // implementations (e.g. Alpine BusyBox) allow switching to root
                // in user mode (#721).
                val rootIdx = shadowLines.indexOfFirst { it.startsWith("root:") }
                if (rootIdx >= 0) {
                    val parts = shadowLines[rootIdx].split(':').toMutableList()
                    if (parts.size >= 2 && parts[1].isNotEmpty()) {
                        parts[1] = ""
                        shadowLines[rootIdx] = parts.joinToString(":")
                        shadowModified = true
                    }
                }
                if (shadowModified) {
                    runCatching {
                        shadowFile.setWritable(true, true)
                        shadowFile.writeText(shadowLines.joinToString("\n") + "\n")
                    }
                }
            }

            val sudoersDir = File(etcDir, "sudoers.d").apply { mkdirs() }
            val sudoersFile = File(sudoersDir, username)
            val sudoersContent = "$username ALL=(ALL:ALL) NOPASSWD: ALL\n"
            if (!sudoersFile.exists() || runCatching { sudoersFile.readText() }.getOrNull() != sudoersContent) {
                runCatching {
                    if (sudoersFile.exists()) sudoersFile.setWritable(true, true)
                    sudoersFile.writeText(sudoersContent)
                    java.nio.file.Files.setPosixFilePermissions(
                        sudoersFile.toPath(),
                        java.nio.file.attribute.PosixFilePermissions.fromString("r--r-----"),
                    )
                }
            }

            // Allow passwordless `su` in user mode on PAM-based distros (#721) by
            // inserting `auth sufficient pam_permit.so` after `pam_rootok.so`.
            val pamDir = File(etcDir, "pam.d")
            if (pamDir.isDirectory) {
                for (pamName in listOf("su", "su-l")) {
                    val pamFile = File(pamDir, pamName)
                    if (!pamFile.isFile) continue
                    val lines = runCatching { pamFile.readLines() }.getOrNull() ?: continue
                    val hasPermit = lines.any { line ->
                        val trimmed = line.trim()
                        !trimmed.startsWith("#") &&
                            trimmed.contains("pam_permit.so") &&
                            trimmed.startsWith("auth")
                    }
                    if (!hasPermit) {
                        val updated = mutableListOf<String>()
                        var inserted = false
                        for (line in lines) {
                            updated.add(line)
                            if (!inserted && !line.trim().startsWith("#") && line.contains("pam_rootok.so")) {
                                updated.add("auth       sufficient pam_permit.so")
                                inserted = true
                            }
                        }
                        if (!inserted) {
                            updated.add(0, "auth       sufficient pam_permit.so")
                        }
                        runCatching {
                            pamFile.setWritable(true, true)
                            pamFile.writeText(updated.joinToString("\n") + "\n")
                        }
                    }
                }
            }

            // Ensure S_ISUID (04755) is set on su/sudo binaries so PRoot's fake_id0
            // extension grants euid=0 + fake CAP_SETUID on execve (#721).
            // Ubuntu 26.04 routes /usr/bin/sudo via /etc/alternatives/sudo to
            // /usr/bin/sudo.ws or /usr/lib/cargo/bin/sudo (#929).
            for (
                relBin in listOf(
                    "bin/su",
                    "usr/bin/su",
                    "usr/bin/sudo",
                    "usr/bin/sudo.ws",
                    "usr/lib/cargo/bin/sudo",
                    "bin/busybox",
                )
            ) {
                val bin = File(rootfsDir, relBin)
                if (bin.isFile && !java.nio.file.Files.isSymbolicLink(bin.toPath())) {
                    runCatching { android.system.Os.chmod(bin.absolutePath, 0b100_111_101_101) } // 04755
                }
            }

            return GuestUserSpec(username = username, uid = uid, gid = gid, home = homeGuest)
        }

        /**
         * Seed synthetic `/proc` files inside `<rootfs>/proc/.<name>` and return
         * the PRoot bind flags that overlay them onto `/proc/<name>` (#780).
         *
         * Android SELinux blocks `untrusted_app` from reading `/proc/version`,
         * `/proc/loadavg`, `/proc/stat`, `/proc/uptime`, `/proc/vmstat`, and
         * `/proc/sys/{kernel/cap_last_cap,fs/inotify/max_user_watches,vm/mmap_min_addr}`.
         * Without these binds on interactive shell and desktop launches, tools
         * such as VS Code's `/usr/bin/code` launcher (`grep -qi Microsoft /proc/version`),
         * `free`, `top`, `ps`, and package post-install scripts fail with
         * `Permission denied`.
         */
        fun ensureFakeProcBindArgs(rootfsDir: File, longForm: Boolean = false): Array<String> {
            val procDir = File(rootfsDir, "proc").apply {
                mkdirs()
                runCatching { android.system.Os.chmod(absolutePath, 0b111_101_101) } // 0755
                setReadable(true, false)
                setExecutable(true, false)
                setWritable(true, true)
            }
            val fakeEntries = listOf(
                Triple(".loadavg", "/proc/loadavg", "0.12 0.07 0.02 2/165 765\n"),
                Triple(".stat", "/proc/stat", "cpu  1957 0 2877 93280 262 342 254 87 0 0\nbtime 1680020856\n"),
                Triple(".uptime", "/proc/uptime", "284.83 1391.42\n"),
                Triple(".version", "/proc/version", "Linux version 6.2.1 (proot@haven) #1 SMP PREEMPT_DYNAMIC\n"),
                Triple(".vmstat", "/proc/vmstat", "nr_free_pages 1000\n"),
                Triple(".sysctl_entry_cap_last_cap", "/proc/sys/kernel/cap_last_cap", "40\n"),
                Triple(".sysctl_inotify_max_user_watches", "/proc/sys/fs/inotify/max_user_watches", "65536\n"),
                Triple(".sysctl_mmap_min_addr", "/proc/sys/vm/mmap_min_addr", "4096\n"),
            )
            val binds = ArrayList<String>(if (longForm) fakeEntries.size else fakeEntries.size * 2)
            for ((fileName, guestTarget, defaultContent) in fakeEntries) {
                val f = File(procDir, fileName)
                if (!f.exists()) {
                    runCatching { f.writeText(defaultContent) }
                }
                if (f.exists()) {
                    runCatching { android.system.Os.chmod(f.absolutePath, 0b110_100_100) } // 0644
                    f.setReadable(true, false)
                    f.setWritable(true, true)
                }
                val spec = "${f.absolutePath}:$guestTarget"
                if (longForm) {
                    binds.add("--bind=$spec")
                } else {
                    binds.add("-b")
                    binds.add(spec)
                }
            }
            return binds.toTypedArray()
        }
    }
}

/**
 * How long the from-source wayvnc build may run before it is stopped (#503).
 *
 * Generous, because on a phone this really is a multi-minute compile and
 * cutting a working build short would be worse than the bug. The point is only
 * that "still going" and "never going to finish" stop looking identical.
 */
internal const val WAYVNC_BUILD_TIMEOUT_MS: Long = 20 * 60 * 1000

/** Outcome of [readProcessBounded]. [timedOut] means the bound was hit, not that the command failed. */
internal data class BoundedRun(val output: String, val exitCode: Int, val timedOut: Boolean)

/**
 * Read [process] to completion, giving up after [timeoutMs].
 *
 * The unbounded version of this — `readText()` then `waitFor()` — can wait
 * forever in two separate ways, and a guest step that used it left the desktop
 * install wedged with no way out (#503). `waitFor()` never returns if the
 * command genuinely hangs; and `readText()` waits for the *pipe* to close, not
 * for the command to exit, so a background grandchild still holding the write
 * end keeps it blocked long after its parent is gone.
 *
 * So the wait is on the process, not on the pipe: a reader thread accumulates
 * output, the bound applies to the process, and after it exits the reader is
 * given [drainGraceMs] to finish rather than however long a stray grandchild
 * feels like holding the pipe.
 */
internal fun readProcessBounded(
    process: Process,
    timeoutMs: Long,
    drainGraceMs: Long = 2_000,
): BoundedRun {
    val out = StringBuilder()
    val reader = Thread {
        try {
            process.inputStream.bufferedReader().forEachLine { out.appendLine(it) }
        } catch (_: Exception) {
            // Pipe torn down by destroyForcibly — whatever arrived is still worth keeping.
        }
    }
    reader.isDaemon = true
    reader.start()
    val finished = process.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
    if (!finished) {
        process.destroyForcibly()
        process.waitFor(drainGraceMs, java.util.concurrent.TimeUnit.MILLISECONDS)
    }
    reader.join(drainGraceMs)
    val exit = if (finished) runCatching { process.exitValue() }.getOrDefault(-1) else -1
    return BoundedRun(out.toString(), exit, timedOut = !finished)
}

private val DATA_USER_PATH_REGEX = Regex("""^/data/user(?:_de)?/(\d+)(?:/|$)""")
private const val ANDROID_PER_USER_UID_RANGE = 100_000

/**
 * Extract the Android multi-user profile ID (`0` for the primary owner, `10+`
 * for work profiles and secondary users, #825) from the app's data directory
 * path (`/data/user/<id>/...` or `/data/user_de/<id>/...`) or Linux UID
 * (`uid / 100000`).
 */
internal fun resolveAndroidUserId(
    filesDirPath: String? = null,
    uid: Int? = null,
): Int {
    if (!filesDirPath.isNullOrBlank()) {
        DATA_USER_PATH_REGEX.find(filesDirPath.trim())
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()
            ?.let { return it }
    }
    if (uid != null && uid >= 0) {
        return uid / ANDROID_PER_USER_UID_RANGE
    }
    return 0
}

/**
 * Resolve the active Android user's primary shared storage path (#825).
 *
 * Returns `/storage/emulated/<userId>` (e.g. `/storage/emulated/11` for Android
 * user 11) so PRoot binds the current user's storage at `/sdcard` instead of
 * hardcoding `/storage/emulated/0` (which fails with `EACCES` under secondary
 * users and work profiles).
 */
internal fun resolveUserEmulatedStoragePath(
    envExternalStoragePath: String? = null,
    filesDirPath: String? = null,
    uid: Int? = null,
): String {
    val userId = resolveAndroidUserId(filesDirPath = filesDirPath, uid = uid)
    val userEmulated = "/storage/emulated/$userId"
    val cleanedEnv = envExternalStoragePath
        ?.trim()
        ?.trimEnd('/')
        ?.takeIf { it.startsWith("/") && it.isNotEmpty() }
    return when {
        cleanedEnv == null -> userEmulated
        userId > 0 && (cleanedEnv == "/storage/emulated/0" || cleanedEnv == "/sdcard") -> userEmulated
        else -> cleanedEnv
    }
}

/**
 * Build PRoot shared-storage bind arguments (`-b /storage -b <emulated>:/sdcard`
 * or `--bind=/storage --bind=<emulated>:/sdcard`, #825).
 */
internal fun buildStorageBindArgs(
    shareStorageWithGuest: Boolean,
    longForm: Boolean,
    emulatedStoragePath: String,
): List<String> {
    if (!shareStorageWithGuest) return emptyList()
    val hostPath = emulatedStoragePath.trim().trimEnd('/').ifEmpty { "/storage/emulated/0" }
    return if (longForm) {
        listOf("--bind=/storage", "--bind=$hostPath:/sdcard")
    } else {
        listOf("-b", "/storage", "-b", "$hostPath:/sdcard")
    }
}

private val CNG_BUILTIN_DEV_MOUNTS = setOf(
    "/dev",
    "/dev/shm",
    "/dev/random",
    "/dev/urandom",
    "/dev/fd",
    "/dev/stdin",
    "/dev/stdout",
    "/dev/stderr",
)

private const val CNG_MAX_BINDS = 64
private const val CNG_MAX_ENV = 128

internal data class ChrootNgInvocation(
    val binary: String,
    val args: List<String>,
    val hostEnv: Map<String, String>,
)

/**
 * Construct a `chroot-ng` CLI invocation and isolated host environment (#573).
 *
 * Key differences from `proot`:
 * - Positional syntax: `chroot-ng [options] <rootfs> <program> [args...]` (no `-r`).
 * - `<program>` must be an absolute guest path; relative commands (e.g. `proxychains4`)
 *   are routed via `/usr/bin/env`.
 * - Host `envp` is NOT inherited by the guest (only `TERM`/`COLORTERM`); guest env vars
 *   are passed explicitly via `-E KEY=VAL` (up to 128), while `hostEnv["TMPDIR"]` points
 *   `chroot-ng` itself at an owner-only `0700` host runtime directory (`cngTmpDir`).
 * - `-b SRC:DST[:ro]` requires an explicit `:` and fails hard (`exit 2`) if `SRC` cannot
 *   be `stat`ted on the host; `/dev` (including `/dev/shm`, `/dev/fd`, `/dev/std*`) and
 *   `/proc` (including synthesized `stat`, `uptime`, `loadavg`, `version`) are provided
 *   natively by `chroot-ng` and must not be shadowed with host `/dev` or `/proc` binds.
 */
internal fun buildChrootNgCommand(
    chrootNgBinary: String,
    rootfsDir: File,
    guestUser: ProotManager.GuestUserSpec,
    workdir: String,
    rawBindSpecs: List<String>,
    guestEnv: List<String>,
    programAndArgs: List<String>,
    cngTmpDir: File,
    hostPathExists: (String) -> Boolean = { File(it).exists() },
): ChrootNgInvocation {
    require(programAndArgs.isNotEmpty()) { "programAndArgs must not be empty" }
    val normalizedWorkdir = workdir.trim().let {
        when {
            it.isEmpty() -> "/"
            it.startsWith("/") -> it
            else -> "/$it"
        }
    }
    if (rootfsDir.isDirectory && normalizedWorkdir != "/") {
        runCatching { File(rootfsDir, normalizedWorkdir.trimStart('/')).mkdirs() }
    }

    // Normalize short (`-b`, `spec`), long (`--bind=spec`), and bare (`/sys`) bind tokens.
    val extractedSpecs = mutableListOf<String>()
    var idx = 0
    while (idx < rawBindSpecs.size) {
        val tok = rawBindSpecs[idx].trim()
        when {
            tok.isEmpty() -> Unit
            tok == "-b" || tok == "--bind" -> {
                if (idx + 1 < rawBindSpecs.size) {
                    val next = rawBindSpecs[idx + 1].trim()
                    if (next.isNotEmpty()) extractedSpecs.add(next)
                    idx++
                }
            }
            tok.startsWith("--bind=") -> {
                val rest = tok.removePrefix("--bind=").trim()
                if (rest.isNotEmpty()) extractedSpecs.add(rest)
            }
            tok.startsWith("-b") && tok.length > 2 -> {
                val rest = tok.substring(2).trim()
                if (rest.isNotEmpty()) extractedSpecs.add(rest)
            }
            else -> extractedSpecs.add(tok)
        }
        idx++
    }

    val dedupedBinds = LinkedHashMap<String, String>()
    for (raw in extractedSpecs) {
        val expanded = if (':' in raw) raw else "$raw:$raw"
        val colon = expanded.indexOf(':')
        if (colon <= 0) continue
        val src = expanded.substring(0, colon).trim()
        val dstAndOpts = expanded.substring(colon + 1).trim()
        if (src.isEmpty() || src == "/" || !src.startsWith("/")) continue
        val roSuffix = dstAndOpts.endsWith(":ro")
        val rawDst = if (roSuffix) dstAndOpts.removeSuffix(":ro") else dstAndOpts
        val dst = rawDst.trimEnd('/').ifEmpty { "/" }
        if (!dst.startsWith("/") || dst == "/") continue
        if (dst in CNG_BUILTIN_DEV_MOUNTS || dst == "/proc" || dst.startsWith("/proc/")) continue
        if (!hostPathExists(src)) continue
        val normalizedSpec = if (roSuffix) "$src:$dst:ro" else "$src:$dst"
        // Keep the latest mount for a given guest target while preserving insertion order
        // of overrides (e.g. `-b /sys:/sys` followed by `-b <empty>:/sys/fs/selinux`).
        dedupedBinds.remove(dst)
        dedupedBinds[dst] = normalizedSpec
    }

    val dedupedEnv = LinkedHashMap<String, String>()
    for (entry in guestEnv) {
        val eq = entry.indexOf('=')
        if (eq <= 0) continue
        val key = entry.substring(0, eq).trim()
        if (key.isEmpty()) continue
        val value = entry.substring(eq + 1)
        dedupedEnv.remove(key)
        dedupedEnv[key] = "$key=$value"
    }

    val effectiveProgram = if (programAndArgs.first().startsWith("/")) {
        programAndArgs
    } else {
        listOf("/usr/bin/env") + programAndArgs
    }

    val args = buildList {
        add(chrootNgBinary)
        if (guestUser.isRoot) {
            add("-u")
        } else {
            add("--fake-id=${guestUser.uid}:${guestUser.gid}")
        }
        add("--setuid-root")
        add("--setgid-root")
        add("-l")
        add("--shared-proc")
        for (spec in dedupedBinds.values.take(CNG_MAX_BINDS)) {
            add("-b")
            add(spec)
        }
        add("-w")
        add(normalizedWorkdir)
        for (envSpec in dedupedEnv.values.take(CNG_MAX_ENV)) {
            add("-E")
            add(envSpec)
        }
        val canonicalRootfsPath = runCatching { rootfsDir.canonicalFile }.getOrDefault(rootfsDir).absolutePath
        add(canonicalRootfsPath)
        addAll(effectiveProgram)
    }

    val termValue = dedupedEnv["TERM"]?.substringAfter('=') ?: "xterm-256color"
    val hostEnv = linkedMapOf(
        "TMPDIR" to cngTmpDir.absolutePath,
        "TERM" to termValue,
    )
    return ChrootNgInvocation(
        binary = chrootNgBinary,
        args = args,
        hostEnv = hostEnv,
    )
}
