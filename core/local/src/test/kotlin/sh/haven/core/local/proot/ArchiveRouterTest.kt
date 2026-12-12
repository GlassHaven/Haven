package sh.haven.core.local.proot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * #959 — the archive routing matrix: sniffed format + listing facts + guest
 * availability decide NATIVE / GUEST / NONE, before anything is written.
 * Pure function, so the whole matrix is table-driven here.
 */
class ArchiveRouterTest {

    @Test
    fun `a plain zip routes native`() {
        val decision = routeArchive(ArchiveFormat.ZIP)
        assertEquals(ArchiveRoute.NATIVE, decision.route)
        assertNull(decision.blockedBy)
    }

    @Test
    fun `a zip with zipcrypto entries routes guest when tools exist`() {
        val decision = routeArchive(ArchiveFormat.ZIP, zipHasZipCrypto = true, guestArchiveToolsAvailable = true)
        assertEquals(ArchiveRoute.GUEST, decision.route)
        assertNull(decision.blockedBy)
    }

    @Test
    fun `a zip with zipcrypto entries is refused without guest tools`() {
        val decision = routeArchive(ArchiveFormat.ZIP, zipHasZipCrypto = true)
        assertEquals(ArchiveRoute.NONE, decision.route)
        assertEquals(ArchiveRouteBlock.ZIP_CRYPTO, decision.blockedBy)
    }

    @Test
    fun `a plain 7z routes native`() {
        val decision = routeArchive(ArchiveFormat.SEVEN_ZIP)
        assertEquals(ArchiveRoute.NATIVE, decision.route)
        assertNull(decision.blockedBy)
    }

    @Test
    fun `a header-encrypted 7z routes guest when tools exist`() {
        val decision =
            routeArchive(ArchiveFormat.SEVEN_ZIP, sevenZipHeaderEncrypted = true, guestArchiveToolsAvailable = true)
        assertEquals(ArchiveRoute.GUEST, decision.route)
        assertNull(decision.blockedBy)
    }

    @Test
    fun `a header-encrypted 7z is refused without guest tools`() {
        val decision = routeArchive(ArchiveFormat.SEVEN_ZIP, sevenZipHeaderEncrypted = true)
        assertEquals(ArchiveRoute.NONE, decision.route)
        assertEquals(ArchiveRouteBlock.SEVEN_ZIP_HEADER_ENCRYPTED, decision.blockedBy)
    }

    @Test
    fun `rar always needs the guest tools`() {
        val withTools = routeArchive(ArchiveFormat.RAR, guestArchiveToolsAvailable = true)
        assertEquals(ArchiveRoute.GUEST, withTools.route)
        assertNull(withTools.blockedBy)
        val withoutTools = routeArchive(ArchiveFormat.RAR)
        assertEquals(ArchiveRoute.NONE, withoutTools.route)
        assertEquals(ArchiveRouteBlock.RAR, withoutTools.blockedBy)
    }

    @Test
    fun `flags do not leak across formats`() {
        // Impossible in practice (the flags come from the matching listing),
        // but the router must key on the format, not on stray flags.
        assertEquals(
            ArchiveRoute.NATIVE,
            routeArchive(ArchiveFormat.ZIP, sevenZipHeaderEncrypted = true).route,
        )
        assertEquals(
            ArchiveRoute.NATIVE,
            routeArchive(ArchiveFormat.SEVEN_ZIP, zipHasZipCrypto = true).route,
        )
    }
}