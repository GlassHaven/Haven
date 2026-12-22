package sh.haven.feature.mail

import sh.haven.core.data.repository.ConnectionLogRepository
import sh.haven.core.mail.MailSessionManager
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Resolves the [MailBackend] for a profile, mirroring `feature/sftp`'s
 * TransportSelector. Pairs the session's [MailClient] with [RfcMailBackend]
 * and passes the profile id + connection log through so sends are audit-logged.
 */
@Singleton
class MailTransportSelector @Inject constructor(
    private val mailSessionManager: MailSessionManager,
    private val connectionLogRepository: ConnectionLogRepository,
) {
    /** A backend for [profileId], or null if the profile has no connected session. */
    fun resolve(profileId: String): MailBackend? {
        val sessionId = mailSessionManager.getSessionIdForProfile(profileId) ?: return null
        val client = mailSessionManager.clientForSession(sessionId) ?: return null
        return RfcMailBackend(client, sessionId, profileId, connectionLogRepository)
    }
}
