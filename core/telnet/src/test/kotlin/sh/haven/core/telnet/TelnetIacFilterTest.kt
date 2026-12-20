package sh.haven.core.telnet

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** Build a byte array from Int literals so tests read as protocol bytes. */
private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

private const val NOTHING = 0

private class Harness(policy: TelnetOptionPolicy = TelnetOptionPolicy()) {
    val filter = TelnetIacFilter(policy)
    fun feed(vararg values: Int): TelnetIngest = filter.feed(bytes(*values))
    fun feedChunks(vararg chunks: ByteArray): List<TelnetIngest> = chunks.map { filter.feed(it) }
}

/**
 * The filter is the whole protocol risk in this module: get it wrong and the
 * terminal shows garbage, or a server waits forever on an answer that never
 * comes. Everything here is asserted against literal bytes rather than against
 * [TelnetOut]'s own builders, so a bug in the builders cannot hide here too.
 */
class TelnetIacFilterTest {

    @Test
    fun `plain data passes through untouched`() {
        val r = Harness().feed(0x41, 0x42, 0x43)
        assertArrayEquals(bytes(0x41, 0x42, 0x43), r.data)
        assertArrayEquals(ByteArray(NOTHING), r.out)
    }

    @Test
    fun `IAC IAC yields a literal 0xFF and no reply`() {
        val r = Harness().feed(Telnet.IAC, Telnet.IAC, 0x41)
        assertArrayEquals(bytes(0xFF, 0x41), r.data)
        assertArrayEquals(ByteArray(NOTHING), r.out)
    }

    @Test
    fun `server WILL ECHO is accepted with DO ECHO`() {
        val r = Harness().feed(Telnet.IAC, Telnet.WILL, Telnet.ECHO)
        assertArrayEquals(ByteArray(NOTHING), r.data)
        assertArrayEquals(bytes(Telnet.IAC, Telnet.DO, Telnet.ECHO), r.out)
    }

    @Test
    fun `server WILL ECHO is refused when the policy says no`() {
        val r = Harness(TelnetOptionPolicy(serverEcho = false))
            .feed(Telnet.IAC, Telnet.WILL, Telnet.ECHO)
        assertArrayEquals(bytes(Telnet.IAC, Telnet.DONT, Telnet.ECHO), r.out)
    }

    @Test
    fun `server DO ECHO is refused, because we do not echo locally`() {
        val r = Harness().feed(Telnet.IAC, Telnet.DO, Telnet.ECHO)
        assertArrayEquals(bytes(Telnet.IAC, Telnet.WONT, Telnet.ECHO), r.out)
    }

    @Test
    fun `suppress-go-ahead is accepted in both directions`() {
        val h = Harness()
        assertArrayEquals(
            bytes(Telnet.IAC, Telnet.DO, Telnet.SUPPRESS_GO_AHEAD),
            h.feed(Telnet.IAC, Telnet.WILL, Telnet.SUPPRESS_GO_AHEAD).out,
        )
        assertArrayEquals(
            bytes(Telnet.IAC, Telnet.WILL, Telnet.SUPPRESS_GO_AHEAD),
            h.feed(Telnet.IAC, Telnet.DO, Telnet.SUPPRESS_GO_AHEAD).out,
        )
    }

    @Test
    fun `server WONT gets no reply`() {
        val r = Harness().feed(Telnet.IAC, Telnet.WONT, Telnet.ECHO)
        assertArrayEquals(ByteArray(NOTHING), r.data)
        assertArrayEquals(ByteArray(NOTHING), r.out)
    }

    @Test
    fun `server DONT is confirmed with WONT`() {
        val r = Harness().feed(Telnet.IAC, Telnet.DONT, Telnet.ECHO)
        assertArrayEquals(bytes(Telnet.IAC, Telnet.WONT, Telnet.ECHO), r.out)
    }

    @Test
    fun `an unknown option is refused rather than accepted`() {
        val r = Harness().feed(Telnet.IAC, Telnet.DO, 99)
        assertArrayEquals(bytes(Telnet.IAC, Telnet.WONT, 99), r.out)
    }

    @Test
    fun `single-byte commands are ignored`() {
        val h = Harness()
        for (cmd in listOf(Telnet.GA, Telnet.NOP, Telnet.AO, Telnet.IP, Telnet.BRK, Telnet.AYT, Telnet.EC, Telnet.EL)) {
            val r = h.feed(Telnet.IAC, cmd)
            assertEquals("IAC $cmd produced data", 0, r.data.size)
            assertEquals("IAC $cmd produced a reply", 0, r.out.size)
        }
    }

