package sh.haven.feature.terminal

import android.util.Log
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.terminal.TerminalEmulatorFactory
import sh.haven.core.ssh.killCommandOn
import sh.haven.core.ssh.listCommandOn
import sh.haven.core.ssh.ConnectionConfig
import sh.haven.core.ssh.HostKeyResult
import sh.haven.core.ssh.HostKeyVerifier
import sh.haven.core.ssh.SessionManager
import sh.haven.core.ssh.SshClient
import sh.haven.core.ssh.OpenKeychainClientFactory
import sh.haven.core.ssh.SessionAttachNotice
import sh.haven.core.ssh.SshSessionManager
import sh.haven.core.ssh.SshSessionManager.SessionState
import sh.haven.core.et.EtSessionManager
import sh.haven.core.mosh.MoshSessionManager
import sh.haven.core.reticulum.ReticulumSessionManager
import sh.haven.core.data.db.entities.ConnectionProfile
import sh.haven.core.data.preferences.UserPreferencesRepository
import javax.inject.Inject
import sh.haven.core.redact.LogRedact

private const val TAG = "TerminalViewModel"

/** Transports that keep the server-side PTY alive across client disconnects;
 *  closing one needs an explicit session-manager detach key first, otherwise
 *  zellij/tmux/screen never sees the client leave. SSH gets HUP for free. */
private val TRANSPORTS_NEEDING_EXPLICIT_DETACH = setOf("MOSH", "ET")

/** How long to wait for a Mosh/ET detach packet to land before tearing down. */
private const val SESSION_MANAGER_DETACH_DELAY_MS = 300L

/** Sentinel for transports that don't report a stall countdown. */
private val NEVER_STALLS: StateFlow<Int?> = MutableStateFlow(null)

/** Sentinel for tabs with no session-manager attach to verify (#731). */
private val NO_ATTACH_NOTICE: StateFlow<SessionAttachNotice?> = MutableStateFlow(null)

/** Sentinel for tabs with no active sudo prompt. */
private val NO_SUDO_PROMPT: StateFlow<String?> = MutableStateFlow(null)

/** Main-thread handler for posting emulator writes. */
private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

/**
 * Records terminal data to a file for replay/debugging.
 *
 * Format: sequential frames of [4-byte LE millis since start][4-byte LE length][data].
 * Replay by reading frames and feeding to TerminalEmulator.writeInput().
 *
 * Uses a ring-buffer approach: when the file exceeds [maxBytes], it rotates
 * to a new file and deletes the oldest, keeping at most 2 files (current + previous).
 * Default cap: 8MB per file, 16MB total.
 */
class TerminalRecorder(
    private val file: java.io.File,
    private val maxBytes: Long = 8L * 1024 * 1024,
) : java.io.Closeable {
    private val startTime = System.currentTimeMillis()
    private var out = java.io.BufferedOutputStream(file.outputStream())
    private val buf = ByteArray(8) // reusable header buffer
    private var bytesWritten = 0L
    private var generation = 0
    private var closed = false

    @Synchronized
    fun record(data: ByteArray, offset: Int, length: Int) {
        // A final write may race the owner's dispose() now that the emulator
        // (and its write buffer) can outlive the recorder; swallow it instead
        // of throwing on the main thread (#290 issue #2 lifecycle).
        if (closed) return
        val elapsed = (System.currentTimeMillis() - startTime).toInt()
        buf[0] = (elapsed and 0xFF).toByte()
        buf[1] = (elapsed ushr 8 and 0xFF).toByte()
        buf[2] = (elapsed ushr 16 and 0xFF).toByte()
        buf[3] = (elapsed ushr 24 and 0xFF).toByte()
        buf[4] = (length and 0xFF).toByte()
        buf[5] = (length ushr 8 and 0xFF).toByte()
        buf[6] = (length ushr 16 and 0xFF).toByte()
        buf[7] = (length ushr 24 and 0xFF).toByte()
        out.write(buf)
        out.write(data, offset, length)
        bytesWritten += 8 + length
        if (bytesWritten >= maxBytes) {
            rotate()
        }
    }

    private fun rotate() {
        try { out.flush(); out.close() } catch (_: Exception) {}
        generation++
        // Delete the file from 2 generations ago (keep current + previous)
        val oldFile = generationFile(generation - 2)
        oldFile.delete()
        val newFile = generationFile(generation)
        out = java.io.BufferedOutputStream(newFile.outputStream())
        bytesWritten = 0
    }

    private fun generationFile(gen: Int): java.io.File {
        if (gen <= 0) return file
        val base = file.nameWithoutExtension
        val ext = file.extension
        return java.io.File(file.parent, "$base.$gen.$ext")
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try { out.flush(); out.close() } catch (_: Exception) {}
    }
}

/**
 * Frame-paced ring buffer between background PTY/SSH/RNS reader threads and
 * [TerminalEmulator.writeInput] on the Android main thread (#928).
 *
 * 1. **Bounded per-frame drain**: each main-thread pass feeds at most
 *    [maxBytesPerFrame] (`64 KiB`) and [maxSliceNanos] (`6 ms`) in
 *    [maxBytesPerSlice] (`32 KiB`) chunks, then yields for `16 ms` so Compose
 *    renders progressively at frame rate, touch/key input never hits Android's
 *    5 s ANR window, and backgrounded tabs still drain without Choreographer.
 * 2. **High-water backpressure**: background reader threads wait once buffered
 *    bytes reach [highWaterBytes] (`256 KiB`) until [drain] drops below
 *    [lowWaterBytes] (`128 KiB`) (or [close] runs), letting the kernel PTY slave
 *    buffer / TCP window throttle local `cat` / `jq` bursts naturally instead of
 *    accumulating unbounded megabytes on the heap.
 */
