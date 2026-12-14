package sh.haven.core.telnet

/**
 * Builders for the bytes a telnet client writes back to a server.
 *
 * Separate from [TelnetIacFilter] so the outbound side is testable without
 * driving the state machine, and so a resize can emit a window-size report
 * without going through the filter's parse state.
 */
object TelnetOut {

    /** `IAC <command> <option>`, three bytes. */
    fun option(command: Int, option: Int): ByteArray = byteArrayOf(
        Telnet.IAC.toByte(),
        command.toByte(),
        option.toByte(),
    )

    fun will(option: Int): ByteArray = option(Telnet.WILL, option)
    fun wont(option: Int): ByteArray = option(Telnet.WONT, option)
    fun doOption(option: Int): ByteArray = option(Telnet.DO, option)
    fun dont(option: Int): ByteArray = option(Telnet.DONT, option)

    /** `IAC SB <option> <payload> IAC SE`. An empty payload is legal. */
    fun subnegotiation(option: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val out = ByteArray(5 + payload.size)
        out[0] = Telnet.IAC.toByte()
        out[1] = Telnet.SB.toByte()
        out[2] = option.toByte()
        // destinationOffset, not startIndex: passing `startIndex` here would read
        // the payload from its own middle and write it at offset 0.
        payload.copyInto(out, destinationOffset = 3)
        out[out.size - 2] = Telnet.IAC.toByte()
        out[out.size - 1] = Telnet.SE.toByte()
        return out
    }

    /**
     * Reply to a server's `TTYPE SEND`. TTYPE's own sub-commands are `IS` (0)
     * and `SEND` (1); only `IS` is ever sent by a client answering a request.
     */
    fun terminalTypeIs(name: String): ByteArray = subnegotiation(
        Telnet.TERMINAL_TYPE,
        byteArrayOf(0) + name.toByteArray(Charsets.US_ASCII),
    )

    /** `IAC SB NAWS <cols-hi> <cols-lo> <rows-hi> <rows-lo> IAC SE`. */
    fun naws(size: TelnetWindowSize): ByteArray =
        subnegotiation(Telnet.NAWS, size.toNawsPayload())

    /**
     * Escape user keystrokes for the wire: every 0xFF becomes `IAC IAC`, since a
     * lone 0xFF would otherwise be read by the server as the start of a command.
     *
     * Deliberately does NOT translate CR to CRLF. RFC 854's NVT rule says a CR
     * should be followed by LF, but every telnetd Haven is likely to meet
     * (BusyBox, a router VTY, an old in.telnetd) accepts a bare CR, and adding
     * the LF ourselves would double every newline on a server that does its own
     * translation. Worth confirming against a real server on device; if a target
     * needs CRLF this is the one line to change.
     */
    fun escape(data: ByteArray): ByteArray {
        var needsEscape = false
        for (b in data) {
            if (isIac(b)) {
                needsEscape = true
                break
            }
        }
        if (!needsEscape) return data
        val out = ByteArray(data.size * 2)
        var n = 0
        for (b in data) {
            if (isIac(b)) out[n++] = Telnet.IAC.toByte()
            out[n++] = b
        }
        return out.copyOf(n)
    }

    /**
     * 0xFF is 255 unsigned and -1 signed, so a bare `toInt()` comparison against
     * [Telnet.IAC] never matches. Every byte comparison in this module masks.
     */
    private fun isIac(b: Byte): Boolean = (b.toInt() and 0xFF) == Telnet.IAC
}