package sh.haven.core.telnet

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Build a byte array from Int literals so tests read as protocol bytes. */
internal fun telnetBytes(vararg values: Int): ByteArray =
    ByteArray(values.size) { values[it].toByte() }

/**
 * A [TelnetLink] with no socket: the server's "output" is whatever the test
 * feeds via [serverSends]; the client's writes accumulate in [writes].
 *
 * Internal rather than private so [TelnetSessionManagerTest] can reuse it.
 */
internal class FakeTelnetLink : TelnetLink {
    val writes = ByteArrayOutputStream()
    val closed = AtomicBoolean(false)
    val closedLatch = CountDownLatch(1)

    /** Set by the failure tests; [connect] throws with this instead of opening. */
    var connectFailure: Exception? = null

    private var onData: ((ByteArray) -> Unit)? = null
    private var onError: ((Throwable) -> Unit)? = null

    override val displayName: String? = "fake:23"

    override fun connect() {
        connectFailure?.let { throw it }
    }

    override fun start(onData: (ByteArray) -> Unit, onError: (Throwable) -> Unit) {
        this.onData = onData
        this.onError = onError
    }

    override fun write(bytes: ByteArray) {
        writes.write(bytes, 0, bytes.size)
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) closedLatch.countDown()
    }

    fun serverSends(bytes: ByteArray) = onData?.invoke(bytes)

    /** Simulate the server hanging up mid-session. */
    fun serverHangup(e: Throwable = RuntimeException("server closed")) = onError?.invoke(e)

    fun awaitClose(seconds: Long = 2): Boolean = closedLatch.await(seconds, TimeUnit.SECONDS)
}

private fun String.ascii(): ByteArray = toByteArray(Charsets.US_ASCII)

class TelnetSessionTest {

    private fun session(
        link: FakeTelnetLink = FakeTelnetLink(),
        policy: TelnetOptionPolicy = TelnetOptionPolicy(),
        onDisconnected: (String) -> Unit = {},
        onData: (ByteArray, Int, Int) -> Unit = { _, _, _ -> },
        gapCapacityBytes: Int = 256 * 1024,
    ) = TelnetSession("s1", link, TelnetIacFilter(policy), onData, onDisconnected, gapCapacityBytes)

    @Test
    fun `server output reaches the terminal with negotiation stripped`() {
        val link = FakeTelnetLink()
        val received = StringBuilder()
        val session = session(link, onData = { buf, off, len ->
            received.append(String(buf, off, len, Charsets.US_ASCII))
        })
        session.start()

        link.serverSends("Login:".ascii() + telnetBytes(Telnet.IAC, Telnet.WILL, Telnet.ECHO))

        assertEquals("Login:", received.toString())
        // The answer to WILL ECHO went back to the server, not to the screen.
        assertArrayEquals(telnetBytes(Telnet.IAC, Telnet.DO, Telnet.ECHO), link.writes.toByteArray())
    }

    @Test
    fun `sendInput escapes a literal 0xFF on the wire`() {
        val link = FakeTelnetLink()
        val session = session(link)
        session.start()

        session.sendInput(telnetBytes('a'.code, Telnet.IAC, 'b'.code))

        assertArrayEquals(
            telnetBytes('a'.code, Telnet.IAC, Telnet.IAC, 'b'.code),
            link.writes.toByteArray(),
        )
    }

    @Test
    fun `sendInput passes ordinary keystrokes through unchanged`() {
        val link = FakeTelnetLink()
        val session = session(link)
        session.start()

        session.sendInput("ls -la\n".ascii())

        assertArrayEquals("ls -la\n".ascii(), link.writes.toByteArray())
    }

    @Test
    fun `resize reports the new window size to the server`() {
        val link = FakeTelnetLink()
        val session = session(link)
        session.start()

        session.resize(132, 43)

        assertArrayEquals(
            telnetBytes(Telnet.IAC, Telnet.SB, Telnet.NAWS, 0, 132, 0, 43, Telnet.IAC, Telnet.SE),
            link.writes.toByteArray(),
        )
    }

    @Test
    fun `a server hangup fires onDisconnected once and releases the link`() {
        val link = FakeTelnetLink()
        var drops = 0
        val session = session(link, onDisconnected = { drops++ })
        session.start()

        link.serverHangup()

        assertEquals(1, drops)
        assertTrue("link released on drop", link.closed.get())
        assertTrue(session.isClosed)
    }

