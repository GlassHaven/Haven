package sh.haven.app.desktop

import android.graphics.Bitmap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import sh.haven.core.ssh.SshSessionManager
import sh.haven.core.vnc.VncClient
import sh.haven.core.rdp.RdpSession
import sh.haven.core.spice.SpiceSession
import sh.haven.core.ui.CursorOverlay

/**
 * A single tab on the Desktop screen, representing an active VNC, RDP,
 * or native Wayland session. Mirrors TerminalTab for terminal sessions.
 */
sealed class DesktopTab {
    abstract val id: String
    abstract val label: String
    abstract val colorTag: Int
    abstract val connected: StateFlow<Boolean>
    abstract val frame: StateFlow<Bitmap?>
    abstract val error: StateFlow<String?>
    open val profileId: String? = null

    /**
     * The protocol-neutral session driver, populated for tabs that
     * carry a remote desktop connection. Null for tabs without one
     * (e.g. native Wayland, which renders into a TextureView and
     * has no agent-driveable input plane). #128.
     */
    abstract val remoteDesktop: RemoteDesktopSession?

    /** Protocol indicator for the tab bar icon/label. */
    val protocol: String get() = when (this) {
        is Vnc -> "VNC"
        is Rdp -> "RDP"
        is Spice -> "SPICE"
        is Glkvm -> "GLKVM"
        is Wayland -> "Wayland"
    }

    data class Vnc(
        override val id: String,
        override val label: String,
        override val colorTag: Int = 0,
        val client: VncClient,
        val _connected: MutableStateFlow<Boolean> = MutableStateFlow(false),
        val _frame: MutableStateFlow<Bitmap?> = MutableStateFlow(null),
        val _error: MutableStateFlow<String?> = MutableStateFlow(null),
        /** Latest cursor shape received from the server via the Cursor pseudo-encoding. */
        val _cursor: MutableStateFlow<CursorOverlay?> = MutableStateFlow(null),
        /** Local pointer position we last sent to the server (framebuffer coords). */
        val _pointerPos: MutableStateFlow<Pair<Int, Int>> = MutableStateFlow(0 to 0),
        /** Suggested colour-depth downshift on slow connections (#107); null = none. */
        val _bandwidthSuggestion: MutableStateFlow<String?> = MutableStateFlow(null),
        /** Latest remote clipboard text pushed via RFB ServerCutText (#718); consumed by UI. */
        val _remoteClipboard: MutableStateFlow<String?> = MutableStateFlow(null),
        /** #723: view-only mode — input (mouse, keyboard, remote clipboard writes) is dropped. */
        val _viewOnly: MutableStateFlow<Boolean> = MutableStateFlow(false),
        /** Lease tying this tab to its SSH tunnel; closing it releases the tunnel. */
        val tunnelLease: SshSessionManager.TunnelLease? = null,
        override val profileId: String? = null,
        // Original connection params kept so the bandwidth-suggestion banner
        // can do a clean reconnect at the new colour depth without losing
        // tunnel / auth context. Default empty string means "unknown" — the
        // connect path falls back to the profile lookup if profileId != null.
        val originalHost: String = "",
        val originalPort: Int = 5900,
        val originalUsername: String? = null,
        val originalPassword: String? = null,
        val sshForward: Boolean = false,
        val sshSessionId: String? = null,
        val colorDepth: String = "BPP_24_TRUE",
    ) : DesktopTab() {
        override val connected: StateFlow<Boolean> get() = _connected
        override val frame: StateFlow<Bitmap?> get() = _frame
        override val error: StateFlow<String?> get() = _error
        override val remoteDesktop: RemoteDesktopSession = VncDesktopSession(client)
        val cursor: StateFlow<CursorOverlay?> get() = _cursor
        val pointerPos: StateFlow<Pair<Int, Int>> get() = _pointerPos
        val bandwidthSuggestion: StateFlow<String?> get() = _bandwidthSuggestion
        val remoteClipboard: StateFlow<String?> get() = _remoteClipboard
        val viewOnly: StateFlow<Boolean> get() = _viewOnly
    }

    data class Rdp(
        override val id: String,
        override val label: String,
        override val colorTag: Int = 0,
        val session: RdpSession,
        val _connected: MutableStateFlow<Boolean> = MutableStateFlow(false),
        val _frame: MutableStateFlow<Bitmap?> = MutableStateFlow(null),
        val _error: MutableStateFlow<String?> = MutableStateFlow(null),
        /** Latest cursor shape from the server via IronRDP server-pointer (#212). */
        val _cursor: MutableStateFlow<CursorOverlay?> = MutableStateFlow(null),
        /** Local pointer position we last sent — drives the touchpad-mode virtual cursor seed. */
        val _pointerPos: MutableStateFlow<Pair<Int, Int>> = MutableStateFlow(0 to 0),
        /** Latest remote clipboard text pushed via MS-RDPECLIP (#890); consumed by UI. */
        val _remoteClipboard: MutableStateFlow<String?> = MutableStateFlow(null),
        /** Lease tying this tab to its SSH tunnel; closing it releases the tunnel. */
        val tunnelLease: SshSessionManager.TunnelLease? = null,
        override val profileId: String? = null,
        /** #606: resolved Windows KLID for character-to-scancode synthesis on this tab. */
        val keyboardLayoutKlid: UInt = sh.haven.core.rdp.keyboardLayoutKlid(),
        /** #890: true when two-way MS-RDPECLIP clipboard sharing is enabled on this connection. */
        val clipboardEnabled: Boolean = false,
        /** #890: true when MS-RDPEL location sharing is enabled on this connection. */
        val locationEnabled: Boolean = false,
        /** #890: true when MS-RDPECAM camera sharing is enabled on this connection. */
        val cameraEnabled: Boolean = false,
        /** #890: true when MS-RDPEAI microphone sharing is enabled on this connection. */
        val microphoneEnabled: Boolean = false,
    ) : DesktopTab() {
        override val connected: StateFlow<Boolean> get() = _connected
        override val frame: StateFlow<Bitmap?> get() = _frame
        override val error: StateFlow<String?> get() = _error
        override val remoteDesktop: RemoteDesktopSession = RdpDesktopSession(session)
        val cursor: StateFlow<CursorOverlay?> get() = _cursor
        val pointerPos: StateFlow<Pair<Int, Int>> get() = _pointerPos
        val remoteClipboard: StateFlow<String?> get() = _remoteClipboard

        /** #422: [frame] carries one bitmap mutated in place, so its identity
         *  stops changing per update; the viewer repaints on this counter. */
        val frameSeq: StateFlow<Long> get() = session.frameSeq
    }

