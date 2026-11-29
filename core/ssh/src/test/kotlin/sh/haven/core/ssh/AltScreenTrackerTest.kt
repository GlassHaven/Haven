package sh.haven.core.ssh

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AltScreenTrackerTest {

    private fun AltScreenTracker.feed(s: String) = s.toByteArray().let { feed(it, 0, it.size) }

    @Test fun `plain shell output is not a full-screen program`() {
        val t = AltScreenTracker()
        t.feed("Last login: Sat\r\n\u001b[32muser@host\u001b[0m:~$ ")
        assertFalse(t.active)
    }

    @Test fun `entering and leaving the alternate screen is followed`() {
        val t = AltScreenTracker()
        t.feed("\u001b[?1049h\u001b[H\u001b[2J")
        assertTrue(t.active)
        t.feed("\u001b[?1049l")
        assertFalse(t.active)
    }

    @Test fun `the older 47 and 1047 modes count too`() {
        for (mode in listOf("47", "1047")) {
            val t = AltScreenTracker()
            t.feed("\u001b[?${mode}h")
            assertTrue("mode $mode", t.active)
        }
    }

    /** tmux sets several private modes in one sequence. */
    @Test fun `the mode is found among several parameters`() {
        val t = AltScreenTracker()
        t.feed("\u001b[?1;1049;2004h")
        assertTrue(t.active)
    }

    @Test fun `other private modes are ignored`() {
        val t = AltScreenTracker()
        t.feed("\u001b[?2004h\u001b[?25l\u001b[?1h")
        assertFalse(t.active)
        t.feed("\u001b[?1049h\u001b[?25l\u001b[?2004l")
        assertTrue("hiding the cursor must not read as leaving", t.active)
    }

    /** A read can end anywhere, including in the middle of the sequence. */
    @Test fun `a sequence split across reads is still seen`() {
        val t = AltScreenTracker()
        t.feed("motd\u001b[?10")
        assertFalse(t.active)
        t.feed("49h")
        assertTrue(t.active)
    }

    @Test fun `reset forgets the previous channel`() {
        val t = AltScreenTracker()
        t.feed("\u001b[?1049h")
        t.reset()
        assertFalse(t.active)
    }
}
