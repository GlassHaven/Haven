package sh.haven.app.desktop

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import sh.haven.core.data.db.entities.ConnectionProfile.GlkvmMouseMode
import sh.haven.core.glkvm.GlkvmCertMismatch
import sh.haven.core.glkvm.GlkvmClient
import sh.haven.core.glkvm.GlkvmException
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable

/**
 * [RemoteDesktopSession] over a [GlkvmClient] (GLKVM kvmd HTTPS API).
 *
 * Unlike VNC/SPICE the kvmd API has no push stream for this client — video
 * is a snapshot JPEG pulled on a timer, so this class owns the poll loop
 * and decodes into the caller's frame callback. The kvmd API exposes no
 * remote clipboard, so `sendClipboardText` is a no-op (same as SPICE's
 * adapter until it grows a verb).
 *
 * The interface's +deltaY-is-up wheel convention is flipped here: the
 * device convention (measured in kvmd.py) is delta_y = -3 per notch down.
 * KeyboardEvent.code lane: kvmd `send_key` takes position codes, dispatched
 * via [sendKey] beyond the [RemoteDesktopSession] surface (same shape as
 * SPICE's scancode lane).
 *
 * The GL absolute-mouse mode maps only the middle 90% of frame width, so
 * clicks in the outer 5% margins land at the reachable edge (see
 * [GlkvmGeometry] docs).
 *
 * Mouse mode: the device's active mouse output is read from `GET /api/hid`
 * once the first frame lands ([applyMouseMode]) and published on
 * [relativeMouse]. With [mouseMode] AUTO the session follows it; with
 * ABSOLUTE or RELATIVE it asks a device that offers both outputs to switch
 * (`POST /api/hid/set_params`) and uses whatever the device then reports. A
 * device with a single output stays in that mode ([mouseSwitchable] false).
 * [setMouseMode] flips it later from the session UI. In relative mode the
 * viewer runs in TOUCHPAD mode and feeds raw drag deltas to
 * [sendMouseDelta] (no cursor tracking),
 * absolute [sendMouseMove] is ignored, taps click in place, and the wheel
 * position re-assert is skipped.
 */
