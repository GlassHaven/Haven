package sh.haven.core.telnet

import android.util.Log
import sh.haven.core.redact.LogRedact
import java.io.EOFException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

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
    /** Optional pre-connected socket dialer (tunnel / upstream SOCKS5 or HTTP proxy, #966). */
    private val socketDialer: ((host: String, port: Int, timeoutMs: Int) -> Socket)? = null,
) : TelnetLink {

    @Volatile
    private var socket: Socket? = null

    @Volatile
    private var reading = false

    private var readerThread: Thread? = null

    // Serializes all outbound writes off the caller thread (InputCoalescer and
    // resize run on the Android main looper, where a direct Socket.write throws
    // NetworkOnMainThreadException) and keeps reader-thread IAC replies from
    // interleaving with keystrokes.
    @Volatile
    private var writerExecutor: ExecutorService? = null

    override val displayName: String get() = "$host:$port"

    /** Test seam: supplies the socket. Real path opens a TCP connection. */
    internal var socketFactory: () -> Socket = { Socket() }

    override fun connect() {
        val dialer = socketDialer
        val opened = if (dialer != null) {
            dialer(host, port, connectTimeoutMs)
        } else {
            socketFactory().also { s ->
                try {
                    s.connect(InetSocketAddress(host, port), connectTimeoutMs)
                } catch (e: Exception) {
                    runCatching { s.close() }
                    throw e
                }
            }
        }
        try {
            opened.tcpNoDelay = true
            opened.keepAlive = true
            if (soTimeoutMs > 0) opened.soTimeout = soTimeoutMs
        } catch (e: Exception) {
            runCatching { opened.close() }
            throw e
        }
        writerExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "telnet-writer-${LogRedact.of(host)}").apply { isDaemon = true }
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
                        // EOF is the server hanging up, not a user teardown. The
                        // host is redacted because TelnetSession's onError writes
                        // this message into a log line, so a raw host here would
                        // reach logcat (#518).
                        onError(EOFException("telnet server ${LogRedact.host(host, port)} closed the connection"))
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
            // The name carries a redacted host token: thread names surface in ANR
            // traces and thread dumps, which is the same sink class as a log line
            // (#518). The token still separates one link's reader from another's.
        }, "telnet-reader-${LogRedact.of(host)}").apply {
            isDaemon = true
            start()
        }
    }

    override fun write(bytes: ByteArray) {
        val exec = writerExecutor ?: return
        if (socket == null || bytes.isEmpty()) return
        val payload = bytes.copyOf()
        runCatching {
            exec.execute {
                val s = socket ?: return@execute
                try {
                    s.getOutputStream().write(payload)
                } catch (e: Exception) {
                    // A failed write is not worth tearing the session down over: the
                    // reader thread hits the same dead socket and reports the real drop.
                    // The host is redacted (#518); LogRedact.host keeps the port because
                    // a port on its own does not identify a machine.
                    Log.d(TAG, "write to ${LogRedact.host(host, port)} failed: ${e.message}")
                }
            }
        }
    }

    override fun close() {
        reading = false
        val s = socket
        socket = null
        val exec = writerExecutor
        writerExecutor = null
        runCatching { s?.close() }
        exec?.shutdownNow()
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