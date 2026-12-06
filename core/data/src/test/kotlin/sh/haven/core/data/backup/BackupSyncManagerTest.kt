package sh.haven.core.data.backup

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test
import java.io.FileNotFoundException

/**
 * #323: BackupSyncManager composes BackupService (encrypt/decrypt) with
 * RemoteBackupIo (move bytes), rotating any existing remote backup to `.prev`
 * before overwrite and guarding background auto-push against clobbering a
 * remote backup that is newer than a recently imported local backup file.
 */
class BackupSyncManagerTest {

    private val encrypted = byteArrayOf(1, 2, 3, 4, 5)
    private val previousRemote = byteArrayOf(9, 8, 7, 6)

    @Test
    fun `push exports then writes the encrypted bytes when no prior remote file exists`() = runTest {
        val backup = mockk<BackupService>(relaxed = true)
        val io = mockk<RemoteBackupIo>(relaxed = true)
        coEvery { io.readBackup("p1", "haven-backup.enc") } throws FileNotFoundException("missing")
        coEvery { backup.export("pw") } returns encrypted
        val mgr = BackupSyncManager(backup, io)

        val written = slot<ByteArray>()
        coEvery { io.writeBackup("p1", "haven-backup.enc", capture(written)) } returns Unit

        mgr.push("p1", "haven-backup.enc", "pw")

        coVerify(exactly = 1) { backup.export("pw") }
        coVerify(exactly = 0) { io.writeBackup("p1", "haven-backup.enc.prev", any()) }
        assertArrayEquals("must write exactly the encrypted blob", encrypted, written.captured)
        coVerify(exactly = 1) { backup.clearLastImportedBackupCreatedAt() }
    }

    @Test
    fun `push rotates existing remote backup to dot-prev before overwriting`() = runTest {
        val backup = mockk<BackupService>(relaxed = true)
        val io = mockk<RemoteBackupIo>(relaxed = true)
        coEvery { io.readBackup("p1", "haven-backup.enc") } returns previousRemote
        coEvery { backup.export("pw") } returns encrypted
        val mgr = BackupSyncManager(backup, io)

        mgr.push("p1", "haven-backup.enc", "pw")

        coVerifyOrder {
            io.readBackup("p1", "haven-backup.enc")
            io.writeBackup("p1", "haven-backup.enc.prev", previousRemote)
            io.writeBackup("p1", "haven-backup.enc", encrypted)
        }
    }

    @Test
    fun `auto push refuses to clobber remote backup newer than imported local backup`() = runTest {
        val backup = mockk<BackupService>(relaxed = true)
        val io = mockk<RemoteBackupIo>(relaxed = true)
        coEvery { io.readBackup("p1", "haven-backup.enc") } returns previousRemote
        coEvery { backup.getLastImportedBackupCreatedAt() } returns 1_700_000_000_000L
        every { backup.readCreatedTimestamp(previousRemote, "pw") } returns 1_702_000_000_000L
        val mgr = BackupSyncManager(backup, io)

        try {
            mgr.push("p1", "haven-backup.enc", "pw", allowClobberNewerRemote = false)
            fail("Expected NewerRemoteBackupException")
        } catch (expected: NewerRemoteBackupException) {
            assertEquals(1_702_000_000_000L, expected.remoteCreatedAtMs)
            assertEquals(1_700_000_000_000L, expected.importedCreatedAtMs)
        }

        coVerify(exactly = 0) { backup.export(any()) }
        coVerify(exactly = 0) { io.writeBackup(any(), any(), any()) }
        coVerify(exactly = 0) { backup.clearLastImportedBackupCreatedAt() }
    }

    @Test
    fun `manual push rotates dot-prev and overwrites even when remote is newer than imported floor`() = runTest {
        val backup = mockk<BackupService>(relaxed = true)
        val io = mockk<RemoteBackupIo>(relaxed = true)
        coEvery { io.readBackup("p1", "haven-backup.enc") } returns previousRemote
        coEvery { backup.getLastImportedBackupCreatedAt() } returns 1_700_000_000_000L
        every { backup.readCreatedTimestamp(previousRemote, "pw") } returns 1_702_000_000_000L
        coEvery { backup.export("pw") } returns encrypted
        val mgr = BackupSyncManager(backup, io)

        mgr.push("p1", "haven-backup.enc", "pw", allowClobberNewerRemote = true)

        coVerifyOrder {
            io.writeBackup("p1", "haven-backup.enc.prev", previousRemote)
            io.writeBackup("p1", "haven-backup.enc", encrypted)
        }
        coVerify(exactly = 1) { backup.clearLastImportedBackupCreatedAt() }
    }

    @Test
    fun `pull reads the remote then imports what it read and clears imported floor`() = runTest {
        val backup = mockk<BackupService>(relaxed = true)
        val io = mockk<RemoteBackupIo>()
        val result = BackupService.BackupResult(count = 7)
        coEvery { io.readBackup("p1", "haven-backup.enc") } returns encrypted
        val imported = slot<ByteArray>()
        coEvery { backup.import(capture(imported), "pw") } returns result
        val mgr = BackupSyncManager(backup, io)

        val out = mgr.pull("p1", "haven-backup.enc", "pw")

        assertArrayEquals("must import exactly the bytes read from the remote", encrypted, imported.captured)
        assertSame("returns the BackupService result verbatim", result, out)
        assertEquals(7, out.count)
        coVerify(exactly = 1) { backup.clearLastImportedBackupCreatedAt() }
    }

    @Test(expected = IllegalStateException::class)
    fun `push propagates a transport failure (e_g_ destination not connected)`() = runTest {
        val backup = mockk<BackupService>(relaxed = true)
        val io = mockk<RemoteBackupIo>()
        coEvery { io.readBackup(any(), any()) } throws IllegalStateException("not connected")
        coEvery { backup.export(any()) } returns encrypted
        coEvery { io.writeBackup(any(), any(), any()) } throws IllegalStateException("not connected")
        BackupSyncManager(backup, io).push("p1", "x.enc", "pw")
    }
}
