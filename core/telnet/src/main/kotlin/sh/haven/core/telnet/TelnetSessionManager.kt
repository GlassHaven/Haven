package sh.haven.core.telnet

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import sh.haven.core.redact.LogRedact
import java.util.UUID
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "TelnetSessionManager"

/**
 * Manages telnet terminal sessions, mirroring
 * [sh.haven.core.usbserial.UsbSerialSessionManager]: register → connect (open the
 * socket) → create terminal → detach/reattach/remove. Only the connect step does
 * IO and runs on [Dispatchers.IO].
 *
 * Unlike the serial transports there is no hardware to resolve: a session is a
 * host/port pair taken straight from the saved profile, so [registerSession]
 * stores what it is given and [connectSession] dials it.
 */
@Singleton
class TelnetSessionManager @Inject constructor() {

    data class SessionState(
        val sessionId: String,
        val profileId: String,
        val label: String,
        val status: Status,
        val host: String,
        val port: Int,
        /** Open link, set by [connectSession], consumed by [createTerminalSession]. */
        val link: TelnetLink? = null,
        val session: TelnetSession? = null,
        /** Why the last connect or read failed; null unless [status] is ERROR. */
        val error: String? = null,
    ) {
        enum class Status { CONNECTING, CONNECTED, DISCONNECTED, ERROR }
    }

    /**
     * What this client negotiates. Mutable so a settings surface can tune it.
     * Defaults to an 80×24 NAWS size (matching the terminal emulator's initial
     * grid) so servers asking `DO NAWS` at connect get `WILL NAWS` + `SB NAWS`
     * before layout triggers [resizeSession] with the real dimensions.
     */
    var policy: TelnetOptionPolicy = TelnetOptionPolicy(windowSize = DEFAULT_WINDOW_SIZE)

    /** Open the socket for a host/port pair. Test seam (real path = socket IO). */
    internal var openLink: (host: String, port: Int) -> TelnetLink = { host, port ->
        SocketTelnetLink(host, port)
    }