    @Test
    fun `an explicit close is a user teardown and does not fire onDisconnected`() {
        val link = FakeTelnetLink()
        var drops = 0
        val session = session(link, onDisconnected = { drops++ })
        session.start()

        session.close()

        assertEquals("no disconnect callback on user teardown", 0, drops)
        assertTrue(link.closed.get())
        assertTrue(session.isClosed)
    }

    @Test
    fun `close is idempotent`() {
        val link = FakeTelnetLink()
        val session = session(link)
        session.start()
        session.close()
        session.close()
        assertTrue(link.closed.get())
        // The latch counts down once, so a second countDown would have thrown.
        assertTrue(link.awaitClose())
    }

    @Test
    fun `detach buffers the gap and reattach replays it before live output`() {
        val link = FakeTelnetLink()
        val first = StringBuilder()
        val second = StringBuilder()
        val session = session(link, onData = { buf, off, len ->
            first.append(String(buf, off, len, Charsets.US_ASCII))
        })
        session.start()

        link.serverSends("ab".ascii())
        session.detach()
        link.serverSends("cd".ascii())
        session.reattach { buf, off, len -> second.append(String(buf, off, len, Charsets.US_ASCII)) }
        link.serverSends("ef".ascii())

        assertEquals("ab", first.toString())
        // "cd" arrived while nothing was attached and is replayed first, so
        // the new terminal sees the stream in order: "cd" then "ef".
        assertEquals("cdef", second.toString())
    }

    @Test
    fun `the gap ring evicts the oldest bytes once full`() {
        val link = FakeTelnetLink()
        val replayed = StringBuilder()
        val session = session(link, gapCapacityBytes = 4)
        session.start()
        session.detach()

        link.serverSends("abcd".ascii())
        link.serverSends("e".ascii())

        session.reattach { buf, off, len -> replayed.append(String(buf, off, len, Charsets.US_ASCII)) }

        assertEquals("bcde", replayed.toString())
    }

    @Test
    fun `a second reattach without an intervening detach does not replay twice`() {
        val link = FakeTelnetLink()
        val first = StringBuilder()
        val second = StringBuilder()
        val session = session(link, onData = { buf, off, len ->
            first.append(String(buf, off, len, Charsets.US_ASCII))
        })
        session.start()

        link.serverSends("ab".ascii())
        session.detach()
        link.serverSends("cd".ascii())
        session.reattach { buf, off, len -> first.append(String(buf, off, len, Charsets.US_ASCII)) }
        session.reattach { buf, off, len -> second.append(String(buf, off, len, Charsets.US_ASCII)) }
        link.serverSends("ef".ascii())

        // The gap was handed to the first reattach; the second takes over
        // without a replay, and only live output reaches it.
        assertEquals("abcd", first.toString())
        assertEquals("ef", second.toString())
    }

    @Test
    fun `negotiation is still answered while detached and only literal bytes are buffered`() {
        val link = FakeTelnetLink()
        val replayed = StringBuilder()
        val session = session(link)
        session.start()
        session.detach()

        link.serverSends(
            telnetBytes(Telnet.IAC, Telnet.WILL, Telnet.ECHO) + "hi".ascii(),
        )

        session.reattach { buf, off, len -> replayed.append(String(buf, off, len, Charsets.US_ASCII)) }

        // The IAC sequence never reached the gap ring; only "hi" did.
        assertEquals("hi", replayed.toString())
        // The negotiation answer still went out on the wire while detached.
        assertArrayEquals(
            telnetBytes(Telnet.IAC, Telnet.DO, Telnet.ECHO),
            link.writes.toByteArray(),
        )
    }

    @Test
    fun `output arriving after close is dropped`() {
        val link = FakeTelnetLink()
        val received = StringBuilder()
        val session = session(link, onData = { buf, off, len ->
            received.append(String(buf, off, len, Charsets.US_ASCII))
        })
        session.start()
        session.close()

        link.serverSends("late".ascii())

        assertEquals("", received.toString())
        assertTrue(session.isClosed)
    }

    @Test
    fun `sendInput after close writes nothing`() {
        val link = FakeTelnetLink()
        val session = session(link)
        session.start()
        session.close()

        session.sendInput("x".ascii())

        assertEquals(0, link.writes.size())
    }
}