package sh.haven.core.local.proot

/**
 * #959 Part B — the archive routing decision: which extractor handles a
 * file, from the sniffed format ([detectArchiveFormat]) plus the listing
 * facts ([listZipEntries] classifications, [list7zEntries] outcome), decided
 * before anything is written.
 *
 * Pure: no I/O, no guest state. The caller supplies whether guest archive
 * tools are available (installed distro + the [GuestToolCatalog] archive
 * pack) and maps [ArchiveRouteBlock] to a localized message for the user.
 * Unrecognized formats never reach the router — a non-archive is not offered
 * an extraction route at all.
 */

/** Where an archive is extracted. */
enum class ArchiveRoute {
    /** The native reader handles it: plain or WinZip-AES zips, plain 7z. */
    NATIVE,

    /** Hand the whole archive to the guest tools: RAR, ZipCrypto zips, header-encrypted 7z. */
    GUEST,

    /** Neither can handle it; tell the user why via [ArchiveRouteBlock]. */
    NONE,
}

/** Why a file routes to [ArchiveRoute.NONE] — the caller maps it to a localized message. */
enum class ArchiveRouteBlock {
    /** Legacy ZipCrypto entries in a zip; the guest tools are not available. */
    ZIP_CRYPTO,

    /** Header-encrypted 7z (`-mhe=on`); the guest tools are not available. */
    SEVEN_ZIP_HEADER_ENCRYPTED,

    /** RAR (any version); the guest tools are not available. */
    RAR,
}

/**
 * The routing decision for one archive. [blockedBy] is set only when
 * [route] is [ArchiveRoute.NONE]; a [ArchiveRoute.GUEST] decision needs no
 * explanation beyond the format itself.
 */
data class ArchiveRoutingDecision(
    val route: ArchiveRoute,
    val blockedBy: ArchiveRouteBlock? = null,
)

/**
 * Route an archive:
 * - ZIP: native, unless it carries ZipCrypto entries (encrypted on any method
 *   other than 99), which only the guest tools decrypt. With guest tools the
 *   WHOLE archive goes there — a partial native extraction would silently
 *   skip the encrypted entries; without them it is refused outright.
 * - SEVEN_ZIP: native; a header-encrypted archive needs the guest tools.
 *   (7z has no content encryption — the header is the only encrypted part.)
 * - RAR: guest tools only; unRAR is license-restricted and the DFSG 7zip
 *   build dropped it.
 *
 * [zipHasZipCrypto] comes from [listZipEntries] (any entry classified
 * [ZipEntryClassification.ZIP_CRYPTO]); [sevenZipHeaderEncrypted] from
 * [list7zEntries] ([SevenZipListOutcome.HeaderEncrypted]).
 */
fun routeArchive(
    format: ArchiveFormat,
    zipHasZipCrypto: Boolean = false,
    sevenZipHeaderEncrypted: Boolean = false,
    guestArchiveToolsAvailable: Boolean = false,
): ArchiveRoutingDecision = when (format) {
    ArchiveFormat.ZIP ->
        if (!zipHasZipCrypto) {
            ArchiveRoutingDecision(ArchiveRoute.NATIVE)
        } else if (guestArchiveToolsAvailable) {
            ArchiveRoutingDecision(ArchiveRoute.GUEST)
        } else {
            ArchiveRoutingDecision(ArchiveRoute.NONE, ArchiveRouteBlock.ZIP_CRYPTO)
        }
    ArchiveFormat.SEVEN_ZIP ->
        if (!sevenZipHeaderEncrypted) {
            ArchiveRoutingDecision(ArchiveRoute.NATIVE)
        } else if (guestArchiveToolsAvailable) {
            ArchiveRoutingDecision(ArchiveRoute.GUEST)
        } else {
            ArchiveRoutingDecision(ArchiveRoute.NONE, ArchiveRouteBlock.SEVEN_ZIP_HEADER_ENCRYPTED)
        }
    ArchiveFormat.RAR ->
        if (guestArchiveToolsAvailable) {
            ArchiveRoutingDecision(ArchiveRoute.GUEST)
        } else {
            ArchiveRoutingDecision(ArchiveRoute.NONE, ArchiveRouteBlock.RAR)
        }
}