    private val _sessions = MutableStateFlow<Map<String, SessionState>>(emptyMap())
    val sessions: StateFlow<Map<String, SessionState>> = _sessions.asStateFlow()

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "telnet-session-io").apply { isDaemon = true }
    }

    val activeSessions: List<SessionState>
        get() = _sessions.value.values.filter {
            it.status == SessionState.Status.CONNECTED || it.status == SessionState.Status.CONNECTING
        }

    /** Register a new session (status CONNECTING). Returns the generated sessionId. */
    fun registerSession(profileId: String, label: String, host: String, port: Int): String {
        val sessionId = UUID.randomUUID().toString()
        _sessions.update { map ->
            map + (sessionId to SessionState(
                sessionId = sessionId,
                profileId = profileId,
                label = label,
                status = SessionState.Status.CONNECTING,
                host = host,
                port = port,
            ))
        }
        return sessionId
    }

    /**
     * Open the telnet connection (blocking, on IO). Sets status CONNECTED and
     * stashes the link for [createTerminalSession] to wrap. Throws on failure
     * (status → ERROR, with the reason kept for the UI).
     */
    suspend fun connectSession(
        sessionId: String,
        socketDialer: ((host: String, port: Int, timeoutMs: Int) -> java.net.Socket)? = null,
    ) {
        val state = _sessions.value[sessionId]
            ?: throw IllegalStateException("Session $sessionId not found")
        if (state.link != null || state.session != null) return
        if (state.host.isEmpty()) throw IllegalStateException("No host for $sessionId")
        require(state.port in 1..65535) { "Invalid telnet port ${state.port} for $sessionId" }

        val link = try {
            withContext(Dispatchers.IO) {
                val created = if (socketDialer != null) {
                    SocketTelnetLink(state.host, state.port, socketDialer = socketDialer)
                } else {
                    openLink(state.host, state.port)
                }
                created.also { it.connect() }
            }
        } catch (e: Exception) {
            Log.e(TAG, "telnet connect failed for ${LogRedact.of(state.label)}: ${e.message}")
            markError(sessionId, e.message ?: e.javaClass.simpleName)
            throw e
        }
        _sessions.update { map ->
            val existing = map[sessionId] ?: return@update map
            map + (sessionId to existing.copy(
                status = SessionState.Status.CONNECTED,
                link = link,
                error = null,
            ))
        }
    }

    /**
     * Wrap the already-open link ([connectSession] first) in a terminal session,
     * wiring server output through the IAC filter to [onDataReceived]. Non-suspend
     * so the terminal syncSessions loop can call it.
     *
     * When a session is already attached its callback is rewired to the new sink
     * and the same session returned, rather than failing the way
     * [sh.haven.core.local.LocalSessionManager.createTerminalSession] does. That
     * manager returns null because an agent may already own a headless PTY and
     * the UI has to adopt it instead; telnet has no agent-owned sessions yet, so
     * there is nothing to adopt and rewiring is the simpler correct answer.
     */
    fun createTerminalSession(
        sessionId: String,
        onDataReceived: (ByteArray, Int, Int) -> Unit,
    ): TelnetSession? {
        val state = _sessions.value[sessionId] ?: return null
        state.session?.let {
            it.reattach(onDataReceived)
            return it
        }
        val link = state.link ?: return null

        val session = TelnetSession(
            sessionId = sessionId,
            link = link,
            filter = TelnetIacFilter(policy),
            onDataReceived = onDataReceived,
            onDisconnected = { updateStatus(it, SessionState.Status.DISCONNECTED) },
        )
        session.start()

        _sessions.update { map ->
            val existing = map[sessionId] ?: return@update map
            map + (sessionId to existing.copy(session = session))
        }
        return session
    }

    /** Re-wire output to a (new) terminal after a tab remount. False if not ours. */
    fun reattachTerminalSession(
        sessionId: String,
        onDataReceived: (ByteArray, Int, Int) -> Unit,
    ): Boolean {
        val session = _sessions.value[sessionId]?.session ?: return false
        session.reattach(onDataReceived)
        return true
    }

    fun getActiveSession(sessionId: String): TelnetSession? =
        _sessions.value[sessionId]?.session

    fun isReadyForTerminal(sessionId: String): Boolean {
        val s = _sessions.value[sessionId] ?: return false
        return s.status == SessionState.Status.CONNECTED && s.session == null && s.link != null
    }

    /**
     * Detach the terminal UI WITHOUT dropping the connection or the session
     * object.
     *
     * The session is deliberately kept non-null so [isReadyForTerminal] stays
     * false and the next TerminalViewModel [reattachTerminalSession]s instead of
     * building a second terminal over the same socket. This is the shape
     * [sh.haven.core.local.LocalSessionManager] settled on after #272, where
     * detaching closed the PTY and the user came back to a blank, freshly
     * spawned shell.
     *
     * Called from TerminalViewModel.onCleared, so the gap is Activity
     * destruction: normally sub-second for a rotation or configuration change,
     * only long after a swipe-away-and-return or a system reclaim. Output
     * arriving during the gap is held in the session's gap ring and replayed
     * by [reattachTerminalSession], matching the LOCAL and GUEST transports'
     * snapshot-and-replay shape.
     */
    fun detachTerminalSession(sessionId: String) {
        val state = _sessions.value[sessionId] ?: return
        state.session?.detach()
    }

    /** Report a new terminal size to the server (NAWS). */
    fun resizeSession(sessionId: String, columns: Int, rows: Int) {
        _sessions.value[sessionId]?.session?.resize(columns, rows)
    }

    fun updateStatus(sessionId: String, status: SessionState.Status) {
        _sessions.update { map ->
            val existing = map[sessionId] ?: return@update map
            map + (sessionId to existing.copy(
                status = status,
                error = if (status == SessionState.Status.ERROR) existing.error else null,
            ))
        }
    }

    /** Move to ERROR and keep [message] for the UI to show. */
    fun markError(sessionId: String, message: String) {
        _sessions.update { map ->
            val existing = map[sessionId] ?: return@update map
            map + (sessionId to existing.copy(
                status = SessionState.Status.ERROR,
                error = message,
            ))
        }
    }

    /** Send [text] as UTF-8 to the session (sendInput contract, #366). */
    fun sendInput(sessionId: String, text: String) {
        val session = _sessions.value[sessionId]?.session
            ?: throw IllegalStateException("No live telnet session: $sessionId")
        session.sendInput(text.toByteArray(Charsets.UTF_8))
    }

    // Close the terminal session if one exists (it owns the link), else the bare
    // link opened by connectSession before a terminal was created.
    private fun tearDown(state: SessionState) {
        runCatching { state.session?.close() ?: state.link?.close() }
            .onFailure { Log.e(TAG, "tearDown failed for ${state.sessionId}", it) }
    }

    fun removeSession(sessionId: String) {
        val state = _sessions.value[sessionId] ?: return
        _sessions.update { it - sessionId }
        ioExecutor.execute { tearDown(state) }
    }

    fun removeAllSessionsForProfile(profileId: String) {
        val toRemove = _sessions.value.values.filter { it.profileId == profileId }
        _sessions.update { map -> map.filterValues { it.profileId != profileId } }
        ioExecutor.execute { toRemove.forEach { tearDown(it) } }
    }

    fun disconnectAll() {
        val snapshot = _sessions.value.values.toList()
        _sessions.update { emptyMap() }
        ioExecutor.execute { snapshot.forEach { tearDown(it) } }
    }

    fun getSessionsForProfile(profileId: String): List<SessionState> =
        _sessions.value.values.filter { it.profileId == profileId }

    fun isProfileConnected(profileId: String): Boolean =
        _sessions.value.values.any {
            it.profileId == profileId && it.status == SessionState.Status.CONNECTED
        }

    companion object {
        private val DEFAULT_WINDOW_SIZE = TelnetWindowSize(80, 24)
    }
}