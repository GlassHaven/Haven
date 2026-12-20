package sh.haven.core.telnet

import kotlinx.coroutines.test.runTest
import sh.haven.core.telnet.TelnetSessionManager.SessionState.Status
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException

/**
 * The manager is the seam the rest of the app touches, so these tests drive it
 * through [openLink] with a [FakeTelnetLink] and never open a socket. What they
 * check is the state machine the terminal ViewModel and the Connections screen
 * read: register, connect, attach, detach, tear down.
 */
class TelnetSessionManagerTest {


    private fun manager(link: TelnetLink): TelnetSessionManager =
        TelnetSessionManager().apply { openLink = { _, _ -> link } }

    private fun countingManager(link: () -> TelnetLink): Pair<TelnetSessionManager, () -> Int> {
        var opened = 0
        val m = TelnetSessionManager().apply { openLink = { _, _ -> opened++; link() } }
        return m to { opened }
    }

    @Test
    fun `registerSession stores the endpoint and starts CONNECTING`() {
        val m = TelnetSessionManager()
        val id = m.registerSession("p1", "router", "192.168.1.1", 23)
        val s = m.sessions.value[id]!!
        assertEquals(Status.CONNECTING, s.status)
        assertEquals("192.168.1.1", s.host)
        assertEquals(23, s.port)
        assertEquals("router", s.label)
        assertEquals("p1", s.profileId)
        assertNull("no error before a connect is attempted", s.error)
    }

    @Test
    fun `connectSession opens the link and reports CONNECTED`() = runTest {
        val link = FakeTelnetLink()
        val m = manager(link)
        val id = m.registerSession("p1", "router", "10.0.0.1", 23)

        m.connectSession(id)

        val s = m.sessions.value[id]!!
        assertEquals(Status.CONNECTED, s.status)
        assertSame(link, s.link)
        assertTrue(m.isProfileConnected("p1"))
        assertEquals(1, m.activeSessions.size)
    }

    @Test
    fun `a refused connect lands in ERROR with the reason kept for the UI`() = runTest {
        val link = FakeTelnetLink().apply {
            connectFailure = ConnectException("Connection refused")
        }
        val m = manager(link)
        val id = m.registerSession("p1", "router", "10.0.0.1", 23)

        val result = runCatching { m.connectSession(id) }

        assertTrue("connect failure propagates to the caller", result.isFailure)
        val s = m.sessions.value[id]!!
        assertEquals(Status.ERROR, s.status)
        assertEquals("Connection refused", s.error)
        assertEquals("an errored session is not active", 0, m.activeSessions.size)
    }

    @Test
    fun `connectSession on an unknown session throws`() = runTest {
        val m = TelnetSessionManager()
        assertTrue(runCatching { m.connectSession("nope") }.exceptionOrNull() is IllegalStateException)
    }

    @Test
    fun `an empty host fails before any socket is opened`() = runTest {
        val (m, opened) = countingManager { FakeTelnetLink() }
        val id = m.registerSession("p1", "router", "", 23)

        assertTrue(runCatching { m.connectSession(id) }.isFailure)

        assertEquals("no socket opened for an empty host", 0, opened())
    }

    @Test
    fun `an out-of-range port fails before any socket is opened`() = runTest {
        val (m, opened) = countingManager { FakeTelnetLink() }
        for (port in listOf(0, -1, 65536)) {
            val id = m.registerSession("p1", "router", "10.0.0.1", port)
            assertTrue("port $port rejected", runCatching { m.connectSession(id) }.isFailure)
        }
        assertEquals(0, opened())
    }

    @Test
    fun `connectSession twice does not open a second link`() = runTest {
        val link = FakeTelnetLink()
        val (m, opened) = countingManager { link }
        val id = m.registerSession("p1", "router", "10.0.0.1", 23)

        m.connectSession(id)
        m.connectSession(id)

        assertEquals("the second connect is a no-op", 1, opened())
    }

    @Test
    fun `createTerminalSession attaches and strips negotiation`() = runTest {
        val link = FakeTelnetLink()
        val m = manager(link)
        val id = m.registerSession("p1", "router", "10.0.0.1", 23)
        m.connectSession(id)
        assertTrue(m.isReadyForTerminal(id))

        val received = StringBuilder()
        val session = m.createTerminalSession(id) { buf, off, len ->
            received.append(String(buf, off, len, Charsets.US_ASCII))
        }

        assertTrue(session != null)
        assertFalse("no longer ready once a terminal is attached", m.isReadyForTerminal(id))
        assertSame(session, m.sessions.value[id]!!.session)

        link.serverSends("MTS".toByteArray() + telnetBytes(Telnet.IAC, Telnet.WILL, Telnet.ECHO))
        assertEquals("MTS", received.toString())
        assertArrayEquals(telnetBytes(Telnet.IAC, Telnet.DO, Telnet.ECHO), link.writes.toByteArray())
    }

