package sh.haven.feature.sftp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.haven.core.local.proot.ArchiveFormat

/**
 * #959 step 8 — pure tests for the guest command builder: exact flag shape,
 * shell quoting, and the guest-visible path rule. The command forms were
 * verified empirically against 7-Zip 26.00 and unar 1.10.8 (see
 * [GuestArchiveCommands]'s KDoc); these tests pin the string the ViewModel
 * hands to ProotManager.runCommandInProot.
 */
class GuestArchiveCommandsTest {

    @Test
    fun `7z extract command without a password`() {
        val cmd = GuestArchiveCommands.buildExtractCommand(
            format = ArchiveFormat.SEVEN_ZIP,
            archivePath = "/storage/x/a.7z",
            destPath = "/storage/x/a-extracted",
            password = null,
            unarAvailable = true,
        )
        assertEquals("7z x -y '/storage/x/a.7z' -o'/storage/x/a-extracted' < /dev/null", cmd)
    }

    @Test
    fun `7z extract command carries the password quoted`() {
        val cmd = GuestArchiveCommands.buildExtractCommand(
            format = ArchiveFormat.ZIP,
            archivePath = "/storage/x/a.zip",
            destPath = "/storage/x/a-extracted",
            password = "hunter2",
            unarAvailable = true,
        )
        assertEquals("7z x -y -p'hunter2' '/storage/x/a.zip' -o'/storage/x/a-extracted' < /dev/null", cmd)
    }

    @Test
    fun `blank password is omitted`() {
        val cmd = GuestArchiveCommands.buildExtractCommand(
            format = ArchiveFormat.ZIP,
            archivePath = "/a.zip",
            destPath = "/dest",
            password = "",
            unarAvailable = true,
        )
        assertFalse(cmd!!.contains("-p"))
    }

    @Test
    fun `unar command shape`() {
        val cmd = GuestArchiveCommands.buildExtractCommand(
            format = ArchiveFormat.RAR,
            archivePath = "/storage/x/a.rar",
            destPath = "/storage/x/a-extracted",
            password = null,
            unarAvailable = true,
        )
        assertEquals("unar -D -o '/storage/x/a-extracted' '/storage/x/a.rar' < /dev/null", cmd)
    }

    @Test
    fun `unar carries the password`() {
        val cmd = GuestArchiveCommands.buildExtractCommand(
            format = ArchiveFormat.RAR,
            archivePath = "/a.rar",
            destPath = "/dest",
            password = "pw",
            unarAvailable = true,
        )
        assertEquals("unar -D -p 'pw' -o '/dest' '/a.rar' < /dev/null", cmd)
    }

    @Test
    fun `rar without unar has no command`() {
        val cmd = GuestArchiveCommands.buildExtractCommand(
            format = ArchiveFormat.RAR,
            archivePath = "/a.rar",
            destPath = "/dest",
            password = null,
            unarAvailable = false,
        )
        assertNull(cmd)
    }

    @Test
    fun `single quotes in the password are shell-escaped`() {
        val cmd = GuestArchiveCommands.buildExtractCommand(
            format = ArchiveFormat.ZIP,
            archivePath = "/a.zip",
            destPath = "/dest",
            password = "o'brien",
            unarAvailable = true,
        )
        assertTrue(cmd!!.contains("-p'o'\\''brien'"))
    }

    @Test
    fun `guest-visible paths are the shared storage mounts`() {
        assertTrue(isGuestVisiblePath("/storage/emulated/0/Download/a.zip"))
        assertTrue(isGuestVisiblePath("/sdcard/a.zip"))
        assertFalse(isGuestVisiblePath("/data/user/0/sh.haven.app/cache/a.zip"))
        assertFalse(isGuestVisiblePath("/"))
    }
}