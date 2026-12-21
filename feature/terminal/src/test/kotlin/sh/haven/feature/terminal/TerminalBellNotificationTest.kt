package sh.haven.feature.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #753: the BEL → notification policy. The gate is the whole feature — a
 * bell that lands while the user is looking at the terminal must not post,
 * and a disabled setting must never post — so the decision is a pure
 * function and tested as one.
 */
class TerminalBellNotificationTest {

    @Test
    fun `background bell with setting on notifies`() {
        assertTrue(shouldNotifyOnBell(settingEnabled = true, isForeground = false))
    }

    @Test
    fun `foreground bell never notifies`() {
        assertFalse(shouldNotifyOnBell(settingEnabled = true, isForeground = true))
    }

    @Test
    fun `setting off never notifies`() {
        assertFalse(shouldNotifyOnBell(settingEnabled = false, isForeground = false))
        assertFalse(shouldNotifyOnBell(settingEnabled = false, isForeground = true))
    }

    @Test
    fun `bell ids are stable per tab, distinct across tabs, and never zero`() {
        val dev1 = bellNotificationId("dev")
        val dev2 = bellNotificationId("dev")
        val prod = bellNotificationId("prod")
        assertEquals(dev1, dev2)
        assertNotEquals(dev1, prod)
        assertNotEquals(SUMMARY_ID, dev1)
        assertNotEquals(SUMMARY_ID, prod)
        assertTrue(dev1 > 0)
        assertTrue(prod > 0)
    }

    @Test
    fun `repeat counter increments active notification and resets after dismissal`() {
        val counter = RepeatNotificationCounter()
        val devId = bellNotificationId("dev")
        val prodId = bellNotificationId("prod")
        val devKey = TAG_BELL to devId

        assertEquals(1, counter.nextCount(TAG_BELL, devId, emptySet()))
        assertEquals(2, counter.nextCount(TAG_BELL, devId, setOf(devKey)))
        assertEquals(3, counter.nextCount(TAG_BELL, devId, setOf(devKey)))

        // A second tab starts at 1 without disturbing the active first tab.
        assertEquals(1, counter.nextCount(TAG_BELL, prodId, setOf(devKey)))

        // Once dismissed (no longer in activeNotifications), count resets to 1.
        assertEquals(1, counter.nextCount(TAG_BELL, devId, emptySet()))
    }

    @Test
    fun `formatRepeatedBody appends count only after the first occurrence`() {
        assertEquals("A terminal program rang the bell", formatRepeatedBody("A terminal program rang the bell", 1))
        assertEquals("A terminal program rang the bell (\u00D74)", formatRepeatedBody("A terminal program rang the bell", 4))
    }

    @Test
    fun `summary posts once two or more child notifications are active`() {
        assertFalse(shouldPostGroupSummary(0))
        assertFalse(shouldPostGroupSummary(1))
        assertTrue(shouldPostGroupSummary(2))
    }

    @Test
    fun `alert ids collapse identical messages and separate distinct ones`() {
        assertEquals(
            alertNotificationId("Build", "Done", "dev"),
            alertNotificationId("Build", "Done", "dev"),
        )
        assertNotEquals(
            alertNotificationId("Build", "Done", "dev"),
            alertNotificationId("Build", "Failed", "dev"),
        )
        assertNotEquals(
            alertNotificationId("Build", "Done", "dev"),
            alertNotificationId("Build", "Done", "prod"),
        )
    }

    @Test
    fun `terminal alert posts only when backgrounded`() {
        assertTrue(shouldPostBackgroundTerminalAlert(isForeground = false))
        assertFalse(shouldPostBackgroundTerminalAlert(isForeground = true))
    }
}