    @Test
    fun `createTerminalSession is idempotent and returns the same session`() = runTest {
        val link = FakeTelnetLink()
        val m = manager(link)
        val id = m.registerSession("p1", "router", "10.0.0.1", 23)
        m.connectSession(id)

        val first = m.createTerminalSession(id) { _, _, _ -> }
        val second = m.createTerminalSession(id) { _, _, _ -> }

        assertSame(first, second)
    }

    @Test
    fun `createTerminalSession before connect returns null`() {
        val m = TelnetSessionManager()
        val id = m.registerSession("p1", "router", "10.0.0.1", 23)
        assertNull(m.createTerminalSession(id) { _, _, _ -> })
    }

    @Test
    fun `detach keeps the session and replays the gap to the reattached ViewModel`() = runTest {
        val link = FakeTelnetLink()
        val m = manager(link)
        val id = m.registerSession("p1", "router", "10.0.0.1", 23)
        m.connectSession(id)
        val first = StringBuilder()
        val session = m.createTerminalSession(id) { buf, off, len ->
            first.append(String(buf, off, len, Charsets.US_ASCII))
        }!!

        link.serverSends("ab".toByteArray())
        m.detachTerminalSession(id)

        // #272: the session object survives, so isReadyForTerminal stays false
        // and a recreated ViewModel reattaches rather than building a second
        // terminal over the same socket.
        assertSame(session, m.sessions.value[id]!!.session)
        assertEquals(Status.CONNECTED, m.sessions.value[id]!!.status)
        assertFalse(m.isReadyForTerminal(id))

        // The old emulator is gone with the old ViewModel, but the session's
        // gap ring holds the bytes until the next one reattaches.
        link.serverSends("gap".toByteArray())

        val second = StringBuilder()
        assertTrue(m.reattachTerminalSession(id) { buf, off, len ->
            second.append(String(buf, off, len, Charsets.US_ASCII))
        })
        link.serverSends("cd".toByteArray())

        assertEquals("ab", first.toString())
        // The gap arrives before the live output, in order.
        assertEquals("gapcd", second.toString())
        assertFalse("the link survived the detach", link.closed.get())
    }

    @Test
    fun `createTerminalSession rewires an already-attached session`() = runTest {
        val link = FakeTelnetLink()
        val m = manager(link)
        val id = m.registerSession("p1", "router", "10.0.0.1", 23)
        m.connectSession(id)
        val original = m.createTerminalSession(id) { _, _, _ -> }!!

        val rewired = StringBuilder()
        val returned = m.createTerminalSession(id) { buf, off, len ->
            rewired.append(String(buf, off, len, Charsets.US_ASCII))
        }

        assertSame(original, returned)
        link.serverSends("x".toByteArray())
        assertEquals("x", rewired.toString())
    }

    @Test
    fun `reattachTerminalSession reports false for a session it does not own`() {
        val m = TelnetSessionManager()
        assertFalse(m.reattachTerminalSession("nope") { _, _, _ -> })
    }

    @Test
    fun `a server hangup moves the session to DISCONNECTED`() = runTest {
        val link = FakeTelnetLink()
        val m = manager(link)
        val id = m.registerSession("p1", "router", "10.0.0.1", 23)
        m.connectSession(id)
        m.createTerminalSession(id) { _, _, _ -> }

        link.serverHangup()

        assertEquals(Status.DISCONNECTED, m.sessions.value[id]!!.status)
        assertTrue(link.closed.get())
    }

    @Test
    fun `sendInput reaches the server`() = runTest {
        val link = FakeTelnetLink()
        val m = manager(link)
        val id = m.registerSession("p1", "router", "10.0.0.1", 23)
        m.connectSession(id)
        m.createTerminalSession(id) { _, _, _ -> }

        m.sendInput(id, "help\n")

        assertArrayEquals("help\n".toByteArray(), link.writes.toByteArray())
    }

    @Test
    fun `sendInput on a session with no terminal throws`() {
        val m = TelnetSessionManager()
        val id = m.registerSession("p1", "router", "10.0.0.1", 23)
        assertTrue(runCatching { m.sendInput(id, "x") }.isFailure)
    }