class GlkvmDesktopSession(
    private val client: GlkvmClient,
    /** Target machine's OS keyboard layout for IME char strokes ("uk"/"us", null = uk). */
    val targetLayout: String? = null,
    /** Profile's mouse mode setting; applied once after the first frame. */
    private val mouseMode: GlkvmMouseMode = GlkvmMouseMode.AUTO,
    /** ms between snapshot fetches while the tab is live and foregrounded. */
    private val pollIntervalMs: Long = GLKVM_POLL_INTERVAL_MS,
    private val onFrame: (Bitmap) -> Unit,
    private val onConnected: () -> Unit,
    private val onError: (Throwable) -> Unit,
    private val onDisconnected: () -> Unit,
    /** Optional test hook overriding the single-frame snapshot fetch+decode. */
    private val pollSnap: (() -> Unit)? = null,
) : RemoteDesktopSession, Closeable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pollJob: Job? = null
    private val pollLock = Any()
    private val eventSeq = java.util.concurrent.atomic.AtomicLong(0L)

    @Volatile
    private var paused = false

    private val pauseWake = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    private var connecting = true

    @Volatile
    private var closed = false

    @Volatile
    private var lastFrameSeq = 0L

    @Volatile
    private var lastInputSeq = 0L

    @Volatile
    private var lastFrameAtMs = 0L

    @Volatile
    private var lastInputAtMs = 0L

    private val activeInputs = java.util.concurrent.atomic.AtomicInteger(0)

    /** Bumped once per framebuffer update so draw scopes repaint without recomposing viewer chrome. */
    val frameSeq: StateFlow<Long> get() = _frameSeq
    private val _frameSeq = MutableStateFlow(0L)

    private val frameBuffer = GlkvmFrameBuffer(
        decodeBounds = { jpeg ->
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
            opts.outWidth to opts.outHeight
        },
        decodeFresh = { jpeg ->
            val opts = BitmapFactory.Options().apply {
                inMutable = true
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
        },
        decodeInto = { jpeg, existing ->
            val opts = BitmapFactory.Options().apply {
                inMutable = true
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inSampleSize = 1
                inBitmap = existing
            }
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
        },
        dimensionsOf = { bmp -> bmp.width to bmp.height },
    )

    private val _relativeMouse = MutableStateFlow(false)

    /**
     * True while the device's active mouse output is relative. The UI uses it
     * to pin the viewer to TOUCHPAD input; false until [applyMouseMode] runs.
     */
    val relativeMouse: StateFlow<Boolean> get() = _relativeMouse

    private val _mouseSwitchable = MutableStateFlow(false)

    /** True when the device offers both mouse outputs, so [setMouseMode] can switch. */
    val mouseSwitchable: StateFlow<Boolean> get() = _mouseSwitchable

    private val isRelativeMouse: Boolean
        get() = client.mouseMode == GlkvmClient.MouseMode.RELATIVE

    /** Detected active horizontal bounds `[activeLeftPx, activeLeftPx + activeWidthPx]` within the captured frame. */
    val activeLeftPx: Int get() = client.activeLeftPx
    val activeWidthPx: Int get() = client.activeWidthPx

    /** Launch the snapshot poll loop. Non-blocking (unlike SPICE's blocking start()). */
    fun start() {
        check(pollJob == null) { "GlkvmDesktopSession.start() called twice" }
        pollJob = scope.launch { pollLoop() }
    }

    /**
     * Read the device's mouse state (`GET /api/hid`), switch outputs when the
     * profile's [mouseMode] asks for the other one and the device offers it,
     * and publish the mode the device ends up reporting. Failures keep
     * absolute behaviour.
     */
    internal fun applyMouseMode() {
        runCatching {
            val state = client.readMouseState()
            val wanted = when (mouseMode) {
                GlkvmMouseMode.AUTO -> null
                GlkvmMouseMode.ABSOLUTE -> GlkvmClient.MouseMode.ABSOLUTE
                GlkvmMouseMode.RELATIVE -> GlkvmClient.MouseMode.RELATIVE
            }
            if (wanted != null && state.switchable && state.mode != wanted) client.setMouseMode(wanted)
        }.onFailure { Log.w(TAG, "GLKVM mouse mode setup failed: ${it.message}") }
        publishMouseMode()
    }

    /**
     * Switch a device that offers both outputs to relative or absolute from
     * the session UI, then publish what it reports.
     */
    fun setMouseMode(relative: Boolean) = runCatchingInput {
        client.setMouseMode(if (relative) GlkvmClient.MouseMode.RELATIVE else GlkvmClient.MouseMode.ABSOLUTE)
        publishMouseMode()
    }

    private fun publishMouseMode() {
        val relative = client.mouseMode == GlkvmClient.MouseMode.RELATIVE
        if (relative != _relativeMouse.value) {
            Log.i(TAG, "GLKVM mouse is ${if (relative) "relative: using touchpad deltas" else "absolute"}")
        }
        _relativeMouse.value = relative
        _mouseSwitchable.value = client.mouseSwitchable
    }

    /** One snapshot fetch+decode+dispatch. */
    @Throws(Exception::class)
    internal fun fetchAndDispatchFrame() = pollOnce()

    /**
     * Ensure the latest frame reflects recent input or a paused tab before an
     * MCP capture/OCR call reads it. If an input completed after (or within
     * [minSettleMs] before) the last fetched snapshot, waits the remaining
     * settle window so the target OS has rendered the change, then pulls one
     * fresh snapshot synchronously.
     */
    internal fun refreshFrameIfNeeded(
        force: Boolean = false,
        minSettleMs: Long = GLKVM_INPUT_SETTLE_MS,
    ) {
        if (closed) return
        // Wait briefly if an input call is still in flight on another thread.
        val waitDeadline = System.currentTimeMillis() + 500L
        while (activeInputs.get() > 0 && System.currentTimeMillis() < waitDeadline) {
            Thread.sleep(15)
        }
        val now = System.currentTimeMillis()
        val inputSinceLastFrame = lastInputSeq > lastFrameSeq ||
            (lastInputAtMs > 0L && lastFrameAtMs < lastInputAtMs + minSettleMs)
        val needsRefresh = force || paused || lastFrameSeq == 0L || inputSinceLastFrame
        if (!needsRefresh) return

        if (lastInputAtMs > 0L && minSettleMs > 0L) {
            val elapsed = System.currentTimeMillis() - lastInputAtMs
            if (elapsed in 0 until minSettleMs) {
                Thread.sleep(minSettleMs - elapsed)
            }
        }
        runCatching { pollOnce() }
    }

    private suspend fun pollLoop() {
        try {
            // First snapshot decides "connected"; failures here surface via onError.
            pollOnce()
            applyMouseMode()
            connecting = false
            onConnected()
            while (coroutineContext.isActive) {
                if (paused) {
                    client.keepStreamAliveIfNeeded()
                    withTimeoutOrNull(GLKVM_PAUSE_IDLE_MS) { pauseWake.receive() }
                    continue
                }
                delay(pollIntervalMs)
                runCatching { pollOnce() }
                    .onFailure { e ->
                        // While HID input (e.g. a multi-character paste) is actively
                        // executing against kvmd, snapshot requests can contend with
                        // kvmd's HTTP worker pool; don't count contended ticks toward
                        // the fatal disconnect threshold.
                        if (activeInputs.get() > 0) {
                            Log.d(TAG, "GLKVM snapshot tick contended during active input: ${e.message}")
                            return@onFailure
                        }
                        // A single failed tick (brief Wi-Fi drop, token flip)
                        // shouldn't kill the tab — mark and continue; on the
                        // next success the frame flows again. Persistent
                        // failures surface as a disconnect after a threshold.
                        consecutiveFailures++
                        Log.w(TAG, "GLKVM snapshot tick failed ($consecutiveFailures): ${e.message}")
                        if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                            throw e
                        }
                    }
                    .onSuccess { consecutiveFailures = 0 }
            }
            // Loop exited — cancel() was called.
            closed = true
            onDisconnected()
        } catch (ce: kotlinx.coroutines.CancellationException) {
            closed = true
            throw ce // normal close
        } catch (e: Throwable) {
            closed = true
            Log.e(TAG, "GLKVM session error", e)
            onError(e)
        }
    }

    private fun pollOnce(): Unit = synchronized(pollLock) {
        val custom = pollSnap
        if (custom != null) {
            custom()
            _frameSeq.value = _frameSeq.value + 1
            lastFrameSeq = eventSeq.incrementAndGet()
            lastFrameAtMs = System.currentTimeMillis()
            return@synchronized
        }
        client.ensureStreamSession()
        val jpeg = try {
            val raw = client.snapshot()
            if (raw.isEmpty()) throw GlkvmException("empty snapshot from /streamer/snapshot")
            raw
        } catch (e: Exception) {
            // If HDMI signal dropped (typical after a KVM reboot while target OS still
            // thinks Duplicate is active), re-emit EDID once per connect to pulse HPD.
            if (!edidProddedSinceConnect && runCatching { !client.videoState().signal }.getOrDefault(false)) {
                edidProddedSinceConnect = true
                if (runCatching { client.edidProd(timeoutMs = 12_000L) }.getOrDefault(false)) {
                    val recovered = client.snapshot()
                    if (recovered.isEmpty()) throw GlkvmException("empty snapshot after EDID recovery")
                    recovered
                } else {
                    throw e
                }
            } else {
                throw e
            }
        }
        val bmp = frameBuffer.decode(jpeg)
            ?: throw GlkvmException("snapshot JPEG failed to decode (${jpeg.size} bytes)")
        updateFrameGeometry(bmp)
        _frameSeq.value = _frameSeq.value + 1
        onFrame(bmp)
        lastFrameSeq = eventSeq.incrementAndGet()
        lastFrameAtMs = System.currentTimeMillis()
    }

    /**
     * Update [client.frameWidth]/[client.frameHeight] and pillarbox bounds with 2px
     * hysteresis so 4:2:0 JPEG border ringing never jitters click coordinates by 1px
     * between consecutive snapshot polls.
     */
    internal fun updateFrameGeometry(bmp: Bitmap) {
        val sameWidth = geometryInitialized && client.frameWidth == bmp.width && client.frameHeight == bmp.height
        val (activeLeft, activeWidth) = detectActiveHorizontalBounds(bmp)
        if (sameWidth &&
            kotlin.math.abs(activeLeft - client.activeLeftPx) <= 2 &&
            kotlin.math.abs(activeWidth - client.activeWidthPx) <= 4
        ) {
            return
        }
        client.frameWidth = bmp.width
        client.frameHeight = bmp.height
        client.activeLeftPx = activeLeft
        client.activeWidthPx = activeWidth
        geometryInitialized = true
    }

    private fun detectActiveHorizontalBounds(bmp: Bitmap): Pair<Int, Int> {
        val w = bmp.width
        val h = bmp.height
        if (w < 64 || h < 64) return 0 to w
        // Sample 16 vertical positions spanning the full height (including top titlebar & bottom taskbar).
        val sampleYs = IntArray(16) { i -> ((i + 0.5) * h / 16.0).toInt().coerceIn(0, h - 1) }
        return sh.haven.core.glkvm.GlkvmGeometry.detectHorizontalPillarbox(w) { x ->
            var allBlack = true
            for (y in sampleYs) {
                val c = bmp.getPixel(x, y)
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                if (!sh.haven.core.glkvm.GlkvmGeometry.isPillarboxBlackRgb(r, g, b)) {
                    allBlack = false
                    break
                }
            }
            allBlack
        }
    }

    private var consecutiveFailures = 0

    @Volatile
    private var geometryInitialized = false

    @Volatile
    private var edidProddedSinceConnect = false

    @Volatile
    private var lastTargetMouseX: Int = -1

    @Volatile
    private var lastTargetMouseY: Int = -1

    @Volatile
    private var lastMousePositionAtMs: Long = 0L

    // -- RemoteDesktopSession ------------------------------------------------

    override fun sendMouseMove(x: Int, y: Int) = runCatchingInput {
        // A relative mouse has no absolute position to warp to; motion arrives
        // through sendMouseDelta.
        if (isRelativeMouse) return@runCatchingInput
        lastTargetMouseX = x
        lastTargetMouseY = y
        lastMousePositionAtMs = System.currentTimeMillis()
        client.sendMouseMove(x, y)
    }

    /**
     * Guard for callers that aim at screen coordinates (MCP tools): a relative
     * mouse would click wherever the cursor happens to be, so fail loudly.
     */
    fun requireAbsoluteMouse() = check(!isRelativeMouse) {
        "GLKVM mouse is in relative mode: it cannot move to or click at coordinates. " +
            "Switch the connection's Mouse mode to Absolute, or use the keyboard."
    }

    /** Raw touchpad motion, used only when the target's mouse is relative. */
    override fun sendMouseDelta(dx: Int, dy: Int) {
        if (isRelativeMouse) runCatchingInput { client.sendMouseRelative(dx, dy) }
    }

    override fun sendMouseButton(button: Int, pressed: Boolean) =
        runCatchingInput { client.sendMouseButton(toKvmdButton(button), pressed) }

    override fun sendMouseClick(x: Int, y: Int, button: Int) = runCatchingInput {
        if (isRelativeMouse) {
            // No absolute warp: click where the cursor is.
            client.sendMouseButtonClick(toKvmdButton(button))
            return@runCatchingInput
        }
        lastTargetMouseX = x
        lastTargetMouseY = y
        lastMousePositionAtMs = System.currentTimeMillis()
        client.sendMouseClick(x, y, toKvmdButton(button))
    }

    /**
     * Abstraction: positive deltaY scrolls UP; kvmd device convention is opposite.
     * Re-asserts the last intentional target pointer position before scrolling if
     * enough time has elapsed for the GLKVM hardware mouse wobbler to drift the cursor.
     */
    override fun sendMouseWheel(deltaY: Int) {
        val notches = deltaY.coerceIn(-NOTCH_MAX, NOTCH_MAX)
        if (notches == 0) return
        runCatchingInput {
            val tx = lastTargetMouseX
            val ty = lastTargetMouseY
            val now = System.currentTimeMillis()
            // Relative mice have no absolute position to re-assert.
            if (!isRelativeMouse && tx >= 0 && ty >= 0 && now - lastMousePositionAtMs >= GLKVM_WOBBLE_REASSERT_MS) {
                client.sendMouseMove(tx, ty)
                lastMousePositionAtMs = now
            }
            client.sendWheel(-notches)
        }
    }

    // kvmd has no remote-clipboard verb; keep the no-op explicit.
    override fun sendClipboardText(text: String) {}

    /**
     * Whether the server-side mouse jiggler ("wobble") is currently active.
     * Gates the OCR tile-cache wobble-ignore heuristic so small non-text changes
     * are only dismissed when the jiggler is actually running. False on firmware
     * that does not expose the jiggler (e.g. stock PiKVM without it enabled).
     */
    fun jigglerActive(): Boolean =
        runCatching { client.jigglerState().optBoolean("active", false) }.getOrDefault(false)

    /**
     * Seconds since the last target HID input from any source (this client, a
     * human at the KVM console, or another kvmd client). Null on firmware without
     * the endpoint — the GL fork 404s it, so this is an upstream-PiKVM signal.
     * Note the mouse jiggler's own events also reset this counter.
     */
    fun hidInactivitySeconds(): Double? =
        runCatching { client.hidInactivitySeconds() }.getOrNull()

    /** Jiggler state {enabled, active, interval, schedule} for management. */
    fun jigglerState(): JSONObject =
        runCatching { client.jigglerState() }.getOrDefault(JSONObject())

    /** Persist + activate a jiggler schedule (HH:MM day-windows); survives reboots. */
    fun setJigglerSchedule(periods: JSONArray) {
        client.setJigglerSchedule(periods)
    }

    override fun pause() {
        paused = true
    }

    override fun resume() {
        paused = false
        pauseWake.trySend(Unit)
    }

    override fun close() {
        closed = true
        scope.cancel()
        client.close()
        frameBuffer.clear()
    }

    // -- keyboard lane (beyond the RemoteDesktopSession surface, like SPICE) --

    /**
     * Press or release a key by KeyboardEvent.code name. Physical-key
     * dispatch converts Android key events → codes; IME text should use the
     * [sh.haven.core.glkvm.GlkvmLayout] sequences (phase-2 MCP verb, not the
     * UI lane).
     */
    fun sendKey(code: String, pressed: Boolean) = runCatchingInput {
        client.sendKey(code, pressed)
    }

    /** Atomically press and release [keys] server-side in a single HTTP request. */
    fun sendShortcut(keys: List<String>) = runCatchingInput {
        client.sendShortcut(keys)
    }

    /**
     * Type [text] as real keystrokes (blocking; run through the input lane).
     * Layout-targeted: mapped chars are position codes + Shift, the rest go
     * to kvmd's US-layout printer.
     */
    fun typeText(text: String) = runCatchingInput {
        client.typeText(text, targetLayout, isCancelled = { closed || !scope.isActive })
    }

    fun describeCertError(e: Throwable): String? =
        (e as? GlkvmCertMismatch)?.message

    // -- helpers ---------------------------------------------------------------

    private inline fun runCatchingInput(block: () -> Unit) {
        if (closed) return
        activeInputs.incrementAndGet()
        try {
            block()
            consecutiveFailures = 0
        } catch (e: Exception) {
            // Input on a dead session fires from lane dispatch after a drop;
            // swallow and log so the lane keeps draining other tabs.
            Log.w(TAG, "GLKVM input dropped: ${e.message}")
        } finally {
            lastInputSeq = eventSeq.incrementAndGet()
            lastInputAtMs = System.currentTimeMillis()
            activeInputs.decrementAndGet()
        }
    }

    private fun toKvmdButton(x11Button: Int): String = when (x11Button) {
        2 -> "middle"
        3 -> "right"
        else -> "left"
    }

    companion object {
        private const val TAG = "GlkvmDesktopSession"

        /** ~4 fps default snapshot cadence — configurable at construction. */
        const val GLKVM_POLL_INTERVAL_MS = 250L

        /** Minimum target render-settle window after HID input before an on-demand MCP capture. */
        const val GLKVM_INPUT_SETTLE_MS = 120L

        /** Idle threshold after which sendMouseWheel re-asserts lastTargetMouseX/Y against hardware mouse-wobbler drift. */
        const val GLKVM_WOBBLE_REASSERT_MS = 750L

        /** Parked loop delay while paused (don't busy-spin, don't drift far either). */
        const val GLKVM_PAUSE_IDLE_MS = 500L

        /** Fail ticks before the session is declared dead. */
        const val MAX_CONSECUTIVE_FAILURES = 12

        /** Wheel notches sent per abstraction call. */
        const val NOTCH_MAX = 10
    }
}

