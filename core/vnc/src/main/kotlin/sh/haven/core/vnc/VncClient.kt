package sh.haven.core.vnc

import android.graphics.Bitmap
import android.util.Log
import sh.haven.core.vnc.io.CountingInputStream
import sh.haven.core.vnc.io.ThroughputTracker
import sh.haven.core.vnc.protocol.Handshaker
import sh.haven.core.vnc.protocol.Initializer
import sh.haven.core.vnc.rendering.Framebuffer
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.locks.ReentrantLock

private const val TAG = "VncClient"

/**
 * VNC client that connects to a VNC server and delivers framebuffer updates
 * as Android Bitmaps. Ported from vernacular-vnc (MIT) with AWT replaced
 * by android.graphics.
 */
class VncClient(private val config: VncConfig) : Closeable {

    private var session: VncSession? = null
    private var serverEventLoop: Thread? = null
    private var clientEventLoop: Thread? = null

    /**
     * Serializes all keyboard traffic. [VncSession] locks each individual
     * message write, but a shifted character is a *sequence* of messages
     * (Shift-down → key down/up → Shift-up) and a typed string is a
     * sequence of those; the callers dispatch each commit from its own
     * coroutine, so two commits could interleave mid-sequence and leave a
     * dangling Shift_L on the wire (bug #5 — the capture rig saw doubled
     * Shift_L downs). Holding this across the whole sequence keeps every
     * commit atomic and in source order.
     */
    private val keyboardLock = ReentrantLock(true)

    @Volatile
    var running = false
        private set

    @Volatile
    var paused = false

    fun start(host: String, port: Int) {
        start(Socket(host, port), host)
    }

    /** Start with an existing socket. [host] is used for TLS SNI / certificate checks. */
    fun start(socket: Socket, host: String = socket.inetAddress?.hostAddress ?: "localhost") {
        if (running) throw IllegalStateException("VNC client is already running")
        running = true

        try {
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            val sess = VncSession(config, input, output)

            Log.d(TAG, "Handshaking...")
            Handshaker.handshake(sess, socket, host)
            Log.d(TAG, "Initialising...")
            Initializer.initialise(sess)
            Log.d(TAG, "Connected: ${sess.serverInit?.name} ${sess.serverInit?.framebufferWidth}x${sess.serverInit?.framebufferHeight}")

            // Wrap the (now-final) input stream with a byte counter for the
            // bandwidth-suggestion feature (#107). On VeNCrypt-TLS sessions
            // the stream we wrap is the SSLSocket's stream — i.e. counted
            // bytes are the post-decryption payload, not raw on-the-wire
            // bytes. The TLS overhead is small and bandwidth-decisions
            // care about magnitude, so this is fine.
            val counter = CountingInputStream(sess.inputStream)
            sess.inputStream = counter
            sess.bandwidthCounter = counter

            session = sess
            val framebuffer = Framebuffer(sess)

            startServerEventLoop(sess, framebuffer)
            startClientEventLoop(sess)
        } catch (e: Exception) {
            Log.e(TAG, "Connection failed during setup", e)
            handleError(e)
        }
    }

    /** Move the remote mouse pointer. */
    fun moveMouse(x: Int, y: Int) {
        session?.sendPointerEvent(x, y)
    }

    /** Press or release a mouse button (1=left, 2=middle, 3=right, 4/5=scroll). */
    fun updateMouseButton(button: Int, pressed: Boolean) {
        session?.updateMouseButton(button, pressed)
    }

    /** Click (press + release) a mouse button. */
    fun click(button: Int) {
        updateMouseButton(button, true)
        updateMouseButton(button, false)
    }

    /** Press or release a key by X11 KeySym. */
    fun updateKey(keySym: Int, pressed: Boolean) {
        keyboardLock.lock()
        try {
            session?.sendKeyEvent(keySym, pressed)
        } finally {
            keyboardLock.unlock()
        }
    }

