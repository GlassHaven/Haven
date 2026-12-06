package sh.haven.core.data.backup

import javax.inject.Inject
import javax.inject.Singleton

/**
 * Reads/writes the encrypted backup blob to a remote destination the user
 * already trusts — an existing connected SFTP / SMB / rclone profile (#323).
 * The interface lives in core/data so [BackupSyncManager] and the settings
 * layer depend only on it; the transport-backed implementation lives in the
 * app module (it needs `feature/sftp`'s `TransportSelector`, the same seam
 * `MailToolProvider` uses to write attachments to any connected filesystem).
 */
interface RemoteBackupIo {
    /** Write [data] to [remotePath] on the backend for [profileId]. */
    suspend fun writeBackup(profileId: String, remotePath: String, data: ByteArray)

    /** Read [remotePath] from the backend for [profileId]. */
    suspend fun readBackup(profileId: String, remotePath: String): ByteArray
}

/**
 * Push/pull an encrypted config backup to an existing remote (#323).
 *
 * Deliberately thin: [BackupService] already produces and consumes the
 * AES-256-GCM blob, and [RemoteBackupIo] already moves bytes to any connected
 * profile. This just composes the two. No scheduler and no conflict merge in
 * v1 — the remote copy is last-write-wins, and sync is a manual action, per
 * the shape agreed on the issue. Periodic automation can layer on later.
 *
 * The destination profile must be **connected** first (same as browsing it in
 * the Files tab): [RemoteBackupIo] resolves the live backend, opening an SFTP
 * session on demand but requiring SMB/rclone to be already connected. A
 * failure to resolve surfaces as the exception the caller maps to "connect the
 * destination first".
 */
/**
 * Thrown by [BackupSyncManager.push] when `allowClobberNewerRemote = false`
 * (automatic background push) and the remote destination holds a backup whose
 * `created` timestamp is newer than a local backup file that was just imported.
 */
class NewerRemoteBackupException(
    val remoteCreatedAtMs: Long,
    val importedCreatedAtMs: Long,
) : IllegalStateException(
    "Remote backup ($remoteCreatedAtMs) is newer than the imported local backup ($importedCreatedAtMs)",
)

@Singleton
class BackupSyncManager @Inject constructor(
    private val backupService: BackupService,
    private val remoteBackupIo: RemoteBackupIo,
) {
    /**
     * Encrypt the current config and write it to [remotePath] on [profileId].
     *
     * Before overwriting an existing remote backup, rotates the previous bytes
     * to `"$remotePath.prev"`. When [allowClobberNewerRemote] is false (used by
     * automatic background sync), refuses to overwrite a remote backup whose
     * `created` timestamp is newer than a recently imported local backup file.
     */
    suspend fun push(
        profileId: String,
        remotePath: String,
        password: String,
        allowClobberNewerRemote: Boolean = true,
    ) {
        val existing = runCatching { remoteBackupIo.readBackup(profileId, remotePath) }.getOrNull()
        if (existing != null && existing.isNotEmpty() && !allowClobberNewerRemote) {
            val floor = backupService.getLastImportedBackupCreatedAt()
            if (floor != null) {
                val remoteCreated = backupService.readCreatedTimestamp(existing, password)
                if (remoteCreated != null && remoteCreated > floor) {
                    throw NewerRemoteBackupException(remoteCreated, floor)
                }
            }
        }
        val data = backupService.export(password)
        if (existing != null && existing.isNotEmpty() && !existing.contentEquals(data)) {
            runCatching { remoteBackupIo.writeBackup(profileId, "$remotePath.prev", existing) }
        }
        remoteBackupIo.writeBackup(profileId, remotePath, data)
        backupService.clearLastImportedBackupCreatedAt()
    }

    /** Read [remotePath] from [profileId], decrypt, and restore it. */
    suspend fun pull(profileId: String, remotePath: String, password: String): BackupService.BackupResult {
        val data = remoteBackupIo.readBackup(profileId, remotePath)
        val result = backupService.import(data, password)
        backupService.clearLastImportedBackupCreatedAt()
        return result
    }
}
