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
}
