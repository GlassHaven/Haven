package sh.haven.core.telnet

import android.util.Log
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A live telnet terminal session over an open [TelnetLink].
 *
 * Same transport-session shape as [sh.haven.core.usbserial.UsbSerialSession], so
 * the terminal ViewModel wires it identically — [callback] IS termlib's
 * `feedOutput`. The difference is what sits between the socket and the callback:
 * a telnet server's byte stream carries negotiation, so every chunk goes through
 * [TelnetIacFilter] first and only the literal bytes reach the emulator.
 *
 * The remote server allocates the PTY. There is no `nativeForkPty` here and there
 * must not be: a local PTY in front of the socket would double the terminal
 * emulation and break the server's own line editing.
 *
 * @param onDataReceived output sink — (buffer, offset, length), the emulator feed.
 * @param onDisconnected fired once when the link drops on its own (NOT on an
 *   explicit [close], which is a user teardown).
 */
class TelnetSession(
    val sessionId: String,
    private val link: TelnetLink,
    private val filter: TelnetIacFilter,
    onDataReceived: (ByteArray, Int, Int) -> Unit,
    private val onDisconnected: (String) -> Unit,
) : Closeable {

    @Volatile
    private var callback: ((ByteArray, Int, Int) -> Unit)? = onDataReceived

    private val closed = AtomicBoolean(false)

    fun start() {
        link.start(
            onData = { buf ->
                if (!closed.get()) {
                    // The filter is touched only from this reader thread; the
                    // one other entry point, resize(), writes a single field.
                    val ingest = filter.feed(buf)
                    if (ingest.data.isNotEmpty()) {
                        callback?.invoke(ingest.data, 0, ingest.data.size)
                    }
                    if (ingest.out.isNotEmpty()) {
                        runCatching { link.write(ingest.out) }
                    }
                }
            },
            onError = { e ->
                // The link died on its own (server hung up, socket reset). Report
                // the drop once; an explicit close() already set `closed`, so this
                // no-ops there.
                if (!closed.get()) Log.d(TAG, "read loop ended for $sessionId: ${e.message}")
                if (closed.compareAndSet(false, true)) {
                    runCatching { link.close() }
                    onDisconnected(sessionId)
                }
            },
        )
    }

    /** Send keystrokes to the server. Escapes 0xFF; no-op once closed. */
    fun sendInput(bytes: ByteArray) {
        if (closed.get()) return
        runCatching { link.write(TelnetOut.escape(bytes)) }
            .onFailure { Log.d(TAG, "write failed for $sessionId: ${it.message}") }
    }

    /**
     * Tell the server our new window size (NAWS) so it wraps at the right column.
     * Sent even if the server never asked; one that did not negotiate NAWS
     * ignores it.
     */
    fun resize(columns: Int, rows: Int) {
        if (closed.get()) return
        val report = filter.reportWindowSize(columns, rows)
        if (report.isEmpty()) return
        runCatching { link.write(report) }
    }

    /** Stop delivering output to the current terminal without dropping the link. */
    fun detach() {
        callback = null
    }

    /** Re-wire output to a (new) terminal after a tab remount. */
    fun reattach(onDataReceived: (ByteArray, Int, Int) -> Unit) {
        callback = onDataReceived
    }

    val displayName: String? get() = link.displayName

    val isClosed: Boolean get() = closed.get()

    /** User teardown — does NOT fire [onDisconnected]. */
    override fun close() {
        if (closed.compareAndSet(false, true)) {
            callback = null
            runCatching { link.close() }
        }
    }

    companion object {
        private const val TAG = "TelnetSession"
    }
}