internal class EmulatorWriteBuffer(
    private val emulator: () -> TerminalEmulator?,
    private val recorder: TerminalRecorder? = null,
    private val maxBytesPerSlice: Int = DEFAULT_MAX_BYTES_PER_SLICE,
    private val maxBytesPerFrame: Int = DEFAULT_MAX_BYTES_PER_FRAME,
    private val maxSliceNanos: Long = DEFAULT_MAX_SLICE_NANOS,
    private val highWaterBytes: Int = DEFAULT_HIGH_WATER_BYTES,
    private val lowWaterBytes: Int = DEFAULT_LOW_WATER_BYTES,
    private val isMainThread: () -> Boolean = {
        android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
    },
    private val scheduleImmediate: (Runnable) -> Unit = { mainHandler.post(it) },
    private val scheduleNextFrame: (Runnable) -> Unit = { mainHandler.postDelayed(it, FRAME_PACING_MS) },
    private val nanoTime: () -> Long = System::nanoTime,
) : java.io.Closeable {
    private val lock = Object()
    private var ring = ByteArray(minOf(INITIAL_RING_BYTES, highWaterBytes.coerceAtLeast(1024)))
    private var head = 0
    private var tail = 0
    private var size = 0
    private var drainScheduled = false
    private var closed = false
    private val sliceBuf = ByteArray(maxBytesPerSlice.coerceAtLeast(512))
    private val drainRunnable = Runnable { drain() }

    fun append(data: ByteArray, offset: Int, len: Int) {
        if (len <= 0) return
        val onMain = isMainThread()
        var pos = offset
        var remaining = len
        synchronized(lock) {
            while (remaining > 0 && !closed) {
                if (!onMain && size >= highWaterBytes) {
                    if (!drainScheduled) {
                        drainScheduled = true
                        scheduleImmediate(drainRunnable)
                    }
                    try {
                        lock.wait(100L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return
                    }
                    continue
                }
                val chunk = if (onMain) {
                    ensureCapacityLocked(size + remaining)
                    remaining
                } else {
                    val room = (highWaterBytes - size).coerceAtLeast(1)
                    val toWrite = minOf(remaining, room)
                    ensureCapacityLocked(size + toWrite)
                    toWrite
                }
                writeToRingLocked(data, pos, chunk)
                pos += chunk
                remaining -= chunk
                if (!drainScheduled) {
                    drainScheduled = true
                    scheduleImmediate(drainRunnable)
                }
            }
        }
    }

    private fun drain() {
        val startNs = nanoTime()
        var consumedThisFrame = 0
        while (true) {
            val sliceLen: Int
            synchronized(lock) {
                if (closed || size == 0) {
                    drainScheduled = false
                    lock.notifyAll()
                    return
                }
                val remainingFrameBudget = (maxBytesPerFrame - consumedThisFrame).coerceAtLeast(0)
                if (consumedThisFrame > 0 && (remainingFrameBudget == 0 || nanoTime() - startNs >= maxSliceNanos)) {
                    drainScheduled = true
                    if (size <= lowWaterBytes) lock.notifyAll()
                    scheduleNextFrame(drainRunnable)
                    return
                }
                sliceLen = minOf(size, minOf(sliceBuf.size, remainingFrameBudget.coerceAtLeast(1)))
                readFromRingLocked(sliceBuf, sliceLen)
                if (size <= lowWaterBytes) {
                    lock.notifyAll()
                }
            }
            val em = runCatching { emulator() }.getOrNull()
            if (em == null) {
                synchronized(lock) {
                    head = 0
                    tail = 0
                    size = 0
                    drainScheduled = false
                    lock.notifyAll()
                }
                return
            }
            recorder?.record(sliceBuf, 0, sliceLen)
            em.writeInput(sliceBuf, 0, sliceLen)
            consumedThisFrame += sliceLen
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            head = 0
            tail = 0
            size = 0
            drainScheduled = false
            lock.notifyAll()
        }
    }

    internal fun bufferedBytesForTest(): Int = synchronized(lock) { size }

    private fun ensureCapacityLocked(required: Int) {
        if (required <= ring.size) return
        var newCap = ring.size.coerceAtLeast(1024)
        while (newCap < required) newCap *= 2
        val grown = ByteArray(newCap)
        if (size > 0) {
            val first = minOf(size, ring.size - head)
            System.arraycopy(ring, head, grown, 0, first)
            if (size > first) {
                System.arraycopy(ring, 0, grown, first, size - first)
            }
        }
        ring = grown
        head = 0
        tail = size
    }

    private fun writeToRingLocked(src: ByteArray, srcOff: Int, count: Int) {
        val first = minOf(count, ring.size - tail)
        System.arraycopy(src, srcOff, ring, tail, first)
        if (count > first) {
            System.arraycopy(src, srcOff + first, ring, 0, count - first)
        }
        tail = (tail + count) % ring.size
        size += count
    }

    private fun readFromRingLocked(dst: ByteArray, count: Int) {
        val first = minOf(count, ring.size - head)
        System.arraycopy(ring, head, dst, 0, first)
        if (count > first) {
            System.arraycopy(ring, 0, dst, first, count - first)
        }
        head = (head + count) % ring.size
        size -= count
    }

    companion object {
        private const val INITIAL_RING_BYTES = 16 * 1024
        private const val DEFAULT_MAX_BYTES_PER_SLICE = 32 * 1024
        private const val DEFAULT_MAX_BYTES_PER_FRAME = 64 * 1024
        private const val DEFAULT_MAX_SLICE_NANOS = 6_000_000L
        private const val DEFAULT_HIGH_WATER_BYTES = 256 * 1024
        private const val DEFAULT_LOW_WATER_BYTES = 128 * 1024
        private const val FRAME_PACING_MS = 16L
    }
}

/**
 * Flushes a coalesced single-byte input batch.
 *
 * IME double-fire (commitText plus a raw view key) is suppressed in
 * ImeInputView, not here. This function must not drop repeated printable
 * ASCII or repeated control bytes: genuine "aa", paste of "aa", and
 * Vietnamese Gboard replacement DELs (0x7F 0x7F) are all intentional.
 */
internal fun normalizeCoalescedInput(buffer: List<Byte>): ByteArray {
    return buffer.toByteArray()
}

internal interface InputFlushScheduler {
    fun schedule(runnable: Runnable)
    fun cancel(runnable: Runnable)
}

private class MainLooperFlushScheduler : InputFlushScheduler {
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    override fun schedule(runnable: Runnable) {
        handler.removeCallbacks(runnable)
        handler.post(runnable)
    }

    override fun cancel(runnable: Runnable) {
        handler.removeCallbacks(runnable)
    }
}

/**
 * Decide whether an input chunk should join the current coalescing batch.
 *
 * Single-byte inputs and non-ESC multi-byte UTF-8 characters (e.g. 2/3/4-byte
 * CJK or Unicode codepoints emitted per-codepoint during IME commitText bursts)
 * coalesce so a multi-line paste containing UTF-8 lands in one atomic PTY write
 * instead of flushing mid-paste while Bash Readline restores kernel ECHO (#911).
 * Multi-byte escape sequences (CSI/SS3 arrows, Alt-combos, etc., starting with
 * 0x1B) still flush pending text and dispatch directly.
 */
internal fun shouldCoalesceInputChunk(data: ByteArray): Boolean =
    data.isNotEmpty() && (data.size == 1 || data[0] != 0x1B.toByte())

/**
 * Coalesces rapid text inputs into one PTY/SSH write.
 *
 * A posted Runnable flushes after the current Handler message, so a
 * burst of onKeyboardInput callbacks (IME paste iteration, per-codepoint
 * dispatch including multi-byte UTF-8) becomes a single sink() call.
 *
 * Duplicate printable input is no longer guessed here. Gboard's
 * commitText+raw-key echo is dropped in ImeInputView where the
 * callback identity still exists.
 *
 * Multi-byte escape sequences (toolbar, arrows, Alt-combos) bypass coalescing.
 */
internal class InputCoalescer(
    private val scheduler: InputFlushScheduler = MainLooperFlushScheduler(),
    private val sink: (ByteArray) -> Unit,
) {
    private val buffer = mutableListOf<Byte>()

    private val flushRunnable = Runnable { flush() }

    fun send(data: ByteArray) {
        if (data.isEmpty()) return
        if (!shouldCoalesceInputChunk(data)) {
            // Multi-byte escape sequence (toolbar key combos, arrows, etc.) — flush pending then send directly
            flush()
            sink(data)
            return
        }

        synchronized(buffer) {
            for (b in data) {
                buffer.add(b)
            }
        }

        // Post flush after the current message so a burst of text callbacks
        // (1-byte ASCII/CR + multi-byte UTF-8) is written as one sink() call.
        scheduler.schedule(flushRunnable)
    }

    private fun flush() {
        scheduler.cancel(flushRunnable)
        val bytes: ByteArray
        synchronized(buffer) {
            if (buffer.isEmpty()) return
            bytes = normalizeCoalescedInput(buffer)
            buffer.clear()
        }
        sink(bytes)
    }
}

data class TerminalTab(
    val sessionId: String,
    val profileId: String,
    val colorTag: Int = 0,
    val label: String,
    val transportType: String,
    val emulator: TerminalEmulator,
    val mouseMode: StateFlow<Boolean>,
    val activeMouseMode: StateFlow<Int?>,
    val bracketPasteMode: StateFlow<Boolean>,
    /** True while the remote is on the alternate screen buffer (vim/less/…). (#175) */
    val altScreen: StateFlow<Boolean>,
    /** True while DECCKM (application cursor keys) is set — alt-screen swipe
     *  arrows are SS3-encoded (ESC O A) instead of CSI (ESC [ A). (#255) */
    val cursorKeyAppMode: StateFlow<Boolean>,
    val oscHandler: OscHandler,
    /** Injects raw bytes through this tab's real output pipeline (OSC scan
     *  → mouse-mode scan → emulator), as if received from the remote.
     *  Used by the MCP agent's feed_terminal_output test tool. */
    val feedOutput: (ByteArray, Int, Int) -> Unit,
    val cwd: StateFlow<String?>,
    val hyperlinkUri: StateFlow<String?>,
    val isReconnecting: StateFlow<Boolean>,
    /** Non-null when the transport has gone silent and is counting down to a
     *  forced disconnect. Currently only Mosh emits a value; other transports
     *  stay null. */
    val stallSeconds: StateFlow<Int?>,
    val sendInput: (ByteArray) -> Unit,
    val resize: (Int, Int) -> Unit,
    val close: () -> Unit,
    /** Effective terminal colour scheme for this tab — the profile's
     *  override (#144) when set, or null to follow the live global
     *  preference. The screen resolves null tabs to the global scheme
     *  (which itself respects the system-driven auto-switch toggle) so
     *  that flipping the system between light and dark mode repaints
     *  every tab that doesn't have an explicit override. */
    val colorScheme: UserPreferencesRepository.TerminalColorScheme? = null,
    /** Per-tab terminal background opacity override (0.0–1.0). Null = follow
     *  the live global preference. The screen resolves null at render time so
     *  changing the global slider repaints tabs without an explicit override. */
    val backgroundOpacity: Float? = null,
    /** The session-manager (tmux/zellij/screen/byobu/herdr) name this session
     *  is attached under, when wrapped in one — null for plain shells. The
     *  tab strip uses it to let the user's multiplexer labelling win over
     *  program-set OSC titles when that preference is on. */
    val multiplexerName: String? = null,
    /** The connection this tab belongs to (its profile/session label), kept
     *  apart from [label] because a session-manager rename replaces that.
     *  The tab strip shows it under the title when the two differ. Null for
     *  on-device shells, which have no machine to name. */
    val hostLabel: String? = null,
    /** Post-attach session-manager verification result (#731). Non-null when
     *  the shell came up but the session manager didn't (not installed / the
     *  start command failed), so the terminal can say why the user landed in
     *  a plain prompt. Null for healthy attaches and non-SSH tabs. */
    val attachNotice: StateFlow<SessionAttachNotice?> = NO_ATTACH_NOTICE,
    /** Non-null when the terminal output ends at an interactive sudo/doas password prompt. */
    val sudoPrompt: StateFlow<String?> = NO_SUDO_PROMPT,
    val dismissSudoPrompt: () -> Unit = {},
    /** Wall-clock ms when this tab was first created. Reconcile passes carry
     *  existing tabs across by copy(), so this records the original open
     *  time, not the last sync's. #728: a session's natural death (exit /
     *  transport drop) bounces back to Connect only if it had been open
     *  longer than [TerminalViewModel.naturalEmptyBounceMinMs] — a connect
     *  that fails right away stays put (the #208 flicker). */
    val openedAtMs: Long = System.currentTimeMillis(),
)

/** Prompt to enter (and optionally save) a sudo password when none is stored on the profile. */
data class SudoPasswordEntryRequest(
    val sessionId: String,
    val profileId: String,
    val profileLabel: String,
)

/** Negotiated SSH crypto & optional server audit state for the Session security dialog. */
data class SessionSecurityUi(
    val sessionId: String,
    val label: String,
    val negotiated: sh.haven.core.ssh.SshNegotiatedCrypto?,
    val auditing: Boolean = false,
    val serverReport: sh.haven.core.ssh.ServerCryptoReport? = null,
    val auditError: String? = null,
)

/** VNC connection info for the active terminal's host. */
data class VncInfo(
    val host: String,
    val port: Int,
    val username: String?,
    val password: String?,
    val sshForward: Boolean,
    val profileId: String,
    val sessionId: String,
    val stored: Boolean,
    val colorDepth: String = "BPP_24_TRUE",
)

@HiltViewModel
class TerminalViewModel @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val appContext: android.content.Context,
    private val sessionManager: SshSessionManager,
    private val sshSessionAttacher: sh.haven.core.ssh.SshSessionAttacher,
    private val reticulumSessionManager: ReticulumSessionManager,
    private val moshSessionManager: MoshSessionManager,
    private val etSessionManager: EtSessionManager,
    private val btSerialSessionManager: sh.haven.core.btserial.BtSerialSessionManager,
    private val bleSerialSessionManager: sh.haven.core.bleserial.BleSerialSessionManager,
    private val usbSerialSessionManager: sh.haven.core.usbserial.UsbSerialSessionManager,
    private val telnetSessionManager: sh.haven.core.telnet.TelnetSessionManager,
    private val usbBroker: sh.haven.core.usb.UsbBroker,
    private val localSessionManager: sh.haven.core.local.LocalSessionManager,
    private val umlGuestManager: sh.haven.core.local.uml.UmlGuestManager,
    private val hostKeyVerifier: HostKeyVerifier,
    private val fidoAuthenticator: sh.haven.core.fido.FidoAuthenticator,
    private val keystoreSshKeySigner: sh.haven.core.ssh.KeystoreSshKeySigner,
    private val preferencesRepository: UserPreferencesRepository,
    private val inlineImageConsent: InlineImageConsentRegistry,
    private val connectionRepository: sh.haven.core.data.repository.ConnectionRepository,
    private val tunnelResolver: sh.haven.core.tunnel.TunnelResolver,
    private val agentUiCommandBus: sh.haven.core.data.agent.AgentUiCommandBus,
    private val userMessageBus: sh.haven.core.data.message.UserMessageBus,
    val attachCoordinator: sh.haven.feature.sftp.attach.TerminalAttachCoordinator,
    val terminalSessionRegistry: sh.haven.feature.terminal.agent.TerminalSessionRegistry,
    private val sshEmulatorOwner: SshTerminalEmulatorOwner,
    private val barcodeDecoder: sh.haven.core.scan.BarcodeDecoder,
    private val textRecognizer: sh.haven.core.scan.TextRecognizer,
    private val sudoPasswordUnlocker: SudoPasswordUnlocker,
    private val pairedMutinyPeerRepository: sh.haven.core.data.agent.PairedMutinyPeerRepository?,
    private val mutinyPeerClient: sh.haven.core.tunnel.mutiny.MutinyPeerClient?,
    private val mcpStatusHolder: sh.haven.core.data.agent.McpStatusHolder?,
) : ViewModel() {

    internal constructor(
        appContext: android.content.Context,
        sessionManager: SshSessionManager,
        sshSessionAttacher: sh.haven.core.ssh.SshSessionAttacher,
        reticulumSessionManager: ReticulumSessionManager,
        moshSessionManager: MoshSessionManager,
        etSessionManager: EtSessionManager,
        btSerialSessionManager: sh.haven.core.btserial.BtSerialSessionManager,
        bleSerialSessionManager: sh.haven.core.bleserial.BleSerialSessionManager,
        usbSerialSessionManager: sh.haven.core.usbserial.UsbSerialSessionManager,
        telnetSessionManager: sh.haven.core.telnet.TelnetSessionManager,
        usbBroker: sh.haven.core.usb.UsbBroker,
        localSessionManager: sh.haven.core.local.LocalSessionManager,
        umlGuestManager: sh.haven.core.local.uml.UmlGuestManager,
        hostKeyVerifier: HostKeyVerifier,
        fidoAuthenticator: sh.haven.core.fido.FidoAuthenticator,
        keystoreSshKeySigner: sh.haven.core.ssh.KeystoreSshKeySigner,
        preferencesRepository: UserPreferencesRepository,
        inlineImageConsent: InlineImageConsentRegistry,
        connectionRepository: sh.haven.core.data.repository.ConnectionRepository,
        tunnelResolver: sh.haven.core.tunnel.TunnelResolver,
        agentUiCommandBus: sh.haven.core.data.agent.AgentUiCommandBus,
        userMessageBus: sh.haven.core.data.message.UserMessageBus,
        attachCoordinator: sh.haven.feature.sftp.attach.TerminalAttachCoordinator,
        terminalSessionRegistry: sh.haven.feature.terminal.agent.TerminalSessionRegistry,
        sshEmulatorOwner: SshTerminalEmulatorOwner,
        barcodeDecoder: sh.haven.core.scan.BarcodeDecoder,
        textRecognizer: sh.haven.core.scan.TextRecognizer,
        sudoPasswordUnlocker: SudoPasswordUnlocker,
    ) : this(
        appContext,
        sessionManager,
        sshSessionAttacher,
        reticulumSessionManager,
        moshSessionManager,
        etSessionManager,
        btSerialSessionManager,
        bleSerialSessionManager,
        usbSerialSessionManager,
        telnetSessionManager,
        usbBroker,
        localSessionManager,
        umlGuestManager,
        hostKeyVerifier,
        fidoAuthenticator,
        keystoreSshKeySigner,
        preferencesRepository,
        inlineImageConsent,
        connectionRepository,
        tunnelResolver,
        agentUiCommandBus,
        userMessageBus,
        attachCoordinator,
        terminalSessionRegistry,
        sshEmulatorOwner,
        barcodeDecoder,
        textRecognizer,
        sudoPasswordUnlocker,
        pairedMutinyPeerRepository = null,
        mutinyPeerClient = null,
        mcpStatusHolder = null,
    )

    private val _sudoPasswordEntryPrompt = MutableStateFlow<SudoPasswordEntryRequest?>(null)
    val sudoPasswordEntryPrompt: StateFlow<SudoPasswordEntryRequest?> = _sudoPasswordEntryPrompt.asStateFlow()

    val sudoPromptDetectionEnabled: StateFlow<Boolean> =
        preferencesRepository.sudoPromptDetectionEnabled
            .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    fun setSudoPromptDetectionEnabled(enabled: Boolean) {
        if (!enabled) {
            _sudoPasswordEntryPrompt.value = null
            _tabs.value.forEach { it.dismissSudoPrompt() }
        }
        viewModelScope.launch {
            preferencesRepository.setSudoPromptDetectionEnabled(enabled)
        }
    }

    fun dismissSudoPrompt(sessionId: String) {
        _tabs.value.firstOrNull { it.sessionId == sessionId }?.dismissSudoPrompt?.invoke()
    }

    fun dismissSudoPasswordEntryPrompt() {
        _sudoPasswordEntryPrompt.value = null
    }

    fun triggerSudoFill(sessionId: String) {
        val tab = _tabs.value.firstOrNull { it.sessionId == sessionId } ?: return
        viewModelScope.launch {
            when (val result = sudoPasswordUnlocker.unlock(tab.profileId)) {
                is SudoUnlockResult.Unlocked -> {
                    tab.dismissSudoPrompt()
                    tab.sendInput((result.password + "\r").toByteArray(Charsets.UTF_8))
                }
                is SudoUnlockResult.NoPasswordStored -> {
                    _sudoPasswordEntryPrompt.value = SudoPasswordEntryRequest(
                        sessionId = tab.sessionId,
                        profileId = tab.profileId,
                        profileLabel = result.profileLabel.ifBlank { tab.label },
                    )
                }
                is SudoUnlockResult.Declined -> {
                    // User cancelled or prompt unavailable; leave terminal untouched.
                }
            }
        }
    }

    fun submitSudoPasswordEntry(
        sessionId: String,
        password: String,
        saveToProfile: Boolean,
    ) {
        _sudoPasswordEntryPrompt.value = null
        if (password.isEmpty()) return
        val tab = _tabs.value.firstOrNull { it.sessionId == sessionId } ?: return
        tab.dismissSudoPrompt()
        tab.sendInput((password + "\r").toByteArray(Charsets.UTF_8))
        if (saveToProfile) {
            viewModelScope.launch(Dispatchers.IO) {
                val profile = connectionRepository.getById(tab.profileId) ?: return@launch
                if (!profile.ephemeral) {
                    connectionRepository.save(profile.copy(sshPassword = password))
                }
            }
        }
    }

    /**
     * Run the paperclip flow on this VM's scope so it survives the screen
     * leaving composition while the user navigates the SFTP picker. On
     * success the returned (already shell-quoted) payload is fed to the
     * active tab's stdin so it lands at the cursor in the live shell.
     * [files] may hold several picks: they share one folder choice and their
     * paths are pasted together.
     */
    fun runAttachFlow(
        files: List<sh.haven.feature.sftp.attach.TerminalAttachCoordinator.AttachFile>,
        initialProfileId: String?,
        /** The active tab's raw OSC 7 payload (`file://host/path`), when its
         *  shell reported one. Parsed into a remote path so the picker opens
         *  in the tab's current directory (#981); dropped when the carrier
         *  profile is stripped below, since a local tab's directory is not a
         *  valid destination on a remote host. */
        activeTabCwd: String? = null,
    ) {
        if (files.isEmpty()) return
        viewModelScope.launch {
            // A local shell has no remote filesystem to upload into, and the
            // Files tab's pick banner refuses local destinations — so passing
            // the local tab's profile here would pre-select a destination the
            // banner can never confirm and the flow would dead-end. Strip it
            // and let the banner offer remote destinations as it does for
            // every other attach origin: the user picks their SSH host and
            // the upload rides the active protocol (SFTP for a connected
            // carrier).
            val carrier = initialProfileId
                ?.takeIf { connectionRepository.getById(it)?.isLocal != true }
            val payload = attachCoordinator.attach(
                files = files,
                initialProfileId = carrier,
                initialPath = carrier?.let { parseOsc7Path(activeTabCwd) },
            ) ?: return@launch
            _pendingAttachInjection.value = payload
        }
    }

    /**
     * Extract a browsable remote path from a raw OSC 7 payload
     * (`file://host/path`, percent-encoded). Null when the payload is
     * missing or not a `file://` URI, has no path component, or does not
     * resolve to an absolute path — the picker then opens where it normally
     * would. Only the path is taken: the URI's host is the tab's own view of
     * its machine and is not cross-checked against the carrier profile.
     */
    private fun parseOsc7Path(payload: String?): String? {
        val raw = payload?.trim() ?: return null
        if (!raw.startsWith("file://")) return null
        val afterScheme = raw.removePrefix("file://")
        val slash = afterScheme.indexOf('/')
        if (slash < 0) return null // host-only URI — no path to land on
        val path = percentDecodePath(afterScheme.substring(slash))
        return path.takeIf { it.startsWith("/") }
    }

    /**
     * Percent-decode a URI path. Unlike [java.net.URLDecoder] this keeps a
     * literal '+' as itself (form decoding would turn it into a space), and
     * decodes byte-wise so multi-byte UTF-8 sequences (%C3%A9) survive.
     * Malformed escapes (%zz, truncated) stay literal.
     */
    private fun percentDecodePath(s: String): String {
        if ('%' !in s) return s
        val bytes = ArrayList<Byte>(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%' && i + 2 < s.length) {
                val hi = Character.digit(s[i + 1], 16)
                val lo = Character.digit(s[i + 2], 16)
                if (hi >= 0 && lo >= 0) {
                    bytes.add(((hi shl 4) or lo).toByte())
                    i += 3
                    continue
                }
            }
            c.toString().toByteArray(Charsets.UTF_8).forEach { bytes.add(it) }
            i++
        }
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }

    /** What kind of recognition to run over the [runScanFlow] image. */
    enum class ScanMode { BARCODE, OCR }

    /**
     * Recognised text waiting to be injected at the cursor. The screen
     * drains this on the main thread, wrapping in bracket-paste when the
     * active emulator has it enabled, and clears the flow via
     * [consumeScanInjection]. StateFlow rather than a Channel so a screen
     * recomposition that happens mid-recognition still sees the result.
     */
    private val _pendingScanInjection = MutableStateFlow<String?>(null)
    val pendingScanInjection: StateFlow<String?> = _pendingScanInjection.asStateFlow()
    fun consumeScanInjection() { _pendingScanInjection.value = null }

    /** Same as [pendingScanInjection], but for the Attach → "Send a file" flow. */
    private val _pendingAttachInjection = MutableStateFlow<String?>(null)
    val pendingAttachInjection: StateFlow<String?> = _pendingAttachInjection.asStateFlow()
    fun consumeAttachInjection() { _pendingAttachInjection.value = null }

    /**
     * Decode [sourceUri] into a bitmap, hand it to the appropriate scan
     * engine, and publish the result for the screen to paste. Empty
     * results / no-match outcomes surface via [newTabMessage] so the user
     * sees why nothing landed at the cursor.
     */
    fun runScanFlow(sourceUri: android.net.Uri, mode: ScanMode) {
        viewModelScope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                runCatching { decodeBitmapFromUri(sourceUri) }
            }.getOrElse {
                Log.w(TAG, "Scan: bitmap decode failed for $sourceUri", it)
                _newTabMessage.value = appContext.getString(
                    R.string.terminal_scan_failed,
                    it.message ?: it.javaClass.simpleName,
                )
                return@launch
            } ?: run {
                _newTabMessage.value = appContext.getString(
                    R.string.terminal_scan_failed,
                    "could not decode image",
                )
                return@launch
            }

            val result: String? = try {
                when (mode) {
                    ScanMode.BARCODE -> withContext(Dispatchers.Default) { barcodeDecoder.decode(bitmap) }
                    ScanMode.OCR -> textRecognizer.recognize(bitmap)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Scan: recognition failed", t)
                _newTabMessage.value = appContext.getString(
                    R.string.terminal_scan_failed,
                    t.message ?: t.javaClass.simpleName,
                )
                bitmap.recycle()
                return@launch
            }
            bitmap.recycle()

            if (result.isNullOrEmpty()) {
                _newTabMessage.value = appContext.getString(
                    when (mode) {
                        ScanMode.BARCODE -> R.string.terminal_scan_no_code
                        ScanMode.OCR -> R.string.terminal_scan_no_text
                    },
                )
                return@launch
            }
            _pendingScanInjection.value = result
        }
    }

    private fun decodeBitmapFromUri(uri: android.net.Uri): android.graphics.Bitmap? {
        return appContext.contentResolver.openInputStream(uri)?.use { input ->
            // ARGB_8888 by default; ZXing needs ARGB pixels, Tesseract handles
            // either. inMutable=false because we don't draw into the result.
            android.graphics.BitmapFactory.decodeStream(input)
        }
    }

    /**
     * Cached `verboseLoggingEnabled` so [createRecorderIfEnabled] — called from
     * syncSessions on the main thread during connection churn — doesn't do a
     * blocking DataStore read on the UI thread (cold reads were an ANR source).
     * (#208 finding 14)
     */
    @Volatile
    private var verboseLoggingCached = false

    /**
     * Split-pane layout state (#141). Declared above both `init` blocks so
     * synchronous `selectTab` / `syncSessions` emissions during construction
     * never observe an uninitialized reference (#688).
     */
    private val _paneLayout = MutableStateFlow<PaneLayout>(PaneLayout.Single)
    val paneLayout: StateFlow<PaneLayout> = _paneLayout.asStateFlow()

    init {
        viewModelScope.launch {
            preferencesRepository.verboseLoggingEnabled.collect { verboseLoggingCached = it }
        }
        // Cross-tab agent verbs: focus an existing tab (focus_terminal_session)
        // or open a new one for a profile (workspace launcher's
        // OpenTerminalSession). The matching pager switch happens in
        // HavenNavHost.
        viewModelScope.launch {
            agentUiCommandBus.commands.collect { command ->
                when (command) {
                    is sh.haven.core.data.agent.AgentUiCommand.FocusTerminalSession -> {
                        val index = _tabs.value.indexOfFirst { it.sessionId == command.sessionId }
                        if (index >= 0) selectTab(index)
                    }
                    is sh.haven.core.data.agent.AgentUiCommand.OpenTerminalSession -> {
                        val profile = connectionRepository.getById(command.profileId)
                        if (profile == null) {
                            Log.w(TAG, "OpenTerminalSession: profile ${command.profileId} not found")
                        } else {
                            when {
                                profile.isLocal ->
                                    addLocalTabForProfile(profile.id, profile.label)
                                profile.isBtSerial ->
                                    addBtSerialTabForProfile(profile.id, profile.label)
                                profile.isBleSerial ->
                                    addBleSerialTabForProfile(profile.id, profile.label)
                                profile.isUsbSerial ->
                                    addUsbSerialTabForProfile(profile.id, profile.label)
                                profile.isTelnet ->
                                    // Reuses the session the workspace launcher
                                    // already dialed; see addTelnetTabForProfile.
                                    addTelnetTabForProfile(profile.id, profile.label)
                                profile.isSsh ->
                                    // Adds a tab on an already-live SSH session
                                    // (reusing its connection); toasts and
                                    // no-ops if none is up. The workspace
                                    // launcher now dials cold profiles itself
                                    // (ConnectProfile) before emitting this, so
                                    // it only reaches here once connected. A
                                    // sessionName reattaches the tab to that
                                    // tmux/zellij session, skipping the picker.
                                    addSshTabForProfile(profile.id, command.sessionName)
                                else -> {
                                    _newTabMessage.value =
                                        "${profile.label}: ${profile.connectionType} doesn't support new tabs from a workspace yet"
                                }
                            }
                        }
                    }
                    else -> { /* handled by other collectors */ }
                }
            }
        }
    }

    private val activeRecorders = mutableListOf<TerminalRecorder>()
    private val activeWriteBuffers = java.util.concurrent.ConcurrentHashMap<String, EmulatorWriteBuffer>()

    private fun registerWriteBuffer(sessionId: String, wb: EmulatorWriteBuffer): EmulatorWriteBuffer {
        activeWriteBuffers.put(sessionId, wb)?.close()
        return wb
    }

    override fun onCleared() {
        super.onCleared()
        activeWriteBuffers.values.forEach { it.close() }
        activeWriteBuffers.clear()
        activeRecorders.forEach { it.close() }
        activeRecorders.clear()
        // Detach terminal sessions so they can be re-picked up by a new ViewModel.
        // This happens when the Activity is destroyed but the process stays alive
        // (foreground service keeps SSH connections open).
        for (tab in _tabs.value) {
            when (tab.transportType) {
                "SSH" -> {
                    // The emulator lives in SshTerminalEmulatorOwner across ViewModel
                    // lifecycles now (#290 issue #2) — do NOT detach the session or
                    // unregister the emulator (the owner disposes both on session
                    // teardown). Just repoint the owner's input/resize sinks off this
                    // dying VM, back at the session, so a remote app's query is still
                    // answered while no UI exists; the new VM re-adopts on recreation.
                    sshEmulatorOwner.resetSinks(tab.sessionId)
                }
                "RETICULUM" -> reticulumSessionManager.detachTerminalSession(tab.sessionId)
                "MOSH" -> moshSessionManager.detachTerminalSession(tab.sessionId)
                "ET" -> etSessionManager.detachTerminalSession(tab.sessionId)
                "BTSERIAL" -> btSerialSessionManager.detachTerminalSession(tab.sessionId)
                "BLESERIAL" -> bleSerialSessionManager.detachTerminalSession(tab.sessionId)
                "USBSERIAL" -> usbSerialSessionManager.detachTerminalSession(tab.sessionId)
                "TELNET" -> telnetSessionManager.detachTerminalSession(tab.sessionId)
                "LOCAL" -> {
                    localSessionManager.detachTerminalSession(tab.sessionId)
                    // Two teardown shapes (#555): a tab the agent opened
                    // headless hands the registry entry back to its retained
                    // agent shell — the session stays registered, so the
                    // structured tools keep working while no UI exists, the
                    // LOCAL/GUEST counterpart of the SSH resetSinks branch.
                    // A UI-opened session has no agent shell behind it; drop
                    // the stale emulator so a recreated ViewModel reattaches
                    // (fresh emulator + scrollback replay + live rewire)
                    // instead of re-adopting this torn-down emulator (#272).
                    // Because the registry is @Singleton and every tab
                    // registers into it, the adoption path always found an
                    // entry and short-circuited the reattach path — leaving
                    // the proot terminal blank on return-from-background
                    // despite the shell staying alive.
                    if (!terminalSessionRegistry.restoreAgentHandles(tab.sessionId)) {
                        terminalSessionRegistry.unregister(tab.sessionId)
                    }
                }
                "GUEST" -> {
                    umlGuestManager.detachTerminalSession(tab.sessionId)
                    // Same reasoning as LOCAL: restore the agent shell if one
                    // is behind this tab, otherwise drop the stale emulator
                    // so the recreated ViewModel reattaches with a fresh
                    // emulator and a scrollback replay instead of adopting
                    // the dead grid.
                    if (!terminalSessionRegistry.restoreAgentHandles(tab.sessionId)) {
                        terminalSessionRegistry.unregister(tab.sessionId)
                    }
                }
            }
        }
        trackedSessionIds.clear()
    }

    private fun createRecorderIfEnabled(sessionId: String): TerminalRecorder? {
        if (!verboseLoggingCached) return null
        val dir = java.io.File(appContext.filesDir, "terminal-recordings").apply { mkdirs() }
        val ts = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
        val file = java.io.File(dir, "session-${ts}-${sessionId.take(8)}.bin")
        Log.d(TAG, "Recording terminal data to ${file.absolutePath}")
        val recorder = TerminalRecorder(file)
        activeRecorders.add(recorder)
        return recorder
    }

    /**
     * Pushed down by [TerminalScreen] every time `isSystemInDarkTheme()`
     * recomposes — the ViewModel can't read Compose state itself, but
     * needs the value so [effectiveGlobalScheme] resolves correctly when
     * auto-switch is enabled.
     */
    private val systemIsDark = MutableStateFlow(true)

    /** Called from the screen on every recomposition that observes the system theme. */
    fun setSystemIsDark(isDark: Boolean) {
        systemIsDark.value = isDark
    }

    /** Toolbar key-scale multiplier (#641), applied by the toolbar composable. */
    val toolbarKeyScale: StateFlow<Float> = preferencesRepository.toolbarKeyScale
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            UserPreferencesRepository.DEFAULT_TOOLBAR_KEY_SCALE,
        )

    /**
     * Live global terminal colour scheme — respects the auto-switch toggle:
     * when enabled, follows the system light/dark mode (via [systemIsDark])
     * by picking the light or dark pref; otherwise returns the manual
     * [UserPreferencesRepository.terminalColorScheme] pref.
     */
    val terminalColorScheme: StateFlow<UserPreferencesRepository.TerminalColorScheme> =
        combine(
            preferencesRepository.terminalColorScheme,
            preferencesRepository.terminalAutoSwitchScheme,
            preferencesRepository.terminalLightColorScheme,
            preferencesRepository.terminalDarkColorScheme,
            systemIsDark,
        ) { manual, autoSwitch, light, dark, isDark ->
            if (autoSwitch) (if (isDark) dark else light) else manual
        }.stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            UserPreferencesRepository.TerminalColorScheme.HAVEN,
        )

    /**
     * Whether to push the active scheme's ANSI palette to the emulator
     * (#407). Off by default — see [UserPreferencesRepository.terminalApplySchemePalette].
     */
    val terminalApplySchemePalette: StateFlow<Boolean> =
        preferencesRepository.terminalApplySchemePalette
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    /**
     * Whether tab titles prefer the session-manager (tmux/zellij/screen)
     * name over titles set by running programs. Only affects sessions that
     * actually carry a multiplexer name — see
     * [UserPreferencesRepository.terminalTabTitlesFollowSession].
     */
    val tabTitlesFollowSession: StateFlow<Boolean> =
        preferencesRepository.terminalTabTitlesFollowSession
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    /** Live global terminal background opacity (0.0–1.0). 1.0 = opaque. */
    val terminalBackgroundOpacity: StateFlow<Float> =
        preferencesRepository.terminalBackgroundOpacity
            .stateIn(viewModelScope, SharingStarted.Eagerly, 1f)

    /**
     * Scrollback ring size for newly created emulators (#151). Read at
     * construction by [TerminalEmulatorFactory.create]; existing tabs keep
     * the size they were created with.
     */
    private val terminalScrollbackRows: StateFlow<Int> =
        preferencesRepository.terminalScrollbackRows
            .stateIn(
                viewModelScope,
                SharingStarted.Eagerly,
                UserPreferencesRepository.DEFAULT_SCROLLBACK_ROWS,
            )

    /** Inline-image consent policy (#583). Re-policed on live tabs when it changes. */
    private val terminalInlineImages: StateFlow<UserPreferencesRepository.TerminalInlineImages> =
        preferencesRepository.terminalInlineImages
            .stateIn(
                viewModelScope,
                SharingStarted.Eagerly,
                UserPreferencesRepository.TerminalInlineImages.ASK,
            )

    /** #753: BEL → background notification. Read at emulator creation. */
    private val terminalBellNotification: StateFlow<Boolean> =
        preferencesRepository.terminalBellNotification
            .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    /** #753: BEL callback shared by every emulator this VM creates. */
    private fun bellCallback(tabLabel: String): () -> Unit = {
        if (terminalBellNotification.value) showBellNotification(appContext, tabLabel)
    }

    /** Ambiwidth mode for East Asian Ambiguous characters (#719). */
    val terminalAmbiwidthMode: StateFlow<UserPreferencesRepository.TerminalAmbiwidthMode> =
        preferencesRepository.terminalAmbiwidthMode
            .stateIn(
                viewModelScope,
                SharingStarted.Eagerly,
                UserPreferencesRepository.TerminalAmbiwidthMode.NARROW,
            )

    private fun currentTermlibAmbiwidthMode(): org.connectbot.terminal.AmbiwidthMode {
        return when (terminalAmbiwidthMode.value) {
            UserPreferencesRepository.TerminalAmbiwidthMode.NARROW -> org.connectbot.terminal.AmbiwidthMode.NARROW
            UserPreferencesRepository.TerminalAmbiwidthMode.AUTO_NARROW -> org.connectbot.terminal.AmbiwidthMode.AUTO_NARROW
            UserPreferencesRepository.TerminalAmbiwidthMode.WIDE -> org.connectbot.terminal.AmbiwidthMode.WIDE
            UserPreferencesRepository.TerminalAmbiwidthMode.AUTO_WIDE -> org.connectbot.terminal.AmbiwidthMode.AUTO_WIDE
        }
    }

    /**
     * Resolve the per-tab colour scheme for a tab built off [profile].
     * Returns the profile's override (#144) when set, or null to mean
     * "use the live global scheme" — the screen resolves null at
     * render time so auto-switch and manual changes both propagate
     * without us having to mutate existing tabs.
     */
    private fun effectiveColorScheme(
        profile: sh.haven.core.data.db.entities.ConnectionProfile?,
    ): UserPreferencesRepository.TerminalColorScheme? {
        return profile?.terminalColorScheme?.let { name ->
            runCatching {
                UserPreferencesRepository.TerminalColorScheme.valueOf(name)
            }.getOrNull()
        }
    }

    /**
     * Per-tab background opacity override for a tab built off [profile].
     * Returns the profile's value when set, or null to follow the live
     * global opacity (resolved by the screen at render time).
     */
    private fun effectiveOpacity(
        profile: sh.haven.core.data.db.entities.ConnectionProfile?,
    ): Float? = profile?.terminalBackgroundOpacity

    /**
     * Pick the scheme used to seed a brand-new emulator's default fg/bg.
     * Override wins; otherwise the current effective global is used so
     * the very first frame matches the surrounding chrome. The screen
     * replaces this via [TerminalEmulator.setDefaultColors] on the next
     * recomposition anyway, so any drift after construction is benign.
     */
    private fun initialEmulatorScheme(
        override: UserPreferencesRepository.TerminalColorScheme?,
    ): UserPreferencesRepository.TerminalColorScheme = override ?: terminalColorScheme.value

    private val _tabs = MutableStateFlow<List<TerminalTab>>(emptyList())
    val tabs: StateFlow<List<TerminalTab>> = _tabs.asStateFlow()

    /** Connected sessions that don't have an open terminal tab.
     *  Shown in the tab long-press popup to quickly open a tab. */
    data class AvailableSession(val profileId: String, val label: String, val sessionId: String)

    val untabbedSessions: StateFlow<List<AvailableSession>> =
        combine(
            sessionManager.sessions,
            reticulumSessionManager.sessions,
            moshSessionManager.sessions,
            etSessionManager.sessions,
            _tabs,
        ) { ssh, rns, mosh, et, tabs ->
            val tabbedSessionIds = tabs.map { it.sessionId }.toSet()
            val available = mutableListOf<AvailableSession>()
            for ((id, state) in ssh) {
                if (id !in tabbedSessionIds && state.status == SshSessionManager.SessionState.Status.CONNECTED) {
                    available.add(AvailableSession(state.profileId, state.label, id))
                }
            }
            for ((id, state) in rns) {
                if (id !in tabbedSessionIds && state.status == ReticulumSessionManager.SessionState.Status.CONNECTED) {
                    available.add(AvailableSession(state.profileId, state.label, id))
                }
            }
            for ((id, state) in mosh) {
                if (id !in tabbedSessionIds && state.status == MoshSessionManager.SessionState.Status.CONNECTED) {
                    available.add(AvailableSession(state.profileId, state.label, id))
                }
            }
            for ((id, state) in et) {
                if (id !in tabbedSessionIds && state.status == EtSessionManager.SessionState.Status.CONNECTED) {
                    available.add(AvailableSession(state.profileId, state.label, id))
                }
            }
            available
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Remote session manager session names (tmux/zellij/screen) for the active tab's connection. */
    private val _remoteSessionNames = MutableStateFlow<List<String>>(emptyList())
    val remoteSessionNames: StateFlow<List<String>> = _remoteSessionNames.asStateFlow()

    /**
     * Refresh the list of remote sessions for the active tab's connection.
     * Resets [_remoteSessionNames] in every early-return path — the long-
     * press tab menu reads this list to surface attach-existing-session
     * shortcuts, and stale state (left over from a previous tab whose
     * profile was tmux/zellij/screen) was getting shown on tabs whose
     * profile is sessionManager=NONE. Picking a stale name then ran
     * openRemoteSession against the NONE-resolved manager so no tmux
     * attach actually happened and the user landed on bare bash.
     */
    fun refreshRemoteSessions() {
        val activeTab = _tabs.value.getOrNull(_activeTabIndex.value)
        if (activeTab == null || activeTab.transportType != "SSH") {
            _remoteSessionNames.value = emptyList()
            return
        }
        val configPair = sessionManager.getConnectionConfigForProfile(activeTab.profileId)
        if (configPair == null) {
            _remoteSessionNames.value = emptyList()
            return
        }
        val (_, sshSessionMgr) = configPair
        val listCmd = sshSessionMgr.listCommand
        if (listCmd == null) {
            _remoteSessionNames.value = emptyList()
            return
        }
        val session = sessionManager.getSession(activeTab.sessionId)
        if (session == null) {
            _remoteSessionNames.value = emptyList()
            return
        }
        val client = session.client
        viewModelScope.launch {
            try {
                val platformListCmd = sshSessionMgr.listCommandOn(client) ?: listCmd
                val result = withContext(Dispatchers.IO) { client.execCommand(platformListCmd) }
                _remoteSessionNames.value = if (result.exitStatus == 0) {
                    SessionManager.parseSessionList(sshSessionMgr, result.stdout)
                } else {
                    emptyList()
                }
            } catch (_: Exception) {
                _remoteSessionNames.value = emptyList()
            }
        }
    }

    /** #728: how long a session must have been open before its natural death
     *  (exit / transport drop) bounces the user back to Connect when it was
     *  the last tab. Explicit closes bounce unconditionally at their own
     *  call sites. Internal so tests can pin it deterministically. */
    internal var naturalEmptyBounceMinMs = 5_000L

    /** Emitted once when a session closes and no tabs remain. */
    private val _navigateToConnections = MutableStateFlow(false)
    val navigateToConnections: StateFlow<Boolean> = _navigateToConnections.asStateFlow()

    fun onNavigatedToConnections() {
        _navigateToConnections.value = false
    }

    private val _activeTabIndex = MutableStateFlow(0)
    val activeTabIndex: StateFlow<Int> = _activeTabIndex.asStateFlow()

    // Modifier key state — read by onKeyboardInput callback, toggled by toolbar
    private val _ctrlActive = MutableStateFlow(false)
    val ctrlActive: StateFlow<Boolean> = _ctrlActive.asStateFlow()

    private val _altActive = MutableStateFlow(false)
    val altActive: StateFlow<Boolean> = _altActive.asStateFlow()

    /**
     * Locked modifiers survive more than one keystroke (#522). A lock is the
     * second consecutive tap of the same modifier, so the three states cycle
     * off → one-shot → locked → off on successive taps.
     */
    private val _ctrlLocked = MutableStateFlow(false)
    val ctrlLocked: StateFlow<Boolean> = _ctrlLocked.asStateFlow()

    private val _altLocked = MutableStateFlow(false)
    val altLocked: StateFlow<Boolean> = _altLocked.asStateFlow()

    fun toggleCtrl() {
        when {
            _ctrlLocked.value -> { _ctrlLocked.value = false; _ctrlActive.value = false }
            _ctrlActive.value -> _ctrlLocked.value = true
            else -> _ctrlActive.value = true
        }
    }

    fun toggleAlt() {
        when {
            _altLocked.value -> { _altLocked.value = false; _altActive.value = false }
            _altActive.value -> _altLocked.value = true
            else -> _altActive.value = true
        }
    }

    /**
     * The active modifiers as libvterm's dispatchKey mask — bit 0 Shift, bit 1
     * Alt, bit 2 Ctrl (`Terminal.cpp`). The toolbar's own keys dispatch a key
     * code rather than bytes, so this is what carries a tapped Ctrl to them;
     * without it Ctrl+End left as a bare End. Shift never needs folding here —
     * the toolbar owns that state and adds bit 0 itself when dispatching
     * (#665), so what arrives at dispatchKey already carries it.
     */
    fun toolbarModifierMask(): Int =
        (if (_altActive.value) 2 else 0) or (if (_ctrlActive.value) 4 else 0)

    /**
     * Clear the one-shot sticky Ctrl/Alt after a keystroke has consumed them.
     * Called from the terminal's [org.connectbot.terminal.ModifierManager.clearTransients]
     * so a tapped modifier can't get stuck — e.g. in Standard keyboard mode a
     * Ctrl that the IME composed past would otherwise persist and turn the next
     * Enter into Ctrl+Enter (`^[[13;5u`). (#298)
     *
     * A locked modifier is not transient at all: it applies to every keystroke
     * until the user taps it off — the requester's follow-up on #522 settled
     * that this, not a keystroke budget, is what "locked" means. Keeping the
     * release policy in this one function also lets every consume site call it
     * safely: it is idempotent, so a keystroke that passes through both the
     * key-event path and the byte path can't spend anything twice.
     */
    fun clearStickyModifiers() {
        if (!_ctrlLocked.value) _ctrlActive.value = false
        if (!_altLocked.value) _altActive.value = false
    }

    /**
     * #524: while on, a vertical swipe sends ↑/↓ even at a plain shell prompt
     * (command history without arrow keys on the toolbar), instead of only on
     * the alternate screen. A latched mode, not a modifier — it survives
     * session end and app restart, because its point is to permanently free
     * the four arrow-key toolbar slots.
     */
    val swipeArrowsMode: StateFlow<Boolean> = preferencesRepository.swipeArrowsMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun toggleSwipeArrows() {
        viewModelScope.launch {
            preferencesRepository.setSwipeArrowsMode(!swipeArrowsMode.value)
        }
    }

    /**
     * Drop all modifier state, locks included. Runs when the tab list
     * reconciles to empty: a lock is scoped to the sessions it was locked
     * for, so exiting the last one (the #522 follow-up's Ctrl-locked
     * Ctrl+D) must not hand the next connection a pre-locked key. Not
     * called on individual tab closes — the toolbar state is shared, and
     * a surviving tab may be mid-use of the lock.
     */
    private fun resetModifiers() {
        _ctrlLocked.value = false
        _altLocked.value = false
        _ctrlActive.value = false
        _altActive.value = false
    }

    fun setFontSize(sizeSp: Int) {
        viewModelScope.launch {
            preferencesRepository.setTerminalFontSize(sizeSp)
        }
    }

    /** True when any PRoot desktop environment is installed. */
    val isLocalDesktopInstalled: Boolean
        get() = localSessionManager.prootManager.hasAnyDesktopInstalled

    /** Start the first installed desktop via DesktopManager. */
    suspend fun startLocalVncServer() {
        val de = localSessionManager.prootManager.installedDesktop ?: return
        withContext(Dispatchers.IO) {
            localSessionManager.desktopManager.startDesktop(de)
        }
    }

    /** No-op — VNC profiles are no longer needed for local desktops. */
    suspend fun ensureLocalVncProfile() { }

    /** Get the stored VNC password for local desktop (localhost:5901). */
    suspend fun getLocalVncPassword(): String? =
        connectionRepository.getAll()
            .find { it.connectionType == "VNC" && it.host == "localhost" && it.vncPort == 5901 }
            ?.vncPassword

    /** Get VNC connection info for the active terminal tab's SSH host. */
    suspend fun getActiveVncInfo(): VncInfo? {
        val tab = _tabs.value.getOrNull(_activeTabIndex.value) ?: return null
        val profile = connectionRepository.getById(tab.profileId)

        // For SSH tabs, use the stored connection config; for mosh/ET, use the profile directly
        val host = sessionManager.getConnectionConfigForProfile(tab.profileId)?.first?.host
            ?: profile?.host
            ?: return null
        return VncInfo(
            host = host,
            port = profile?.vncPort ?: 5900,
            username = profile?.vncUsername,
            password = profile?.vncPassword,
            sshForward = profile?.vncSshForward ?: true,
            profileId = tab.profileId,
            sessionId = tab.sessionId,
            stored = profile?.vncPort != null,
            colorDepth = profile?.vncColorDepth ?: "BPP_24_TRUE",
        )
    }

    // sendRedrawIfZellij (auto Ctrl+L on keyboard hide, from abc8b1b2b) was
    // REMOVED for #554: it injected 0x0C into whatever the pane was running on
    // every IME visible->hidden transition — including app backgrounding and
    // the #515 restore's resume flicker — echoing ^L into foreground commands
    // and force-clearing the screen. Device-verified 2026-08-17 that zellij
    // 0.44 repaints the full viewport on a bare SIGWINCH after an IME-dismiss
    // resize, so the nudge is obsolete; every timing/size heuristic tried to
    // scope it raced one way or the other. Users who want a manual nudge have
    // the toolbar's ^L macro preset.

    /**
     * Send the session manager's native search key sequence to the active tab.
     * Falls back to Ctrl+R (shell reverse search) when no session manager is configured.
     * Uses default prefix keys (Ctrl+B for tmux, Ctrl+A for screen/byobu).
     */
    fun sendSearchKeys() {
        val tab = _tabs.value.getOrNull(_activeTabIndex.value) ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val profile = connectionRepository.getById(tab.profileId)
            val smOverride = profile?.sessionManager
            val smName = if (smOverride != null) {
                smOverride.uppercase()
            } else {
                preferencesRepository.sessionManager.first().name
            }

            when (smName) {
                "TMUX", "RMUX" -> {
                    tab.sendInput(byteArrayOf(0x02)) // Ctrl+B (tmux prefix)
                    kotlinx.coroutines.delay(50)
                    tab.sendInput("[/".toByteArray()) // copy-mode + forward search
                }
                "ZELLIJ" -> {
                    tab.sendInput(byteArrayOf(0x13)) // Ctrl+S (search mode)
                }
                "SCREEN", "BYOBU" -> {
                    tab.sendInput(byteArrayOf(0x01)) // Ctrl+A (screen/byobu prefix)
                    kotlinx.coroutines.delay(50)
                    tab.sendInput("[/".toByteArray()) // copy-mode + forward search
                }
                else -> {
                    tab.sendInput(byteArrayOf(0x12)) // Ctrl+R (shell reverse search)
                }
            }
        }
    }

    /**
     * Copy the last completed command's output to clipboard.
     * Uses OSC 133 semantic markers (COMMAND_INPUT → COMMAND_FINISHED) to extract output.
     * Returns the output text, or null if no completed command found (shell needs
     * OSC 133 support, e.g. bash/zsh with shell integration configured).
     */
    fun copyLastCommandOutput(): String? {
        val tab = _tabs.value.getOrNull(_activeTabIndex.value) ?: return null
        return tab.emulator.getLastCommandOutput()
    }

    /** Save VNC settings for a profile. */
    fun saveVncSettings(
        profileId: String,
        port: Int,
        username: String?,
        password: String?,
        sshForward: Boolean,
        colorDepth: String = "BPP_24_TRUE",
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            connectionRepository.updateVncSettings(profileId, port, username, password, sshForward)
            // Colour depth lives on the profile but isn't part of the
            // single-call updateVncSettings signature in
            // ConnectionRepository — patch it via a fresh getById/upsert
            // so the VNC-on-SSH save path doesn't lose the new setting.
            val existing = connectionRepository.getById(profileId)
            if (existing != null && existing.vncColorDepth != colorDepth) {
                connectionRepository.save(existing.copy(vncColorDepth = colorDepth))
            }
        }
    }

    /**
     * Apply Ctrl/Alt modifiers to keyboard input, then release them through
     * [clearStickyModifiers] so a lock survives. This function clearing the
     * state directly was the #522 follow-up bug: it knew nothing about locks,
     * so a locked Ctrl worked for exactly one keypress and then sat there
     * blue and inert — the byte path spent it while the visual said held.
     * Ctrl+letter -> char AND 0x1F (e.g. Ctrl+C = 0x03).
     * Alt+char -> ESC prefix.
     */
    private fun applyModifiers(data: ByteArray): ByteArray {
        val ctrl = _ctrlActive.value
        val alt = _altActive.value
        if (!ctrl && !alt) return data

        clearStickyModifiers()

        var result = data
        if (ctrl && result.size == 1) {
            val b = result[0].toInt() and 0xFF
            if (b in 0x40..0x7F) {
                result = byteArrayOf((b and 0x1F).toByte())
            }
        }
        if (alt) {
            result = byteArrayOf(0x1b) + result
        }
        return result
    }

    private val trackedSessionIds = mutableSetOf<String>()

    /**
     * Serialises the reconcile. syncSessions snapshots the session maps and
     * then suspends at its profile batch, and nine collectors fire it on
     * different emissions, so two passes interleave across that suspension:
     * a pass whose snapshot predates a new CONNECTED session resumes with a
     * stale activeIds set and its removal logic deletes the tab a concurrent
     * pass just created — untracking it without detaching, which leaves the
     * transport's terminal-session field non-null so every later pass skips
     * the session as "connected but not ready" (#601: second Reticulum tab
     * never appeared while the notification counted it). Holding the mutex
     * across the whole function means every pass acts on a snapshot taken
     * after the previous pass finished; queued passes re-snapshot on
     * acquire, so the extra reconciles are idempotent.
     *
     * Declared before the init block on purpose: viewModelScope is
     * Dispatchers.Main.immediate, so a session collector's first StateFlow
     * emission runs syncSessions() synchronously inside the constructor, and
     * Kotlin initialises properties in declaration order — a mutex declared
     * after the init block is still null when that first pass dereferences
     * it (#688: NPE at launch on 5.89.24).
     */
    private val syncMutex = Mutex()

    init {
        // React to session state changes (e.g., "Disconnect All" from notification)
        // even when the TerminalScreen isn't actively composing.
        viewModelScope.launch {
            sessionManager.sessions.collect { syncSessions() }
        }
        viewModelScope.launch {
            reticulumSessionManager.sessions.collect { syncSessions() }
        }
        viewModelScope.launch {
            moshSessionManager.sessions.collect { syncSessions() }
        }
        viewModelScope.launch {
            etSessionManager.sessions.collect { syncSessions() }
        }
        viewModelScope.launch {
            btSerialSessionManager.sessions.collect { syncSessions() }
        }
        viewModelScope.launch {
            bleSerialSessionManager.sessions.collect { syncSessions() }
        }
        viewModelScope.launch {
            usbSerialSessionManager.sessions.collect { syncSessions() }
        }
        viewModelScope.launch {
            telnetSessionManager.sessions.collect { syncSessions() }
        }
        // Inline-image policy (#583): re-police live tabs when the consent
        // preference changes; new emulators read the current value at create.
        viewModelScope.launch {
            terminalInlineImages.collect { mode ->
                for (tab in _tabs.value) {
                    tab.emulator.setInlineImages(inlineImagesPolicy(mode, inlineImageConsent.state(tab.sessionId)))
                }
            }
        }
        // Ambiwidth mode (#719): re-police live tabs when the preference changes;
        // new emulators read the current value at create.
        viewModelScope.launch {
            terminalAmbiwidthMode.collect { mode ->
                val termlibMode = when (mode) {
                    UserPreferencesRepository.TerminalAmbiwidthMode.NARROW -> org.connectbot.terminal.AmbiwidthMode.NARROW
                    UserPreferencesRepository.TerminalAmbiwidthMode.AUTO_NARROW -> org.connectbot.terminal.AmbiwidthMode.AUTO_NARROW
                    UserPreferencesRepository.TerminalAmbiwidthMode.WIDE -> org.connectbot.terminal.AmbiwidthMode.WIDE
                    UserPreferencesRepository.TerminalAmbiwidthMode.AUTO_WIDE -> org.connectbot.terminal.AmbiwidthMode.AUTO_WIDE
                }
                for (tab in _tabs.value) {
                    tab.emulator.setAmbiwidthMode(termlibMode)
                }
            }
        }
        viewModelScope.launch {
            localSessionManager.sessions.collect { syncSessions() }
        }
        viewModelScope.launch {
            umlGuestManager.sessions.collect { syncSessions() }
        }
    }

    /** The per-transport facts the shared LOCAL/GUEST tab loop needs. */
    private class PtyTabSource(
        val transportType: String,
        val activeIds: Set<String>,
        val sessionOf: (String) -> PtyTabSession?,
        val getActive: (String) -> sh.haven.core.local.LocalSession?,
        val isReady: (String) -> Boolean,
        /** `plain` is only meaningful for LOCAL; GUEST has no plain-shell mode. */
        val create: (String, (ByteArray, Int, Int) -> Unit, Boolean) -> sh.haven.core.local.LocalSession?,
        val reattach: (String, (ByteArray, Int, Int) -> Unit) -> sh.haven.core.local.LocalSession?,
        val snapshot: (String) -> ByteArray?,
    )

    private class PtyTabSession(
        val sessionId: String,
        val profileId: String,
        val label: String,
    )

    /**
     * A raw byte-stream terminal handle. [resize] is null for the serial
     * transports, which have no window-size channel; telnet sets it so a
     * rotation reaches the server as NAWS.
     */
    private class SerialTerminalHandle(
        val sendInput: (ByteArray) -> Unit,
        val close: () -> Unit,
        val resize: ((Int, Int) -> Unit)? = null,
    )

    private class SerialTabSession(
        val sessionId: String,
        val profileId: String,
        val label: String,
    )

    private class SerialTabSource(
        val transportType: String,
        val activeIds: Set<String>,
        val sessionOf: (String) -> SerialTabSession?,
        val isReady: (String) -> Boolean,
        val create: (String, (ByteArray, Int, Int) -> Unit) -> SerialTerminalHandle?,
        /**
         * True when a session already exists and [create] will re-wire it
         * instead of starting a new one. Telnet needs this: after the ViewModel
         * is cleared the session survives the detach (#272), so a recreated
         * ViewModel must reattach rather than skip the tab because
         * [isReady] is false. Defaults to false, which keeps the serial
         * transports on the ready-only path.
         */
        val reattachable: (String) -> Boolean = { false },
    )

    private class RoamingTerminalHandle(
        val sendInput: (ByteArray) -> Unit,
        val resize: (Int, Int) -> Unit,
        val start: () -> Unit,
        val close: () -> Unit,
        val stallSeconds: StateFlow<Int?>,
    )

    private class RoamingTabSession(
        val sessionId: String,
        val profileId: String,
        val label: String,
        val initialCommand: String?,
    )

    private class RoamingShellTabSource(
        val transportType: String,
        val activeIds: Set<String>,
        val sessionOf: (String) -> RoamingTabSession?,
        val isReady: (String) -> Boolean,
        val create: (String, (ByteArray, Int, Int) -> Unit) -> RoamingTerminalHandle?,
    )

    private fun buildSerialTabs(
        source: SerialTabSource,
        currentTabs: MutableList<TerminalTab>,
        trackedSessionIds: MutableSet<String>,
        profilesById: Map<String, ConnectionProfile?>,
    ) {
        for (sessionId in source.activeIds) {
            if (sessionId in trackedSessionIds) continue
            if (!source.isReady(sessionId) && !source.reattachable(sessionId)) continue

            val session = source.sessionOf(sessionId) ?: continue
            val profile = profilesById[session.profileId]
            val tabLabel = generateTabLabel(session.label, session.profileId, currentTabs)

            lateinit var emulator: TerminalEmulator
            val writeBuffer = registerWriteBuffer(sessionId, EmulatorWriteBuffer({ emulator }, createRecorderIfEnabled(sessionId)))
            val mouseTracker = MouseModeTracker()
            val oscHandler = OscHandler()
            val cwdFlow = MutableStateFlow<String?>(null)
            val hyperlinkFlow = MutableStateFlow<String?>(null)
            oscHandler.onCwdChanged = { cwdFlow.value = it }
            oscHandler.onHyperlink = { uri -> hyperlinkFlow.value = uri }
            val feedOutput: (ByteArray, Int, Int) -> Unit = { data, offset, length ->
                synchronized(oscHandler) {
                    oscHandler.process(data, offset, length)
                    mouseTracker.process(oscHandler.outputBuf, 0, oscHandler.outputLen)
                    val len = oscHandler.outputLen
                    if (len > 0) {
                        writeBuffer.append(oscHandler.outputBuf, 0, len)
                    }
                }
            }
            val handle = source.create(sessionId) { data, offset, length ->
                feedOutput(data, offset, length)
            } ?: continue

            val coalescer = InputCoalescer { data -> handle.sendInput(data) }
            val scheme = effectiveColorScheme(profile)
            val initialScheme = initialEmulatorScheme(scheme)
            emulator = TerminalEmulatorFactory.create(
                autoDetectUrls = true,
                initialRows = 24,
                initialCols = 80,
                defaultForeground = Color(initialScheme.foreground),
                defaultBackground = Color(initialScheme.background),
                enableAltScreen = profile?.disableAltScreen != true,
                onKeyboardInput = { data -> coalescer.send(applyModifiers(data)) },
                // Telnet has a window-size channel (NAWS); the serial
                // transports behind the same loop have none, so their handle
                // carries null and this stays a no-op for them.
                onResize = { dims -> handle.resize?.invoke(dims.columns, dims.rows) },
                maxScrollbackLines = terminalScrollbackRows.value,
                inlineImages = inlineImagesPolicy(terminalInlineImages.value, inlineImageConsent.state(sessionId)),
                ambiwidthMode = currentTermlibAmbiwidthMode(),
                onBell = bellCallback(tabLabel),
            )

            currentTabs.add(
                TerminalTab(
                    sessionId = session.sessionId,
                    profileId = session.profileId,
                    colorTag = profile?.colorTag ?: 0,
                    label = tabLabel,
                    hostLabel = session.label,
                    transportType = source.transportType,
                    emulator = emulator,
                    mouseMode = mouseTracker.mouseMode,
                    activeMouseMode = mouseTracker.activeMouseMode,
                    bracketPasteMode = mouseTracker.bracketPasteMode,
                    altScreen = mouseTracker.altScreen,
                    cursorKeyAppMode = mouseTracker.cursorKeyAppMode,
                    oscHandler = oscHandler,
                    feedOutput = feedOutput,
                    cwd = cwdFlow,
                    hyperlinkUri = hyperlinkFlow,
                    isReconnecting = MutableStateFlow(false),
                    stallSeconds = NEVER_STALLS,
                    sendInput = { data -> handle.sendInput(data) },
                    resize = { cols, rows -> handle.resize?.invoke(cols, rows) },
                    close = { handle.close() },
                    colorScheme = scheme,
                    backgroundOpacity = effectiveOpacity(profile),
                )
            )
            trackedSessionIds.add(session.sessionId)
        }
    }

    private fun buildRoamingShellTabs(
        source: RoamingShellTabSource,
        currentTabs: MutableList<TerminalTab>,
        trackedSessionIds: MutableSet<String>,
        profilesById: Map<String, ConnectionProfile?>,
    ) {
        for (sessionId in source.activeIds) {
            if (sessionId in trackedSessionIds) continue
            if (!source.isReady(sessionId)) continue

            val session = source.sessionOf(sessionId) ?: continue
            val profile = profilesById[session.profileId]
            val tabLabel = generateTabLabel(session.label, session.profileId, currentTabs, sessionName = profile?.lastSessionName)

            lateinit var emulator: TerminalEmulator
            val writeBuffer = registerWriteBuffer(sessionId, EmulatorWriteBuffer({ emulator }, createRecorderIfEnabled(sessionId)))
            val mouseTracker = MouseModeTracker()
            val sudoDetector = SudoPromptDetector()
            val oscHandler = OscHandler()
            val cwdFlow = MutableStateFlow<String?>(null)
            val hyperlinkFlow = MutableStateFlow<String?>(null)
            oscHandler.onCwdChanged = { cwdFlow.value = it }
            oscHandler.onHyperlink = { uri -> hyperlinkFlow.value = uri }
            val feedOutput: (ByteArray, Int, Int) -> Unit = { data, offset, length ->
                synchronized(oscHandler) {
                    oscHandler.process(data, offset, length)
                    mouseTracker.process(oscHandler.outputBuf, 0, oscHandler.outputLen)
                    sudoDetector.process(oscHandler.outputBuf, 0, oscHandler.outputLen)
                    val len = oscHandler.outputLen
                    if (len > 0) {
                        writeBuffer.append(oscHandler.outputBuf, 0, len)
                    }
                }
            }

            // Defer initial command until shell prompt detected
            val initialCmd = session.initialCommand
            val pendingSent = java.util.concurrent.atomic.AtomicBoolean(false)
            val handleRef = arrayOfNulls<RoamingTerminalHandle>(1)

            val handle = source.create(sessionId) { data, offset, length ->
                feedOutput(data, offset, length)
                if (initialCmd != null && !pendingSent.get()) {
                    val raw = String(data, offset, length)
                    val stripped = raw.replace(Regex("\u001b(?:\\[[^a-zA-Z]*[a-zA-Z]|][^\u0007]*\u0007)"), "").trimEnd()
                    if (stripped.isNotEmpty()) {
                        val last = stripped.last()
                        if (last == '$' || last == '#' || last == '%' || last == '>') {
                            if (pendingSent.compareAndSet(false, true)) {
                                // A full-screen program is already up, so the login
                                // shell went straight into one and this is not a
                                // prompt: typing the start command would put it into
                                // whatever has focus in there. Same guard as the SSH
                                // path (TerminalSession.sendNextPendingCommand).
                                if (mouseTracker.altScreen.value) {
                                    Log.d(TAG, "${source.transportType}: full-screen program already running, not sending session manager command")
                                } else {
                                    Log.d(TAG, "${source.transportType}: shell prompt detected ('$last'), sending session manager command")
                                    handleRef[0]?.sendInput((initialCmd + "\n").toByteArray())
                                }
                            }
                        }
                    }
                }
            } ?: continue
            handleRef[0] = handle

            val coalescer = InputCoalescer { data ->
                sudoDetector.clear()
                handle.sendInput(data)
            }
            val scheme = effectiveColorScheme(profile)
            val initialScheme = initialEmulatorScheme(scheme)
            emulator = TerminalEmulatorFactory.create(
                autoDetectUrls = true,
                initialRows = 24,
                initialCols = 80,
                defaultForeground = Color(initialScheme.foreground),
                defaultBackground = Color(initialScheme.background),
                enableAltScreen = profile?.disableAltScreen != true && profile?.sessionManager != "screen",
                onKeyboardInput = { data -> coalescer.send(applyModifiers(data)) },
                onResize = { dims ->
                    Log.d(TAG, "${source.transportType} onResize: ${dims.columns}x${dims.rows}")
                    handle.resize(dims.columns, dims.rows)
                },
                maxScrollbackLines = terminalScrollbackRows.value,
                inlineImages = inlineImagesPolicy(terminalInlineImages.value, inlineImageConsent.state(sessionId)),
                ambiwidthMode = currentTermlibAmbiwidthMode(),
                onBell = bellCallback(tabLabel),
            )

            handle.start()

            currentTabs.add(
                TerminalTab(
                    sessionId = session.sessionId,
                    profileId = session.profileId,
                    colorTag = profile?.colorTag ?: 0,
                    label = tabLabel,
                    hostLabel = session.label,
                    transportType = source.transportType,
                    emulator = emulator,
                    mouseMode = mouseTracker.mouseMode,
                    activeMouseMode = mouseTracker.activeMouseMode,
                    bracketPasteMode = mouseTracker.bracketPasteMode,
                    altScreen = mouseTracker.altScreen,
                    cursorKeyAppMode = mouseTracker.cursorKeyAppMode,
                    oscHandler = oscHandler,
                    feedOutput = feedOutput,
                    cwd = cwdFlow,
                    hyperlinkUri = hyperlinkFlow,
                    isReconnecting = MutableStateFlow(false),
                    stallSeconds = handle.stallSeconds,
                    sendInput = { data ->
                        sudoDetector.clear()
                        handle.sendInput(data)
                    },
                    resize = { cols, rows -> handle.resize(cols, rows) },
                    close = { handle.close() },
                    colorScheme = scheme,
                    backgroundOpacity = effectiveOpacity(profile),
                    sudoPrompt = sudoDetector.activePrompt,
                    dismissSudoPrompt = { sudoDetector.clear() },
                )
            )
            trackedSessionIds.add(session.sessionId)
        }
    }

    private fun buildPtyTabSources(
        localStates: Map<String, sh.haven.core.local.LocalSessionManager.SessionState>,
        guestStates: Map<String, sh.haven.core.local.uml.UmlGuestManager.SessionState>,
        activeLocalIds: Set<String>,
        activeGuestIds: Set<String>,
    ): List<PtyTabSource> = listOf(
        PtyTabSource(
            transportType = "LOCAL",
            activeIds = activeLocalIds,
            sessionOf = { id -> localStates[id]?.let { PtyTabSession(it.sessionId, it.profileId, it.label) } },
            getActive = { localSessionManager.getActiveSession(it) },
            isReady = { localSessionManager.isReadyForTerminal(it) },
            create = { id, onData, plain ->
                localSessionManager.createTerminalSession(id, onData, plain = plain)
            },
            reattach = { id, onData -> localSessionManager.reattachTerminalSession(id, onData) },
            snapshot = { localSessionManager.snapshotScrollback(it) },
        ),
        PtyTabSource(
            transportType = "GUEST",
            activeIds = activeGuestIds,
            sessionOf = { id -> guestStates[id]?.let { PtyTabSession(it.sessionId, it.profileId, it.label) } },
            getActive = { umlGuestManager.getActiveSession(it) },
            isReady = { umlGuestManager.isReadyForTerminal(it) },
            create = { id, onData, _ -> umlGuestManager.createTerminalSession(id, onData) },
            reattach = { id, onData -> umlGuestManager.reattachTerminalSession(id, onData) },
            snapshot = { umlGuestManager.snapshotScrollback(it) },
        ),
    )

    /**
     * The shared tab builder for the two PTY-backed transports (LOCAL and GUEST).
     * One loop, three attach branches (agent adoption, UI reattach, fresh),
     * driven entirely by the [PtyTabSource] adapter.
     */
    private fun buildPtyTabs(
        source: PtyTabSource,
        currentTabs: MutableList<TerminalTab>,
        trackedSessionIds: MutableSet<String>,
        profilesById: Map<String, ConnectionProfile?>,
    ) {
        for (sessionId in source.activeIds) {
            if (sessionId in trackedSessionIds) continue
            // Adoption path: the MCP agent's `open_local_shell` may already
            // have started a headless LocalSession and registered its
            // TerminalEmulator with [terminalSessionRegistry]. In that case
            // [isReadyForTerminal] is false (a PTY is attached) and we
            // can't legally re-create the session. Reuse the existing
            // emulator + LocalSession so the UI tab presents the same byte
            // stream the agent sees, and so this tab's HavenTerminal mounts
            // the SelectionController / ScrollController the agent transport
            // needs for `start_selection` / `drag_selection_to` to operate.
            //
            // OSC 7 / OSC 8 tracking is not retroactively wired — the
            // LocalSession's onDataReceived callback was set when the agent
            // started it headlessly and can't be teed into additional
            // handlers here. Mouse / bracketed-paste modes ARE live: the
            // agent's own MouseModeTracker sits on the PTY tee (#336) and
            // its flows are reused below. libvterm's native OSC 133 dispatch
            // still works because that runs inside the adopted emulator.
            val existingHeadless = source.getActive(sessionId)
            val agentRegistryEntry = if (existingHeadless != null) terminalSessionRegistry.get(sessionId) else null
            if (existingHeadless != null && agentRegistryEntry != null) {
                val session = source.sessionOf(sessionId) ?: continue
                val tabLabel = generateTabLabel(session.label, session.profileId, currentTabs)
                val localProfile = profilesById[session.profileId]
                val localScheme = effectiveColorScheme(localProfile)
                // The adopted headless session's real onDataReceived belongs
                // to the agent transport and can't be teed here, so OSC /
                // mouse tracking aren't wired to the live stream. These
                // handlers exist only so the agent's feed_terminal_output
                // test tool still has a working pipeline on this tab.
                val adoptedOscHandler = OscHandler()
                val adoptedWriteBuffer = registerWriteBuffer(sessionId, EmulatorWriteBuffer({ agentRegistryEntry.emulator }))
                val adoptedFeedOutput: (ByteArray, Int, Int) -> Unit = { data, offset, length ->
                    synchronized(adoptedOscHandler) {
                        adoptedOscHandler.process(data, offset, length)
                        val len = adoptedOscHandler.outputLen
                        if (len > 0) {
                            adoptedWriteBuffer.append(adoptedOscHandler.outputBuf, 0, len)
                        }
                    }
                }
                currentTabs.add(
                    TerminalTab(
                        sessionId = session.sessionId,
                        profileId = session.profileId,
                        colorTag = localProfile?.colorTag ?: 0,
                        label = tabLabel,
                        transportType = source.transportType,
                        emulator = agentRegistryEntry.emulator,
                        // The agent's headless shell runs its own MouseModeTracker
                        // on the PTY tee (#336) — reuse those flows so the tab's
                        // paste-wrapping / mouse routing track the live stream.
                        // Dead stubs only when the entry predates mode tracking.
                        mouseMode = agentRegistryEntry.mouseMode ?: MutableStateFlow(false),
                        activeMouseMode = agentRegistryEntry.activeMouseMode ?: MutableStateFlow<Int?>(null),
                        bracketPasteMode = agentRegistryEntry.bracketPasteMode ?: MutableStateFlow(false),
                        altScreen = agentRegistryEntry.altScreen ?: MutableStateFlow(false),
                        cursorKeyAppMode = agentRegistryEntry.cursorKeyAppMode ?: MutableStateFlow(false),
                        oscHandler = adoptedOscHandler,
                        feedOutput = adoptedFeedOutput,
                        cwd = MutableStateFlow(null),
                        hyperlinkUri = MutableStateFlow(null),
                        isReconnecting = MutableStateFlow(false),
                        stallSeconds = NEVER_STALLS,
                        sendInput = { data -> existingHeadless.sendInput(data) },
                        resize = { cols, rows -> existingHeadless.resize(cols, rows) },
                        close = { existingHeadless.close() },
                        colorScheme = localScheme,
                        backgroundOpacity = effectiveOpacity(localProfile),
                    )
                )
                trackedSessionIds.add(sessionId)
                continue
            }

            // UI reattach: the proot PTY survived a ViewModel teardown (Activity
            // destroyed while the process stayed alive). The shell is still
            // running but its old emulator died with the previous ViewModel.
            // Build a fresh emulator, replay the buffered output so the screen +
            // scrollback are restored, and rewire the live stream to it — instead
            // of killing the shell and starting a blank one (#272). Detected by a
            // live LocalSession with no agent-registry entry (handled above) and
            // isReadyForTerminal == false (a PTY is still attached).
            if (source.getActive(sessionId) != null &&
                !source.isReady(sessionId)
            ) {
                val session = source.sessionOf(sessionId) ?: continue
                val tabLabel = generateTabLabel(session.label, session.profileId, currentTabs)

                lateinit var reEmulator: TerminalEmulator
                val reWriteBuffer = registerWriteBuffer(sessionId, EmulatorWriteBuffer({ reEmulator }, createRecorderIfEnabled(sessionId)))
                val reMouseTracker = MouseModeTracker()
                val reSudoDetector = SudoPromptDetector()
                val reOscHandler = OscHandler()
                val reCwdFlow = MutableStateFlow<String?>(null)
                val reHyperlinkFlow = MutableStateFlow<String?>(null)
                reOscHandler.onCwdChanged = { reCwdFlow.value = it }
                reOscHandler.onHyperlink = { uri -> reHyperlinkFlow.value = uri }
                val reFeedOutput: (ByteArray, Int, Int) -> Unit = { data, offset, length ->
                    synchronized(reOscHandler) {
                        reOscHandler.process(data, offset, length)
                        reMouseTracker.process(reOscHandler.outputBuf, 0, reOscHandler.outputLen)
                        reSudoDetector.process(reOscHandler.outputBuf, 0, reOscHandler.outputLen)
                        val len = reOscHandler.outputLen
                        if (len > 0) reWriteBuffer.append(reOscHandler.outputBuf, 0, len)
                    }
                }
                val localProfile = profilesById[session.profileId]
                val localScheme = effectiveColorScheme(localProfile)
                val reInitialScheme = initialEmulatorScheme(localScheme)
                val reCoalescer = InputCoalescer { data ->
                    reSudoDetector.clear()
                    source.getActive(sessionId)?.sendInput(data)
                }
                reEmulator = TerminalEmulatorFactory.create(
                    autoDetectUrls = true,
                    initialRows = 24,
                    initialCols = 80,
                    defaultForeground = Color(reInitialScheme.foreground),
                    defaultBackground = Color(reInitialScheme.background),
                    enableAltScreen = localProfile?.disableAltScreen != true && localProfile?.sessionManager != "screen",
                    onKeyboardInput = { data -> reCoalescer.send(applyModifiers(data)) },
                    onResize = { dims ->
                        source.getActive(sessionId)?.resize(dims.columns, dims.rows)
                    },
                    maxScrollbackLines = terminalScrollbackRows.value,
                inlineImages = inlineImagesPolicy(terminalInlineImages.value, inlineImageConsent.state(sessionId)),
                ambiwidthMode = currentTermlibAmbiwidthMode(),
                onBell = bellCallback(tabLabel),
                xtversion = XtversionIdentity.of(appContext),
                )
                // The guest console runs opencode, whose Ink renderer diffs
                // line-by-line against its own model; a backfilling grow
                // reflows content under it and every skipped line strands
                // popped scrollback (see GrowBackfillDiffRenderTest). Anchor
                // grows at the top instead — the app's WINCH repaint fills
                // the new rows.
                if (source.transportType == "GUEST") {
                    reEmulator.backfillScrollbackOnGrow = false
                }
                // Replay buffered output into the fresh emulator BEFORE wiring the
                // live stream, so the restore and new output don't interleave.
                source.snapshot(sessionId)?.let { buffered ->
                    reFeedOutput(buffered, 0, buffered.size)
                }
                val reattached = source.reattach(sessionId) { data, offset, length ->
                    reFeedOutput(data, offset, length)
                } ?: continue
                currentTabs.add(
                    TerminalTab(
                        sessionId = session.sessionId,
                        profileId = session.profileId,
                        colorTag = localProfile?.colorTag ?: 0,
                        label = tabLabel,
                        transportType = source.transportType,
                        emulator = reEmulator,
                        mouseMode = reMouseTracker.mouseMode,
                        activeMouseMode = reMouseTracker.activeMouseMode,
                        bracketPasteMode = reMouseTracker.bracketPasteMode,
                        altScreen = reMouseTracker.altScreen,
                        cursorKeyAppMode = reMouseTracker.cursorKeyAppMode,
                        oscHandler = reOscHandler,
                        feedOutput = reFeedOutput,
                        cwd = reCwdFlow,
                        hyperlinkUri = reHyperlinkFlow,
                        isReconnecting = MutableStateFlow(false),
                        stallSeconds = NEVER_STALLS,
                        sendInput = { data ->
                            reSudoDetector.clear()
                            reattached.sendInput(data)
                        },
                        resize = { cols, rows -> reattached.resize(cols, rows) },
                        close = { reattached.close() },
                        colorScheme = localScheme,
                        backgroundOpacity = effectiveOpacity(localProfile),
                        sudoPrompt = reSudoDetector.activePrompt,
                        dismissSudoPrompt = { reSudoDetector.clear() },
                    )
                )
                Log.d(TAG, "Reattached to existing local session $sessionId")
                trackedSessionIds.add(session.sessionId)
                continue
            }

            if (!source.isReady(sessionId)) continue

            val session = source.sessionOf(sessionId) ?: continue
            val tabLabel = generateTabLabel(session.label, session.profileId, currentTabs)

            lateinit var emulator: TerminalEmulator
            val localWriteBuffer = registerWriteBuffer(sessionId, EmulatorWriteBuffer({ emulator }, createRecorderIfEnabled(sessionId)))
            val localMouseTracker = MouseModeTracker()
            val localSudoDetector = SudoPromptDetector()
            val localOscHandler = OscHandler()
            val localCwdFlow = MutableStateFlow<String?>(null)
            val localHyperlinkFlow = MutableStateFlow<String?>(null)
            localOscHandler.onCwdChanged = { localCwdFlow.value = it }
            localOscHandler.onHyperlink = { uri -> localHyperlinkFlow.value = uri }
            val localFeedOutput: (ByteArray, Int, Int) -> Unit = { data, offset, length ->
                synchronized(localOscHandler) {
                    localOscHandler.process(data, offset, length)
                    localMouseTracker.process(localOscHandler.outputBuf, 0, localOscHandler.outputLen)
                    localSudoDetector.process(localOscHandler.outputBuf, 0, localOscHandler.outputLen)
                    val len = localOscHandler.outputLen
                    if (len > 0) {
                        localWriteBuffer.append(localOscHandler.outputBuf, 0, len)
                    }
                }
            }
            val localSession = source.create(
                sessionId,
                { data, offset, length -> localFeedOutput(data, offset, length) },
                plainSessionIds.remove(sessionId),
            ) ?: continue

            val localCoalescer = InputCoalescer { data ->
                localSudoDetector.clear()
                localSession.sendInput(data)
            }
            val localProfile = profilesById[session.profileId]
            val localScheme = effectiveColorScheme(localProfile)
            val localInitialScheme = initialEmulatorScheme(localScheme)
            emulator = TerminalEmulatorFactory.create(
                autoDetectUrls = true,
                initialRows = 24,
                initialCols = 80,
                defaultForeground = Color(localInitialScheme.foreground),
                defaultBackground = Color(localInitialScheme.background),
                enableAltScreen = localProfile?.disableAltScreen != true && localProfile?.sessionManager != "screen",
                onKeyboardInput = { data -> localCoalescer.send(applyModifiers(data)) },
                onResize = { dims ->
                    Log.d(TAG, "LOCAL onResize: ${dims.columns}x${dims.rows}")
                    localSession.resize(dims.columns, dims.rows)
                },
                maxScrollbackLines = terminalScrollbackRows.value,
                inlineImages = inlineImagesPolicy(terminalInlineImages.value, inlineImageConsent.state(sessionId)),
                ambiwidthMode = currentTermlibAmbiwidthMode(),
                onBell = bellCallback(tabLabel),
            )
            // Guest console: disable grow backfill — Ink's line-diff repaint
            // strands popped scrollback in skipped rows (GrowBackfillDiffRenderTest).
            if (source.transportType == "GUEST") {
                emulator.backfillScrollbackOnGrow = false
            }

            localSession.start()

            currentTabs.add(
                TerminalTab(
                    sessionId = session.sessionId,
                    profileId = session.profileId,
                    colorTag = localProfile?.colorTag ?: 0,
                    label = tabLabel,
                    transportType = source.transportType,
                    emulator = emulator,
                    mouseMode = localMouseTracker.mouseMode,
                    activeMouseMode = localMouseTracker.activeMouseMode,
                    bracketPasteMode = localMouseTracker.bracketPasteMode,
                    altScreen = localMouseTracker.altScreen,
                    cursorKeyAppMode = localMouseTracker.cursorKeyAppMode,
                    oscHandler = localOscHandler,
                    feedOutput = localFeedOutput,
                    cwd = localCwdFlow,
                    hyperlinkUri = localHyperlinkFlow,
                    isReconnecting = MutableStateFlow(false),
                    stallSeconds = NEVER_STALLS,
                    sendInput = { data ->
                        localSudoDetector.clear()
                        localSession.sendInput(data)
                    },
                    resize = { cols, rows -> localSession.resize(cols, rows) },
                    close = { localSession.close() },
                    colorScheme = localScheme,
                    backgroundOpacity = effectiveOpacity(localProfile),
                    sudoPrompt = localSudoDetector.activePrompt,
                    dismissSudoPrompt = { localSudoDetector.clear() },
                )
            )
            trackedSessionIds.add(session.sessionId)
        }
    }

    /**
     * Sync tabs with session manager state.
     * Creates emulator + terminal session for new CONNECTED sessions.
     */
    suspend fun syncSessions() = syncMutex.withLock { reconcileSessions() }

    private suspend fun reconcileSessions() {
        val sshSessions = sessionManager.sessions.value
        val rnsSessions = reticulumSessionManager.sessions.value
        val moshSessions = moshSessionManager.sessions.value
        val etSessions = etSessionManager.sessions.value
        val btSerialSessions = btSerialSessionManager.sessions.value
        val bleSerialSessions = bleSerialSessionManager.sessions.value
        val usbSerialSessions = usbSerialSessionManager.sessions.value
        val telnetSessions = telnetSessionManager.sessions.value
        val localSessions = localSessionManager.sessions.value
        val guestSessions = umlGuestManager.sessions.value

        // Resolve the display config (color scheme, alt-screen, color tag) for
        // every active session's profile in one off-main batch. The per-branch
        // tab setup below reads from this map instead of a per-session blocking
        // Room+Keystore lookup — syncSessions runs on the main thread from the
        // session collectors, where runBlocking was an ANR source. (#208 #14)
        val profilesById = withContext(Dispatchers.IO) {
            buildSet {
                sshSessions.values.forEach { add(it.profileId) }
                rnsSessions.values.forEach { add(it.profileId) }
                moshSessions.values.forEach { add(it.profileId) }
                etSessions.values.forEach { add(it.profileId) }
                btSerialSessions.values.forEach { add(it.profileId) }
                bleSerialSessions.values.forEach { add(it.profileId) }
                usbSerialSessions.values.forEach { add(it.profileId) }
                telnetSessions.values.forEach { add(it.profileId) }
                localSessions.values.forEach { add(it.profileId) }
                guestSessions.values.forEach { add(it.profileId) }
            }.associateWith { connectionRepository.getById(it) }
        }

        // Find SSH sessions that are connected or reconnecting
        val activeSshIds = sshSessions.values
            .filter {
                it.status == SessionState.Status.CONNECTED ||
                    it.status == SessionState.Status.RECONNECTING
            }
            .map { it.sessionId }
            .toSet()

        // Find Reticulum sessions that are connected
        val activeRnsIds = rnsSessions.values
            .filter {
                it.status == ReticulumSessionManager.SessionState.Status.CONNECTED
            }
            .map { it.sessionId }
            .toSet()

        // Find Mosh sessions that are connected
        val activeMoshIds = moshSessions.values
            .filter {
                it.status == MoshSessionManager.SessionState.Status.CONNECTED
            }
            .map { it.sessionId }
            .toSet()

        // Find ET sessions that are connected
        val activeEtIds = etSessions.values
            .filter {
                it.status == EtSessionManager.SessionState.Status.CONNECTED
            }
            .map { it.sessionId }
            .toSet()

        // Find Bluetooth-serial sessions that are connected
        val activeBtIds = btSerialSessions.values
            .filter {
                it.status == sh.haven.core.btserial.BtSerialSessionManager.SessionState.Status.CONNECTED
            }
            .map { it.sessionId }
            .toSet()

        val activeBleIds = bleSerialSessions.values
            .filter {
                it.status == sh.haven.core.bleserial.BleSerialSessionManager.SessionState.Status.CONNECTED
            }
            .map { it.sessionId }
            .toSet()

        // Find USB-serial sessions that are connected
        val activeUsbIds = usbSerialSessions.values
            .filter {
                it.status == sh.haven.core.usbserial.UsbSerialSessionManager.SessionState.Status.CONNECTED
            }
            .map { it.sessionId }
            .toSet()

        // Find telnet sessions that are connected
        val activeTelnetIds = telnetSessions.values
            .filter {
                it.status == sh.haven.core.telnet.TelnetSessionManager.SessionState.Status.CONNECTED
            }
            .map { it.sessionId }
            .toSet()

        // Find Local sessions that are connected
        val activeLocalIds = localSessions.values
            .filter {
                it.status == sh.haven.core.local.LocalSessionManager.SessionState.Status.CONNECTED
            }
            .map { it.sessionId }
            .toSet()

        // Find UML guest sessions that are connected (excluding internal
        // headless desktop/cage boots driven by UmlDesktopManager, which pass
        // `haven.desktop=1` and have no ConnectionProfile row).
        val activeGuestIds = guestSessions.values
            .filter {
                it.status == sh.haven.core.local.uml.UmlGuestManager.SessionState.Status.CONNECTED &&
                    sh.haven.core.local.uml.UmlDesktopManager.DESKTOP_KERNEL_ARG !in it.extraKernelArgs
            }
            .map { it.sessionId }
            .toSet()

        val allActiveIds = activeSshIds + activeRnsIds + activeMoshIds + activeEtIds + activeBtIds + activeBleIds + activeUsbIds + activeTelnetIds + activeLocalIds + activeGuestIds

        val currentTabs = _tabs.value.toMutableList()

        // Remove tabs for disconnected sessions
        val removed = currentTabs.removeAll { tab ->
            when (tab.transportType) {
                "SSH" -> tab.sessionId !in activeSshIds ||
                    sshSessions[tab.sessionId]?.terminalSession == null
                "RETICULUM" -> tab.sessionId !in activeRnsIds ||
                    rnsSessions[tab.sessionId]?.reticulumSession == null
                "MOSH" -> tab.sessionId !in activeMoshIds ||
                    moshSessions[tab.sessionId]?.moshSession == null
                "ET" -> tab.sessionId !in activeEtIds ||
                    etSessions[tab.sessionId]?.etSession == null
                "LOCAL" -> tab.sessionId !in activeLocalIds ||
                    localSessions[tab.sessionId]?.localSession == null
                "GUEST" -> tab.sessionId !in activeGuestIds ||
                    guestSessions[tab.sessionId]?.localSession == null
                "BTSERIAL" -> tab.sessionId !in activeBtIds ||
                    btSerialSessions[tab.sessionId]?.session == null
                "BLESERIAL" -> tab.sessionId !in activeBleIds ||
                    bleSerialSessions[tab.sessionId]?.session == null
                "USBSERIAL" -> tab.sessionId !in activeUsbIds ||
                    usbSerialSessions[tab.sessionId]?.session == null
                "TELNET" -> tab.sessionId !in activeTelnetIds ||
                    telnetSessions[tab.sessionId]?.session == null
                else -> true
            }
        }
        if (removed) {
            for (gone in _tabs.value.map { it.sessionId }.toSet() - currentTabs.map { it.sessionId }.toSet()) {
                inlineImageConsent.drop(gone)
            }
            trackedSessionIds.retainAll(currentTabs.map { it.sessionId }.toSet())
        }

        // Adopt SSH emulators created at connect time by SshTerminalEmulatorOwner
        // (#290 issue #2). The emulator already exists and has been parsing output
        // — answering tmux's attach-time probes — since connect; here we wire it to
        // a tab and route user input/resize through the ViewModel. After Activity
        // recreation this re-adopts the SAME live emulator, so the screen comes back
        // intact with no scrollback replay (the old #272-SSH replay path is gone).
        for (sessionId in activeSshIds) {
            if (sessionId in trackedSessionIds) continue
            val session = sshSessions[sessionId] ?: continue
            if (session.tunnelOpened && session.shellChannel == null && session.terminalSession == null) continue
            val b = sshEmulatorOwner.bundleFor(sessionId) ?: continue
            if (b.closed) continue
            val tabLabel = generateTabLabel(session.label, session.profileId, currentTabs, sessionName = session.chosenSessionName)
            val sshProfile = profilesById[session.profileId]

            // User input goes through keyboard-modifier state + the IME-dedupe
            // coalescer; the owner's default sink (probe responses → session) is
            // swapped to this while the tab is mounted.
            val coalescer = InputCoalescer { data ->
                b.sudoDetector.clear()
                b.session?.sendToSsh(data)
            }
            sshEmulatorOwner.setInputSink(sessionId) { data -> coalescer.send(applyModifiers(data)) }
            sshEmulatorOwner.setResizeSink(sessionId) { dims ->
                b.session?.resize(dims.columns, dims.rows)
            }

            val reconnectingFlow = sessionManager.sessions
                .map { it[sessionId]?.status == SessionState.Status.RECONNECTING }
                .stateIn(viewModelScope, SharingStarted.Eagerly, false)

            currentTabs.add(
                TerminalTab(
                    sessionId = sessionId,
                    profileId = session.profileId,
                    colorTag = sshProfile?.colorTag ?: 0,
                    label = tabLabel,
                    hostLabel = session.label,
                    transportType = "SSH",
                    emulator = b.emulator,
                    mouseMode = b.mouseTracker.mouseMode,
                    activeMouseMode = b.mouseTracker.activeMouseMode,
                    bracketPasteMode = b.mouseTracker.bracketPasteMode,
                    altScreen = b.mouseTracker.altScreen,
                    cursorKeyAppMode = b.mouseTracker.cursorKeyAppMode,
                    oscHandler = b.oscHandler,
                    feedOutput = b.feedOutput,
                    cwd = b.cwdFlow,
                    hyperlinkUri = b.hyperlinkFlow,
                    isReconnecting = reconnectingFlow,
                    stallSeconds = NEVER_STALLS,
                    sendInput = { data ->
                        b.sudoDetector.clear()
                        b.session?.sendToSsh(data)
                    },
                    resize = { cols, rows -> b.session?.resize(cols, rows) },
                    close = { b.session?.close() },
                    colorScheme = effectiveColorScheme(sshProfile),
                    backgroundOpacity = effectiveOpacity(sshProfile),
                    multiplexerName = session.chosenSessionName,
                    attachNotice = sessionManager.attachNoticeFlow(sessionId),
                    sudoPrompt = b.sudoDetector.activePrompt,
                    dismissSudoPrompt = { b.sudoDetector.clear() },
                )
            )
            trackedSessionIds.add(sessionId)
            if (session.sessionManager == SessionManager.TMUX && !session.chosenSessionName.isNullOrBlank()) {
                probeAndAdvertiseSharedTmuxPeer(sessionId, session.profileId, session.chosenSessionName!!)
            }
        }

        // Create tabs for new Reticulum sessions
        for (sessionId in activeRnsIds) {
            if (sessionId in trackedSessionIds) {
                if (currentTabs.none { it.sessionId == sessionId }) {
                    Log.w(TAG, "syncSessions RNS $sessionId: tracked but no tab — ghost session, will not re-create")
                }
                continue
            }
            if (!reticulumSessionManager.isReadyForTerminal(sessionId)) {
                Log.w(TAG, "syncSessions RNS $sessionId: CONNECTED but not ready for terminal")
                continue
            }

            val session = rnsSessions[sessionId] ?: continue
            val tabLabel = generateTabLabel(session.label, session.profileId, currentTabs)

            lateinit var emulator: TerminalEmulator
            val rnsWriteBuffer = registerWriteBuffer(sessionId, EmulatorWriteBuffer({ emulator }, createRecorderIfEnabled(sessionId)))
            val rnsMouseTracker = MouseModeTracker()
            val rnsSudoDetector = SudoPromptDetector()
            val rnsOscHandler = OscHandler()
            val rnsCwdFlow = MutableStateFlow<String?>(null)
            val rnsHyperlinkFlow = MutableStateFlow<String?>(null)
            rnsOscHandler.onCwdChanged = { rnsCwdFlow.value = it }
            rnsOscHandler.onHyperlink = { uri -> rnsHyperlinkFlow.value = uri }
            val rnsFeedOutput: (ByteArray, Int, Int) -> Unit = { data, offset, length ->
                synchronized(rnsOscHandler) {
                    rnsOscHandler.process(data, offset, length)
                    rnsMouseTracker.process(rnsOscHandler.outputBuf, 0, rnsOscHandler.outputLen)
                    rnsSudoDetector.process(rnsOscHandler.outputBuf, 0, rnsOscHandler.outputLen)
                    val len = rnsOscHandler.outputLen
                    if (len > 0) {
                        rnsWriteBuffer.append(rnsOscHandler.outputBuf, 0, len)
                    }
                }
            }
            val rnsSession = reticulumSessionManager.createTerminalSession(
                sessionId = sessionId,
                onDataReceived = { data, offset, length ->
                    rnsFeedOutput(data, offset, length)
                },
            ) ?: continue

            val rnsCoalescer = InputCoalescer { data ->
                rnsSudoDetector.clear()
                rnsSession.sendInput(data)
            }
            val rnsProfile = profilesById[session.profileId]
            val rnsScheme = effectiveColorScheme(rnsProfile)
            val rnsInitialScheme = initialEmulatorScheme(rnsScheme)
            emulator = TerminalEmulatorFactory.create(
                autoDetectUrls = true,
                initialRows = 24,
                initialCols = 80,
                defaultForeground = Color(rnsInitialScheme.foreground),
                defaultBackground = Color(rnsInitialScheme.background),
                enableAltScreen = rnsProfile?.disableAltScreen != true && rnsProfile?.sessionManager != "screen",
                onKeyboardInput = { data -> rnsCoalescer.send(applyModifiers(data)) },
                onResize = { dims ->
                    Log.d(TAG, "RNS onResize: ${dims.columns}x${dims.rows}")
                    rnsSession.resize(dims.columns, dims.rows)
                },
                maxScrollbackLines = terminalScrollbackRows.value,
                inlineImages = inlineImagesPolicy(terminalInlineImages.value, inlineImageConsent.state(sessionId)),
                ambiwidthMode = currentTermlibAmbiwidthMode(),
                onBell = bellCallback(tabLabel),
            )

            rnsSession.start()

            currentTabs.add(
                TerminalTab(
                    sessionId = session.sessionId,
                    profileId = session.profileId,
                    colorTag = rnsProfile?.colorTag ?: 0,
                    label = tabLabel,
                    hostLabel = session.label,
                    transportType = "RETICULUM",
                    emulator = emulator,
                    mouseMode = rnsMouseTracker.mouseMode,
                    activeMouseMode = rnsMouseTracker.activeMouseMode,
                    bracketPasteMode = rnsMouseTracker.bracketPasteMode,
                    altScreen = rnsMouseTracker.altScreen,
                    cursorKeyAppMode = rnsMouseTracker.cursorKeyAppMode,
                    oscHandler = rnsOscHandler,
                    feedOutput = rnsFeedOutput,
                    cwd = rnsCwdFlow,
                    hyperlinkUri = rnsHyperlinkFlow,
                    isReconnecting = MutableStateFlow(false),
                    stallSeconds = NEVER_STALLS,
                    sendInput = { data ->
                        rnsSudoDetector.clear()
                        rnsSession.sendInput(data)
                    },
                    resize = { cols, rows -> rnsSession.resize(cols, rows) },
                    close = { rnsSession.close() },
                    colorScheme = rnsScheme,
                    backgroundOpacity = effectiveOpacity(rnsProfile),
                    sudoPrompt = rnsSudoDetector.activePrompt,
                    dismissSudoPrompt = { rnsSudoDetector.clear() },
                )
            )
            trackedSessionIds.add(session.sessionId)
        }

        // Create tabs for raw serial transports (BT RFCOMM #406, BLE GATT UART,
        // USB serial #408). Raw serial links have no window-size channel, so
        // resize is a no-op handled once inside [buildSerialTabs].
        //
        // Telnet (#964) joins the same loop: like the serial transports it has
        // no local PTY — the server's telnetd owns it — so it needs the same
        // tab shape. It differs in two ways: it has a window-size channel
        // (NAWS), and its session survives a ViewModel teardown, so it is the
        // one entry that sets [SerialTabSource.reattachable].
        for (source in listOf(
            SerialTabSource(
                transportType = "BTSERIAL",
                activeIds = activeBtIds,
                sessionOf = { id -> btSerialSessions[id]?.let { SerialTabSession(it.sessionId, it.profileId, it.label) } },
                isReady = { btSerialSessionManager.isReadyForTerminal(it) },
                create = { id, onData ->
                    btSerialSessionManager.createTerminalSession(id, onData)?.let { s ->
                        SerialTerminalHandle(sendInput = s::sendInput, close = s::close)
                    }
                },
            ),
            SerialTabSource(
                transportType = "BLESERIAL",
                activeIds = activeBleIds,
                sessionOf = { id -> bleSerialSessions[id]?.let { SerialTabSession(it.sessionId, it.profileId, it.label) } },
                isReady = { bleSerialSessionManager.isReadyForTerminal(it) },
                create = { id, onData ->
                    bleSerialSessionManager.createTerminalSession(id, onData)?.let { s ->
                        SerialTerminalHandle(sendInput = s::sendInput, close = s::close)
                    }
                },
            ),
            SerialTabSource(
                transportType = "USBSERIAL",
                activeIds = activeUsbIds,
                sessionOf = { id -> usbSerialSessions[id]?.let { SerialTabSession(it.sessionId, it.profileId, it.label) } },
                isReady = { usbSerialSessionManager.isReadyForTerminal(it) },
                create = { id, onData ->
                    usbSerialSessionManager.createTerminalSession(id, onData)?.let { s ->
                        SerialTerminalHandle(sendInput = s::sendInput, close = s::close)
                    }
                },
            ),
            SerialTabSource(
                transportType = "TELNET",
                activeIds = activeTelnetIds,
                sessionOf = { id -> telnetSessions[id]?.let { SerialTabSession(it.sessionId, it.profileId, it.label) } },
                isReady = { telnetSessionManager.isReadyForTerminal(it) },
                reattachable = { id -> telnetSessionManager.getActiveSession(id) != null },
                create = { id, onData ->
                    telnetSessionManager.createTerminalSession(id, onData)?.let { s ->
                        SerialTerminalHandle(
                            sendInput = s::sendInput,
                            resize = { cols, rows -> telnetSessionManager.resizeSession(id, cols, rows) },
                            close = s::close,
                        )
                    }
                },
            ),
        )) {
            buildSerialTabs(source, currentTabs, trackedSessionIds, profilesById)
        }

        // Create tabs for roaming-shell transports (Mosh + Eternal Terminal).
        for (source in listOf(
            RoamingShellTabSource(
                transportType = "MOSH",
                activeIds = activeMoshIds,
                sessionOf = { id -> moshSessions[id]?.let { RoamingTabSession(it.sessionId, it.profileId, it.label, it.initialCommand) } },
                isReady = { moshSessionManager.isReadyForTerminal(it) },
                create = { id, onData ->
                    moshSessionManager.createTerminalSession(id, onData)?.let { s ->
                        RoamingTerminalHandle(
                            sendInput = s::sendInput,
                            resize = s::resize,
                            start = s::start,
                            close = s::close,
                            stallSeconds = s.stallSeconds,
                        )
                    }
                },
            ),
            RoamingShellTabSource(
                transportType = "ET",
                activeIds = activeEtIds,
                sessionOf = { id -> etSessions[id]?.let { RoamingTabSession(it.sessionId, it.profileId, it.label, it.initialCommand) } },
                isReady = { etSessionManager.isReadyForTerminal(it) },
                create = { id, onData ->
                    etSessionManager.createTerminalSession(id, onData)?.let { s ->
                        RoamingTerminalHandle(
                            sendInput = s::sendInput,
                            resize = s::resize,
                            start = s::start,
                            close = s::close,
                            stallSeconds = NEVER_STALLS,
                        )
                    }
                },
            ),
        )) {
            buildRoamingShellTabs(source, currentTabs, trackedSessionIds, profilesById)
        }

        // Create tabs for new Local + UML-guest sessions. Both transports run
        // a LocalSession-backed PTY (a real pty owned by PtyBridge), so one
        // loop serves both through a per-transport [PtyTabSource]; only the
        // manager behind the adapter and the tab's transportType differ.
        for (source in buildPtyTabSources(localSessions, guestSessions, activeLocalIds, activeGuestIds)) {
            buildPtyTabs(source, currentTabs, trackedSessionIds, profilesById)
        }

        // Refresh SSH tab labels when the underlying session's chosenSessionName changes
        // (e.g. after a remote rename). Only updates label-shaped tabs; leaves bespoke
        // labels alone. multiplexerName tracks the same value so the tab strip can tell
        // multiplexer-wrapped sessions from plain shells even when the name is absent.
        for (i in currentTabs.indices) {
            val tab = currentTabs[i]
            if (tab.transportType != "SSH") continue
            val name = sshSessions[tab.sessionId]?.chosenSessionName
            if (name == tab.multiplexerName) continue
            currentTabs[i] = if (!name.isNullOrBlank()) tab.copy(label = name, multiplexerName = name)
            else tab.copy(multiplexerName = null)
        }

        // Tabs that just disappeared: their session is gone, so nothing will
        // write to their emulator again and the native terminal can go now
        // rather than whenever the collector next runs (#509).
        //
        // SSH is excluded deliberately — its emulator outlives this ViewModel
        // in SshTerminalEmulatorOwner (#290), which closes it in dispose(). A
        // tab vanishing here does not mean that session is finished.
        val droppedTabs = _tabs.value.filter { old ->
            old.transportType != "SSH" && currentTabs.none { it.sessionId == old.sessionId }
        }

        // #728: the last tab emptied on its own (session exited / transport
        // dropped — explicit closes bounce at their own call sites, and this
        // path deliberately excludes them). Return to Connect only when the
        // dying tab had actually been up for a moment: a connect that fails
        // right away stays on Terminal so the error is visible, matching the
        // #208 flicker fix that removed the unconditional death-bounce. The
        // dying tab is the most recently opened of the ones being removed.
        val dyingTab = _tabs.value.maxByOrNull { it.openedAtMs }
        val bouncedOnNaturalEmpty = currentTabs.isEmpty() &&
            _tabs.value.isNotEmpty() &&
            dyingTab != null &&
            System.currentTimeMillis() - dyingTab.openedAtMs >= naturalEmptyBounceMinMs

        _tabs.value = currentTabs

        if (currentTabs.isEmpty()) resetModifiers()
        if (bouncedOnNaturalEmpty) _navigateToConnections.value = true

        droppedTabs.forEach { tab ->
            runCatching { tab.emulator.close() }
                .onFailure { Log.w(TAG, "Closing emulator for ${tab.sessionId} failed", it) }
        }

        // Mirror tab → registry so the MCP agent can find each tab's
        // emulator by sessionId. Selection / scroll controllers come in
        // separately from the Compose layer's onXxxControllerAvailable
        // callbacks (see TerminalScreen.kt).
        val liveIds = currentTabs.map { it.sessionId }.toSet()
        for (tab in currentTabs) {
            val existing = terminalSessionRegistry.get(tab.sessionId)
            when {
                existing == null -> {
                    terminalSessionRegistry.register(tab.sessionId, tab.emulator)
                    terminalSessionRegistry.setAgentHandles(
                        tab.sessionId,
                        tab.mouseMode,
                        tab.activeMouseMode,
                        tab.bracketPasteMode,
                        tab.altScreen,
                        tab.cursorKeyAppMode,
                        tab.oscHandler,
                        tab.feedOutput,
                    )
                }
                existing.emulator !== tab.emulator -> {
                    // The entry holds an emulator that is NOT the one this tab
                    // renders — open_local_shell claimed the registry while this
                    // tab was being built (fresh-app-start race, #378). The tab's
                    // emulator is on screen, resized, and fed by its own pipeline;
                    // repoint the agent handles at it so feed_terminal_output /
                    // read_terminal_snapshot see what the user sees. The agent
                    // tee deliberately stays armed: the retained agent shell
                    // keeps consuming PTY output behind the tab, so its
                    // emulator is current when this tab's ViewModel teardown
                    // hands the entry back to it (#555). The double-feed it
                    // costs is one bounded-emulator write per PTY chunk.
                    terminalSessionRegistry.adoptTabHandles(
                        tab.sessionId,
                        tab.emulator,
                        tab.mouseMode,
                        tab.activeMouseMode,
                        tab.bracketPasteMode,
                        tab.altScreen,
                        tab.cursorKeyAppMode,
                        tab.oscHandler,
                        tab.feedOutput,
                    )
                }
                existing.oscHandler == null -> {
                    // Agent-headless entry adopted by a UI tab sharing the SAME
                    // emulator: attach the tab's OSC handler but keep the entry's
                    // feedOutput and mode flows — the agent's MouseModeTracker
                    // sits on the PTY tee (#336) and its feed writes to the shared
                    // emulator; a tab stub would leave bracketPasteMode dead.
                    terminalSessionRegistry.setAgentHandles(
                        tab.sessionId,
                        existing.mouseMode ?: tab.mouseMode,
                        existing.activeMouseMode ?: tab.activeMouseMode,
                        existing.bracketPasteMode ?: tab.bracketPasteMode,
                        existing.altScreen ?: tab.altScreen,
                        existing.cursorKeyAppMode ?: tab.cursorKeyAppMode,
                        tab.oscHandler,
                        existing.feedOutput ?: tab.feedOutput,
                    )
                }
            }
        }
        // Unregister registry entries whose underlying *session* has
        // disconnected — not just entries without a UI tab. Headless
        // shells opened by the MCP agent (open_local_shell) live in
        // localSessions but never appear in currentTabs; sweeping by
        // tab presence alone tore those out immediately and broke
        // every snapshot-style MCP tool against agent-owned shells.
        val knownSessionIds = sshSessions.keys + rnsSessions.keys +
            moshSessions.keys + etSessions.keys + btSerialSessions.keys + bleSerialSessions.keys + usbSerialSessions.keys +
            localSessions.keys + guestSessions.keys + telnetSessions.keys
        for (id in terminalSessionRegistry.sessions.value.keys.toList()) {
            if (id !in knownSessionIds) terminalSessionRegistry.unregister(id)
        }

        // Reconcile split-pane layout (#141) before clamping activeTabIndex so
        // closing or disconnecting one side of a split collapses cleanly to the
        // surviving pane's tab.
        val (reconciledLayout, focusSessionId) = _paneLayout.value.reconcile(liveIds)
        _paneLayout.value = reconciledLayout
        val focusedIndex = focusSessionId?.let { id ->
            currentTabs.indexOfFirst { it.sessionId == id }
        } ?: -1
        if (focusedIndex >= 0) {
            _activeTabIndex.value = focusedIndex
        } else if (currentTabs.isEmpty()) {
            _activeTabIndex.value = 0
        } else if (_activeTabIndex.value >= currentTabs.size) {
            _activeTabIndex.value = currentTabs.size - 1
        }
    }

    /**
     * Generate a tab label using the session name when available.
     * Falls back to connection label with numeric suffix for duplicates.
     */
    private fun generateTabLabel(
        baseLabel: String,
        profileId: String,
        existingTabs: List<TerminalTab>,
        sessionName: String? = null,
    ): String {
        if (!sessionName.isNullOrBlank()) return sessionName
        return baseLabel
    }

    fun selectTab(index: Int) {
        val tabsSnapshot = _tabs.value
        if (index in tabsSnapshot.indices) {
            _activeTabIndex.value = index
            _paneLayout.value = _paneLayout.value.onSelectTab(tabsSnapshot[index].sessionId)
            // Re-query remote sessions for the new active tab — without
            // this the long-press tab menu kept showing tmux names from
            // a previously-active tab whose profile used a different
            // session manager (e.g. user switches from a tmux profile to
            // a NONE profile and the stale tmux list lingers).
            refreshRemoteSessions()
        }
    }

    /**
     * Pair the currently active tab with [targetSessionId] in a side-by-side
     * horizontal split (#141). Active tab stays on the left; [targetSessionId]
     * opens on the right and takes focus.
     */
    fun splitWithSession(targetSessionId: String) {
        val tabsSnapshot = _tabs.value
        val activeSessionId = tabsSnapshot.getOrNull(_activeTabIndex.value)?.sessionId ?: return
        if (tabsSnapshot.none { it.sessionId == targetSessionId }) return
        val next = _paneLayout.value.splitWith(
            activeSessionId = activeSessionId,
            targetSessionId = targetSessionId,
        )
        _paneLayout.value = next
        if (next is PaneLayout.SplitH) {
            val idx = tabsSnapshot.indexOfFirst { it.sessionId == next.focusedSessionId }
            if (idx >= 0) {
                _activeTabIndex.value = idx
                refreshRemoteSessions()
            }
        }
    }

    /** Collapse an active split back to the focused pane (#141); the other session remains an open tab. */
    fun unsplitPanes() {
        val current = _paneLayout.value
        if (current is PaneLayout.SplitH) {
            val idx = _tabs.value.indexOfFirst { it.sessionId == current.focusedSessionId }
            if (idx >= 0) _activeTabIndex.value = idx
            _paneLayout.value = current.unsplit()
        }
    }

    /** Focus the left or right pane of an active split (#141), routing keyboard/toolbar/tab-bar focus to it. */
    fun focusPane(side: SplitSide) {
        val next = _paneLayout.value.focusSide(side)
        _paneLayout.value = next
        if (next is PaneLayout.SplitH) {
            val idx = _tabs.value.indexOfFirst { it.sessionId == next.focusedSessionId }
            if (idx >= 0 && _activeTabIndex.value != idx) {
                _activeTabIndex.value = idx
                refreshRemoteSessions()
            }
        }
    }

    /** Update the horizontal split ratio (`0.2..0.8`, #141). */
    fun resizeSplit(fraction: Float) {
        _paneLayout.value = _paneLayout.value.resizeSplit(fraction)
    }

    /**
     * Pending inline-image consent dialog for a tab (#583), or null when none.
     * Keyed by sessionId so it also reaches sessions whose emulator the SSH
     * owner created before this ViewModel existed.
     */
    fun inlineImagePromptFor(sessionId: String): StateFlow<InlineImagePrompt?> =
        inlineImageConsent.state(sessionId).prompt

    /** Answer the tab's pending inline-image consent dialog (#583). */
    fun answerInlineImage(sessionId: String, allowed: Boolean, alwaysInTab: Boolean) {
        inlineImageConsent.answer(sessionId, allowed, alwaysInTab)
    }

    fun moveTab(fromIndex: Int, direction: Int) {
        val toIndex = fromIndex + direction
        val tabs = _tabs.value.toMutableList()
        if (fromIndex !in tabs.indices || toIndex !in tabs.indices) return
        tabs.add(toIndex, tabs.removeAt(fromIndex))
        _tabs.value = tabs
        // Keep the moved tab selected
        if (_activeTabIndex.value == fromIndex) {
            _activeTabIndex.value = toIndex
        } else if (_activeTabIndex.value == toIndex) {
            _activeTabIndex.value = fromIndex
        }
    }

    fun selectTabByProfileId(profileId: String) {
        val index = _tabs.value.indexOfFirst { it.profileId == profileId }
        if (index >= 0) {
            selectTab(index)
        } else {
            val shellLess = sessionManager.getSessionsForProfile(profileId).firstOrNull {
                !it.headless &&
                    it.status == SessionState.Status.CONNECTED &&
                    it.shellChannel == null &&
                    it.terminalSession == null
            }
            if (shellLess != null) {
                addSshTabForProfile(profileId)
                return
            }
            // Navigation now only happens after the connect path confirmed a
            // live terminal (ConnectionsViewModel.finishConnect awaits the
            // shell outcome), so the tab will appear momentarily — this is a
            // short, silent bridge for compose/sync timing only. No timeout
            // error or Toast here: a "tab never appears" state can no longer
            // occur on a successful connect, and on failure we never navigate.
            viewModelScope.launch {
                withTimeoutOrNull(2000) {
                    _tabs.first { tabs -> tabs.any { it.profileId == profileId } }
                }
                _tabs.value.indexOfFirst { it.profileId == profileId }
                    .takeIf { it >= 0 }
                    ?.let { selectTab(it) }
            }
        }
    }

    fun selectTabBySessionId(sessionId: String) {
        val index = _tabs.value.indexOfFirst { it.sessionId == sessionId }
        if (index >= 0) {
            selectTab(index)
        }
    }

    fun closeTab(sessionId: String) {
        val tab = _tabs.value.firstOrNull { it.sessionId == sessionId }
        if (tab != null && tab.transportType in TRANSPORTS_NEEDING_EXPLICIT_DETACH) {
            viewModelScope.launch(Dispatchers.IO) {
                sendSessionManagerDetach(tab)
                removeTabAndSync(sessionId)
            }
        } else {
            removeTabAndSync(sessionId)
        }
    }

    /** Close all sessions for a profile (called from connections disconnect). */
    fun closeSession(profileId: String) {
        val profileTabs = _tabs.value.filter { it.profileId == profileId }
        val needsDetach = profileTabs.filter { it.transportType in TRANSPORTS_NEEDING_EXPLICIT_DETACH }
        if (needsDetach.isNotEmpty()) {
            viewModelScope.launch(Dispatchers.IO) {
                val smName = effectiveSessionManagerName(profileId)
                val detachBytes = detachBytesFor(smName)
                if (detachBytes != null) {
                    needsDetach.forEach { it.sendInput(detachBytes) }
                    kotlinx.coroutines.delay(SESSION_MANAGER_DETACH_DELAY_MS)
                }
                removeAllForProfileAndSync(profileId)
            }
        } else {
            removeAllForProfileAndSync(profileId)
        }
    }

    private fun removeTabAndSync(sessionId: String) {
        if (sessionManager.sessions.value.containsKey(sessionId)) {
            sessionManager.closeShellOrRemoveSession(sessionId)
        } else if (moshSessionManager.sessions.value.containsKey(sessionId)) {
            moshSessionManager.removeSession(sessionId)
        } else if (etSessionManager.sessions.value.containsKey(sessionId)) {
            etSessionManager.removeSession(sessionId)
        } else if (localSessionManager.sessions.value.containsKey(sessionId)) {
            localSessionManager.removeSession(sessionId)
        } else if (btSerialSessionManager.sessions.value.containsKey(sessionId)) {
            btSerialSessionManager.removeSession(sessionId)
        } else if (bleSerialSessionManager.sessions.value.containsKey(sessionId)) {
            bleSerialSessionManager.removeSession(sessionId)
        } else if (usbSerialSessionManager.sessions.value.containsKey(sessionId)) {
            usbSerialSessionManager.removeSession(sessionId)
        } else if (telnetSessionManager.sessions.value.containsKey(sessionId)) {
            telnetSessionManager.removeSession(sessionId)
        } else if (umlGuestManager.sessions.value.containsKey(sessionId)) {
            // Graceful poweroff can take up to 5 s in closeGuest; keep it off
            // the main thread. The manager still marks the session DISCONNECTED
            // before the tab reconciliation runs (the collector fires
            // syncSessions), so this only affects when the process exits.
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                umlGuestManager.closeGuest(sessionId)
            }
        } else {
            reticulumSessionManager.removeSession(sessionId)
        }
        trackedSessionIds.remove(sessionId)
        // Removal is synchronous; the tab reconciliation (now suspending, since
        // it resolves profiles off-main) runs in a launched coroutine. (#208 #14)
        viewModelScope.launch {
            syncSessions()
            // Returning to Connections fires HERE — on an EXPLICIT user tab
            // close that empties the list — not inside syncSessions(). A
            // session dying on its own (e.g. a flaky-WireGuard drop right after
            // connect) also runs syncSessions and removes its tab, but must NOT
            // bounce the user off the Terminal they just connected to. That
            // reconciliation-driven bounce was the connect→Terminal→Connections
            // flicker.
            if (_tabs.value.isEmpty()) {
                _navigateToConnections.value = true
            }
        }
    }

    private fun removeAllForProfileAndSync(profileId: String) {
        sessionManager.removeAllSessionsForProfile(profileId)
        reticulumSessionManager.removeAllSessionsForProfile(profileId)
        moshSessionManager.removeAllSessionsForProfile(profileId)
        etSessionManager.removeAllSessionsForProfile(profileId)
        localSessionManager.removeAllSessionsForProfile(profileId)
        btSerialSessionManager.removeAllSessionsForProfile(profileId)
        bleSerialSessionManager.removeAllSessionsForProfile(profileId)
        usbSerialSessionManager.removeAllSessionsForProfile(profileId)
        telnetSessionManager.removeAllSessionsForProfile(profileId)
        umlGuestManager.removeAllSessionsForProfile(profileId)
        trackedSessionIds.removeAll(
            _tabs.value.filter { it.profileId == profileId }.map { it.sessionId }.toSet()
        )
        viewModelScope.launch {
            syncSessions()
            // Explicit close (Connections-screen disconnect) → return to
            // Connections only if it emptied the tab list. See removeTabAndSync.
            if (_tabs.value.isEmpty()) {
                _navigateToConnections.value = true
            }
        }
    }

    /**
     * Send the session manager's detach key sequence over a Mosh or ET tab so
     * the server-side multiplexer (zellij/tmux/screen) drops this client before
     * we tear the transport down. SSH gets HUP for free when the channel
     * closes; Mosh and ET keep the PTY alive across disconnects, so without
     * this nudge the next reconnect looks like a second concurrent client.
     */
    private suspend fun sendSessionManagerDetach(tab: TerminalTab) {
        val smName = effectiveSessionManagerName(tab.profileId)
        val detachBytes = detachBytesFor(smName) ?: return
        tab.sendInput(detachBytes)
        kotlinx.coroutines.delay(SESSION_MANAGER_DETACH_DELAY_MS)
    }

    private suspend fun effectiveSessionManagerName(profileId: String): String {
        val profile = connectionRepository.getById(profileId)
        return profile?.sessionManager?.uppercase()
            ?: preferencesRepository.sessionManager.first().name
    }

    private fun detachBytesFor(smName: String): ByteArray? = when (smName) {
        "TMUX", "BYOBU", "RMUX" -> byteArrayOf(0x02, 'd'.code.toByte()) // Ctrl+B d
        "ZELLIJ" -> byteArrayOf(0x0F, 'd'.code.toByte())        // Ctrl+O d
        "SCREEN" -> byteArrayOf(0x01, 'd'.code.toByte())        // Ctrl+A d
        "HERDR" -> byteArrayOf(0x02, 'q'.code.toByte())         // Ctrl+B q (herdr default prefix+detach)
        "PSMUX" -> byteArrayOf(0x02, 'd'.code.toByte())         // Ctrl+B d (psmux default prefix+detach)
        else -> null
    }

    /** When non-null, the UI should show a session picker for a new tab. */
    data class NewTabSessionSelection(
        val profileId: String,
        val managerLabel: String,
        val sessionNames: List<String>,
        val sessionId: String,
        val manager: SessionManager = SessionManager.NONE,
        val error: String? = null,
        /** Pre-filled name for the "Create new session" text field. (#112) */
        val suggestedNewName: String = "",
    )

    private val _newTabSessionPicker = MutableStateFlow<NewTabSessionSelection?>(null)
    val newTabSessionPicker: StateFlow<NewTabSessionSelection?> = _newTabSessionPicker.asStateFlow()

    private val _newTabLoading = MutableStateFlow(false)
    val newTabLoading: StateFlow<Boolean> = _newTabLoading.asStateFlow()

    private val _newTabMessage = MutableStateFlow<String?>(null)
    val newTabMessage: StateFlow<String?> = _newTabMessage.asStateFlow()
    fun dismissNewTabMessage() { _newTabMessage.value = null }
    fun showNewTabMessage(message: String) { _newTabMessage.value = message }

    /**
     * FIDO2/security-key touch/PIN prompt, surfaced so the terminal screen can
     * show the same dialog as the Connections screen when a new-tab fresh dial
     * needs a security-key assertion — otherwise that auth would block with no
     * UI. Backed by the singleton [sh.haven.core.fido.FidoAuthenticator].
     */
    val fidoTouchPrompt: StateFlow<sh.haven.core.fido.FidoTouchPrompt?> = fidoAuthenticator.touchPrompt
    fun cancelFido() = fidoAuthenticator.cancelPending()

    /**
     * Add a new tab by creating a fresh connection to the same server as the current tab.
     */
    fun addTab() {
        val activeTab = _tabs.value.getOrNull(_activeTabIndex.value)
        if (activeTab == null) {
            Log.w(TAG, "addTab: no active tab (index=${_activeTabIndex.value}, tabs=${_tabs.value.size})")
            _newTabMessage.value = appContext.getString(R.string.terminal_new_tab_no_active)
            return
        }

        if (activeTab.transportType == "RETICULUM") {
            addReticulumTab(activeTab)
            return
        }

        if (activeTab.transportType == "MOSH") {
            // Mosh tunnels each session via its own UDP exchange, so a "new
            // tab" means a fresh Mosh connection — same shape as SSH multi-
            // tab. We don't support that yet. Within the existing tab,
            // Zellij/tmux session-switching keys still work to add named
            // sessions to the same tunnel. (#113)
            _newTabMessage.value = "Mosh supports one tab per connection. " +
                "To open another session inside this tab, use Zellij " +
                "(Ctrl-o then s) or tmux's prefix. For multiple tabs, " +
                "switch the profile to SSH transport."
            return
        }

        if (activeTab.transportType == "ET") {
            // Same shape as Mosh — ET tunnels each session via its own SSH
            // bootstrap, so a new tab means a new connection. The picker
            // dialog's "Create new session" option is for sessions inside
            // the existing tunnel, not for new tabs — clarify the
            // distinction. (#113)
            _newTabMessage.value = "Eternal Terminal supports one tab per " +
                "connection. To open another session inside this tab, use " +
                "Zellij (Ctrl-o then s) or tmux's prefix. For multiple " +
                "tabs, switch the profile to SSH transport."
            return
        }

        if (activeTab.transportType == "LOCAL") {
            addLocalTab(activeTab)
            return
        }

        if (activeTab.transportType == "GUEST") {
            addGuestTabForProfile(activeTab.profileId, activeTab.label)
            return
        }

        addSshTabForProfile(activeTab.profileId)
    }

    private fun addLocalTab(activeTab: TerminalTab) {
        val sourceSession = localSessionManager.sessions.value[activeTab.sessionId]
        addLocalTabForProfile(
            activeTab.profileId,
            activeTab.label,
            prootDistroIdOverride = sourceSession?.prootDistroId,
        )
    }

    /**
     * Open a local shell tab for [profileId] from scratch, picking the
     * `useAndroidShell` flag from any existing local session for the same
     * profile (so the workspace launcher matches what the user picked
     * when they last set up the profile manually). [label] defaults to
     * the profile's display name when called from outside the
     * clone-current-tab path.
     */
    /**
     * Sessions opened as plain shells, consumed once when the PTY is created.
     *
     * The session manager takes `plain` at [LocalSessionManager.createTerminalSession] time,
     * which happens later in syncSessions than the call that asked for the shell, so the
     * request has to be parked somewhere in between. Removed on use so a session id that is
     * later reused cannot inherit it.
     */
    private val plainSessionIds = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<String, Boolean>(),
    )

    /**
     * True when a plain shell is meaningful for this tab: a local shell (whose PTY can skip
     * the session-manager wrapper) or an SSH profile configured with one.
     *
     * The point of the affordance is escaping a multiplexer, so it appears wherever there is
     * a multiplexer to escape — not only on local tabs. Serial and other transports have no
     * session-manager concept and are left alone.
     */
    fun canOpenPlainShell(sessionId: String): Boolean {
        if (localSessionManager.sessions.value[sessionId] != null) return true
        val profileId = sessionManager.getSession(sessionId)?.profileId ?: return false
        return sessionManager.getConnectionConfigForProfile(profileId)?.second?.listCommand != null
    }

    /**
     * Open a second shell on this tab's profile with the user's session-manager preference
     * (tmux/zellij/screen/byobu) bypassed — a bare login shell.
     *
     * Worth having in reach: a multiplexer's status bar reserves the bottom row with DECSTBM,
     * which defeats Haven's own scrollback capture, and a wedged multiplexer is easiest to
     * debug from a shell that is not inside it. The agent-facing open_local_shell has had
     * `plain` since #285; this is the same thing for the person holding the phone.
     */
    fun addPlainShellTab(sessionId: String) {
        localSessionManager.sessions.value[sessionId]?.let { localSession ->
            addLocalTabForProfile(
                localSession.profileId,
                label = localSession.label,
                plain = true,
                prootDistroIdOverride = localSession.prootDistroId,
            )
            return
        }
        val profileId = sessionManager.getSession(sessionId)?.profileId ?: return
        addSshTabForProfile(profileId, plain = true)
    }

    /** Clear a session-manager attach banner (#731 follow-up) — the notice has
     *  no auto-dismiss and previously only cleared on re-attach or removal. */
    fun dismissAttachNotice(sessionId: String) {
        sessionManager.dismissAttachNotice(sessionId)
    }

    fun addLocalTabForProfile(
        profileId: String,
        label: String? = null,
        desktopDeId: String? = null,
        plain: Boolean = false,
        prootDistroIdOverride: String? = null,
    ) {
        viewModelScope.launch {
            _newTabLoading.value = true
            try {
                val profile = connectionRepository.getById(profileId)
                val requestedDistroId = prootDistroIdOverride?.takeIf { it.isNotBlank() }
                val existingSession = localSessionManager.sessions.value.values
                    .find { session ->
                        session.profileId == profileId &&
                            (requestedDistroId == null || session.prootDistroId == requestedDistroId)
                    }
                val resolvedLabel = label
                    ?: profile?.label
                    ?: profileId.take(8)
                val shellMode = if (requestedDistroId != null) {
                    ConnectionProfile.LocalShellMode.PROOT
                } else {
                    existingSession?.localShellMode
                        ?: profile?.resolvedLocalShellMode
                        ?: ConnectionProfile.LocalShellMode.PROOT
                }
                if (shellMode == ConnectionProfile.LocalShellMode.SHIZUKU) {
                    localSessionManager.ensureShizukuReady()
                }
                // Join a running desktop session (#285) when a deId was supplied.
                val desktopEnv = if (shellMode == ConnectionProfile.LocalShellMode.PROOT) {
                    localSessionManager.resolveDesktopEnv(desktopDeId)
                } else {
                    null
                }
                val resolvedDistroId = requestedDistroId
                    ?: if (profile != null) {
                        profile.prootDistroId?.takeIf { it.isNotBlank() }
                    } else {
                        existingSession?.prootDistroId?.takeIf { it.isNotBlank() }
                    }
                val sessionId = localSessionManager.registerSession(
                    profileId, resolvedLabel,
                    useAndroidShell = shellMode == ConnectionProfile.LocalShellMode.ANDROID_SHELL,
                    prootDistroId = resolvedDistroId,
                    desktopEnv = desktopEnv,
                    localShellMode = shellMode,
                    localShellRoot = existingSession?.localShellRoot ?: profile?.localShellRoot ?: false,
                    localWorkingDir = existingSession?.localWorkingDir ?: profile?.localWorkingDir,
                    localColorPrompt = existingSession?.localColorPrompt ?: profile?.localColorPrompt ?: false,
                    localCustomPs1 = existingSession?.localCustomPs1 ?: profile?.localCustomPs1,
                    localShellCommand = existingSession?.localShellCommand ?: profile?.localShellCommand,
                )
                if (plain) plainSessionIds.add(sessionId)
                localSessionManager.connectSession(sessionId)
                syncSessions()
                selectTabBySessionId(sessionId)
            } catch (e: Exception) {
                Log.e(TAG, "addLocalTabForProfile failed: ${e.message}", e)
                _newTabMessage.value = appContext.getString(
                    R.string.terminal_new_tab_connection_failed,
                    e.message ?: e.javaClass.simpleName,
                )
            } finally {
                _newTabLoading.value = false
            }
        }
    }

    /**
     * Open a UML-guest terminal for a GUEST profile: register + connect a
     * session, then let [syncSessions] build the tab (the kernel boots when
     * the tab's PTY is created). Mirrors [addLocalTabForProfile] minus the
     * desktop/plain options a guest doesn't have.
     */
    fun addGuestTabForProfile(profileId: String, label: String? = null) {
        viewModelScope.launch {
            _newTabLoading.value = true
            try {
                val profile = connectionRepository.getById(profileId)
                val resolvedLabel = label
                    ?: profile?.label
                    ?: profileId.take(8)
                val sessionId = umlGuestManager.registerSession(profileId, resolvedLabel)
                umlGuestManager.connectSession(sessionId)
                syncSessions()
                selectTabBySessionId(sessionId)
            } catch (e: Exception) {
                Log.e(TAG, "addGuestTabForProfile failed: ${e.message}", e)
                _newTabMessage.value = appContext.getString(
                    R.string.terminal_new_tab_connection_failed,
                    e.message ?: e.javaClass.simpleName,
                )
            } finally {
                _newTabLoading.value = false
            }
        }
    }

    /**
     * Open a Bluetooth-serial terminal for a BTSERIAL profile (#406): register a
     * session, open the RFCOMM link (blocking, on IO), then let [syncSessions]
     * build the tab from the now-CONNECTED session. Mirrors [addLocalTabForProfile].
     */
    fun addBtSerialTabForProfile(profileId: String, label: String? = null) {
        viewModelScope.launch {
            _newTabLoading.value = true
            try {
                val profile = connectionRepository.getById(profileId)
                    ?: throw IllegalStateException("profile $profileId not found")
                val resolvedLabel = label ?: profile.label.ifBlank { profile.host }
                val sessionId = btSerialSessionManager.registerSession(
                    profileId = profileId,
                    label = resolvedLabel,
                    deviceAddress = profile.btDeviceAddress,
                )
                btSerialSessionManager.connectSession(sessionId) // opens RFCOMM (IO); throws on failure
                syncSessions()
                selectTabBySessionId(sessionId)
            } catch (e: Exception) {
                Log.e(TAG, "addBtSerialTabForProfile failed: ${e.message}", e)
                _newTabMessage.value = appContext.getString(
                    R.string.terminal_new_tab_connection_failed,
                    e.message ?: e.javaClass.simpleName,
                )
            } finally {
                _newTabLoading.value = false
            }
        }
    }

    /**
     * Open a BLE-serial terminal for a BLESERIAL profile: register a session,
     * open the GATT link (blocking, on IO), then let [syncSessions] build the tab.
     * Mirrors [addBtSerialTabForProfile]; BLE UART is a separate GATT transport.
     */
    fun addBleSerialTabForProfile(profileId: String, label: String? = null) {
        viewModelScope.launch {
            _newTabLoading.value = true
            try {
                val profile = connectionRepository.getById(profileId)
                    ?: throw IllegalStateException("profile $profileId not found")
                val resolvedLabel = label ?: profile.label.ifBlank { profile.host }
                val sessionId = bleSerialSessionManager.registerSession(
                    profileId = profileId,
                    label = resolvedLabel,
                    deviceAddress = profile.bleDeviceAddress,
                )
                bleSerialSessionManager.connectSession(sessionId) // GATT connect (IO); throws on failure
                syncSessions()
                selectTabBySessionId(sessionId)
            } catch (e: Exception) {
                Log.e(TAG, "addBleSerialTabForProfile failed: ${e.message}", e)
                _newTabMessage.value = appContext.getString(
                    R.string.terminal_new_tab_connection_failed,
                    e.message ?: e.javaClass.simpleName,
                )
            } finally {
                _newTabLoading.value = false
            }
        }
    }

    /** Open a USB-serial terminal tab for a USBSERIAL profile (#408). Resolves the
     *  attached device by vid:pid, requests USB permission, opens the port. */
    fun addUsbSerialTabForProfile(profileId: String, label: String? = null) {
        viewModelScope.launch {
            _newTabLoading.value = true
            try {
                val profile = connectionRepository.getById(profileId)
                    ?: throw IllegalStateException("profile $profileId not found")
                val resolvedLabel = label ?: profile.label.ifBlank { profile.host }
                val key = profile.usbDeviceKey
                // Resolve + grant USB permission before opening (see connectUsbSerial).
                val info = usbBroker.listDevices().firstOrNull {
                    "%04x:%04x".format(it.vendorId, it.productId) == key
                } ?: throw IllegalStateException("USB device $key is not plugged in")
                if (!usbBroker.requestPermission(info.deviceName)) {
                    throw IllegalStateException("USB permission denied")
                }
                val sessionId = usbSerialSessionManager.registerSession(
                    profileId = profileId,
                    label = resolvedLabel,
                    deviceKey = key,
                    params = sh.haven.core.usbserial.UsbSerialParams.fromConfigString(
                        profile.usbBaudRate,
                        profile.usbSerialConfig,
                    ),
                )
                usbSerialSessionManager.connectSession(sessionId) // opens the port (IO); throws on failure
                syncSessions()
                selectTabBySessionId(sessionId)
            } catch (e: Exception) {
                Log.e(TAG, "addUsbSerialTabForProfile failed: ${e.message}", e)
                _newTabMessage.value = appContext.getString(
                    R.string.terminal_new_tab_connection_failed,
                    e.message ?: e.javaClass.simpleName,
                )
            } finally {
                _newTabLoading.value = false
            }
        }
    }

    /**
     * Open a telnet terminal for a TELNET profile (#964): register + dial the
     * socket, then let [syncSessions] build the tab. The server's telnetd
     * allocates the PTY, so nothing is forked locally. Mirrors
     * [addBtSerialTabForProfile] except for the reuse guard: the workspace
     * launcher dials a cold profile through ConnectionsViewModel before it
     * emits OpenTerminalSession, and unlike the serial managers telnet keeps
     * one session per socket, so a second registerSession here would open a
     * second connection to the same telnetd.
     */
    fun addTelnetTabForProfile(profileId: String, label: String? = null) {
        viewModelScope.launch {
            _newTabLoading.value = true
            try {
                val profile = connectionRepository.getById(profileId)
                    ?: throw IllegalStateException("profile $profileId not found")
                val resolvedLabel = label ?: profile.label.ifBlank { profile.host }
                val live = telnetSessionManager.getSessionsForProfile(profileId)
                    .firstOrNull {
                        it.status == sh.haven.core.telnet.TelnetSessionManager.SessionState.Status.CONNECTED
                    }
                val sessionId = if (live != null) {
                    live.sessionId
                } else {
                    val dialer = tunnelResolver.socketDialer(profile)
                    telnetSessionManager.registerSession(
                        profileId = profileId,
                        label = resolvedLabel,
                        host = profile.host,
                        port = profile.port,
                    ).also { telnetSessionManager.connectSession(it, socketDialer = dialer) } // opens the socket (IO); throws on failure
                }
                syncSessions()
                selectTabBySessionId(sessionId)
            } catch (e: Exception) {
                Log.e(TAG, "addTelnetTabForProfile failed: ${e.message}", e)
                _newTabMessage.value = appContext.getString(
                    R.string.terminal_new_tab_connection_failed,
                    e.message ?: e.javaClass.simpleName,
                )
            } finally {
                _newTabLoading.value = false
            }
        }
    }

    internal var sshClientFactory: () -> SshClient = {
        SshClient().apply {
            fidoAuthenticator = this@TerminalViewModel.fidoAuthenticator
            hardwareKeySigner = this@TerminalViewModel.keystoreSshKeySigner
            openKeychainClients = OpenKeychainClientFactory.from(appContext)
        }
    }

    /**
     * Add a new SSH tab for a profile by creating a fresh connection.
     * Called from [addTab] (clone current tab) and from the Connections screen
     * "New Session" context menu item.
     */
    fun addSshTabForProfile(
        profileId: String,
        preselectedSessionName: String? = null,
        plain: Boolean = false,
    ) {
        val configPair = sessionManager.getConnectionConfigForProfile(profileId)
        if (configPair == null) {
            Log.w(TAG, "addSshTabForProfile: no connection config for profile $profileId")
            _newTabMessage.value = appContext.getString(R.string.terminal_new_tab_no_config)
            return
        }
        val (config, sshSessionMgr) = configPair

        // Derive label from an existing tab or the profile's config host
        val existingTab = _tabs.value.firstOrNull { it.profileId == profileId }
        val label = existingTab?.label ?: config.host

        viewModelScope.launch {
            _newTabLoading.value = true
            var reusedClientChannelRejected = false
            // Named-reattach path (workspace restore / OpenTerminalSession with
            // a session name): the shared SshSessionAttacher rides the live
            // connection and is idempotent — relaunching a workspace reselects
            // the existing tab instead of duplicating it. NoLiveConnection
            // falls through to the fresh-dial path below.
            if (preselectedSessionName != null) {
                val attach = sshSessionAttacher.ensureAttached(profileId, preselectedSessionName)
                val attachedId = when (attach) {
                    is sh.haven.core.ssh.SshSessionAttacher.Result.Attached -> attach.sessionId
                    is sh.haven.core.ssh.SshSessionAttacher.Result.AlreadyLive -> attach.sessionId
                    else -> null
                }
                if (attachedId != null) {
                    syncSessions()
                    selectTabBySessionId(attachedId)
                    _newTabLoading.value = false
                    return@launch
                }
                if (attach is sh.haven.core.ssh.SshSessionAttacher.Result.Failed) {
                    if (attach.channelRejected && !config.authMethod.containsFidoKey()) {
                        // #888: shared SSH client hit MaxSessions — fall through with
                        // reuse suppressed so this named session dials an overflow client.
                        reusedClientChannelRejected = true
                    } else {
                        _newTabMessage.value =
                            appContext.getString(R.string.terminal_new_tab_connection_failed, attach.message)
                        _newTabLoading.value = false
                        return@launch
                    }
                }
            }
            // Reuse a live SSH connection to this profile instead of dialing a
            // second flow — a 2nd dial over a WireGuard/Tailscale tunnel can't be
            // serviced by some peers (a FRITZ!Box drops the 2nd concurrent WG→LAN
            // flow), and one SSH connection carrying several tmux sessions is the
            // canonical model. Reused for tunnel-routed profiles AND any
            // session-manager profile (tmux/screen/byobu/zellij) — re-dialing the
            // latter would force a second authentication (e.g. a FIDO/YubiKey tap,
            // whose prompt isn't surfaced in the terminal screen, so it would hang).
            // Only "None" keeps independent-per-tab shells.
            // If this profile already has a CONNECTED shell-less session (e.g.
            // an auto-opened jump host or a jump carrier whose terminal tab was
            // closed via closeShellOnly, #764), attach a shell directly to that
            // session instead of registering a second session and dialing again.
            val existingShellLess = if (reusedClientChannelRejected) {
                null
            } else {
                sessionManager.getSessionsForProfile(profileId).firstOrNull {
                    !it.headless &&
                        it.status == SessionState.Status.CONNECTED &&
                        it.shellChannel == null &&
                        it.terminalSession == null
                }
            }
            val reuseClient = if (reusedClientChannelRejected) {
                null
            } else if (existingShellLess != null) {
                existingShellLess.client
            } else if (
                connectionRepository.getById(profileId)?.tunnelConfigId != null ||
                sshSessionMgr.listCommand != null
            ) {
                // awaitReusableClient also waits for an in-flight connect (the MCP
                // carrier on app launch) so a restored tab reuses it instead of
                // racing a second dial.
                sessionManager.awaitReusableClient(profileId)
            } else null
            var activeClient = reuseClient ?: sshClientFactory()
            val sessionId = existingShellLess?.sessionId
                ?: sessionManager.registerSession(profileId, label, activeClient)
            try {
                if (existingShellLess != null) {
                    Log.i(TAG, "Opening shell on existing shell-less session $sessionId for $label")
                } else if (reuseClient != null) {
                    Log.i(TAG, "Reusing live SSH connection to $label for a new tab (no new dial)")
                    sessionManager.storeReuseConfig(sessionId, profileId, sshSessionMgr)
                } else {
                    // Route through the profile's tunnel (WireGuard / Tailscale) or
                    // legacy SOCKS/HTTP proxy, same as the primary connect path
                    // (ConnectionsViewModel). Without this a second tab on a
                    // tunnel-routed profile dials the host directly and times out
                    // ("Session not connected") because the host is only reachable
                    // through the tunnel.
                    val proxy = connectionRepository.getById(profileId)
                        ?.let { tunnelResolver.havenProxy(it) }
                    var verifiedInKex = false
                    var rejectedChanged: Boolean? = null
                    val hostKeyEntry = try {
                        withContext(Dispatchers.IO) {
                            activeClient.connect(
                                config,
                                proxy = proxy,
                                trustedHostCaKeys = hostKeyVerifier.trustedHostCaKeys(),
                                hostKeyGate = { entry ->
                                    when (hostKeyVerifier.verify(entry)) {
                                        is HostKeyResult.Trusted -> verifiedInKex = true
                                        is HostKeyResult.NewHost -> {
                                            rejectedChanged = false
                                            throw sh.haven.core.ssh.SshHostKeyRejectedException(entry)
                                        }
                                        is HostKeyResult.KeyChanged -> {
                                            rejectedChanged = true
                                            throw sh.haven.core.ssh.SshHostKeyRejectedException(entry)
                                        }
                                    }
                                },
                            )
                        }
                    } catch (_: sh.haven.core.ssh.SshHostKeyRejectedException) {
                        activeClient.disconnect()
                        sessionManager.removeSession(sessionId)
                        val changed = rejectedChanged == true
                        Log.w(
                            TAG,
                            "${if (changed) "Host key changed" else "Unknown host key"} for ${LogRedact.host(config.host, config.port)} — aborting new tab",
                        )
                        _newTabMessage.value = appContext.getString(
                            if (changed) R.string.terminal_new_tab_host_key_changed else R.string.terminal_new_tab_host_key_unknown,
                            "${config.host}:${config.port}",
                        )
                        _newTabLoading.value = false
                        return@launch
                    }

                    // Defense-in-depth for unit-test mocks that return a KnownHostEntry
                    // without invoking hostKeyGate (#5).
                    if (!verifiedInKex) {
                        when (if (hostKeyEntry == null) HostKeyResult.Trusted else hostKeyVerifier.verify(hostKeyEntry)) {
                            is HostKeyResult.Trusted -> { /* matches — continue */ }
                            is HostKeyResult.NewHost -> {
                                activeClient.disconnect()
                                sessionManager.removeSession(sessionId)
                                Log.w(TAG, "Unknown host key for ${LogRedact.host(config.host, config.port)} — aborting new tab")
                                _newTabMessage.value = appContext.getString(
                                    R.string.terminal_new_tab_host_key_unknown,
                                    "${config.host}:${config.port}",
                                )
                                _newTabLoading.value = false
                                return@launch
                            }
                            is HostKeyResult.KeyChanged -> {
                                activeClient.disconnect()
                                sessionManager.removeSession(sessionId)
                                Log.w(TAG, "Host key changed for ${LogRedact.host(config.host, config.port)} — aborting new tab")
                                _newTabMessage.value = appContext.getString(
                                    R.string.terminal_new_tab_host_key_changed,
                                    "${config.host}:${config.port}",
                                )
                                _newTabLoading.value = false
                                return@launch
                            }
                        }
                    }

                    sessionManager.storeConnectionConfig(sessionId, config, sshSessionMgr)
                    // Re-resolve the profile's tunnel / proxy on auto-reconnect, the
                    // same way the initial connect did — otherwise a tunnel-routed
                    // tab reconnects directly and stalls when off-LAN.
                    sessionManager.setReconnectProxyProvider(sessionId) {
                        connectionRepository.getById(profileId)?.let { tunnelResolver.havenProxy(it) }
                    }
                }

                // Restore path: attach straight to the saved session and skip the
                // picker (mirrors ConnectionsViewModel.connectSsh's preselected
                // branch). tmux/zellij "new-session -A -s <name>" attaches if it
                // exists and creates it otherwise.
                if (preselectedSessionName != null) {
                    sessionManager.setChosenSessionName(sessionId, preselectedSessionName)
                }

                // "Plain shell": never offer the session list, and tell the SSH side to
                // ignore the profile's tmux/zellij/screen wrapper for this connection only.
                // Same two calls the picker's own Plain shell row makes, so there is one
                // implementation of what "plain" means on an SSH profile.
                if (plain) {
                    sessionManager.setBypassSessionManager(sessionId, true)
                    sessionManager.setChosenSessionName(sessionId, "shell")
                    finishNewSshTab(sessionId)
                    return@launch
                }
                val listCmd = sshSessionMgr.listCommandOn(activeClient)
                if (preselectedSessionName == null && listCmd != null) {
                    val existingSessions = withContext(Dispatchers.IO) {
                        try {
                            val result = activeClient.execCommand(listCmd)
                            if (result.exitStatus == 0) {
                                SessionManager.parseSessionList(sshSessionMgr, result.stdout)
                            } else emptyList()
                        } catch (_: sh.haven.core.ssh.SshChannelOpenRejectedException) {
                            if (sessionManager.isClientShared(sessionId)) {
                                val overflow = dialOverflowClientForSession(sessionId)
                                if (overflow != null) {
                                    activeClient = overflow
                                    return@withContext try {
                                        val retry = overflow.execCommand(listCmd)
                                        if (retry.exitStatus == 0) {
                                            SessionManager.parseSessionList(sshSessionMgr, retry.stdout)
                                        } else emptyList()
                                    } catch (_: Exception) {
                                        emptyList()
                                    }
                                }
                            }
                            emptyList()
                        } catch (_: Exception) {
                            emptyList()
                        }
                    }
                    if (existingSessions.isNotEmpty()) {
                        val baseLabel = sessionManager.getSession(sessionId)?.label
                            ?: sessionId.take(8)
                        _newTabSessionPicker.value = NewTabSessionSelection(
                            profileId = profileId,
                            managerLabel = sshSessionMgr.label,
                            sessionNames = existingSessions,
                            sessionId = sessionId,
                            manager = sshSessionMgr,
                            suggestedNewName = generateUniqueSessionName(baseLabel, existingSessions),
                        )
                        _newTabLoading.value = false
                        return@launch
                    }
                }

                finishNewSshTab(sessionId)
            } catch (e: Exception) {
                Log.e(TAG, "addSshTabForProfile failed", e)
                sessionManager.closeShellOrRemoveSession(sessionId)
                val detail = e.message ?: e.javaClass.simpleName
                _newTabMessage.value = appContext.getString(R.string.terminal_new_tab_connection_failed, detail)
            } finally {
                _newTabLoading.value = false
            }
        }
    }

    /**
     * Add a new Reticulum tab to the same destination as the current tab.
     */
    private fun addReticulumTab(activeTab: TerminalTab) {
        val profileId = activeTab.profileId
        val rnsSession = reticulumSessionManager.sessions.value.values
            .firstOrNull { it.profileId == profileId }
        if (rnsSession == null) {
            _newTabMessage.value = appContext.getString(R.string.terminal_new_tab_reticulum_no_session)
            return
        }
        val label = activeTab.label
        viewModelScope.launch {
            _newTabLoading.value = true
            var sessionId: String? = null
            try {
                // Re-issue the profile's own stack parameters, not blanks.
                // The stack is already up, so a blank host:0 is classified as
                // a gateway request: against a shared-instance stack that is
                // rejected outright (IllegalStateException), and against a
                // gateway stack it registers a bogus "<blank>:0" interface
                // instead of reusing the live one (#601). connectSession
                // matches the running stack by host/port, so the profile's
                // values return AlreadySatisfied and only a genuinely new
                // gateway gets an interface added.
                val profile = connectionRepository.getById(profileId)
                val configDir = java.io.File(
                    appContext.filesDir, "reticulum",
                ).apply { mkdirs() }.absolutePath
                sessionId = reticulumSessionManager.registerSession(
                    profileId = profileId,
                    label = label,
                    destinationHash = rnsSession.destinationHash,
                )
                withContext(Dispatchers.IO) {
                    reticulumSessionManager.connectSession(
                        sessionId = sessionId!!,
                        configDir = configDir,
                        host = profile?.reticulumHost ?: "",
                        port = profile?.reticulumPort ?: 0,
                        ifacNetname = profile?.reticulumNetworkName,
                        ifacNetkey = profile?.reticulumPassphrase,
                        socketDialer = profile?.let { tunnelResolver.socketDialer(it) },
                    )
                }
                syncSessions()
                selectTabBySessionId(sessionId)
            } catch (e: Exception) {
                Log.e(TAG, "addReticulumTab failed", e)
                // Drop the registered entry so a failed duplicate doesn't sit
                // in the sessions map as a dead tab (the ERROR status added in
                // connectSession also stops it counting as active, but the
                // tab should not be there at all).
                sessionId?.let { reticulumSessionManager.removeSession(it) }
                _newTabMessage.value = appContext.getString(
                    R.string.terminal_new_tab_connection_failed,
                    e.message ?: e.javaClass.simpleName,
                )
            } finally {
                _newTabLoading.value = false
            }
        }
    }

    /** Open a new tab attached to a named remote session (tmux/zellij/screen).
     *  Creates a new SSH connection to the same profile and attaches to the named session. */
    fun openRemoteSession(profileId: String, sessionName: String, sessionManagerOverride: SessionManager? = null) {
        val configPair = sessionManager.getConnectionConfigForProfile(profileId)
        if (configPair == null) {
            _newTabMessage.value = appContext.getString(R.string.terminal_new_tab_no_config)
            return
        }
        val (config, configuredSessionMgr) = configPair
        val sshSessionMgr = sessionManagerOverride ?: configuredSessionMgr
        val existingTab = _tabs.value.firstOrNull { it.profileId == profileId }
        val label = existingTab?.label ?: config.host

        viewModelScope.launch {
            _newTabLoading.value = true
            // Reuse a live SSH connection to this profile instead of dialing a
            // second flow (a 2nd dial over a WireGuard tunnel can't be serviced
            // by some peers; one SSH connection carries multiple tmux sessions).
            // Reused for tunnel-routed AND session-manager profiles — re-dialing
            // the latter would force a second auth (e.g. a FIDO/YubiKey tap).
            val reuseClient = if (
                connectionRepository.getById(profileId)?.tunnelConfigId != null ||
                sshSessionMgr.listCommand != null
            ) {
                // awaitReusableClient also waits for an in-flight connect (the MCP
                // carrier on app launch) so a restored tab reuses it instead of
                // racing a second dial.
                sessionManager.awaitReusableClient(profileId)
            } else null
            val client = reuseClient ?: SshClient().apply {
                fidoAuthenticator = this@TerminalViewModel.fidoAuthenticator
                hardwareKeySigner = this@TerminalViewModel.keystoreSshKeySigner
                openKeychainClients = OpenKeychainClientFactory.from(appContext)
            }
            val sessionId = sessionManager.registerSession(profileId, label, client)
            try {
                if (reuseClient != null) {
                    Log.i(TAG, "Reusing live SSH connection to $label to attach session '$sessionName' (no new dial)")
                    sessionManager.storeReuseConfig(sessionId, profileId, sshSessionMgr)
                } else {
                    // Route through the profile's tunnel / proxy (see addSshTabForProfile).
                    val proxy = connectionRepository.getById(profileId)
                        ?.let { tunnelResolver.havenProxy(it) }
                    var verifiedInKex = false
                    var rejectedChanged: Boolean? = null
                    val hostKeyEntry = try {
                        withContext(Dispatchers.IO) {
                            client.connect(
                                config,
                                proxy = proxy,
                                trustedHostCaKeys = hostKeyVerifier.trustedHostCaKeys(),
                                hostKeyGate = { entry ->
                                    when (hostKeyVerifier.verify(entry)) {
                                        is HostKeyResult.Trusted -> verifiedInKex = true
                                        is HostKeyResult.NewHost -> {
                                            rejectedChanged = false
                                            throw sh.haven.core.ssh.SshHostKeyRejectedException(entry)
                                        }
                                        is HostKeyResult.KeyChanged -> {
                                            rejectedChanged = true
                                            throw sh.haven.core.ssh.SshHostKeyRejectedException(entry)
                                        }
                                    }
                                },
                            )
                        }
                    } catch (_: sh.haven.core.ssh.SshHostKeyRejectedException) {
                        client.disconnect()
                        sessionManager.removeSession(sessionId)
                        _newTabMessage.value = appContext.getString(
                            if (rejectedChanged == true) R.string.terminal_new_tab_host_key_changed else R.string.terminal_new_tab_host_key_unknown,
                            "${config.host}:${config.port}",
                        )
                        _newTabLoading.value = false
                        return@launch
                    }
                    if (!verifiedInKex) {
                        when (if (hostKeyEntry == null) HostKeyResult.Trusted else hostKeyVerifier.verify(hostKeyEntry)) {
                            is HostKeyResult.Trusted -> {}
                            is HostKeyResult.NewHost -> {
                                client.disconnect()
                                sessionManager.removeSession(sessionId)
                                _newTabMessage.value = appContext.getString(
                                    R.string.terminal_new_tab_host_key_unknown,
                                    "${config.host}:${config.port}",
                                )
                                _newTabLoading.value = false
                                return@launch
                            }
                            is HostKeyResult.KeyChanged -> {
                                client.disconnect()
                                sessionManager.removeSession(sessionId)
                                _newTabMessage.value = appContext.getString(
                                    R.string.terminal_new_tab_host_key_changed,
                                    "${config.host}:${config.port}",
                                )
                                _newTabLoading.value = false
                                return@launch
                            }
                        }
                    }
                    sessionManager.storeConnectionConfig(sessionId, config, sshSessionMgr)
                    // Re-resolve the profile's tunnel / proxy on auto-reconnect.
                    sessionManager.setReconnectProxyProvider(sessionId) {
                        connectionRepository.getById(profileId)?.let { tunnelResolver.havenProxy(it) }
                    }
                }
                sessionManager.setChosenSessionName(sessionId, sessionName)
                finishNewSshTab(sessionId)
            } catch (e: Exception) {
                Log.e(TAG, "openRemoteSession failed", e)
                sessionManager.removeSession(sessionId)
                _newTabMessage.value = appContext.getString(
                    R.string.terminal_new_tab_connection_failed,
                    e.message ?: e.javaClass.simpleName,
                )
            } finally {
                _newTabLoading.value = false
            }
        }
    }

    /**
     * "Plain shell" path from the new-tab picker — finish the SSH side
     * for [sessionId] without invoking the configured session manager.
     * Mirrors [sh.haven.feature.connections.ConnectionsViewModel.onPlainShellSelected]
     * for the long-press-tab flow, so a one-off bare bash on a tmux
     * profile is reachable from either entry point.
     */
    fun onNewTabPlainShellSelected(sessionId: String) {
        _newTabSessionPicker.value = null
        viewModelScope.launch {
            _newTabLoading.value = true
            try {
                sessionManager.setBypassSessionManager(sessionId, true)
                sessionManager.setChosenSessionName(sessionId, "shell")
                finishNewSshTab(sessionId)
            } catch (e: Exception) {
                Log.e(TAG, "onNewTabPlainShellSelected failed", e)
                sessionManager.closeShellOrRemoveSession(sessionId)
                _newTabMessage.value = appContext.getString(
                    R.string.terminal_new_tab_shell_failed,
                    e.message ?: e.javaClass.simpleName,
                )
            } finally {
                _newTabLoading.value = false
            }
        }
    }

    fun onNewTabSessionSelected(sessionId: String, sessionName: String?) {
        val remoteNames = _newTabSessionPicker.value?.sessionNames ?: emptyList()
        _newTabSessionPicker.value = null
        viewModelScope.launch {
            _newTabLoading.value = true
            try {
                val effectiveName = sessionName ?: generateUniqueSessionName(
                    sessionManager.getSession(sessionId)?.label ?: sessionId.take(8),
                    remoteNames,
                )
                sessionManager.setChosenSessionName(sessionId, effectiveName)
                finishNewSshTab(sessionId)
            } catch (e: Exception) {
                Log.e(TAG, "onNewTabSessionSelected failed", e)
                sessionManager.closeShellOrRemoveSession(sessionId)
                _newTabMessage.value = appContext.getString(
                    R.string.terminal_new_tab_shell_failed,
                    e.message ?: e.javaClass.simpleName,
                )
            } finally {
                _newTabLoading.value = false
            }
        }
    }

    private fun generateUniqueSessionName(label: String, remoteNames: List<String>): String {
        val base = sanitizeSessionName(label)
        val existing = remoteNames.toSet()
        if (base !in existing) return base
        var i = 2
        while ("$base-$i" in existing) i++
        return "$base-$i"
    }

    fun killRemoteSession(sessionName: String) {
        val sel = _newTabSessionPicker.value ?: return
        // Session names come from server-controlled `tmux ls`/`screen -ls` output
        // and a free-form rename field; sanitize before they reach the `sh -c '…'`
        // command template, mirroring buildSessionManagerCommand. (#208 finding 5)
        if (sel.manager.killCommand == null) return
        val session = sessionManager.getSession(sel.sessionId) ?: return

        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val killCmd = sel.manager.killCommandOn(session.client, sanitizeSessionName(sessionName))
                        ?: return@withContext
                    session.client.execCommand(killCmd)
                }
                val listCmd = sel.manager.listCommandOn(session.client) ?: return@launch
                val updated = withContext(Dispatchers.IO) {
                    try {
                        val result = session.client.execCommand(listCmd)
                        if (result.exitStatus == 0) {
                            SessionManager.parseSessionList(sel.manager, result.stdout)
                        } else emptyList()
                    } catch (_: Exception) {
                        emptyList()
                    }
                }
                if (updated.isNotEmpty()) {
                    _newTabSessionPicker.value = sel.copy(sessionNames = updated)
                } else {
                    _newTabSessionPicker.value = null
                }
            } catch (e: Exception) {
                Log.e(TAG, "killRemoteSession failed", e)
            }
        }
    }

    fun renameRemoteSession(oldName: String, newName: String) {
        val sel = _newTabSessionPicker.value ?: return
        // Sanitize both names before they hit the rename command template — the
        // new name is free-form user input, the old name is server-listed. (#208 #5)
        val renameCmd = sel.manager.renameCommand?.invoke(
            sanitizeSessionName(oldName), sanitizeSessionName(newName),
        ) ?: return
        val session = sessionManager.getSession(sel.sessionId) ?: return

        viewModelScope.launch {
            try {
                val renameResult = withContext(Dispatchers.IO) {
                    session.client.execCommand(renameCmd)
                }
                val renameSucceeded = renameResult.exitStatus == 0
                val renameError = if (!renameSucceeded) {
                    Log.w(TAG, "renameRemoteSession failed: exit=${renameResult.exitStatus} stderr='${renameResult.stderr}'")

                    renameResult.stderr.ifBlank { "Rename failed (exit ${renameResult.exitStatus})" }
                } else null
                // Give the session manager a moment to propagate the rename
                kotlinx.coroutines.delay(500)
                val listCmd = sel.manager.listCommandOn(session.client) ?: return@launch
                val updated = withContext(Dispatchers.IO) {
                    try {
                        val result = session.client.execCommand(listCmd)
                        if (result.exitStatus == 0) {
                            SessionManager.parseSessionList(sel.manager, result.stdout)
                        } else emptyList()
                    } catch (_: Exception) {
                        emptyList()
                    }
                }
                if (renameSucceeded) {
                    propagateSessionRename(sel.profileId, oldName, newName)
                }
                if (updated.isNotEmpty()) {
                    _newTabSessionPicker.value = sel.copy(sessionNames = updated, error = renameError)
                } else {
                    _newTabSessionPicker.value = null
                }
            } catch (e: Exception) {
                Log.e(TAG, "renameRemoteSession failed", e)
            }
        }
    }

    /**
     * Returns the current chosen session name if the tab's underlying SSH
     * session is wrapped in a session manager (tmux/zellij/screen/byobu) that
     * supports rename. Null if there's nothing to rename — used by the long-
     * press menu to decide whether to surface the Rename action.
     */
    fun renameableSessionName(sessionId: String): String? {
        val s = sessionManager.getSession(sessionId) ?: return null
        val name = s.chosenSessionName?.takeIf { it.isNotBlank() } ?: return null
        if (s.sessionManager.renameCommand == null) return null
        return name
    }

    /**
     * Three-layer "where am I?" snapshot for a live terminal tab:
     * door (connection card), path (transport), room (multiplexer session).
     */
    data class ConnectionWhereabouts(
        val sessionId: String,
        /** Door — connection profile label. */
        val doorLabel: String,
        val doorId: String,
        val doorHost: String,
        val doorUser: String,
        /** Path — SSH / Mosh / Eternal Terminal / … */
        val pathTransport: String,
        val pathDetail: String,
        /** Room — live multiplexer / tab session name when known. */
        val roomName: String?,
        /** Room the card's remoteCommand is pinned to (if any). */
        val roomPinnedOnCard: String?,
        /** True when live room differs from the card pin. */
        val roomMismatch: Boolean,
        val summaryText: String,
    )

    /**
     * Draft for "Save connection" — pin the live multiplexer session onto a
     * connection profile (name editable, id stable), with door/path/room context.
     */
    data class SaveConnectionUi(
        val draft: SaveConnectionFromSession.Draft,
        val sourceProfileId: String,
        val doorLabel: String,
        val pathTransport: String,
        val roomName: String,
        val roomPinnedOnCard: String?,
        val roomMismatch: Boolean,
    )

    private val _saveConnectionUi = MutableStateFlow<SaveConnectionUi?>(null)
    val saveConnectionUi: StateFlow<SaveConnectionUi?> = _saveConnectionUi.asStateFlow()

    private val _whereaboutsUi = MutableStateFlow<ConnectionWhereabouts?>(null)
    val whereaboutsUi: StateFlow<ConnectionWhereabouts?> = _whereaboutsUi.asStateFlow()

    fun dismissSaveConnection() {
        _saveConnectionUi.value = null
    }

    fun dismissWhereabouts() {
        _whereaboutsUi.value = null
    }

    private val _sessionSecurityUi = MutableStateFlow<SessionSecurityUi?>(null)
    val sessionSecurityUi: StateFlow<SessionSecurityUi?> = _sessionSecurityUi.asStateFlow()

    /** Session security is available for live SSH tabs (whose connection exposes negotiated crypto). */
    fun canShowSessionSecurity(sessionId: String): Boolean =
        sessionManager.getSession(sessionId) != null

    fun beginShowSessionSecurity(sessionId: String) {
        val ssh = sessionManager.getSession(sessionId) ?: return
        _sessionSecurityUi.value = SessionSecurityUi(
            sessionId = sessionId,
            label = ssh.label,
            negotiated = ssh.client.negotiatedCrypto,
        )
    }

    fun dismissSessionSecurity() {
        _sessionSecurityUi.value = null
    }

    fun runServerCryptoAudit(sessionId: String) {
        val current = _sessionSecurityUi.value ?: return
        if (current.sessionId != sessionId || current.auditing) return
        _sessionSecurityUi.value = current.copy(auditing = true, auditError = null)
        viewModelScope.launch {
            val ssh = sessionManager.getSession(sessionId)
            val negotiated = ssh?.client?.negotiatedCrypto ?: current.negotiated
            val stdout = sessionManager.execCommandOnSession(
                sessionId = sessionId,
                command = sh.haven.core.ssh.SshCryptoAudit.SERVER_AUDIT_COMMAND,
                timeoutMs = 10_000L,
            )
            val latest = _sessionSecurityUi.value
            if (latest == null || latest.sessionId != sessionId) return@launch
            if (stdout == null) {
                _sessionSecurityUi.value = latest.copy(
                    negotiated = negotiated,
                    auditing = false,
                    auditError = appContext.getString(R.string.terminal_security_audit_failed),
                )
            } else {
                val report = sh.haven.core.ssh.SshCryptoAudit.parseServerCryptoAudit(stdout, negotiated)
                _sessionSecurityUi.value = latest.copy(
                    negotiated = negotiated,
                    auditing = false,
                    serverReport = report,
                    auditError = null,
                )
            }
        }
    }

    /** Details is available for any SSH-family terminal tab. */
    fun canShowDetails(sessionId: String): Boolean {
        val tab = _tabs.value.find { it.sessionId == sessionId } ?: return false
        return tab.transportType in setOf("SSH", "MOSH", "ET")
    }

    /**
     * Whether the tab menu should offer Save connection. Cheap sync check;
     * full validation runs in [beginSaveConnection].
     */
    fun canSaveConnection(sessionId: String): Boolean {
        val ssh = sessionManager.getSession(sessionId)
        if (ssh != null &&
            ssh.sessionManager != SessionManager.NONE &&
            !ssh.chosenSessionName.isNullOrBlank()
        ) {
            return true
        }
        val tab = _tabs.value.find { it.sessionId == sessionId } ?: return false
        return tab.transportType in setOf("SSH", "MOSH", "ET")
    }

    /** Open the Details (where am I?) dialog for [sessionId]. */
    fun beginShowDetails(sessionId: String) {
        viewModelScope.launch {
            val w = buildWhereabouts(sessionId)
            if (w == null) {
                _newTabMessage.value =
                    appContext.getString(R.string.terminal_details_unavailable)
                return@launch
            }
            _whereaboutsUi.value = w
        }
    }

    /** Open the Save connection confirm dialog for [sessionId]. */
    fun beginSaveConnection(sessionId: String) {
        viewModelScope.launch {
            val pin = resolveSavePin(sessionId)
            if (pin == null) {
                _newTabMessage.value =
                    appContext.getString(R.string.terminal_save_connection_need_session)
                return@launch
            }
            val (source, sessionName, manager) = pin
            val existing = withContext(Dispatchers.IO) { connectionRepository.getAll() }
            // Prefer card label as default name when pinning the same room already
            // on the card; otherwise use the live room name (clearer for new pins).
            val cardPin = SaveConnectionFromSession.sessionNameFromRemoteCommand(source.remoteCommand)
            val defaultLabel = when {
                cardPin != null && cardPin == sessionName && source.label.isNotBlank() -> source.label
                else -> sessionName
            }
            val draft = SaveConnectionFromSession.draft(
                source = source,
                sessionName = sessionName,
                manager = manager,
                existing = existing,
                defaultLabel = defaultLabel,
            )
            if (draft == null) {
                _newTabMessage.value =
                    appContext.getString(R.string.terminal_save_connection_need_session)
                return@launch
            }
            val tab = _tabs.value.find { it.sessionId == sessionId }
            val path = formatTransport(tab?.transportType, source)
            val mismatch = cardPin != null && cardPin != sessionName
            _saveConnectionUi.value = SaveConnectionUi(
                draft = draft,
                sourceProfileId = source.id,
                doorLabel = source.label,
                pathTransport = path,
                roomName = sessionName,
                roomPinnedOnCard = cardPin,
                roomMismatch = mismatch,
            )
        }
    }

    private suspend fun buildWhereabouts(sessionId: String): ConnectionWhereabouts? {
        val tab = _tabs.value.find { it.sessionId == sessionId } ?: return null
        if (tab.transportType !in setOf("SSH", "MOSH", "ET")) return null
        val profile = withContext(Dispatchers.IO) {
            connectionRepository.getById(tab.profileId)
        } ?: return null
        val ssh = sessionManager.getSession(sessionId)
        val liveRoom = ssh?.chosenSessionName?.takeIf { it.isNotBlank() }
            ?: SaveConnectionFromSession.sessionNameFromRemoteCommand(profile.remoteCommand)
            ?: profile.lastSessionName?.split("|")?.map { it.trim() }?.filter { it.isNotEmpty() }?.singleOrNull()
            ?: tab.label.takeIf { it.isNotBlank() && it != profile.label }
        val pinned = SaveConnectionFromSession.sessionNameFromRemoteCommand(profile.remoteCommand)
        val path = formatTransport(tab.transportType, profile)
        val pathDetail = buildString {
            append(profile.username)
            append('@')
            append(profile.host)
            append(':')
            append(profile.port)
            when {
                profile.useEternalTerminal -> append(" · etPort ").append(profile.etPort)
                profile.useMosh -> append(" · mosh")
            }
            if (!profile.remoteCommand.isNullOrBlank()) {
                append("\nremoteCommand: ").append(profile.remoteCommand)
            }
        }
        val mismatch = pinned != null && liveRoom != null &&
            SessionManager.sanitizeSessionName(pinned) != SessionManager.sanitizeSessionName(liveRoom)
        val summary = buildString {
            appendLine("DOOR (card)")
            appendLine("  ${profile.label}")
            appendLine("  id ${profile.id}")
            appendLine("  ${profile.username}@${profile.host}:${profile.port}")
            appendLine()
            appendLine("PATH (transport)")
            appendLine("  $path")
            appendLine("  ${profile.username}@${profile.host}:${profile.port}")
            when {
                profile.useEternalTerminal -> appendLine("  etPort ${profile.etPort}")
                profile.useMosh -> appendLine("  mosh")
            }
            appendLine()
            appendLine("ROOM (session)")
            appendLine("  live: ${liveRoom ?: "— unknown —"}")
            appendLine("  card pin: ${pinned ?: "— none —"}")
            if (mismatch) appendLine("  ⚠ live room differs from card pin")
        }.trimEnd()
        return ConnectionWhereabouts(
            sessionId = sessionId,
            doorLabel = profile.label,
            doorId = profile.id,
            doorHost = profile.host,
            doorUser = profile.username,
            pathTransport = path,
            pathDetail = pathDetail,
            roomName = liveRoom,
            roomPinnedOnCard = pinned,
            roomMismatch = mismatch,
            summaryText = summary,
        )
    }

    private fun formatTransport(
        transportType: String?,
        profile: sh.haven.core.data.db.entities.ConnectionProfile,
    ): String = when (transportType) {
        "ET" -> "Eternal Terminal"
        "MOSH" -> "Mosh"
        "GUEST" -> "Linux Guest"
        "TELNET" -> "Telnet"
        "SSH" -> when {
            profile.useEternalTerminal -> "Eternal Terminal"
            profile.useMosh -> "Mosh"
            else -> "SSH"
        }
        else -> transportType ?: when {
            profile.useEternalTerminal -> "Eternal Terminal"
            profile.useMosh -> "Mosh"
            else -> "SSH"
        }
    }

    /**
     * Persist the draft with the user-edited [displayName]. Upserts by
     * label+host+user so a second save with the same name updates the pin.
     */
    fun confirmSaveConnection(displayName: String) {
        val ui = _saveConnectionUi.value ?: return
        viewModelScope.launch {
            val source = withContext(Dispatchers.IO) {
                connectionRepository.getById(ui.sourceProfileId)
            } ?: run {
                _saveConnectionUi.value = null
                return@launch
            }
            val existing = withContext(Dispatchers.IO) { connectionRepository.getAll() }
            val result = SaveConnectionFromSession.build(
                source = source,
                displayName = displayName,
                sessionName = ui.draft.sessionName,
                manager = ui.draft.sessionManager,
                existing = existing,
                preferredId = ui.draft.profileId,
            )
            if (result == null) {
                _newTabMessage.value =
                    appContext.getString(R.string.terminal_save_connection_need_session)
                _saveConnectionUi.value = null
                return@launch
            }
            withContext(Dispatchers.IO) { connectionRepository.save(result.profile) }
            _saveConnectionUi.value = null
            val msgRes = if (result.created) {
                R.string.terminal_save_connection_saved
            } else {
                R.string.terminal_save_connection_updated
            }
            _newTabMessage.value = appContext.getString(msgRes, result.profile.label)
        }
    }

    /**
     * Manager to use when writing a pin. Never [SessionManager.NONE] — a save
     * always needs a real attach command. Global pref NONE still defaults to
     * tmux (most common), otherwise dogfood of remoteCommand / plain-shell
     * profiles falsely shows "attach a multiplexer first" while already inside one.
     */
    private suspend fun resolveManagerForPin(source: sh.haven.core.data.db.entities.ConnectionProfile): SessionManager {
        SaveConnectionFromSession.parseSessionManager(source.sessionManager)
            ?.takeIf { it != SessionManager.NONE }
            ?.let { return it }
        return try {
            val pref = SessionManager.valueOf(preferencesRepository.sessionManager.first().name)
            if (pref == SessionManager.NONE) SessionManager.TMUX else pref
        } catch (_: IllegalArgumentException) {
            SessionManager.TMUX
        }
    }

    /**
     * Resolve the multiplexer session to pin from a live terminal tab.
     * Prefers an SSH [SessionManager] attach; falls back to profile
     * remoteCommand / lastSessionName / tab label (Mosh/ET + remoteCommand).
     */
    private suspend fun resolveSavePin(
        sessionId: String,
    ): Triple<sh.haven.core.data.db.entities.ConnectionProfile, String, SessionManager>? {
        val tab = _tabs.value.find { it.sessionId == sessionId }
        val ssh = sessionManager.getSession(sessionId)
        // Mosh/ET tabs don't live in SshSessionManager — profileId is only on the tab.
        val profileId = tab?.profileId ?: ssh?.profileId ?: return null
        val source = withContext(Dispatchers.IO) {
            connectionRepository.getById(profileId)
        } ?: return null
        if (!source.isSsh) return null

        if (ssh != null &&
            ssh.sessionManager != SessionManager.NONE &&
            !ssh.chosenSessionName.isNullOrBlank()
        ) {
            return Triple(source, ssh.chosenSessionName!!, ssh.sessionManager)
        }

        val mgr = resolveManagerForPin(source)

        // remoteCommand pin (incl. Mosh/ET profiles that skip SessionManager)
        SaveConnectionFromSession.sessionNameFromRemoteCommand(source.remoteCommand)?.let { name ->
            return Triple(source, name, mgr)
        }

        // lastSessionName: single, or pick the part matching the tab label
        val lastParts = source.lastSessionName
            ?.split("|")
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        if (lastParts.size == 1) {
            return Triple(source, lastParts[0], mgr)
        }
        val tabLabel = tab?.label?.trim().orEmpty()
        if (lastParts.size > 1 && tabLabel.isNotEmpty()) {
            val match = lastParts.firstOrNull {
                it == tabLabel || SessionManager.sanitizeSessionName(it) ==
                    SessionManager.sanitizeSessionName(tabLabel)
            }
            if (match != null) return Triple(source, match, mgr)
        }

        // Tab label last resort (often equals the multiplexer / role name)
        if (tabLabel.isNotEmpty()) {
            val san = SessionManager.sanitizeSessionName(tabLabel)
            if (san.isNotBlank()) return Triple(source, san, mgr)
        }
        return null
    }

    /**
     * Rename the tmux/zellij/screen session backing a connected tab — no need
     * to open a duplicate session via the picker. On success, propagates the
     * new name to the profile's lastSessionName + chosenSessionName + tab label.
     */
    fun renameAttachedSession(sessionId: String, newName: String) {
        // Every guard failure is surfaced: a silent return here reads as the dialog
        // ignoring the rename, and leaves the user with nothing to act on.
        val s = sessionManager.getSession(sessionId)
        if (s == null) {
            Log.w(TAG, "renameAttachedSession: no live session for $sessionId (disconnected or tab closed)")
            _newTabMessage.value = "Can't rename: that session is no longer connected."
            return
        }
        val oldName = s.chosenSessionName?.takeIf { it.isNotBlank() }
        if (oldName == null) {
            Log.w(TAG, "renameAttachedSession: chosenSessionName is unset for $sessionId")
            _newTabMessage.value = "Can't rename: the remote session name was lost. Reconnect and try again."
            return
        }
        // Sanitize before the rename template; newName is free-form input. (#208 #5)
        val cmd = s.sessionManager.renameCommand?.invoke(
            sanitizeSessionName(oldName), sanitizeSessionName(newName),
        )
        if (cmd == null) {
            Log.w(TAG, "renameAttachedSession: no rename template for this session type (id=$sessionId)")
            _newTabMessage.value = "Can't rename: this session type doesn't support renames."
            return
        }
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { s.client.execCommand(cmd) }
                if (result.exitStatus != 0) {
                    Log.w(TAG, "renameAttachedSession failed: exit=${result.exitStatus} stderr='${result.stderr}'")
                    _newTabMessage.value = result.stderr.ifBlank { "Rename failed (exit ${result.exitStatus})" }
                    return@launch
                }
                propagateSessionRename(s.profileId, oldName, newName)
            } catch (e: Exception) {
                Log.e(TAG, "renameAttachedSession failed", e)
                _newTabMessage.value = "Failed to rename session: ${e.message}"
            }
        }
    }

    /**
     * After a successful remote rename, update the cached session name everywhere
     * Haven still references the old name: the profile's stored `lastSessionName`
     * (used for restore-on-reconnect), and any live SSH session record on this
     * profile whose `chosenSessionName` matches. Tab labels follow via syncSessions.
     */
    private suspend fun propagateSessionRename(profileId: String, oldName: String, newName: String) {
        val oldSan = sanitizeSessionName(oldName)
        val newSan = sanitizeSessionName(newName)
        if (oldSan == newSan) return
        val profile = connectionRepository.getById(profileId) ?: return
        profile.lastSessionName?.takeIf { it.isNotBlank() }?.let { current ->
            val parts = current.split("|")
            if (oldSan in parts) {
                val updated = parts.map { if (it == oldSan) newSan else it }.joinToString("|")
                if (updated != current) connectionRepository.save(profile.copy(lastSessionName = updated))
            }
        }
        sessionManager.sessions.value.values
            .filter { it.profileId == profileId && sanitizeSessionName(it.chosenSessionName ?: "") == oldSan }
            .forEach { sessionManager.setChosenSessionName(it.sessionId, newName) }
    }

    private fun sanitizeSessionName(name: String): String =
        SessionManager.sanitizeSessionName(name)

    fun dismissNewTabSessionPicker() {
        val sel = _newTabSessionPicker.value ?: return
        _newTabSessionPicker.value = null
        sessionManager.closeShellOrRemoveSession(sel.sessionId)
    }

    private suspend fun finishNewSshTab(sessionId: String) {
        // Await a definitive shell outcome (same contract as ConnectionsViewModel
        // .finishConnect): only add + select the tab on a confirmed live shell;
        // on an immediate shell-close show a clear, navigation-surviving error
        // instead of leaving a blank tab / stranding on another. (#215 follow-up)
        var outcome = withContext(Dispatchers.IO) {
            sessionManager.openShellAndAwaitReady(sessionId)
        }
        // #888: when a reused SSH connection hits OpenSSH's MaxSessions cap (10
        // by default), dial an overflow SshClient for this tab (unless auth
        // requires an interactive FIDO touch that TerminalScreen cannot prompt)
        // so tab #11+ opens cleanly and subsequent tabs ride the new client.
        if (outcome is sh.haven.core.ssh.ShellOutcome.Failed &&
            outcome.channelRejected &&
            sessionManager.isClientShared(sessionId)
        ) {
            outcome = retryShellOnOverflowClient(sessionId) ?: outcome
        }
        when (outcome) {
            is sh.haven.core.ssh.ShellOutcome.Ready -> {
                sessionManager.updateStatus(sessionId, SessionState.Status.CONNECTED)
                syncSessions()
                selectTabBySessionId(sessionId)
            }
            is sh.haven.core.ssh.ShellOutcome.ShellClosed -> {
                sessionManager.closeShellOrRemoveSession(sessionId)
                userMessageBus.error("Shell closed — is your session manager (tmux/zellij/screen) installed on this host?")
            }
            is sh.haven.core.ssh.ShellOutcome.Failed -> {
                sessionManager.closeShellOrRemoveSession(sessionId)
                userMessageBus.error(outcome.reason.ifBlank { "Failed to open the remote shell" })
            }
        }
    }

    private suspend fun retryShellOnOverflowClient(sessionId: String): sh.haven.core.ssh.ShellOutcome? {
        dialOverflowClientForSession(sessionId) ?: return null
        return try {
            withContext(Dispatchers.IO) {
                sessionManager.openShellAndAwaitReady(sessionId)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Overflow SSH shell open failed for $sessionId: ${e.message}")
            null
        }
    }

    private suspend fun dialOverflowClientForSession(sessionId: String): SshClient? {
        val current = sessionManager.getSession(sessionId) ?: return null
        val profileId = current.profileId
        val (config, sshSessionMgr) = sessionManager.getConnectionConfigForProfile(profileId) ?: return null
        if (config.authMethod.containsFidoKey()) return null
        val overflowClient = sshClientFactory()
        return try {
            Log.i(TAG, "Shared SSH client reached MaxSessions for ${LogRedact.of(current.label)} — dialing overflow client (#888)")
            val proxy = connectionRepository.getById(profileId)?.let { tunnelResolver.havenProxy(it) }
            var verifiedInKex = false
            val hostKeyEntry = withContext(Dispatchers.IO) {
                overflowClient.connect(
                    config,
                    proxy = proxy,
                    trustedHostCaKeys = hostKeyVerifier.trustedHostCaKeys(),
                    hostKeyGate = { entry ->
                        if (hostKeyVerifier.verify(entry) !is HostKeyResult.Trusted) {
                            throw sh.haven.core.ssh.SshHostKeyRejectedException(entry)
                        }
                        verifiedInKex = true
                    },
                )
            }
            if (!verifiedInKex) {
                val hkResult = if (hostKeyEntry == null) HostKeyResult.Trusted else hostKeyVerifier.verify(hostKeyEntry)
                if (hkResult !is HostKeyResult.Trusted) {
                    overflowClient.disconnect()
                    return null
                }
            }
            val chosenName = current.chosenSessionName
            val bypassMgr = current.bypassSessionManager
            sessionManager.replaceSessionClient(sessionId, overflowClient)
            sessionManager.storeConnectionConfig(sessionId, config, sshSessionMgr)
            if (chosenName != null) sessionManager.setChosenSessionName(sessionId, chosenName)
            if (bypassMgr) sessionManager.setBypassSessionManager(sessionId, true)
            sessionManager.setReconnectProxyProvider(sessionId) {
                connectionRepository.getById(profileId)?.let { tunnelResolver.havenProxy(it) }
            }
            overflowClient
        } catch (e: Exception) {
            Log.w(TAG, "Overflow SSH client dial failed for $sessionId: ${e.message}")
            runCatching { overflowClient.disconnect() }
            null
        }
    }

    // --- Bidirectional Mutiny Desktop Peering (Slice 2B) ---

    val pairedMutinyPeers: StateFlow<List<sh.haven.core.data.agent.PairedMutinyPeer>> =
        pairedMutinyPeerRepository?.peers ?: MutableStateFlow(emptyList())

    data class MutinyPaneDriverState(
        val peer: sh.haven.core.data.agent.PairedMutinyPeer,
        val paneId: Long,
        val title: String,
        val screenText: String,
        val loading: Boolean = false,
    )

    private val _mutinySessionTree = MutableStateFlow<sh.haven.core.tunnel.mutiny.MutinySessionTree?>(null)
    val mutinySessionTree: StateFlow<sh.haven.core.tunnel.mutiny.MutinySessionTree?> = _mutinySessionTree.asStateFlow()

    private val _mutinyTreeLoading = MutableStateFlow(false)
    val mutinyTreeLoading: StateFlow<Boolean> = _mutinyTreeLoading.asStateFlow()

    private val _mutinyPaneDriver = MutableStateFlow<MutinyPaneDriverState?>(null)
    val mutinyPaneDriver: StateFlow<MutinyPaneDriverState?> = _mutinyPaneDriver.asStateFlow()
    private val mutinyPaneRequestGate = MutinyPaneRequestGate()

    private fun postInfoMessage(text: String) {
        userMessageBus.emit(
            sh.haven.core.data.message.UserMessage(
                text = text,
                severity = sh.haven.core.data.message.UserMessage.Severity.INFO,
            ),
        )
    }

    fun loadMutinySessionTree(peerIdOrLabel: String = "", refresh: Boolean = true) {
        val client = mutinyPeerClient ?: return
        viewModelScope.launch {
            _mutinyTreeLoading.value = true
            runCatching { client.getSessionTree(peerIdOrLabel, refresh) }
                .onSuccess { _mutinySessionTree.value = it }
                .onFailure { userMessageBus.error(it.message ?: "Mutiny session tree failed") }
            _mutinyTreeLoading.value = false
        }
    }

    fun dismissMutinySessionTree() {
        _mutinySessionTree.value = null
    }

    fun handoffTabToMutiny(sessionId: String, peerIdOrLabel: String = "") {
        val client = mutinyPeerClient ?: return
        val tab = _tabs.value.firstOrNull { it.sessionId == sessionId }
        val sshSession = sessionManager.getSession(sessionId)
        val muxName = sshSession?.chosenSessionName?.takeIf { it.isNotBlank() }
            ?: tab?.multiplexerName?.takeIf { it.isNotBlank() }
        val muxKind = sshSession?.sessionManager?.name?.lowercase()?.let {
            if ("zellij" in it) "zellij" else "tmux"
        } ?: "tmux"
        viewModelScope.launch {
            val result = runCatching {
                if (muxName != null) {
                    client.openSession(peerIdOrLabel = peerIdOrLabel, name = muxName, kind = muxKind, mode = "tab")
                    muxName
                } else {
                    val cwd = tab?.cwd?.value
                    client.spawnPane(peerIdOrLabel = peerIdOrLabel, mode = "tab", cwd = cwd)
                    tab?.label ?: "tab"
                }
            }
            result.fold(
                onSuccess = { opened -> postInfoMessage("Opened '$opened' in Mutiny") },
                onFailure = { err -> userMessageBus.error(err.message ?: "Mutiny handoff failed") },
            )
        }
    }

    fun attachMutinyMuxSession(
        peer: sh.haven.core.data.agent.PairedMutinyPeer,
        mux: sh.haven.core.tunnel.mutiny.MutinyMuxSession,
        fallbackProfileId: String?,
    ) {
        viewModelScope.launch {
            val target = resolveMutinyAttachTarget(connectionRepository, peer, mux, fallbackProfileId)
            if (target == null) {
                val host = mux.host?.trim().orEmpty()
                if (host.isNotEmpty()) {
                    userMessageBus.error("No SSH profile matches '${mux.host}' for ${mux.muxKind} session '${mux.name}'")
                } else {
                    userMessageBus.error("Set a default SSH profile on '${peer.label}' or open from an active SSH tab")
                }
                return@launch
            }
            openRemoteSession(target.profileId, mux.name, target.sessionManager)
        }
    }

    fun openMutinyRemotePane(
        peer: sh.haven.core.data.agent.PairedMutinyPeer,
        paneId: Long,
        title: String,
    ) {
        val client = mutinyPeerClient ?: return
        val request = mutinyPaneRequestGate.next()
        _mutinyPaneDriver.value = MutinyPaneDriverState(
            peer = peer,
            paneId = paneId,
            title = title,
            screenText = "",
            loading = true,
        )
        viewModelScope.launch {
            runCatching { client.readPaneSnapshot(peer.id, paneId, maxLines = 80) }
                .onSuccess { snap ->
                    if (mutinyPaneRequestGate.isCurrent(request)) {
                        _mutinyPaneDriver.value = MutinyPaneDriverState(
                            peer = peer,
                            paneId = paneId,
                            title = snap.title.ifBlank { title },
                            screenText = snap.screenText,
                            loading = false,
                        )
                    }
                }
                .onFailure { err ->
                    if (mutinyPaneRequestGate.isCurrent(request)) {
                        _mutinyPaneDriver.value = _mutinyPaneDriver.value?.copy(
                            screenText = "Error: ${err.message}",
                            loading = false,
                        )
                    }
                }
        }
    }

    fun refreshMutinyRemotePane() {
        val current = _mutinyPaneDriver.value ?: return
        openMutinyRemotePane(current.peer, current.paneId, current.title)
    }

    fun sendMutinyRemotePaneInput(text: String?, keys: List<String> = emptyList()) {
        val client = mutinyPeerClient ?: return
        val current = _mutinyPaneDriver.value ?: return
        val request = mutinyPaneRequestGate.next()
        viewModelScope.launch {
            runCatching {
                client.sendTerminalInput(
                    peerIdOrLabel = current.peer.id,
                    paneId = current.paneId,
                    text = text,
                    keys = keys,
                    returnSnapshot = true,
                ) ?: client.readPaneSnapshot(current.peer.id, current.paneId, maxLines = 80)
            }.onSuccess { snap ->
                if (mutinyPaneRequestGate.isCurrent(request)) {
                    _mutinyPaneDriver.value = current.copy(
                        title = snap.title.ifBlank { current.title },
                        screenText = snap.screenText,
                        loading = false,
                    )
                }
            }.onFailure { err ->
                userMessageBus.error(err.message ?: "Mutiny input failed")
            }
        }
    }

    data class SharedMutinyOffer(
        val sessionId: String,
        val label: String,
        val url: String,
        val sessionName: String,
        val tunnelConfigId: String?,
        val sshProfileId: String,
        val isRemoteLoopback: Boolean,
        val port: Int,
    )

    private val _sharedMutinyOffer = MutableStateFlow<SharedMutinyOffer?>(null)
    val sharedMutinyOffer: StateFlow<SharedMutinyOffer?> = _sharedMutinyOffer.asStateFlow()

    private val dismissedMutinyOfferUrls = mutableSetOf<String>()
    private val probedSharedSessions = mutableSetOf<String>()

    private fun probeAndAdvertiseSharedTmuxPeer(
        sessionId: String,
        profileId: String,
        muxSessionName: String,
    ) {
        if (!probedSharedSessions.add(sessionId)) return
        val repo = pairedMutinyPeerRepository ?: return
        viewModelScope.launch(Dispatchers.IO) {
            // Brief settle so the tmux server and near reverse-tunnel carrier are live.
            kotlinx.coroutines.delay(1_200)
            val near = mcpStatusHolder?.nearCarrier?.value
            val havenUrl = when {
                near != null && near.active && near.profileId == profileId ->
                    "http://127.0.0.1:${near.remotePort}/mcp"
                else -> mcpStatusHolder?.tunnelEndpointUrl?.value
            }
            val cmd = sh.haven.core.tunnel.mutiny.SharedSessionBeacon.buildTmuxProbeAndAdvertiseCommand(
                havenUrl = havenUrl,
                havenLabel = android.os.Build.MODEL ?: "Haven",
            )
            val stdout = sessionManager.execCommandOnSession(sessionId, cmd) ?: return@launch
            val advertised = sh.haven.core.tunnel.mutiny.SharedSessionBeacon.parseMutinyBeaconOutput(stdout)
                ?: return@launch
            if (advertised.url in dismissedMutinyOfferUrls) return@launch
            val existing = runCatching { repo.getAll() }.getOrDefault(emptyList())
            val alreadyPaired = existing.any { peer ->
                peer.url.trimEnd('/') == advertised.url.trimEnd('/') ||
                    peer.label.equals(advertised.label, ignoreCase = true)
            }
            if (alreadyPaired) return@launch

            val sshProfile = runCatching { connectionRepository.getById(profileId) }.getOrNull()
            val tunnelConfigId = if (advertised.isRemoteLoopback) null else sshProfile?.tunnelConfigId
            _sharedMutinyOffer.value = SharedMutinyOffer(
                sessionId = sessionId,
                label = advertised.label,
                url = advertised.url,
                sessionName = muxSessionName,
                tunnelConfigId = tunnelConfigId,
                sshProfileId = profileId,
                isRemoteLoopback = advertised.isRemoteLoopback,
                port = advertised.port,
            )
        }
    }

    fun dismissSharedMutinyOffer() {
        _sharedMutinyOffer.value?.let { dismissedMutinyOfferUrls.add(it.url) }
        _sharedMutinyOffer.value = null
    }

    fun acceptSharedMutinyOffer() {
        val offer = _sharedMutinyOffer.value ?: return
        val client = mutinyPeerClient ?: return
        dismissedMutinyOfferUrls.add(offer.url)
        _sharedMutinyOffer.value = null
        viewModelScope.launch {
            postInfoMessage(appContext.getString(R.string.terminal_mutiny_shared_pairing, offer.label))
            val result = runCatching {
                val pairUrl = establishSharedMutinyForward(sessionManager, offer)
                client.pairPeer(
                    label = offer.label,
                    url = pairUrl,
                    tunnelConfigId = offer.tunnelConfigId,
                    defaultSshProfileId = offer.sshProfileId,
                    preSharedToken = null,
                    clientName = "Haven (${android.os.Build.MODEL ?: "Android"})",
                )
            }
            result.fold(
                onSuccess = { peer ->
                    postInfoMessage(appContext.getString(R.string.terminal_mutiny_shared_paired, peer.label))
                },
                onFailure = { err ->
                    userMessageBus.error(err.message ?: "Mutiny pairing failed")
                },
            )
        }
    }

    fun closeMutinyRemotePane() {
        mutinyPaneRequestGate.next()
        _mutinyPaneDriver.value = null
    }

    fun presentToMutiny(
        peerIdOrLabel: String,
        messageOrUrl: String?,
        remoteMediaPath: String?,
    ) {
        val client = mutinyPeerClient ?: return
        viewModelScope.launch {
            val res = runCatching {
                if (!remoteMediaPath.isNullOrBlank()) {
                    client.presentMedia(peerIdOrLabel, remoteMediaPath.trim())
                } else {
                    client.presentNotice(peerIdOrLabel, messageOrUrl?.trim())
                }
            }
            res.fold(
                onSuccess = { postInfoMessage("Presented on Mutiny") },
                onFailure = { err -> userMessageBus.error(err.message ?: "Mutiny present failed") },
            )
        }
    }
}

