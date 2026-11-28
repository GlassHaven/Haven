package sh.haven.core.ssh

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #358: tmux uses '.' and ':' as session:window.pane separators, so a
 * session name auto-derived from user@host with an IP host (user-10.0.0.5)
 * makes `tmux new-session -A -s <name>` fail — the exec'd shell closes and
 * the user sees a misleading "is your session manager installed?" error.
 */
class SessionManagerSanitizeNameTest {

    @Test
    fun `dots are replaced`() {
        assertEquals("user-10-0-0-5", SessionManager.sanitizeSessionName("user-10.0.0.5"))
    }

    @Test
    fun `colons are replaced`() {
        assertEquals("host-1-2", SessionManager.sanitizeSessionName("host:1.2"))
    }

    @Test
    fun `allowed characters pass through`() {
        assertEquals("my_host-2", SessionManager.sanitizeSessionName("my_host-2"))
    }

    @Test
    fun `spaces and shell metacharacters are replaced`() {
        assertEquals("my-session--rm--rf-", SessionManager.sanitizeSessionName("my session; rm -rf!"))
    }

    @Test
    fun `leading hyphens are stripped and empty falls back to haven`() {
        assertEquals("force", SessionManager.sanitizeSessionName("--force"))
        assertEquals("haven", SessionManager.sanitizeSessionName("---"))
        assertEquals("haven", SessionManager.sanitizeSessionName(""))
    }

    @Test
    fun `every executable template rejects shell metacharacters and leading-hyphen options`() {
        val unsafeNames = listOf("x';touch /tmp/pwned;#", "--force", "-s", "", "a".repeat(65), "white space", "a\nb")
        SessionManager.entries
            .filter { it != SessionManager.NONE }
            .forEach { mgr ->
                for (bad in unsafeNames) {
                    mgr.command?.let { fn ->
                        org.junit.Assert.assertThrows("${mgr.label} command($bad)", IllegalArgumentException::class.java) {
                            fn(bad)
                        }
                    }
                    mgr.killCommand?.let { fn ->
                        org.junit.Assert.assertThrows("${mgr.label} kill($bad)", IllegalArgumentException::class.java) {
                            fn(bad)
                        }
                    }
                    mgr.renameCommand?.let { fn ->
                        org.junit.Assert.assertThrows("${mgr.label} rename(safe, $bad)", IllegalArgumentException::class.java) {
                            fn("safe", bad)
                        }
                        org.junit.Assert.assertThrows("${mgr.label} rename($bad, safe)", IllegalArgumentException::class.java) {
                            fn(bad, "safe")
                        }
                    }
                }
            }
    }
}