    data class Spice(
        override val id: String,
        override val label: String,
        override val colorTag: Int = 0,
        val session: SpiceSession,
        val _connected: MutableStateFlow<Boolean> = MutableStateFlow(false),
        val _frame: MutableStateFlow<Bitmap?> = MutableStateFlow(null),
        val _error: MutableStateFlow<String?> = MutableStateFlow(null),
        /** Latest cursor shape from the SPICE cursor channel. */
        val _cursor: MutableStateFlow<CursorOverlay?> = MutableStateFlow(null),
        /** Local pointer position we last sent — seeds the touchpad-mode virtual cursor. */
        val _pointerPos: MutableStateFlow<Pair<Int, Int>> = MutableStateFlow(0 to 0),
        /** Lease tying this tab to its SSH tunnel; closing it releases the tunnel. */
        val tunnelLease: SshSessionManager.TunnelLease? = null,
        /** Loopback TCP relay forwarding SPICE channel connections through a WireGuard/Tailscale/proxy factory. */
        val tunnelRelay: java.io.Closeable? = null,
        override val profileId: String? = null,
        /** #606: resolved Windows KLID matching the guest VM's configured keyboard layout. */
        val keyboardLayoutKlid: UInt = sh.haven.core.rdp.keyboardLayoutKlid(),
    ) : DesktopTab() {
        override val connected: StateFlow<Boolean> get() = _connected
        override val frame: StateFlow<Bitmap?> get() = _frame
        override val error: StateFlow<String?> get() = _error
        override val remoteDesktop: RemoteDesktopSession = SpiceDesktopSession(session)
        val cursor: StateFlow<CursorOverlay?> get() = _cursor
        val pointerPos: StateFlow<Pair<Int, Int>> get() = _pointerPos

        /** #607: [frame] reuses one bitmap per surface size; draw scopes observe [frameSeq]. */
        val frameSeq: StateFlow<Long> get() = session.frameSeq

        /** #608: true when SPICE server uses `SPICE_MOUSE_MODE_SERVER` (relative PS/2 deltas only). */
        val serverMouseMode: StateFlow<Boolean> get() = session.serverMouseMode

        /** #607: active preferred still-image compression mode for this SPICE session. */
        val preferredCompression: StateFlow<sh.haven.spice.SpiceCompression> get() = session.preferredCompression
    }

    data class Glkvm(
        override val id: String,
        override val label: String,
        override val colorTag: Int = 0,
        val session: GlkvmDesktopSession,
        val _connected: MutableStateFlow<Boolean> = MutableStateFlow(false),
        val _frame: MutableStateFlow<Bitmap?> = MutableStateFlow(null),
        val _error: MutableStateFlow<String?> = MutableStateFlow(null),
        /** Local pointer position we last sent — tracks the remote pointer for capture overlays. */
        val _pointerPos: MutableStateFlow<Pair<Int, Int>> = MutableStateFlow(0 to 0),
        /** Lease tying this tab to its SSH tunnel; closing it releases the tunnel. */
        val tunnelLease: SshSessionManager.TunnelLease? = null,
        /** Loopback TCP relay forwarding GLKVM HTTPS requests through a WireGuard/Tailscale/proxy factory. */
        val tunnelRelay: java.io.Closeable? = null,
        override val profileId: String? = null,
    ) : DesktopTab() {
        override val connected: StateFlow<Boolean> get() = _connected
        override val frame: StateFlow<Bitmap?> get() = _frame
        override val error: StateFlow<String?> get() = _error
        override val remoteDesktop: RemoteDesktopSession get() = session
        val pointerPos: StateFlow<Pair<Int, Int>> get() = _pointerPos

        /** Reuses one bitmap per framebuffer size; draw scopes observe [frameSeq]. */
        val frameSeq: StateFlow<Long> get() = session.frameSeq
    }

    data class Wayland(
        override val id: String = "wayland-native",
        override val label: String = "Wayland",
        override val colorTag: Int = 0,
        val _connected: MutableStateFlow<Boolean> = MutableStateFlow(true),
        val _error: MutableStateFlow<String?> = MutableStateFlow(null),
    ) : DesktopTab() {
        override val connected: StateFlow<Boolean> get() = _connected
        override val frame: StateFlow<Bitmap?> = MutableStateFlow(null) // N/A — uses TextureView
        override val error: StateFlow<String?> get() = _error
        override val remoteDesktop: RemoteDesktopSession? = null
    }
}