internal fun establishSharedMutinyForward(
    sessionManager: SshSessionManager,
    offer: TerminalViewModel.SharedMutinyOffer,
): String {
    if (!offer.isRemoteLoopback) return offer.url
    val fwd = SshSessionManager.PortForwardInfo(
        ruleId = "mutiny-shared-${offer.port}",
        type = SshSessionManager.PortForwardType.LOCAL,
        bindAddress = "127.0.0.1",
        bindPort = offer.port,
        targetHost = "127.0.0.1",
        targetPort = offer.port,
        critical = true,
        selfHealOnBindFailure = true,
    )
    val applied = sessionManager.applyPortForwards(offer.sessionId, listOf(fwd))
    val boundPort = sessionManager.getSession(offer.sessionId)
        ?.activeForwards
        ?.firstOrNull { it.ruleId == fwd.ruleId }
        ?.actualBoundPort
    if (!applied || boundPort == null || boundPort <= 0) {
        throw IllegalStateException("Mutiny SSH forward did not bind a usable local port")
    }
    val uri = java.net.URI(offer.url)
    return java.net.URI(uri.scheme, uri.userInfo, uri.host, boundPort, uri.path, uri.query, uri.fragment).toString()
}

internal class MutinyPaneRequestGate {
    private var generation = 0L
    fun next(): Long = ++generation
    fun isCurrent(token: Long): Boolean = token == generation
}

