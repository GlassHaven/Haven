package sh.haven.core.local.proot

import java.io.File

/**
 * Curated on-demand guest TOOL packs (#960, from #959 Part B): CLI tools the
 * app calls into the guest, not apps with windows.
 *
 * Sits beside [GuestAppCatalog] (GUI packs that register an app-window def)
 * and [GuestServiceCatalog] (supervised loopback daemons): a tool pack has
 * neither a window nor a service. The consumer probes [isToolPresent] for
 * the binary a format needs and, when it is missing, runs
 * [buildToolPackInstallScript] after the user confirms. That generalizes the
 * audio bridge's pulseaudio-on-first-use install (AudioBridge) from one
 * hardcoded package list into catalog data, so the per-distro package matrix
 * stays verified in one place.
 *
 * Trust model: same as the other catalogs — compiled into the release, no
 * runtime fetching; the package names ride the distro's own repositories.
 * Nothing here is bundled in the APK, so the F-Droid no-prebuilt-binaries
 * rule is not implicated.
 */
data class GuestToolPack(
    val id: String,
    val label: String,
    val description: String,
    /**
     * Per-family package lists. A family absent here means the pack is
     * incompatible with (or unchecked on) that family — same convention as
     * [GuestAppPack.packages].
     */
    val packages: Map<PackageFamily, List<String>>,
    /**
     * Tool name to rootfs-relative binary path. The PACKAGE names differ per
     * family (Arch ships unar inside its `unarchiver` package), but the
     * installed binaries are uniform, so the consumer probes by tool name.
     */
    val toolBinaries: Map<String, String>,
    val supportedArches: Set<Arch> = Arch.entries.toSet(),
) {
    /** Is [tool] installed in the rootfs at [rootfsDir]? */
    fun isToolPresent(rootfsDir: File, tool: String): Boolean {
        val rel = toolBinaries[tool] ?: return false
        return File(rootfsDir, rel).exists()
    }

    /**
     * Whether [family]'s package list actually carries a RAR reader
     * (`unar`, or Arch's `unarchiver`). Derived from the matrix so it cannot
     * drift from it; a future distro renaming the package again would
     * under-report (the UI then says "no RAR here"), which is the safe
     * direction.
     */
    fun supportsRar(family: PackageFamily): Boolean =
        packages[family]?.any { it == "unar" || it == "unarchiver" } == true
}

/**
 * The guest-side install for [pack] on [family] as one `set -e` script:
 * arch guard, PATH, package update + install. Verification is the caller's
 * job — probe [GuestToolPack.toolBinaries] after the script exits 0. There
 * are no config drops, assets, or post-install steps for a tool pack; if a
 * family ever needs one, that is the signal to grow this shape rather than
 * special-case the caller.
 */
fun buildToolPackInstallScript(pack: GuestToolPack, family: PackageFamily): String {
    val pkgs = pack.packages[family]
        ?: error("tool pack ${pack.id} has no package list for family $family")
    val ops = PackageOps.forFamily(family)
    val sb = StringBuilder("set -e\n")
    appendGuestArchGuard(sb, pack.supportedArches)
    sb.append("export PATH=\"/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:\$PATH\"\n")
    sb.append(ops.updateCmd()).append('\n')
    sb.append(ops.installCmd(pkgs)).append('\n')
    return sb.toString()
}

object GuestToolCatalog {

    /**
     * Archive readers/writers for #959 Part B: `unar` (+ `lsar` for listing)
     * and `7zip`. Package matrix verified 2026-12-10 against the distro
     * indexes (#960); not yet device-verified on a real guest.
     *
     * Per-family notes from that verification:
     * - Arch has NO `unar` package — unar and lsar ship inside `unarchiver`.
     * - Alpine (v3.21 and edge) has no unar at all, so RAR is not coverable
     *   with a free tool there; [supportsRar] reports that and the consumer
     *   must surface the gap instead of failing silently. 7zip alone still
     *   covers 7z and zip, including AES.
     * - Ubuntu's unar/7zip live in universe; the proot rootfs images ship
     *   universe enabled (the device-verified qmmp/vice/fs-uae packs are
     *   themselves universe packages).
     * - Do not suggest non-free `unrar` or `7zip-rar` — that is the licensing
     *   decision this whole pack exists to honor.
     */
    val ARCHIVE_TOOLS = GuestToolPack(
        id = "archive-tools",
        label = "Archive tools (unar + 7zip)",
        description = "unar/lsar and 7zip: list and extract zip, RAR, and 7z archives, including AES-encrypted ones. Alpine has no unar package, so RAR is unavailable there.",
        packages = mapOf(
            PackageFamily.APT to listOf("unar", "7zip"),
            PackageFamily.APK to listOf("7zip"),
            PackageFamily.PACMAN to listOf("unarchiver", "7zip"),
            PackageFamily.XBPS to listOf("unar", "7zip"),
        ),
        toolBinaries = mapOf(
            "unar" to "usr/bin/unar",
            "lsar" to "usr/bin/lsar",
            "7z" to "usr/bin/7z",
        ),
    )

    /**
     * Optional guest ffmpeg + ffprobe (#961): lets proot users transcode or
     * probe over the loopback HTTP bridge without replacing the bundled APK
     * binaries. All four supported distro families ship both `/usr/bin/ffmpeg`
     * and `/usr/bin/ffprobe` inside the `ffmpeg` package.
     */
    val FFMPEG_TOOLS = GuestToolPack(
        id = "ffmpeg-tools",
        label = "Media tools (ffmpeg + ffprobe)",
        description = "ffmpeg and ffprobe inside the guest rootfs for optional transcoding and probing over the loopback bridge.",
        packages = mapOf(
            PackageFamily.APT to listOf("ffmpeg"),
            PackageFamily.APK to listOf("ffmpeg"),
            PackageFamily.PACMAN to listOf("ffmpeg"),
            PackageFamily.XBPS to listOf("ffmpeg"),
        ),
        toolBinaries = mapOf(
            "ffmpeg" to "usr/bin/ffmpeg",
            "ffprobe" to "usr/bin/ffprobe",
        ),
    )

    val PACKS: List<GuestToolPack> = listOf(ARCHIVE_TOOLS, FFMPEG_TOOLS)

    fun byId(id: String): GuestToolPack? = PACKS.find { it.id == id }
}