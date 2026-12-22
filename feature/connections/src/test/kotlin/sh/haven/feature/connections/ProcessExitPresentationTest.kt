package sh.haven.feature.connections

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.haven.core.data.ProcessExitKind
import sh.haven.core.data.ProcessExitRecord

class ProcessExitPresentationTest {

    private fun record(ts: Long, kind: ProcessExitKind) = ProcessExitRecord(
        timestampMs = ts,
        kind = kind,
        importance = 125,
        description = null,
    )

    @Test
    fun `user-requested force stop is suppressed from banner`() {
        assertFalse(shouldAnnounceProcessExit(ProcessExitKind.FORCE_STOPPED))
        assertNull(latestProcessExitToAnnounce(listOf(record(100L, ProcessExitKind.FORCE_STOPPED))))
    }

    @Test
    fun `debug-app force stop and system kills remain announced`() {
        val announced = ProcessExitKind.entries.filter { it != ProcessExitKind.FORCE_STOPPED }
        assertTrue(announced.contains(ProcessExitKind.DEBUG_APP_FORCE_STOP))
        for (kind in announced) {
            assertTrue("expected $kind to be announced", shouldAnnounceProcessExit(kind))
        }
    }

    @Test
    fun `newer force stop does not hide an earlier unannounced system kill`() {
        val lowMemory = record(100L, ProcessExitKind.LOW_MEMORY)
        val forceStop = record(200L, ProcessExitKind.FORCE_STOPPED)
        assertEquals(lowMemory, latestProcessExitToAnnounce(listOf(lowMemory, forceStop)))
    }

    @Test
    fun `newest eligible kill wins when multiple system kills occurred`() {
        val frozen = record(100L, ProcessExitKind.FROZEN)
        val anr = record(300L, ProcessExitKind.ANR)
        val forceStop = record(400L, ProcessExitKind.FORCE_STOPPED)
        assertEquals(anr, latestProcessExitToAnnounce(listOf(frozen, anr, forceStop)))
    }

    @Test
    fun `banner disabled suppresses system and debug-app kills too`() {
        val kills = listOf(
            record(100L, ProcessExitKind.LOW_MEMORY),
            record(200L, ProcessExitKind.FROZEN),
            record(300L, ProcessExitKind.DEBUG_APP_FORCE_STOP),
        )
        assertNull(latestProcessExitToAnnounce(kills, bannerEnabled = false))
    }
}