    @Test
    fun `a subnegotiation never reaches the terminal`() {
        // The garbage-suppression claim, stated directly: the server sends a
        // TTYPE request wrapped in visible text and the emulator must only see
        // the text.
        val r = Harness().feed(
            0x72, 0x6F, 0x75, 0x74, // "rou"
            Telnet.IAC, Telnet.SB, Telnet.TERMINAL_TYPE, 1, Telnet.IAC, Telnet.SE,
            0x74, 0x65, 0x72, // "ter"
        )
        assertArrayEquals(bytes(0x72, 0x6F, 0x75, 0x74, 0x74, 0x65, 0x72), r.data)
    }

    @Test
    fun `TTYPE SEND is answered with the policy terminal type`() {
        val r = Harness().feed(Telnet.IAC, Telnet.SB, Telnet.TERMINAL_TYPE, 1, Telnet.IAC, Telnet.SE)
        assertArrayEquals(
            bytes(
                Telnet.IAC, Telnet.SB, Telnet.TERMINAL_TYPE, 0,
                'x'.code, 't'.code, 'e'.code, 'r'.code, 'm'.code,
                Telnet.IAC, Telnet.SE,
            ),
            r.out,
        )
    }

    @Test
    fun `TTYPE IS records the server's type and draws nothing`() {
        val h = Harness()
        val r = h.feed(
            Telnet.IAC, Telnet.SB, Telnet.TERMINAL_TYPE, 0,
            'v'.code, 't'.code, Telnet.IAC, Telnet.SE,
        )
        assertArrayEquals(ByteArray(NOTHING), r.data)
        assertArrayEquals(ByteArray(NOTHING), r.out)
        assertEquals("vt", h.filter.remoteTerminalType)
    }

    @Test
    fun `a null terminal type refuses the option instead of hanging the server`() {
        val h = Harness(TelnetOptionPolicy(terminalType = null))
        assertArrayEquals(
            bytes(Telnet.IAC, Telnet.WONT, Telnet.TERMINAL_TYPE),
            h.feed(Telnet.IAC, Telnet.DO, Telnet.TERMINAL_TYPE).out,
        )
        assertArrayEquals(
            ByteArray(NOTHING),
            h.feed(Telnet.IAC, Telnet.SB, Telnet.TERMINAL_TYPE, 1, Telnet.IAC, Telnet.SE).out,
        )
    }

    @Test
    fun `NAWS is refused until a window size is known`() {
        val r = Harness().feed(Telnet.IAC, Telnet.DO, Telnet.NAWS)
        assertArrayEquals(bytes(Telnet.IAC, Telnet.WONT, Telnet.NAWS), r.out)
    }

    @Test
    fun `NAWS SEND is answered with the reported size`() {
        val h = Harness()
        h.filter.reportWindowSize(80, 24)
        val r = h.feed(Telnet.IAC, Telnet.SB, Telnet.NAWS, 1, Telnet.IAC, Telnet.SE)
        assertArrayEquals(
            bytes(
                Telnet.IAC, Telnet.SB, Telnet.NAWS,
                0, 80, 0, 24,
                Telnet.IAC, Telnet.SE,
            ),
            r.out,
        )
    }

    @Test
    fun `DO NAWS is accepted with WILL and immediate SB NAWS once a size is known`() {
        val h = Harness()
        h.filter.reportWindowSize(120, 40)
        val r = h.feed(Telnet.IAC, Telnet.DO, Telnet.NAWS)
        assertArrayEquals(
            bytes(
                Telnet.IAC, Telnet.WILL, Telnet.NAWS,
                Telnet.IAC, Telnet.SB, Telnet.NAWS, 0, 120, 0, 40, Telnet.IAC, Telnet.SE,
            ),
            r.out,
        )
    }

    @Test
    fun `a short NAWS payload is a request, not a size`() {
        val h = Harness()
        h.feed(Telnet.IAC, Telnet.SB, Telnet.NAWS, 1, Telnet.IAC, Telnet.SE)
        assertNull("a 1-byte payload is not a size", h.filter.remoteWindowSize)
    }

    @Test
    fun `a server-reported window size is parsed as unsigned 16-bit`() {
        // 256 columns is 0x0100: the high byte is 1, and a bare toInt() on a
        // signed byte would corrupt anything at or above 128.
        val h = Harness()
        val r = h.feed(
            Telnet.IAC, Telnet.SB, Telnet.NAWS,
            1, 0, 0, 40,
            Telnet.IAC, Telnet.SE,
        )
        assertEquals(TelnetWindowSize(256, 40), h.filter.remoteWindowSize)
        assertArrayEquals(ByteArray(NOTHING), r.data)
        assertArrayEquals(ByteArray(NOTHING), r.out)
    }

