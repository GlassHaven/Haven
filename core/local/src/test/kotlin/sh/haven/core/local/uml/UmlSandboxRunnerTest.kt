package sh.haven.core.local.uml

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UmlSandboxRunnerTest {

    @Test
    fun `UmlNetworkMode parses offline default and rejects unknown modes`() {
        assertEquals(UmlNetworkMode.OFFLINE, UmlNetworkMode.fromRaw(null))
        assertEquals(UmlNetworkMode.OFFLINE, UmlNetworkMode.fromRaw(""))
        assertEquals(UmlNetworkMode.OFFLINE, UmlNetworkMode.fromRaw("offline"))
        assertEquals(UmlNetworkMode.EGRESS_CONSENT, UmlNetworkMode.fromRaw("egress_consent"))
        assertEquals(UmlNetworkMode.ONLINE, UmlNetworkMode.fromRaw("ONLINE"))
        assertNull(UmlNetworkMode.fromRaw("raw_host_bridge"))
    }

    @Test
    fun `buildGuestRunnerScript unlinks host staging files, sets proxy env when provided, and uses graceful poweroff for persistent`() {
        val ephemeralOffline = UmlSandboxRunner.buildGuestRunnerScript(
            guestProxyUrl = null,
            persistent = false,
        )
        assertTrue(ephemeralOffline.contains("rm -f /host/.haven-run.sh"))
        assertTrue(ephemeralOffline.contains("mv /host/.haven-cmd.sh \"\$CMD_TMP\""))
        assertFalse(ephemeralOffline.contains("HTTP_PROXY="))
        assertTrue(ephemeralOffline.contains("poweroff -f"))

        val persistentConsented = UmlSandboxRunner.buildGuestRunnerScript(
            guestProxyUrl = "http://169.254.2.2:41234",
            persistent = true,
        )
        assertTrue(persistentConsented.contains("export HTTP_PROXY='http://169.254.2.2:41234'"))
        assertTrue(persistentConsented.contains("export HTTPS_PROXY='http://169.254.2.2:41234'"))
        assertTrue(persistentConsented.contains("export ALL_PROXY='http://169.254.2.2:41234'"))
        assertFalse(persistentConsented.contains("poweroff -f"))
        assertTrue(persistentConsented.lines().contains("poweroff"))
    }
}