    /** Type (press + release) a key by X11 KeySym. */
    fun type(keySym: Int) {
        keyboardLock.lock()
        try {
            session?.sendKeyEvent(keySym, true)
            session?.sendKeyEvent(keySym, false)
        } finally {
            keyboardLock.unlock()
        }
    }

    /**
     * Type a string of printable characters using explicit shift-pair
     * encoding: every shifted character (uppercase letter, `!@#$%^&*` …)
     * is sent as `Shift-down → base key down/up → Shift-up`. We never
     * hand the server a "shifted-form" keysym like `0x41` ('A') or
     * `0x3a` (':') and let it figure out the modifier — many VNC
     * servers (notably QEMU's built-in one) misinterpret those and
     * produce mojibake like "iWr HTTP!8765/ENABLE…" for "iwr http:8765/
     * enable…". Driving the shift modifier ourselves matches what
     * RealVNC and TigerVNC do for the same compatibility reason.
     *
     * All chars go through a single call (single thread of execution)
     * so on-wire ordering is guaranteed. A 5 ms inter-char gap is
     * conservative pacing for servers that inject at the scancode
     * level and drop bursts above ~1 kHz. Assumes a US keyboard layout
     * for the shift map; non-US layouts will need a per-layout table.
     */
    fun typeText(text: String) {
        // Send the literal X11 keysym for each character (e.g. 0x41 for
        // 'A', 0x3a for ':') and explicitly wrap shifted chars with
        // Shift_L down/up events. QEMU's keymap requires both:
        //   - the keysym must be the shifted form, because the keymap
        //     entry is `colon 0x27 shift` / `A 0x1e shift` (no entries
        //     for "send the base keysym and we'll auto-shift")
        //   - the shift modifier must be held, because without it QEMU
        //     falls through to the unshifted entry on the same scancode
        //     (so ':' would render as ';')
        //
        // Pacing: 10 ms after shift-down so the modifier registers
        // before the key, 5 ms key down→up, 15 ms char→char. Bursts
        // faster than this drop chars against QEMU's VNC.
        keyboardLock.lock()
        try {
            var offset = 0
            while (offset < text.length) {
                val cp = text.codePointAt(offset)
                offset += Character.charCount(cp)
                val (keySym, needsShift) = codePointToKeyEvent(cp) ?: continue
                if (needsShift) {
                    session?.sendKeyEvent(SHIFT_L, true)
                    if (sleep(10)) return
                }
                session?.sendKeyEvent(keySym, true)
                if (sleep(5)) return
                session?.sendKeyEvent(keySym, false)
                if (needsShift) {
                    if (sleep(5)) return
                    session?.sendKeyEvent(SHIFT_L, false)
                }
                if (sleep(15)) return
            }
        } finally {
            keyboardLock.unlock()
        }
    }

    /** Returns true if interrupted (caller should bail). */
    private fun sleep(ms: Long): Boolean {
        return try { Thread.sleep(ms); false } catch (_: InterruptedException) { true }
    }

    /** Copy text to the remote clipboard. */
    fun copyText(text: String) {
        session?.sendClientCutText(text)
    }

    /**
     * Map a Unicode code point to `(literal X11 keysym, needsShift)`.
     * The keysym is the literal X11 keysym for the printed character (e.g.
     * `0x41` for `'A'`, `0x3a` for `':'`, `0x00e9` for `'é'`, and
     * `0x01000000 or codePoint` for BMP/supplementary Unicode `>= 0x0100`);
     * `needsShift` wraps shifted US-layout ASCII characters with `Shift_L`.
     */
    private fun codePointToKeyEvent(codePoint: Int): Pair<Int, Boolean>? = when (codePoint) {
        '\n'.code, '\r'.code -> RETURN to false
        '\t'.code       -> TAB to false
        '\b'.code       -> BACKSPACE to false
        ' '.code        -> 0x20 to false
        in 'a'.code..'z'.code -> codePoint to false
        in 'A'.code..'Z'.code -> codePoint to true
        in '0'.code..'9'.code -> codePoint to false
        // Unshifted US-layout symbols
        '-'.code, '='.code, '['.code, ']'.code, '\\'.code, ';'.code,
        '\''.code, ','.code, '.'.code, '/'.code, '`'.code -> codePoint to false
        // Shifted US-layout symbols
        '!'.code, '@'.code, '#'.code, '$'.code, '%'.code, '^'.code, '&'.code,
        '*'.code, '('.code, ')'.code, '_'.code, '+'.code, '{'.code, '}'.code,
        '|'.code, ':'.code, '"'.code, '<'.code, '>'.code, '?'.code, '~'.code -> codePoint to true
        // Latin-1 supplement maps 1:1 to X11 KeySym
        in 0xa0..0xff -> codePoint to false
        // Non-Latin-1 BMP and supplementary Unicode use standard X11 0x01000000 | codePoint
        in 0x0100..0x10ffff -> (0x01000000 or codePoint) to false
        else -> null
    }

