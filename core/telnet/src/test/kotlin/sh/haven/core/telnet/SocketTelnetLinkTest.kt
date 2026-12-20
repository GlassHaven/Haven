package sh.haven.core.telnet

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Verifies [SocketTelnetLink] writes off the caller thread (Android throws
 * NetworkOnMainThreadException when InputCoalescer flushes keystrokes or a
 * resize calls link.write from the main looper) and preserves write ordering.
 */
class SocketTelnetLinkTest {

    private class RecordingSocket(
        private val onWrite: (ByteArray, Int, Int) -> Unit,
    ) : Socket() {
        private val output = object : OutputStream() {
            override fun write(b: Int) {
                onWrite(byteArrayOf(b.toByte()), 0, 1)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                onWrite(b, off, len)
            }
        }

        override fun connect(endpoint: SocketAddress?, timeout: Int) = Unit
        override fun getInputStream(): InputStream = throw UnsupportedOperationException()
        override fun getOutputStream(): OutputStream = output
        override fun close() = Unit
    }

    @Test
    fun `write executes off the calling thread and preserves FIFO order`() {
        val callerThread = Thread.currentThread()
        val writerThread = AtomicReference<Thread?>()
        val received = ByteArrayOutputStream()
        val done = CountDownLatch(2)

        val link = SocketTelnetLink("127.0.0.1", 23).apply {
            socketFactory = {
                RecordingSocket { b, off, len ->
                    writerThread.compareAndSet(null, Thread.currentThread())
                    synchronized(received) {
                        received.write(b, off, len)
                    }
                    done.countDown()
                }
            }
        }
        link.connect()
        try {
            val first = "root".toByteArray(Charsets.US_ASCII)
            link.write(first)
            // Mutate caller buffer immediately after write() returns to prove
            // the queued payload was copied before async dispatch.
            first[0] = 'X'.code.toByte()
            link.write("\r".toByteArray(Charsets.US_ASCII))

            assertTrue("writes did not complete in time", done.await(2, TimeUnit.SECONDS))
            assertNotEquals(
                "socket write must run off the caller thread to avoid NetworkOnMainThreadException",
                callerThread,
                writerThread.get(),
            )
            assertArrayEquals("root\r".toByteArray(Charsets.US_ASCII), received.toByteArray())
        } finally {
            link.close()
        }
    }
}
