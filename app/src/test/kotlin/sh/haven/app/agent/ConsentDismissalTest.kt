package sh.haven.app.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for what a consent-sheet dismissal means (#556).
 *
 * `ConsentHost` documented the sheet as non-skippable and then resolved every
 * dismissal as a refusal, so a tap on the scrim answered for the user. On a
 * device that showed up as the first tap of a reconnect silently denying a
 * prompt — and being recorded as a deliberate refusal, which arms the #337
 * cooldown.
 */
class ConsentDismissalTest {

    @Test
    fun `a stray dismissal of a pending request re-shows the sheet`() {
        assertTrue(
            "a dismissal the user did not answer must not resolve the request",
            shouldReshowOnDismiss(currentId = 7L, pendingIds = listOf(7L), answeredId = null),
        )
    }

    @Test
    fun `an answered request is not re-shown`() {
        // Resolving clears `pending`, which animates the sheet out and fires
        // the same callback. Re-showing there would trap the user in a sheet
        // they just answered.
        assertFalse(
            shouldReshowOnDismiss(currentId = 7L, pendingIds = listOf(7L), answeredId = 7L),
        )
    }

    @Test
    fun `a request already gone from pending is not re-shown`() {
        // Timed out, or resolved from somewhere else. Nothing left to ask.
        assertFalse(
            shouldReshowOnDismiss(currentId = 7L, pendingIds = emptyList(), answeredId = null),
        )
    }

    @Test
    fun `answering one request does not suppress the next one`() {
        // The host renders the oldest pending request; once id 7 is answered
        // id 8 slides up, and a stray tap on THAT must still re-show.
        assertTrue(
            shouldReshowOnDismiss(currentId = 8L, pendingIds = listOf(8L), answeredId = 7L),
        )
    }

    @Test
    fun `a queued request behind the current one is still re-shown`() {
        assertTrue(
            shouldReshowOnDismiss(currentId = 7L, pendingIds = listOf(7L, 8L), answeredId = null),
        )
    }

    @Test
    fun `modal sheet shows whenever displayed snapshot matches active upstream`() {
        // First mount and back-to-back requests after a cancelled mid-hide both
        // need an unconditional `sheetState.show()`, even when Material 3 still
        // reports `isVisible == true` mid-hide.
        assertTrue(shouldShowModalSheet(displayedId = 7L, upstreamId = 7L))
        assertTrue(shouldShowModalSheet(displayedId = 8L, upstreamId = 8L))
        assertTrue(shouldShowModalSheet(displayedId = "media-1", upstreamId = "media-1"))
    }

    @Test
    fun `modal sheet does not show before composition or while hiding`() {
        // Before `displayed` is populated, ModalBottomSheet is not yet mounted.
        assertFalse(shouldShowModalSheet(displayedId = null, upstreamId = 7L))
        assertFalse(shouldShowModalSheet(displayedId = null, upstreamId = null))
        // When `upstream` cleared to null, `hide()` is animating out — do not fight it.
        assertFalse(shouldShowModalSheet(displayedId = 7L, upstreamId = null))
        // While `displayed` is still catching up to a newly arrived upstream id.
        assertFalse(shouldShowModalSheet(displayedId = 7L, upstreamId = 8L))
    }
}