internal data class MutinyAttachTarget(
    val profileId: String,
    val sessionManager: SessionManager,
)

internal suspend fun resolveMutinyAttachTarget(
    connectionRepository: sh.haven.core.data.repository.ConnectionRepository,
    peer: sh.haven.core.data.agent.PairedMutinyPeer,
    mux: sh.haven.core.tunnel.mutiny.MutinyMuxSession,
    fallbackProfileId: String?,
): MutinyAttachTarget? {
    val manager = when (mux.muxKind.trim().lowercase()) {
        "tmux" -> SessionManager.TMUX
        "zellij" -> SessionManager.ZELLIJ
        else -> return null
    }
    val host = mux.host?.trim().orEmpty()
    if (host.isNotEmpty()) {
        val candidates = runCatching { connectionRepository.getAll() }.getOrDefault(emptyList())
            .filter { it.connectionType == "SSH" }
        val match = candidates.firstOrNull { it.id == host }
            ?: candidates.firstOrNull { it.label.equals(host, ignoreCase = true) }
            ?: candidates.firstOrNull { it.host.equals(host, ignoreCase = true) }
            ?: candidates.firstOrNull { "${it.host}:${it.port}".equals(host, ignoreCase = true) }
        return match?.let { MutinyAttachTarget(it.id, manager) }
    }
    val profileId = peer.defaultSshProfileId ?: fallbackProfileId
    return profileId?.takeIf { it.isNotBlank() }?.let { MutinyAttachTarget(it, manager) }
}
