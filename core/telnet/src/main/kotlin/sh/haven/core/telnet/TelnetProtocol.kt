package sh.haven.core.telnet

/**
 * RFC 854 command bytes and the option bytes a minimal client has to know.
 *
 * Option numbers and their meanings come from the IANA telnet options registry;
 * the command space is RFC 854. Values are `Int`, not `Byte`: 240..255 do not
 * fit a signed Kotlin `Byte`, and every comparison in the filter masks with
 * `and 0xFF` anyway. Do not reorder — the numbers are the protocol.
 */
object Telnet {
    // Commands (RFC 854).
    const val SE = 240  // End of subnegotiation
    const val NOP = 241
    const val DM = 242  // Data Mark
    const val BRK = 243
    const val IP = 244  // Interrupt process
    const val AO = 245  // Abort output
    const val AYT = 246  // Are You There
    const val EC = 247  // Erase Character
    const val EL = 248  // Erase Line
    const val GA = 249  // Go Ahead
    const val SB = 250  // Subnegotiation begins
    const val WILL = 251
    const val WONT = 252
    const val DO = 253
    const val DONT = 254
    const val IAC = 255  // Interpret As Command

    // Options.
    const val BINARY = 0  // 8-bit data path
    const val ECHO = 1
    const val SUPPRESS_GO_AHEAD = 3
    const val TIMING_MARK = 5
    const val TERMINAL_TYPE = 24
    const val NAWS = 31  // Window size
    const val TERMINAL_SPEED = 32
    const val X_DISPLAY_LOCATION = 35
    const val LINEMODE = 34
    const val NEW_ENVIRON = 39
    const val AUTHENTICATION = 37
    const val ENCRYPT = 38

    /** True when [b] is one of the RFC 854 commands in 240..249. */
    fun isSingleByteCommand(b: Int): Boolean = b in SE..GA

    /** True when [b] is one of WILL / WONT / DO / DONT. */
    fun isOptionCommand(b: Int): Boolean = b == WILL || b == WONT || b == DO || b == DONT

    /** Short name for logs and error text; unknown options print as a number. */
    fun optionName(option: Int): String = when (option) {
        BINARY -> "BINARY"
        ECHO -> "ECHO"
        SUPPRESS_GO_AHEAD -> "SUPPRESS-GO-AHEAD"
        TERMINAL_TYPE -> "TERMINAL-TYPE"
        TERMINAL_SPEED -> "TERMINAL-SPEED"
        NAWS -> "NAWS"
        X_DISPLAY_LOCATION -> "X-DISPLAY-LOCATION"
        LINEMODE -> "LINEMODE"
        NEW_ENVIRON -> "NEW-ENVIRON"
        AUTHENTICATION -> "AUTHENTICATION"
        ENCRYPT -> "ENCRYPT"
        else -> option.toString()
    }

    /** Short name for logs; a byte outside the command space prints as a number. */
    fun commandName(b: Int): String = when (b) {
        SE -> "SE"
        NOP -> "NOP"
        DM -> "DM"
        BRK -> "BRK"
        IP -> "IP"
        AO -> "AO"
        AYT -> "AYT"
        EC -> "EC"
        EL -> "EL"
        GA -> "GA"
        SB -> "SB"
        WILL -> "WILL"
        WONT -> "WONT"
        DO -> "DO"
        DONT -> "DONT"
        IAC -> "IAC"
        else -> b.toString()
    }
}

/**
 * What this client is willing to negotiate, and the strings it answers a server
 * with.
 *
 * Everything not listed here is refused. That is deliberate: a client that
 * answers DO on an option it cannot honour produces a server waiting for a
 * subnegotiation that never arrives, which reads to the user as a hung
 * connection. Refusing is the failure mode that is visible.
 *
 * @param serverEcho accept a server's `WILL ECHO` so the remote side echoes our
 *   keystrokes. Haven has no local echo of its own — the emulator displays what
 *   the server sends back — so turning this off gives a terminal that shows
 *   nothing at all.
 * @param suppressGoAhead accept `WILL SUPPRESS-GO-AHEAD`; cuts the go-ahead
 *   traffic between prompt and response on chatty servers.
 * @param binary accept an 8-bit data path.
 * @param terminalType the string sent in reply to a server's `TTYPE SEND`, or
 *   null to refuse the option. The terminal this app embeds is termlib, a
 *   ConnectBot fork, which behaves as an xterm; a server that only knows vt100
 *   still works, it just does not get colour or cursor keys.
 * @param windowSize the size reported in reply to `NAWS SEND` and on resize.
 *   Null means never report, so a server that wraps on its own guess will
 *   mis-wrap on a rotated phone.
 */
data class TelnetOptionPolicy(
    val serverEcho: Boolean = true,
    val suppressGoAhead: Boolean = true,
    val binary: Boolean = true,
    val terminalType: String? = "xterm",
    val windowSize: TelnetWindowSize? = null,
)

/** A reported terminal window size, in character cells. */
data class TelnetWindowSize(val columns: Int, val rows: Int) {
    /** NAWS carries both dimensions as 16-bit big-endian pairs. */
    fun toNawsPayload(): ByteArray = byteArrayOf(
        ((columns ushr 8) and 0xFF).toByte(),
        (columns and 0xFF).toByte(),
        ((rows ushr 8) and 0xFF).toByte(),
        (rows and 0xFF).toByte(),
    )

    companion object {
        /**
         * Parse a server-reported size. NAWS is 16-bit unsigned, so the mask
         * matters: a bare `toInt()` on a byte above 127 goes negative.
         */
        fun fromPayload(payload: ByteArray): TelnetWindowSize? {
            if (payload.size < 4) return null
            val columns = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
            val rows = ((payload[2].toInt() and 0xFF) shl 8) or (payload[3].toInt() and 0xFF)
            if (columns <= 0 || rows <= 0) return null
            return TelnetWindowSize(columns, rows)
        }
    }
}