    @Test
    fun `an IAC IAC inside a subnegotiation does not end it early`() {
        val h = Harness()
        // The escaped 0xFF must land in the payload, not terminate the SB. If it
        // did, the trailing SE would be read as data and the next byte as a
        // command, leaking control characters into the terminal.
        val r = h.feed(
            Telnet.IAC, Telnet.SB, Telnet.TERMINAL_TYPE, 0,
            'a'.code, Telnet.IAC, Telnet.IAC, 'b'.code,
            Telnet.IAC, Telnet.SE,
        )
        assertArrayEquals("no control characters leaked", ByteArray(NOTHING), r.data)
        assertArrayEquals(ByteArray(NOTHING), r.out)
        // Still in DATA state: the next byte is ordinary terminal output.
        assertArrayEquals(bytes(0x43), h.feed(0x43).data)
    }

    @Test
    fun `a sequence split across chunks still parses`() {
        val h = Harness()
        val results = h.feedChunks(
            byteArrayOf(Telnet.IAC.toByte()),
            byteArrayOf(Telnet.WILL.toByte()),
            byteArrayOf(Telnet.ECHO.toByte(), 0x41),
        )
        assertArrayEquals("first chunk is a bare IAC", ByteArray(NOTHING), results[0].data)
        assertArrayEquals(ByteArray(NOTHING), results[0].out)
        assertArrayEquals(ByteArray(NOTHING), results[1].data)
        assertArrayEquals(bytes(0x41), results[2].data)
        assertArrayEquals(bytes(Telnet.IAC, Telnet.DO, Telnet.ECHO), results[2].out)
    }

    @Test
    fun `a subnegotiation split across chunks still parses`() {
        val h = Harness()
        val full = byteArrayOf(
            Telnet.IAC.toByte(), Telnet.SB.toByte(), Telnet.TERMINAL_TYPE.toByte(), 1,
            Telnet.IAC.toByte(), Telnet.SE.toByte(),
        )
        val a = h.filter.feed(full, 0, 3)
        val b = h.filter.feed(full, 3, full.size - 3)
        assertArrayEquals(ByteArray(NOTHING), a.data)
        assertArrayEquals(ByteArray(NOTHING), a.out)
        assertEquals(
            "TTYPE SEND answered across the chunk boundary",
            TelnetIngest.hex(bytes(Telnet.IAC, Telnet.SB, Telnet.TERMINAL_TYPE, 0, 'x'.code, 't'.code, 'e'.code, 'r'.code, 'm'.code, Telnet.IAC, Telnet.SE)),
            TelnetIngest.hex(b.out),
        )
    }

    @Test
    fun `a command byte inside a subnegotiation is payload and SE still ends it`() {
        val h = Harness()
        // RFC 854: within a subnegotiation everything except IAC SE and the
        // IAC IAC escape is payload, even a byte that is a command outside one.
        // An unknown option keeps the answer empty so the assertion is about
        // parsing, not about what we reply.
        val r = h.feed(Telnet.IAC, Telnet.SB, 99, Telnet.GA, Telnet.IAC, Telnet.SE)
        assertArrayEquals(ByteArray(NOTHING), r.data)
        assertArrayEquals(ByteArray(NOTHING), r.out)
        // Back in DATA: the next byte is ordinary terminal output.
        assertArrayEquals(bytes(0x43), h.feed(0x43).data)
    }

    @Test
    fun `an IAC command byte inside a subnegotiation abandons it and resynchronises`() {
        val h = Harness()
        // IAC SB <opt> <payload> IAC GA is malformed: GA is neither SE nor IAC,
        // so the subnegotiation is abandoned rather than swallowing the stream.
        h.feed(Telnet.IAC, Telnet.SB, 99, 0x41, Telnet.IAC, Telnet.GA)
        // The next byte must be read as data, not as more subnegotiation payload.
        assertArrayEquals(bytes(0x43), h.feed(0x43).data)
    }

    @Test
    fun `reportWindowSize returns the NAWS report and records the size`() {
        val h = Harness()
        val report = h.filter.reportWindowSize(132, 43)
        assertArrayEquals(
            bytes(Telnet.IAC, Telnet.SB, Telnet.NAWS, 0, 132, 0, 43, Telnet.IAC, Telnet.SE),
            report,
        )
        assertEquals(TelnetWindowSize(132, 43), h.filter.windowSize)
    }

    @Test
    fun `a policy window size is the starting report`() {
        val h = Harness(TelnetOptionPolicy(windowSize = TelnetWindowSize(80, 24)))
        assertEquals(TelnetWindowSize(80, 24), h.filter.windowSize)
    }

    @Test
    fun `an out-of-range feed range is rejected rather than silently clipped`() {
        val h = Harness()
        val chunk = bytes(0x41, 0x42)
        assertArrayEquals(bytes(0x41), h.filter.feed(chunk, 0, 1).data)
        // offset+length past the end would silently drop a byte if clipped, so
        // the reader thread's bug surfaces as an exception instead.
        assertThrows(IllegalArgumentException::class.java) { h.filter.feed(chunk, 1, 2) }
    }
}