    private companion object {
        const val RETURN = 0xff0d
        const val TAB = 0xff09
        const val BACKSPACE = 0xff08
        const val SHIFT_L = 0xffe1
    }

    override fun close() {
        stop()
    }

    fun stop() {
        running = false
        serverEventLoop?.join(1000)
        clientEventLoop?.let {
            it.interrupt()
            it.join(1000)
        }
        session?.kill()
        session = null
    }

    private fun startServerEventLoop(sess: VncSession, framebuffer: Framebuffer) {
        serverEventLoop = Thread({
            val input = java.io.PushbackInputStream(sess.inputStream)
            try {
                while (running) {
                    val messageType = input.read()
                    if (messageType == -1) break
                    input.unread(messageType)

                    when (messageType) {
                        0x00 -> {
                            val update = sh.haven.core.vnc.protocol.FramebufferUpdate.decode(input)
                            framebuffer.processUpdate(update)
                        }
                        0x01 -> {
                            val colorMap = sh.haven.core.vnc.protocol.SetColorMapEntries.decode(input)
                            framebuffer.updateColorMap(colorMap)
                        }
                        0x02 -> {
                            // Bell
                            input.read() // consume the type byte
                            config.onBell?.invoke()
                        }
                        0x03 -> {
                            val cutText = sh.haven.core.vnc.protocol.ServerCutText.decode(input)
                            if (cutText.isNotEmpty()) {
                                config.onRemoteClipboard?.invoke(cutText)
                            }
                        }
                        else -> {
                            Log.w(TAG, "Unknown VNC message type: $messageType")
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                if (running) handleError(e)
            } finally {
                running = false
            }
        }, "vnc-server-events").also { it.isDaemon = true; it.start() }
    }

    /**
     * Coordinates RFB FramebufferUpdateRequest pacing so a slow link never
     * floods the server with stacked full-screen non-incremental refreshes.
     *
     * - Before the first rectangle arrives ([receivedPixels] == false), requests
     *   are non-incremental so servers that ignore incremental startup requests
     *   still send an initial frame.
     * - While bytes are advancing on the socket (`bytesRead > lastBytesRead`),
     *   no duplicate request is sent: the server is actively transmitting the
     *   in-flight frame (queueing back-to-back full requests over a 1–2 Mbps link
     *   starves input and cursor updates, #989).
     * - Once pixels have arrived, timeouts with no new bytes stay incremental
     *   instead of forcing a full-screen refresh every 2 s.
     */
    internal class FramebufferUpdatePacer(
        private val initialRetryMs: Long = 2_000L,
        private val idleRetryMs: Long = 10_000L,
    ) {
        enum class Action { WAIT_ONLY, SEND_FULL, SEND_INCREMENTAL }

        private var receivedPixels = false
        private var requestInFlight = false
        private var lastBytesRead = 0L
        private var lastProgressMs = 0L

        fun onStart(nowMs: Long, bytesRead: Long) {
            lastBytesRead = bytesRead
            lastProgressMs = nowMs
        }

        fun nextAction(nowMs: Long, bytesRead: Long): Action {
            if (bytesRead > lastBytesRead) {
                lastBytesRead = bytesRead
                lastProgressMs = nowMs
                if (requestInFlight) return Action.WAIT_ONLY
            }
            if (!requestInFlight) {
                requestInFlight = true
                lastProgressMs = nowMs
                return if (receivedPixels) Action.SEND_INCREMENTAL else Action.SEND_FULL
            }
            val retryAfter = if (receivedPixels) idleRetryMs else initialRetryMs
            return if (nowMs - lastProgressMs >= retryAfter) {
                lastProgressMs = nowMs
                if (receivedPixels) Action.SEND_INCREMENTAL else Action.SEND_FULL
            } else {
                Action.WAIT_ONLY
            }
        }

        fun onUpdateReceived(hadRectangles: Boolean, nowMs: Long, bytesRead: Long) {
            requestInFlight = false
            lastBytesRead = bytesRead
            if (hadRectangles) {
                receivedPixels = true
                lastProgressMs = nowMs
            }
        }
    }

    private fun startClientEventLoop(sess: VncSession) {
        clientEventLoop = Thread({
            try {
                // Bandwidth-suggestion state (#107). Sample bytes-received
                // every loop iteration into the tracker. Once we've measured
                // for at least 10s and throughput is sustained below the
                // suggest-downshift threshold, fire one suggestion. The
                // ViewModel debounces and the UI shows a banner.
                val tracker = ThroughputTracker(windowMs = 10_000L)
                val sessionStartMs = System.currentTimeMillis()
                val pacer = FramebufferUpdatePacer()
                pacer.onStart(sessionStartMs, sess.bandwidthCounter?.bytesRead ?: 0L)
                var bandwidthSuggestionFired = false
                while (running) {
                    if (paused) {
                        Thread.sleep(200)
                        continue
                    }
                    val interval = 1000L / config.targetFps
                    val now = System.currentTimeMillis()
                    val bytesNow = sess.bandwidthCounter?.bytesRead ?: 0L

                    when (pacer.nextAction(now, bytesNow)) {
                        FramebufferUpdatePacer.Action.SEND_FULL ->
                            sess.requestFramebufferUpdate(incremental = false)
                        FramebufferUpdatePacer.Action.SEND_INCREMENTAL ->
                            sess.requestFramebufferUpdate(incremental = true)
                        FramebufferUpdatePacer.Action.WAIT_ONLY -> Unit
                    }

                    // Use timeout so we don't block forever on silent links.
                    val got = sess.waitForFramebufferUpdate(2000)
                    val afterMs = System.currentTimeMillis()
                    val afterBytes = sess.bandwidthCounter?.bytesRead ?: 0L
                    if (got) {
                        pacer.onUpdateReceived(sess.lastUpdateHadRectangles, afterMs, afterBytes)
                    }

                    // Bandwidth check.
                    sess.bandwidthCounter?.let { counter ->
                        tracker.sample(afterMs, counter.bytesRead)
                        if (!bandwidthSuggestionFired &&
                            (afterMs - sessionStartMs) > 10_000L &&
                            tracker.windowSpanMs() >= 10_000L &&
                            config.colorDepth == ColorDepth.BPP_24_TRUE
                        ) {
                            val bps = tracker.throughputBytesPerSec() ?: 0.0
                            // <1 Mbps = 125_000 bytes/sec.
                            if (bps in 1.0..125_000.0) {
                                bandwidthSuggestionFired = true
                                config.onBandwidthSuggestion?.invoke(ColorDepth.BPP_8_INDEXED)
                            }
                        }
                    }

                    // Pace the next request: wait up to `interval` ms, but wake
                    // immediately if the UI sent input so the next refresh goes
                    // out on the RTT instead of on the scheduled tick.
                    if (got) sess.waitForInput(interval)
                }
            } catch (_: InterruptedException) {
            } catch (e: Exception) {
                if (running) handleError(e)
            } finally {
                running = false
            }
        }, "vnc-client-events").also { it.isDaemon = true; it.start() }
    }

    private fun handleError(e: Exception) {
        Log.e(TAG, "VNC error", e)
        config.onError?.invoke(e)
        stop()
    }
}
