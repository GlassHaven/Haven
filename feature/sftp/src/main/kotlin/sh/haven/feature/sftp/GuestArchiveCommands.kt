package sh.haven.feature.sftp

import sh.haven.core.local.proot.ArchiveFormat
import sh.haven.core.security.posixShellQuote

/**
 * #959 step 8 — the guest-side commands for archives the router sends to the
 * guest tools. Pure string building: the caller runs the result through
 * ProotManager.runCommandInProot and owns exit-code handling.
 *
 * Command forms verified empirically 2026-12-12 against 7-Zip 26.00 and
 * unar 1.10.8 on the workstation:
 * - `7z x` covers every guest-routable case (ZipCrypto zips, header-encrypted
 *   7z) and extracts flat into `-o`, matching the native reader's layout;
 *   `-y` overwrites on retry, and `< /dev/null` turns a missing password into
 *   a non-zero exit instead of a stdin prompt hang.
 * - `unar -D` covers RAR (and ZipCrypto zips); `-D` suppresses the containing
 *   directory so results land directly in the sibling `-extracted/` dir.
 */
object GuestArchiveCommands {

    /**
     * The extract command for [format], or null when no guest tool can handle
     * it (RAR without unar). Callers gate on availability before routing, so
     * null here is a programming error, not a user-facing state.
     */
    fun buildExtractCommand(
        format: ArchiveFormat,
        archivePath: String,
        destPath: String,
        password: String?,
        unarAvailable: Boolean,
    ): String? = when (format) {
        ArchiveFormat.ZIP, ArchiveFormat.SEVEN_ZIP -> buildString {
            append("7z x -y")
            if (!password.isNullOrBlank()) append(" -p").append(posixShellQuote(password))
            append(' ').append(posixShellQuote(archivePath))
            append(" -o").append(posixShellQuote(destPath))
            append(" < /dev/null")
        }

        ArchiveFormat.RAR -> {
            if (!unarAvailable) return null
            buildString {
                append("unar -D")
                if (!password.isNullOrBlank()) append(" -p ").append(posixShellQuote(password))
                append(" -o ").append(posixShellQuote(destPath))
                append(' ').append(posixShellQuote(archivePath))
                append(" < /dev/null")
            }
        }
    }
}

/**
 * Whether a Files-tab path is reachable from the guest at the SAME path: the
 * proot storage binds expose /storage and /sdcard verbatim. App-private dirs
 * (cacheDir et al) are bound under different guest paths, so their Android
 * path would not resolve inside the guest.
 */
internal fun isGuestVisiblePath(path: String): Boolean =
    path.startsWith("/storage/") || path.startsWith("/sdcard/")