package sh.haven.core.telnet

import java.io.ByteArrayOutputStream

/**
 * The result of feeding one chunk of server bytes through [TelnetIacFilter].
 *
 * Not a data class: `ByteArray` fields compare by reference in a generated
 * `equals`, so two identical ingests would compare unequal and hide a real
 * regression. [toString] prints both buffers as hex, which is what a test
 * failure needs to see.
 */
class TelnetIngest(val data: ByteArray, val out: ByteArray) {
    override fun toString(): String =
        "TelnetIngest(data=${hex(data)}, out=${hex(out)})"

    companion object {
        fun hex(bytes: ByteArray): String =
            bytes.joinToString(" ") { "%02x".format(it) }
    }
}

/**
 * Strips RFC 854 negotiation from a server's byte stream and answers it.
 *
 * A raw `Socket` cannot do either half on its own. Unhandled IAC sequences reach
 * the terminal emulator as drawn garbage, and a subnegotiation reaches it as a
 * run of control characters; meanwhile a server that asks and hears nothing may
 * sit waiting, which the user reads as a hung connection.
 *
 * [feed] is a pure function of the chunk plus the previous state, which is what
 * makes the whole thing unit-testable without a socket. Chunks may split a
 * sequence anywhere — the reader thread hands over whatever `read()` returned —
 * and the state machine resumes mid-sequence.
 *
 * Not thread-safe: one filter per session, driven by that session's reader
 * thread. [reportWindowSize] is the only other entry point and it reads a single
 * field rather than the parse state.
 */
class TelnetIacFilter(private val policy: TelnetOptionPolicy = TelnetOptionPolicy()) {

    private enum class State { DATA, IAC, OPTION, SB, SB_DATA, SB_IAC }

    private var state = State.DATA
    private var optionCommand = 0
    private var sbOption = 0
    private val data = ByteArrayOutputStream()
    private val out = ByteArrayOutputStream()
    private val subPayload = ByteArrayOutputStream()

    /** The terminal type the server last reported, if it ever did. */
    var remoteTerminalType: String? = null
        private set

    /** The window size the server last reported, if it ever did. */
    var remoteWindowSize: TelnetWindowSize? = null
        private set

    /**
     * Size we report for NAWS. Updated on resize; null means "never report".
     * Volatile because [reportWindowSize] runs on the UI thread while
     * [answer] reads it from the reader thread.
     */
    @Volatile
    var windowSize: TelnetWindowSize? = policy.windowSize
        private set

    /**
     * Consume [length] bytes of [chunk] from [offset].
     *
     * @return the literal bytes for the terminal and the option bytes to write
     *   back. Either may be empty; the caller should skip a zero-length write.
     */
    fun feed(chunk: ByteArray, offset: Int = 0, length: Int = chunk.size - offset): TelnetIngest {
        require(offset >= 0 && length >= 0 && offset + length <= chunk.size) {
            "range outside chunk: offset=$offset length=$length size=${chunk.size}"
        }
        data.reset()
        out.reset()
        var i = offset
        val end = offset + length
        while (i < end) {
            val b = chunk[i].toInt() and 0xFF
            i++
            when (state) {
                State.DATA -> if (b == Telnet.IAC) state = State.IAC else data.write(b)

                State.IAC -> when {
                    // IAC IAC is an escaped literal 0xFF, not a doubled command.
                    b == Telnet.IAC -> {
                        data.write(Telnet.IAC)
                        state = State.DATA
                    }
                    b == Telnet.SB -> {
                        sbOption = 0
                        subPayload.reset()
                        state = State.SB
                    }
                    Telnet.isOptionCommand(b) -> {
                        optionCommand = b
                        state = State.OPTION
                    }
                    // NOP, GA, AO, IP, BRK, AYT, EC, EL, DM and a stray SE all
                    // mean nothing to a client that never sends them.
                    else -> state = State.DATA
                }

                State.OPTION -> {
                    answer(optionCommand, b)
                    state = State.DATA
                }

                State.SB -> {
                    sbOption = b
                    state = State.SB_DATA
                }

                State.SB_DATA -> if (b == Telnet.IAC) state = State.SB_IAC else subPayload.write(b)

                State.SB_IAC -> when (b) {
                    Telnet.SE -> {
                        handleSubnegotiation(sbOption, subPayload.toByteArray())
                        state = State.DATA
                    }
                    // Inside a subnegotiation IAC IAC is again a literal 0xFF.
                    Telnet.IAC -> {
                        subPayload.write(Telnet.IAC)
                        state = State.SB_DATA
                    }
                    // A command byte inside a subnegotiation is malformed. Drop
                    // the rest and resynchronise on DATA rather than guessing.
                    else -> {
                        subPayload.reset()
                        state = State.DATA
                    }
                }
            }
        }
        return TelnetIngest(data.toByteArray(), out.toByteArray())
    }

