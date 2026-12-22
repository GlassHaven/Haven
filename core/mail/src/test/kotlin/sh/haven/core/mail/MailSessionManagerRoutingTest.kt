package sh.haven.core.mail

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * CP-1 (Stage 2a) — proves [MailSessionManager] routes by the session's
 * [MailEngine] across the client registry so IMAP sessions connect and revoke
 * through their registered [MailClient]. No mockk: a recording fake suffices.
 */
class MailSessionManagerRoutingTest {

    private class FakeClient : MailClient {
        val logins = mutableListOf<Pair<String, MailConnectParams>>()
        val logouts = mutableListOf<String>()
        override suspend fun login(sessionId: String, params: MailConnectParams): MailLoginResult {
            logins += sessionId to params
            return MailLoginResult(uid = "uid", accessToken = "at", refreshToken = "rt", saltedKeyPass = "skp")
        }
        override suspend fun listFolders(sessionId: String) = emptyList<MailFolder>()
        override suspend fun listMessages(
            sessionId: String,
            folderId: String,
            desc: Boolean,
            limit: Int,
            offset: Int,
        ) = emptyList<MailMessage>()
        override suspend fun getMessageRaw(sessionId: String, messageId: String) = ByteArray(0)
        override suspend fun send(sessionId: String, mail: OutgoingMail) = SendResult(null, false)
        override suspend fun setSeen(sessionId: String, messageId: String, seen: Boolean) {}
        override suspend fun setFlagged(sessionId: String, messageId: String, flagged: Boolean) {}
        override suspend fun moveMessage(sessionId: String, messageId: String, destFolderId: String) {}
        override suspend fun deleteMessage(sessionId: String, messageId: String) {}
        override suspend fun copyMessage(sessionId: String, messageId: String, destFolderId: String) {}
        override suspend fun search(sessionId: String, folderId: String, criteria: MailSearchCriteria, limit: Int) = emptyList<MailMessage>()
        override suspend fun saveDraft(sessionId: String, mail: OutgoingMail) = "Drafts"
        override suspend fun createFolder(sessionId: String, name: String) = name
        override suspend fun deleteFolder(sessionId: String, folderId: String) {}
        override suspend fun folderUidState(sessionId: String, folderId: String) = MailFolderUidState(1, null, 0)
        override suspend fun listSince(sessionId: String, folderId: String, sinceUid: Long, max: Int) = emptyList<MailNewMessage>()
        override suspend fun logout(sessionId: String) { logouts += sessionId }
    }

    private fun managerWith(imap: FakeClient) =
        MailSessionManager(mapOf(MailEngine.IMAP to imap))

    @Test
    fun connectRoutesToTheSessionsEngine() = runBlocking {
        val imap = FakeClient()
        val mgr = managerWith(imap)

        val isid = mgr.registerSession("p2", "Imap", MailEngine.IMAP)
        mgr.connectSession(
            isid,
            MailConnectParams.Imap(
                username = "u", password = "pw",
                server = "imap.example.com", port = 993, smtpPort = 465, tls = true,
            ),
        )

        assertEquals("imap engine saw exactly its session", listOf(isid), imap.logins.map { it.first })
        assertTrue(imap.logins[0].second is MailConnectParams.Imap)
    }

    @Test
    fun clientLookupReturnsTheEngineForProfileAndSession() = runBlocking {
        val imap = FakeClient()
        val mgr = managerWith(imap)

        val isid = mgr.registerSession("p2", "Imap", MailEngine.IMAP)
        mgr.connectSession(
            isid,
            MailConnectParams.Imap(
                username = "u", password = "pw",
                server = "s", port = 993, smtpPort = 465, tls = true,
            ),
        )

        assertSame(imap, mgr.clientForProfile("p2"))
        assertSame(imap, mgr.clientForSession(isid))
        assertNull("unknown profile has no client", mgr.clientForProfile("nope"))
        assertNull("unknown session has no client", mgr.clientForSession("nope"))
    }

    @Test
    fun connectOnUnknownSessionThrows() = runBlocking {
        val mgr = managerWith(FakeClient())
        try {
            mgr.connectSession(
                "ghost",
                MailConnectParams.Imap(
                    username = "u", password = "pw",
                    server = "imap.example.com", port = 993, smtpPort = 465, tls = true,
                ),
            )
            fail("expected IllegalStateException for an unregistered session")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("ghost"))
        }
    }
}
