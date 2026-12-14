package sh.haven.core.telnet

import android.util.Log
import java.io.EOFException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

private const val TAG = "SocketTelnetLink"

/**
 * A telnet link over a plain TCP socket.
 *
 * One daemon reader thread per link, blocking on `read()` into an 8 KiB buffer
 * and handing whatever arrives to [TelnetSession], which runs it through the IAC
 * filter. Chunk boundaries do not line up with IAC sequences in practice, so the
 * filter is a state machine rather than a per-chunk parser.
 *
 * `tcpNoDelay` is on because a telnet session is keystroke-traffic: Nagle plus a
 * delayed ACK turns every keystroke into a wait. `keepAlive` is on so a phone
 * that lost its Wi-Fi eventually reports the drop instead of holding a session
 * open forever.
 */
class SocketTelnetLink(
    private val host: String,
    private val port: Int,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val soTimeoutMs: Int = 0,
) : TelnetLink {

    @Volatile
    private var socket: Socket? = null

    @Volatile
    private var reading = false

    private var readerThread: Thread? = null

    override val displayName: String get() = "$host:$port"

    /** Test seam: supplies the socket. Real path opens a TCP connection. */
    internal var socketFactory: () -> Socket = { Socket() }

    override fun connect() {
        val opened = socketFactory()
        try {
            opened.connect(InetSocketAddress(host, port), connectTimeoutMs)
            opened.tcpNoDelay = true
            opened.keepAlive = true
            if (soTimeoutMs > 0) opened.soTimeout = soTimeoutMs
        } catch (e: Exception) {
            runCatching { opened.close() }
            throw e
        }
        socket = opened
    }

    override fun start(onData: (ByteArray) -> Unit, onError: (Throwable) -> Unit) {
        val s = socket ?: throw IllegalStateException("connect() before start()")
        if (reading) return
        reading = true
        readerThread = Thread({
            val input = s.getInputStream()
            val buffer = ByteArray(READ_BUFFER_BYTES)
            while (reading) {
                try {
                    val n = input.read(buffer)
                    if (n < 0) {
                        // EOF is the server hanging up, not a user teardown.
                        onError(EOFException("telnet server $host:$port closed the connection"))
                        break
                    }
                    if (n > 0) onData(buffer.copyOf(n))
                } catch (e: SocketTimeoutException) {
                    // soTimeout is a poll interval, not a failure: a server that
                    // is simply quiet stays connected.
                } catch (e: Exception) {
                    if (reading) onError(e)
                    break
                }
            }
            reading = false
        }, "telnet-reader-$host:$port").apply {
            isDaemon = true
            start()
        }
    }

    override fun write(bytes: ByteArray) {
        val s = socket ?: return
        try {
            s.getOutputStream().write(bytes)
        } catch (e: Exception) {
            // A failed write is not worth tearing the session down over: the
            // reader thread hits the same dead socket and reports the real drop.
            Log.d(TAG, "write to $host:$port failed: ${e.message}")
        }
    }

    override fun close() {
        reading = false
        val s = socket
        socket = null
        runCatching { s?.close() }
        // Closing the socket unblocks the reader; interrupt covers a reader parked
        // somewhere else. Both are idempotent.
        readerThread?.interrupt()
        readerThread = null
    }

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000
        private const val READ_BUFFER_BYTES = 8192
    }
}