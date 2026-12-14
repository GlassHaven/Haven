package sh.haven.core.telnet

/**
 * A live telnet byte pipe to a server.
 *
 * Callback-shaped rather than stream-shaped for the same reason
 * [sh.haven.core.usbserial.UsbSerialLink] is: the read loop belongs to the
 * implementation, so [TelnetSession] stays transport-agnostic and unit-testable
 * against a fake link with no socket and no server.
 *
 * [connect] is separate from [start] because the manager has to surface a
 * refused or unreachable connection as a failed connect (status ERROR) rather
 * than as an asynchronous read error after the fact.
 */
interface TelnetLink {

    /** Human-facing endpoint, e.g. `192.168.1.1:23`. */
    val displayName: String?

    /**
     * Open the connection. Throws on failure; the caller turns that into an
     * ERROR session. Must be called before [start].
     */
    fun connect()

    /**
     * Begin pumping incoming bytes to [onData]. [onError] fires once if the read
     * loop dies on its own (server hung up, socket reset); it does NOT fire on an
     * explicit [close].
     */
    fun start(onData: (ByteArray) -> Unit, onError: (Throwable) -> Unit)

    /** Write bytes to the server. Implementations swallow their own failures. */
    fun write(bytes: ByteArray)

    /** Tear down the read loop and release the socket. Idempotent. */
    fun close()
}