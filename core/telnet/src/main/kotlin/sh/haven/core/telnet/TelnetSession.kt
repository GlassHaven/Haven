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
    /** Bytes of detached output to retain before evicting the oldest. */
    private val gapCapacityBytes: Int = DEFAULT_GAP_CAPACITY_BYTES,
) : Closeable {

    /**
     * Guards [callback] and [gapRing] together. The reader thread holds it
     * only for the reference read and the buffer append, never across a
     * callback invocation, so a terminal's write buffer cannot block the
     * detach/reattach transition.
     */
    private val attachLock = Any()

    @Volatile
    private var callback: ((ByteArray, Int, Int) -> Unit)? = onDataReceived

    /** Non-null only while detached: output that would otherwise be dropped. */
    private var gapRing: GapRing? = null

    private val closed = AtomicBoolean(false)

    fun start() {
        link.start(
            onData = { buf ->
                if (!closed.get()) {
                    // The filter is touched only from this reader thread; the
                    // one other entry point, resize(), writes a single field.
                    val ingest = filter.feed(buf)
                    if (ingest.data.isNotEmpty()) {
                        deliver(ingest.data)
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

    /**
     * Stop delivering output to the current terminal without dropping the link.
     *
     * The reader thread keeps running, because negotiation still has to be
     * answered, so literal output arriving from here on is held in [gapRing]
     * instead of being dropped; [reattach] replays it to the new terminal.
     */
    fun detach() {
        synchronized(attachLock) { callback = null }
    }

    /**
     * Re-wire output to a (new) terminal after a tab remount, replaying
     * whatever the server sent while detached first and in order.
     *
     * The replay runs before the new sink takes over, so restored bytes and
     * live bytes cannot interleave. A chunk that arrives mid-replay joins the
     * ring and is picked up by the next pass; the handover happens inside the
     * final locked section, so nothing can be buffered between the empty
     * check and the assignment.
     */
    fun reattach(onDataReceived: (ByteArray, Int, Int) -> Unit) {
        var batch = takeGapBatch(onDataReceived)
        while (batch != null) {
            onDataReceived(batch, 0, batch.size)
            batch = takeGapBatch(onDataReceived)
        }
    }

    /**
     * One chronological batch of detached output, removed from the buffer, or
     * null once the buffer is empty — which is also the point the new sink
     * takes over, under the same lock.
     */
    private fun takeGapBatch(
        sink: (ByteArray, Int, Int) -> Unit,
    ): ByteArray? = synchronized(attachLock) {
        val ring = gapRing
        if (ring == null || ring.isEmpty) {
            gapRing = null
            callback = sink
            null
        } else {
            ring.drain()
        }
    }

    /**
     * Hand [data] to the attached terminal, or hold it when none is.
     *
     * The callback is invoked outside [attachLock]: it feeds the terminal's
     * write buffer, which applies backpressure at the high-water mark, and
     * the reader thread must not hold the transition behind it.
     */
    private fun deliver(data: ByteArray) {
        val sink = synchronized(attachLock) {
            val cb = callback
            if (cb != null) {
                cb
            } else {
                val ring = gapRing ?: GapRing(gapCapacityBytes).also { gapRing = it }
                ring.append(data, 0, data.size)
                null
            }
        }
        sink?.invoke(data, 0, data.size)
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

        /** Matches the SSH agent mirror's scrollback capacity. */
        private const val DEFAULT_GAP_CAPACITY_BYTES = 256 * 1024
    }
}

/**
 * Fixed-capacity byte ring holding the output that arrived while no terminal
 * was attached. Once full, each new byte evicts the oldest.
 *
 * Hand-rolled rather than taken from `:core:data`'s `ScrollbackRing`: this
 * module is deliberately dependency-free, and pulling Room, DataStore and
 * Hilt into a leaf module for a ring buffer is the poor trade
 * `core/redact`'s build file warns about.
 *
 * Not thread-safe on its own; every call site holds [TelnetSession]'s
 * attach lock.
 */
private class GapRing(private val capacity: Int) {

    init {
        require(capacity > 0) { "capacity must be positive" }
    }

    private val buffer = ByteArray(capacity)
    private var writePos = 0
    private var size = 0

    val isEmpty: Boolean get() = size == 0

    /** Append [length] bytes from [data] at [offset], evicting the oldest. */
    fun append(data: ByteArray, offset: Int, length: Int) {
        if (length <= 0) return
        if (length >= capacity) {
            // Only the tail of an oversized chunk can survive.
            System.arraycopy(data, offset + length - capacity, buffer, 0, capacity)
            writePos = 0
            size = capacity
            return
        }
        val first = minOf(length, capacity - writePos)
        System.arraycopy(data, offset, buffer, writePos, first)
        val rest = length - first
        if (rest > 0) {
            System.arraycopy(data, offset + first, buffer, 0, rest)
        }
        writePos = (writePos + length) % capacity
        size = minOf(size + length, capacity)
    }

    /** The held bytes in chronological order, and a reset for the next gap. */
    fun drain(): ByteArray {
        val out = ByteArray(size)
        if (size < capacity) {
            System.arraycopy(buffer, 0, out, 0, size)
        } else {
            // Full: the oldest byte sits at writePos.
            val tail = capacity - writePos
            System.arraycopy(buffer, writePos, out, 0, tail)
            if (writePos > 0) {
                System.arraycopy(buffer, 0, out, tail, writePos)
            }
        }
        writePos = 0
        size = 0
        return out
    }
}