package sh.haven.core.et

import android.content.ContextWrapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class EtSessionManagerTest {

    private class StubSocket : Socket() {
        private val inStream = ByteArrayInputStream(ByteArray(0))
        private val outStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = inStream
        override fun getOutputStream(): OutputStream = outStream
        override fun setTcpNoDelay(on: Boolean) {}
        override fun setSoTimeout(timeout: Int) {}
        override fun close() {}
    }

    @Test
    fun `createTerminalSession forwards profile socketDialer to EtSession transport`() {
        val manager = EtSessionManager(ContextWrapper(null))
        val sessionId = manager.registerSession(profileId = "prof-ygg", label = "Ygg ET")

        val dialed = AtomicReference<Triple<String, Int, Int>>()
        val dialLatch = CountDownLatch(1)

        manager.connectSession(
            sessionId = sessionId,
            serverHost = "200:dab9:abcd::42",
            etPort = 2022,
            clientId = "XXX1234567890abc",
            passkey = "0123456789abcdef0123456789abcdef",
            socketDialer = { host, port, timeoutMs ->
                dialed.set(Triple(host, port, timeoutMs))
                dialLatch.countDown()
                StubSocket()
            },
        )

        val etSession = manager.createTerminalSession(sessionId) { _, _, _ -> }
        assertNotNull(etSession)
        try {
            etSession!!.start()
            assertTrue("Expected EtSession to dial via supplied socketDialer", dialLatch.await(5, TimeUnit.SECONDS))
            assertEquals(Triple("200:dab9:abcd::42", 2022, 10_000), dialed.get())
        } finally {
            etSession?.close()
            manager.removeSession(sessionId)
        }
    }

    @Test
    fun `Phase 2 transport dial failure transitions session to ERROR, releases sshClient and tunnelLease, and notifies callback`() {
        val manager = EtSessionManager(ContextWrapper(null))
        val sessionId = manager.registerSession(profileId = "prof-et", label = "ET Prod")

        val sshClosedLatch = CountDownLatch(1)
        val leaseClosedLatch = CountDownLatch(1)
        val errorLatch = CountDownLatch(1)
        val reportedError = AtomicReference<Pair<String, String?>>()
        val verboseBuffer = java.util.concurrent.ConcurrentLinkedQueue<String>()

        manager.connectSession(
            sessionId = sessionId,
            serverHost = "10.0.0.42",
            etPort = 2022,
            clientId = "XXX1234567890abc",
            passkey = "0123456789abcdef0123456789abcdef",
            sshClient = java.io.Closeable { sshClosedLatch.countDown() },
            verboseBuffer = verboseBuffer,
            socketDialer = { _, _, _ -> throw java.net.ConnectException("Connection refused (port 2022)") },
            tunnelLease = java.io.Closeable { leaseClosedLatch.countDown() },
            onTransportError = { msg, log ->
                reportedError.set(msg to log)
                errorLatch.countDown()
            },
        )

        val etSession = manager.createTerminalSession(sessionId) { _, _, _ -> }
        assertNotNull(etSession)
        try {
            etSession!!.start()
            assertTrue("Expected onTransportError callback", errorLatch.await(5, TimeUnit.SECONDS))
            val state = manager.sessions.value[sessionId]
            assertNotNull(state)
            assertEquals(EtSessionManager.SessionState.Status.ERROR, state!!.status)
            assertTrue(state.lastError.orEmpty().contains("Connection refused"))
            assertTrue(reportedError.get().first.contains("Connection refused"))
            assertTrue("Expected verbose transport log to be drained", !reportedError.get().second.isNullOrBlank())
            assertTrue("Expected kept-alive sshClient to be closed", sshClosedLatch.await(3, TimeUnit.SECONDS))
            assertTrue("Expected jump-host tunnelLease to be closed", leaseClosedLatch.await(3, TimeUnit.SECONDS))
        } finally {
            etSession?.close()
            manager.removeSession(sessionId)
        }
    }

    @Test
    fun `removeSession closes attached tunnelLease and sshClient`() {
        val manager = EtSessionManager(ContextWrapper(null))
        val sessionId = manager.registerSession(profileId = "prof-jump", label = "Jump ET")
        val sshClosedLatch = CountDownLatch(1)
        val leaseClosedLatch = CountDownLatch(1)

        manager.connectSession(
            sessionId = sessionId,
            serverHost = "127.0.0.1",
            etPort = 41234,
            clientId = "XXX1234567890abc",
            passkey = "0123456789abcdef0123456789abcdef",
            sshClient = java.io.Closeable { sshClosedLatch.countDown() },
            tunnelLease = java.io.Closeable { leaseClosedLatch.countDown() },
        )

        manager.removeSession(sessionId)
        assertTrue(leaseClosedLatch.await(3, TimeUnit.SECONDS))
        assertTrue(sshClosedLatch.await(3, TimeUnit.SECONDS))
    }
}