/**
 * Reuses one mutable framebuffer bitmap per `(width, height)` across GLKVM
 * snapshot decodes via `inBitmap`, avoiding per-frame full-screen allocations
 * and Compose viewer recompositions while never calling `recycle()` on bitmaps
 * that Compose may still be drawing (#425).
 */
internal class GlkvmFrameBuffer<B : Any>(
    private val decodeBounds: (ByteArray) -> Pair<Int, Int>,
    private val decodeFresh: (ByteArray) -> B?,
    private val decodeInto: (ByteArray, B) -> B?,
    private val dimensionsOf: (B) -> Pair<Int, Int>,
) {
    private var currentBitmap: B? = null
    private var currentWidth: Int = 0
    private var currentHeight: Int = 0

    @Synchronized
    fun decode(jpeg: ByteArray): B? {
        val (w, h) = decodeBounds(jpeg)
        val existing = currentBitmap
        if (existing != null && w > 0 && h > 0 && currentWidth == w && currentHeight == h) {
            val reused = runCatching { decodeInto(jpeg, existing) }.getOrNull()
            if (reused != null && dimensionsOf(reused) == (w to h)) {
                currentBitmap = reused
                return reused
            }
        }
        val fresh = decodeFresh(jpeg) ?: return null
        val (fw, fh) = dimensionsOf(fresh)
        currentBitmap = fresh
        currentWidth = fw
        currentHeight = fh
        return fresh
    }

    @Synchronized
    fun clear() {
        currentBitmap = null
        currentWidth = 0
        currentHeight = 0
    }
}