    /**
     * Record a new terminal size and return the NAWS report to send, or empty
     * when there is nothing valid to report.
     *
     * Sent whether or not the server asked for it. A server that never
     * negotiated NAWS ignores an unsolicited subnegotiation, and waiting to be
     * asked means a server that only ever sends `DO NAWS` once at connect never
     * learns about a rotation.
     */
    fun reportWindowSize(columns: Int, rows: Int): ByteArray {
        val size = TelnetWindowSize(columns, rows)
        windowSize = size
        return TelnetOut.naws(size)
    }

    /** Answer a WILL / WONT / DO / DONT the server just sent. */
    private fun answer(command: Int, option: Int) {
        val reply = when (command) {
            // "I will do it" — accept with DO, refuse with DONT.
            Telnet.WILL -> when (option) {
                Telnet.ECHO -> if (policy.serverEcho) Telnet.DO else Telnet.DONT
                Telnet.SUPPRESS_GO_AHEAD -> if (policy.suppressGoAhead) Telnet.DO else Telnet.DONT
                Telnet.BINARY -> if (policy.binary) Telnet.DO else Telnet.DONT
                else -> null
            }

            // "I will not do it" — nothing to confirm, and promising to do it
            // ourselves would mean echoing locally, which Haven does not.
            Telnet.WONT -> null

            // "Please do it" — accept with WILL, refuse with WONT.
            Telnet.DO -> when (option) {
                // The server asks us to echo. The emulator displays whatever the
                // server sends back, so echoing here would double every
                // keystroke on the screen.
                Telnet.ECHO -> Telnet.WONT
                Telnet.SUPPRESS_GO_AHEAD -> if (policy.suppressGoAhead) Telnet.WILL else Telnet.WONT
                Telnet.BINARY -> if (policy.binary) Telnet.WILL else Telnet.WONT
                Telnet.TERMINAL_TYPE -> if (policy.terminalType != null) Telnet.WILL else Telnet.WONT
                Telnet.NAWS -> {
                    val size = windowSize
                    if (size != null) {
                        // Send SB NAWS immediately after WILL NAWS (RFC 1073):
                        // servers such as BusyBox telnetd expect the client to
                        // volunteer its window size without sending a prompt.
                        emit(TelnetOut.option(Telnet.WILL, Telnet.NAWS))
                        emit(TelnetOut.naws(size))
                        return
                    }
                    Telnet.WONT
                }
                else -> Telnet.WONT
            }

            // "Stop doing it" — confirm with WONT.
            Telnet.DONT -> Telnet.WONT
            else -> null
        } ?: return
        emit(TelnetOut.option(reply, option))
    }

    private fun handleSubnegotiation(option: Int, payload: ByteArray) {
        when (option) {
            Telnet.TERMINAL_TYPE -> {
                // A leading 0 is TTYPE's IS sub-command; the single-byte SEND
                // (and anything else) is a request for our type.
                if (payload.isNotEmpty() && payload[0].toInt() == 0) {
                    remoteTerminalType = payload.copyOfRange(1, payload.size)
                        .toString(Charsets.US_ASCII)
                        .takeIf { it.isNotEmpty() }
                } else {
                    val name = policy.terminalType ?: return
                    emit(TelnetOut.terminalTypeIs(name))
                }
            }

            Telnet.NAWS -> {
                // Four bytes is a size report from the server; anything shorter
                // (the single-byte SEND) is a request for ours. Keying on length
                // rather than on the SEND constant avoids depending on a value
                // the RFC does not need us to know.
                if (payload.size >= 4) {
                    remoteWindowSize = TelnetWindowSize.fromPayload(payload)
                } else {
                    windowSize?.let { emit(TelnetOut.naws(it)) }
                }
            }

            // TERMINAL_SPEED, LINEMODE, NEW-ENVIRON, X-DISPLAY-LOCATION and the
            // rest are refused at the option level, so a subnegotiation for them
            // should not arrive. Ignoring it is the safe answer if one does.
            else -> Unit
        }
    }

    private fun emit(bytes: ByteArray) {
        out.write(bytes, 0, bytes.size)
    }
}