    @Test
    fun `resizeSession reports the new size to the server`() = runTest {
        val link = FakeTelnetLink()
        val m = manager(link)
        val id = m.registerSession("p1", "router", "10.0.0.1", 23)
        m.connectSession(id)
        m.createTerminalSession(id) { _, _, _ -> }

        m.resizeSession(id, 80, 24)

        assertArrayEquals(
            telnetBytes(Telnet.IAC, Telnet.SB, Telnet.NAWS, 0, 80, 0, 24, Telnet.IAC, Telnet.SE),
            link.writes.toByteArray(),
        )
    }

    @Test
    fun `default manager policy accepts DO NAWS with WILL and SB NAWS`() = runTest {
        val link = FakeTelnetLink()
        val m = manager(link)
        val id = m.registerSession("p1", "router", "10.0.0.1", 23)
        m.connectSession(id)
        m.createTerminalSession(id) { _, _, _ -> }

        link.serverSends(telnetBytes(Telnet.IAC, Telnet.DO, Telnet.NAWS))

        assertArrayEquals(
            telnetBytes(
                Telnet.IAC, Telnet.WILL, Telnet.NAWS,
                Telnet.IAC, Telnet.SB, Telnet.NAWS, 0, 80, 0, 24, Telnet.IAC, Telnet.SE,
            ),
            link.writes.toByteArray(),
        )
    }

    @Test
    fun `the manager policy is what the terminal actually negotiates with`() = runTest {
        val link = FakeTelnetLink()
        val m = manager(link)
        m.policy = TelnetOptionPolicy(terminalType = null)
        val id = m.registerSession("p1", "router", "10.0.0.1", 23)
        m.connectSession(id)
        m.createTerminalSession(id) { _, _, _ -> }

        link.serverSends(telnetBytes(Telnet.IAC, Telnet.SB, Telnet.TERMINAL_TYPE, 1, Telnet.IAC, Telnet.SE))

        assertEquals("a null terminal type answers nothing", 0, link.writes.size())
    }

    @Test
    fun `removeSession drops the session and closes the link`() = runTest {
        val link = FakeTelnetLink()
        val m = manager(link)
        val id = m.registerSession("p1", "router", "10.0.0.1", 23)
        m.connectSession(id)
        m.createTerminalSession(id) { _, _, _ -> }

        m.removeSession(id)

        assertTrue(m.sessions.value.isEmpty())
        assertTrue("link closed on teardown", link.awaitClose())
    }

    @Test
    fun `removeAllSessionsForProfile only touches that profile`() = runTest {
        val a = FakeTelnetLink()
        val b = FakeTelnetLink()
        val m = TelnetSessionManager().apply {
            var next = 0
            openLink = { _, _ -> if (next++ == 0) a else b }
        }
        val idA = m.registerSession("p1", "router", "10.0.0.1", 23)
        val idB = m.registerSession("p2", "player", "10.0.0.2", 23)
        m.connectSession(idA)
        m.connectSession(idB)
        m.createTerminalSession(idA) { _, _, _ -> }
        m.createTerminalSession(idB) { _, _, _ -> }

        m.removeAllSessionsForProfile("p1")

        assertEquals(listOf(idB), m.sessions.value.keys.toList())
        assertTrue(a.awaitClose())
        assertFalse("the other profile's link is untouched", b.closed.get())
    }

    @Test
    fun `disconnectAll empties the manager and closes every link`() = runTest {
        val a = FakeTelnetLink()
        val b = FakeTelnetLink()
        val m = TelnetSessionManager().apply {
            var next = 0
            openLink = { _, _ -> if (next++ == 0) a else b }
        }
        val idA = m.registerSession("p1", "router", "10.0.0.1", 23)
        val idB = m.registerSession("p2", "player", "10.0.0.2", 23)
        m.connectSession(idA)
        m.connectSession(idB)

        m.disconnectAll()

        assertTrue(m.sessions.value.isEmpty())
        assertTrue(a.awaitClose())
        assertTrue(b.awaitClose())
        assertFalse(m.isProfileConnected("p1"))
    }

    @Test
    fun `getSessionsForProfile returns only that profile's sessions`() = runTest {
        val m = TelnetSessionManager().apply { openLink = { _, _ -> FakeTelnetLink() } }
        m.registerSession("p1", "router", "10.0.0.1", 23)
        m.registerSession("p2", "player", "10.0.0.2", 23)

        assertEquals(1, m.getSessionsForProfile("p1").size)
        assertEquals(0, m.getSessionsForProfile("p3").size)
    }
}