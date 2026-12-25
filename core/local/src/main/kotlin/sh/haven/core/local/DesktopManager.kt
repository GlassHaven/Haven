package sh.haven.core.local

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import sh.haven.core.data.preferences.UserPreferencesRepository
import sh.haven.core.local.proot.LaunchSpec
import sh.haven.core.local.proot.PackageFamily
import sh.haven.core.wayland.WaylandBridge
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "DesktopManager"

/**
 * Manages multiple desktop environment processes running simultaneously.
 * Each desktop gets its own X11 display number and VNC port.
 * Native Wayland is limited to one instance (WaylandBridge is singleton).
 *
 * X11/VNC desktops use software rendering to avoid virgl contention
 * with the native Wayland compositor.
 */
@Singleton
class DesktopManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val prootManager: ProotManager,
    private val userPreferencesRepository: UserPreferencesRepository,
    private val umlDesktopProvider: javax.inject.Provider<sh.haven.core.local.uml.UmlDesktopManager>,
) {
    private val umlDesktop: sh.haven.core.local.uml.UmlDesktopManager?
        get() = runCatching { umlDesktopProvider.get() }.getOrNull()

    /** True when the UML guest backend is available to host single-app cage windows. */
    val isUmlCageAvailable: Boolean
        get() = umlDesktop?.isAvailable == true
    enum class DesktopState { STOPPED, STARTING, RUNNING, ERROR }

    /** An exit this soon after launch is reported as a startup failure even
     * if the VNC port check already flipped the row to RUNNING (#550). */
    private val EARLY_DEATH_WINDOW_MS = 15_000L

    data class DesktopInstance(
        val de: ProotManager.DesktopEnvironment,
        val displayNumber: Int,
        val vncPort: Int,
        val state: DesktopState,
        val errorMessage: String? = null,
    )

    private val _desktops = MutableStateFlow<Map<ProotManager.DesktopEnvironment, DesktopInstance>>(emptyMap())
    val desktops: StateFlow<Map<ProotManager.DesktopEnvironment, DesktopInstance>> = _desktops.asStateFlow()

    // Internal process tracking (not exposed in DesktopInstance)
    private val processes = mutableMapOf<ProotManager.DesktopEnvironment, Process>()

    // Rolling tail of stdout/stderr per DE (most recent 20 lines), so that
    // a script-exit-during-startup can be reported with context rather
    // than just "didn't come up". Used by the exit thread when state is
    // still STARTING at process exit (#162 bug B, Arch silent fail —
    // there is no early signal otherwise).
    private val logTails = mutableMapOf<ProotManager.DesktopEnvironment, ArrayDeque<String>>()
    private val logTailLimit = 20

    // Display number allocation for X11 desktops
    private val usedDisplays = mutableSetOf<Int>()

    // Per-(distro, DE) VNC port preference. Empty when the user accepted
    // the default at install time; non-zero when the install dialog's
    // port field was edited. Reads/writes go through getPortPreference /
    // setPortPreference so the SharedPreferences instance is consulted
    // once per startDesktop rather than once per accessor.
    private val portPrefs by lazy {
        context.getSharedPreferences("desktop-port-prefs", Context.MODE_PRIVATE)
    }

    private val initScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Kill orphaned Xvnc processes from previous app instances off the main thread
    // so Hilt singleton construction does not fork/wait on /proc scans, and skip
    // scanning /proc altogether when no PRoot distro rootfs is installed (#893).
    internal val orphanReapJob: Job = initScope.launch {
        if (hasInstalledProotRootfs(context.filesDir, prootManager)) {
            killAllOrphanedXvnc()
        }
    }

    // Synchronized: concurrent app windows (multiple cages) can call
    // allocate/release at once, and a racing read-then-add on the plain
    // mutableSet could hand two sessions the same display → same VNC port.
    @Synchronized
    private fun allocateDisplay(): Int {
        var display = 1
        while (display in usedDisplays || 5900 + display in allPinnedPorts()) display++
        usedDisplays.add(display)
        return display
    }

    /**
     * Ports pinned by ANY family in the shared pref store — proot decks
     * (`<distro>_<de>`) and the UML guest's desktop pins (`uml_<kind>`,
     * set by UmlDesktopManager) live in one space. Cross-family skips here
     * are what keep a fresh proot install from landing on the port a UML
     * desktop was pinned to.
     */
    private fun allPinnedPorts(excludeKey: String? = null): Set<Int> =
        portPrefs.all.entries.asSequence()
            .filter { it.key != excludeKey }
            .mapNotNull { (it.value as? Int)?.takeIf { v -> v in 5901..5999 } }
            .toSet()

    @Synchronized
    private fun releaseDisplay(display: Int) {
        usedDisplays.remove(display)
    }

    /**
     * Per-(distro, DE) port preference. Returns 0 when no preference is
     * stored — caller falls back to [allocateDisplay] + 5900. Stored
     * keys are `<distroId>_<deId>` so the same DE on different distros
     * (Alpine xfce4 vs Debian xfce4) keeps independent ports.
     */
    fun getPortPreference(distroId: String, deId: String): Int {
        return portPrefs.getInt("${distroId}_${deId}", 0)
    }

    fun setPortPreference(distroId: String, deId: String, port: Int) {
        portPrefs.edit().putInt("${distroId}_${deId}", port).apply()
    }

    /**
     * Suggest the next free VNC port for a new install. Considers ports
     * currently in use by running DEs and ports already pinned by other
     * installed DEs' preferences — across ALL pref keys, not just
     * [distroId]'s: the UML guest desktops (UmlDesktopManager, keys
     * `uml_<kind>`) and imported-distro DEs share this one loopback port
     * space, so a suggestion blind to them collides. [distroId] param kept
     * for call-site compatibility with the per-distro UI. Returns the first
     * unused 5900+N; defaults to 5901 when nothing is in play.
     */
    fun suggestNextVncPort(distroId: String): Int {
        val takenByRunning = _desktops.value.values.map { it.vncPort }.toSet()
        val taken = takenByRunning + allPinnedPorts()
        var port = 5901
        while (port in taken) port++
        return port
    }

    /**
     * Start a desktop environment.
     * X11/VNC desktops use software rendering (no virgl).
     * Native Wayland uses the JNI compositor + virgl for GPU acceleration.
     */
    fun startDesktop(
        de: ProotManager.DesktopEnvironment,
        shellCommand: String = "/bin/sh -l",
    ) {
        // Stop any existing instance first (handles stale state from crashes)
        if (_desktops.value.containsKey(de)) {
            stopDesktop(de)
        }

        when (de.spec.launch) {
            is LaunchSpec.NativeCompositor -> {
                if (!WaylandBridge.available) {
                    // liblabwc_android.so is built for arm64 only, so it is
                    // absent on other devices — but since #510 it is also
                    // absent from the terminal build on arm64. Telling an
                    // arm64 user their device is unsupported would send them
                    // looking for the wrong thing entirely, so distinguish
                    // the two rather than reuse one message for both.
                    val arm64 = android.os.Build.SUPPORTED_64_BIT_ABIS.any { it == "arm64-v8a" }
                    _desktops.update { it + (de to DesktopInstance(
                        de, 0, 0, DesktopState.ERROR,
                        errorMessage = if (arm64) {
                            "This build of Haven doesn't include the native Wayland desktop. " +
                                "Desktops that run over VNC still work."
                        } else {
                            "The native Wayland desktop requires an arm64 device"
                        },
                    )) }
                    return
                }
                if (WaylandBridge.nativeIsRunning()) {
                    _desktops.update { it + (de to DesktopInstance(
                        de, 0, 0, DesktopState.ERROR,
                        errorMessage = "Native compositor already running",
                    )) }
                    return
                }
                startNativeCompositor(de, shellCommand)
                return
            }
            is LaunchSpec.NestedWayland -> {
                // Phase 4: launch is structurally identical to X11Vnc up to
                // the per-DE process-spawn step. Allocate display + port
                // through the same code, then call launchNestedWayland().
                // Fall through to the shared X11/Nested branch below; the
                // per-DE process spawner is dispatched on launch type.
                //
                // Migrate a superseded Haven config first (e.g. the
                // fuzzel→foot autostart swap, #162 / #840) so existing installs
                // with a frozen write-if-absent config pick up the fix on
                // the next start rather than only on a fresh install.
                prootManager.migrateDesktopConfigs(de)
            }
            is LaunchSpec.X11Vnc -> {
                prootManager.migrateDesktopConfigs(de)
            }
        }

        // Honour the user's per-DE port preference (set at install time
        // in the Manage view) when present. The preference is stored as
        // an absolute port (5900-base); display = port - 5900 maps it
        // back into the X11 display-number space the Xvnc command line
        // expects. Falls back to allocateDisplay when unset OR when the
        // preferred display is already in use (multiple DEs pinned to
        // the same port — Manage view should prevent this but defend).
        val preferredPort = getPortPreference(prootManager.activeDistroId, de.spec.id)
        val display: Int
        val port: Int
        if (preferredPort in 5901..5999) {
            val candidateDisplay = preferredPort - 5900
            // Own pref excluded from the pinned scan (this IS the pref);
            // another family's pin — e.g. a UML desktop — still blocks.
            val pinnedElsewhere = allPinnedPorts(
                excludeKey = "${prootManager.activeDistroId}_${de.spec.id}",
            ) + usedDisplays.map { 5900 + it }
            if (preferredPort !in pinnedElsewhere) {
                display = candidateDisplay
                port = preferredPort
                usedDisplays.add(display)
            } else {
                Log.w(TAG, "preferred port $preferredPort for ${de.spec.id} already in use; falling back")
                display = allocateDisplay()
                port = 5900 + display
            }
        } else {
            display = allocateDisplay()
            port = 5900 + display
        }
        _desktops.update { it + (de to DesktopInstance(de, display, port, DesktopState.STARTING)) }
        synchronized(logTails) { logTails[de] = ArrayDeque() }

        try {
            val process = when (val spec = de.spec.launch) {
                is LaunchSpec.NestedWayland -> launchNestedWayland(spec.compositorCmd, de.label, display, port)
                is LaunchSpec.X11Vnc -> launchX11Desktop(de, display, shellCommand)
                is LaunchSpec.NativeCompositor ->
                    error("NativeCompositor handled above; unreachable")
            }
            processes[de] = process
            val launchedAt = System.currentTimeMillis()
            // Stays at STARTING — flips to RUNNING via `markRunning(de)`
            // once the caller (DesktopViewModel.startDesktop) confirms the
            // VNC port is listening. If the proot script exits before
            // that signal arrives, the exit thread transitions to ERROR
            // with the log tail attached, so the UI gets a real diagnosis
            // instead of an 8-second silent timeout (#162 bug B).

            // Log output on a background thread, also tee'd into the
            // rolling tail buffer so the exit handler can attach context.
            Thread({
                try {
                    process.inputStream.bufferedReader().forEachLine { line ->
                        Log.d(TAG, "${de.label}[:$display]: $line")
                        synchronized(logTails) {
                            val tail = logTails[de] ?: return@synchronized
                            tail.addLast(line)
                            while (tail.size > logTailLimit) tail.removeFirst()
                        }
                    }
                } catch (_: Exception) {}
                val exitCode = process.waitFor()
                Log.d(TAG, "${de.label}[:$display] exited: $exitCode")
                _desktops.update { current ->
                    val instance = current[de] ?: return@update current
                    // #550: an exit shortly after the port check flipped us to
                    // RUNNING is still a startup failure — the VNC server was
                    // up but the session command died (the `sleep 3` in the
                    // launch script means the port poll always wins that
                    // race). Removing the row silently here is exactly the
                    // appear-then-vanish the reporter filmed.
                    val earlyDeath = instance.state == DesktopState.RUNNING &&
                        System.currentTimeMillis() - launchedAt < EARLY_DEATH_WINDOW_MS
                    when {
                        instance.state == DesktopState.RUNNING && !earlyDeath -> {
                            releaseDisplay(display)
                            processes.remove(de)
                            synchronized(logTails) { logTails.remove(de) }
                            current - de
                        }
                        instance.state == DesktopState.STARTING || earlyDeath -> {
                            releaseDisplay(display)
                            processes.remove(de)
                            val tail = synchronized(logTails) {
                                logTails.remove(de)?.toList().orEmpty()
                            }
                            val message = buildString {
                                append("${de.label} exited during startup (code $exitCode)")
                                if (tail.isNotEmpty()) {
                                    append(":\n")
                                    append(tail.takeLast(8).joinToString("\n"))
                                }
                            }
                            current + (de to DesktopInstance(
                                de, display, port, DesktopState.ERROR, errorMessage = message,
                            ))
                        }
                        else -> current
                    }
                }
            }, "desktop-${de.name}-log").apply { isDaemon = true }.start()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start ${de.label}", e)
            releaseDisplay(display)
            synchronized(logTails) { logTails.remove(de) }
            _desktops.update { it + (de to DesktopInstance(
                de, display, port, DesktopState.ERROR,
                errorMessage = e.message,
            )) }
        }
    }

    /**
     * Caller (DesktopViewModel) signals that the desktop has reached a
     * usable state — VNC port listening for X11Vnc/NestedWayland, or
     * the native compositor reporting alive. Flips state from STARTING
     * to RUNNING. No-op if the entry is no longer STARTING (e.g. the
     * exit thread already transitioned it to ERROR because the script
     * crashed in the same window).
     */
    fun markRunning(de: ProotManager.DesktopEnvironment) {
        _desktops.update { current ->
            val instance = current[de] ?: return@update current
            if (instance.state == DesktopState.STARTING) {
                current + (de to instance.copy(state = DesktopState.RUNNING))
            } else current
        }
    }

    /**
     * Resolve (or auto-start) the phone-side X11 TCP port (`6000 + display`)
     * for one-tap SSH X11 forwarding (#605):
     * 1. If a Haven X11/VNC desktop is already `RUNNING` or `STARTING`, return
     *    its X11 TCP port (`6000 + displayNumber`).
     * 2. If an external phone X11 server (e.g. Termux:X11 `:0` with TCP
     *    enabled) is listening on `127.0.0.1:6000`, return `6000`.
     * 3. If an X11/VNC desktop environment is installed in the active proot
     *    distro, auto-start it in the background (and poll its VNC port to
     *    transition it to `RUNNING`) and return `6000 + displayNumber`.
     * 4. Otherwise fall back to `6000`.
     */
    fun ensureLocalX11TcpPort(): Int {
        val activeX11 = _desktops.value.values.firstOrNull { instance ->
            instance.de.spec.launch is LaunchSpec.X11Vnc &&
                (instance.state == DesktopState.RUNNING || instance.state == DesktopState.STARTING) &&
                instance.displayNumber > 0
        }
        if (activeX11 != null) {
            return 6000 + activeX11.displayNumber
        }

        if (isLoopbackPortOpen(6000)) {
            return 6000
        }

        if (prootManager.isReady) {
            val installedX11De = ProotManager.DesktopEnvironment.entries.firstOrNull { de ->
                de.spec.launch is LaunchSpec.X11Vnc && prootManager.isDesktopInstalled(de)
            }
            if (installedX11De != null) {
                startDesktop(installedX11De)
                val instance = _desktops.value[installedX11De]
                if (instance != null && instance.displayNumber > 0) {
                    val vncPort = instance.vncPort
                    Thread({
                        val deadline = System.currentTimeMillis() + 15_000L
                        while (System.currentTimeMillis() < deadline) {
                            if (_desktops.value[installedX11De]?.state == DesktopState.ERROR) break
                            if (isLoopbackPortOpen(vncPort)) {
                                markRunning(installedX11De)
                                break
                            }
                            try {
                                Thread.sleep(400)
                            } catch (_: InterruptedException) {
                                break
                            }
                        }
                    }, "x11-autostart-${installedX11De.id}").apply {
                        isDaemon = true
                        start()
                    }
                    return 6000 + instance.displayNumber
                }
            }
        }

        return 6000
    }

    private fun isLoopbackPortOpen(port: Int, timeoutMs: Int = 150): Boolean =
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
            }
            true
        } catch (_: Exception) {
            false
        }

    /**
     * Runtime log of a nested-Wayland desktop's compositor — the contents
     * of the compositor.log that [launchNestedWayland] redirects the
     * sway/Hyprland/niri process's stdout+stderr into
     * (`$XDG_RUNTIME_DIR/compositor.log`, where XDG_RUNTIME_DIR is
     * `/tmp/xdg-runtime-<display>` and /tmp is bound to the app cacheDir).
     * Returns null for non-nested-Wayland DEs, or when the instance/log
     * isn't present. Exposed for the read_desktop_log MCP endpoint so
     * grey-screen / no-frames diagnosis doesn't need a proot shell.
     */
    fun compositorLogFor(de: ProotManager.DesktopEnvironment): String? {
        if (de.spec.launch !is LaunchSpec.NestedWayland) return null
        val display = _desktops.value[de]?.displayNumber ?: return null
        val logFile = File(context.cacheDir, "xdg-runtime-$display/compositor.log")
        return if (logFile.exists()) logFile.readText() else null
    }

    /**
     * Rolling tail (last [logTailLimit] lines) of the launch process's
     * own stdout/stderr — the `[haven]` progress markers, wayvnc output,
     * and any pre-compositor errors. Captured live in [startDesktop]'s
     * reader thread; cleared when the process exits cleanly.
     */
    fun capturedOutputFor(de: ProotManager.DesktopEnvironment): List<String> =
        synchronized(logTails) { logTails[de]?.toList().orEmpty() }

    /**
     * Stop a running desktop environment.
     */
    fun stopDesktop(de: ProotManager.DesktopEnvironment) {
        val instance = _desktops.value[de] ?: return
        val launch = de.spec.launch
        if (launch is LaunchSpec.NativeCompositor && WaylandBridge.available) {
            if (WaylandBridge.nativeIsRunning()) {
                WaylandBridge.nativeStop()
            }
            WaylandBridge.refreshCompositorState()
            WaylandBridge.nativeStopVirglServer()
            WaylandSocketHelper.tryRemoveSymlink()
        }
        // #551: the row-removal is in `finally` — Stop must ALWAYS clear the
        // session entry. If any sweep below throws, a thrown-past removal
        // left a permanent zombie row whose Stop button repeated the same
        // throw forever; only force-killing the app cleared it.
        try {
            processes[de]?.destroyForcibly()
            processes.remove(de)
            if (launch !is LaunchSpec.NativeCompositor) {
                // destroyForcibly() only kills the proot launch shell —
                // children (Xvnc / sway / Hyprland / niri / wayvnc / foot)
                // become orphans reparented to the app, kept running until
                // they exit on their own. Sweep them explicitly so a
                // subsequent start_desktop doesn't hit "Another wayvnc
                // process is already running" on the control socket or a
                // wedged port 590x.
                if (launch is LaunchSpec.X11Vnc) {
                    killOrphanedXvnc(instance.displayNumber)
                } else if (launch is LaunchSpec.NestedWayland) {
                    killOrphanedNestedWayland(launch.compositorCmd)
                }
                releaseDisplay(instance.displayNumber)
                cleanupDisplayRuntime(instance.displayNumber)
            }
        } catch (e: Exception) {
            Log.e(TAG, "stopDesktop sweep failed for ${de.label} (row cleared anyway)", e)
        } finally {
            _desktops.update { it - de }
        }
    }

    /**
     * Remove a finished desktop's per-display runtime debris from the app
     * cache (the host side of the guest `/tmp` bind): the XDG_RUNTIME_DIR
     * `xdg-runtime-<display>` with its accumulating `wayland-N` +
     * `sway-ipc.*.sock` — wlroots compositors never unlink their IPC socket on
     * exit, so without this they pile up (169 stale sockets observed across
     * repeated start/stop) — plus the Xwayland socket and X lock. Call only
     * once the compositor and its orphans for [display] are dead, so we never
     * unlink a live socket directory.
     */
    private fun cleanupDisplayRuntime(display: Int) {
        val xdg = File(context.cacheDir, "xdg-runtime-$display")
        if (xdg.exists()) forceDeleteRecursively(xdg)
        File(context.cacheDir, ".X11-unix/X$display").delete()
        File(context.cacheDir, ".X$display-lock").delete()
    }

    /**
     * Stop all running desktops.
     */
    fun stopAll() {
        _desktops.value.keys.toList().forEach { stopDesktop(it) }
    }

    /**
     * Get the VNC port allocated for a desktop. Returns the port for
     * both STARTING and RUNNING entries — callers polling the socket
     * to confirm readiness (DesktopViewModel.startDesktop) need to know
     * the target port before the state has flipped to RUNNING. Returns
     * null for STOPPED / ERROR / missing entries.
     */
    fun getVncPort(de: ProotManager.DesktopEnvironment): Int? =
        _desktops.value[de]?.takeIf {
            it.state == DesktopState.RUNNING || it.state == DesktopState.STARTING
        }?.vncPort

    // ---- Agent capture / window enumeration (X11/VNC desktops) ----

    /** A visible top-level X11 window on a running desktop. */
    data class WindowInfo(
        val id: String,
        val title: String,
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
    )

    /**
     * Resolve a running X11/VNC desktop's display number, throwing a
     * caller-friendly message otherwise. Capture and enumeration only
     * make sense for X11Vnc desktops driven by Xvnc — nested-Wayland
     * desktops render through wayvnc and have no X display to talk to.
     */
    private fun requireX11Display(de: ProotManager.DesktopEnvironment): Int {
        val instance = _desktops.value[de]
            ?: throw IllegalStateException("Desktop '${de.spec.id}' is not running")
        if (de.spec.launch !is LaunchSpec.X11Vnc) {
            throw IllegalStateException(
                "Capture/enumeration is only supported for X11/VNC desktops; " +
                    "'${de.spec.id}' is ${de.spec.launch::class.simpleName}",
            )
        }
        return instance.displayNumber
    }

    /**
     * Resolve the client environment a process needs to talk to a RUNNING
     * desktop session — DISPLAY / WAYLAND_DISPLAY / XDG_RUNTIME_DIR — so a
     * local shell (or any guest process) can drive the desktop's apps from
     * the command line (#285). The desktop's sockets live under the shared
     * app cacheDir (bound at /tmp in every proot launch), so a plain local
     * shell already SEES them; it just needs these vars pointed at the right
     * socket. Wayland socket names aren't a fixed number, so they're
     * discovered now via a one-shot `ls` in the active proot.
     *
     * Returns concrete KEY→VALUE env. Throws if [de] is not running.
     */
    suspend fun resolveClientEnv(de: ProotManager.DesktopEnvironment): Map<String, String> {
        val instance = _desktops.value[de]
            ?: throw IllegalStateException("Desktop '${de.spec.id}' is not running")
        return when (de.spec.launch) {
            is LaunchSpec.X11Vnc -> mapOf(
                "DISPLAY" to ":${instance.displayNumber}",
                "XAUTHORITY" to "/root/.Xauthority",
            )
            is LaunchSpec.NestedWayland -> {
                val xdg = "/tmp/xdg-runtime-${instance.displayNumber}"
                val sock = resolveSock(xdg, Regex("^wayland-[0-9]+$"))
                    ?: throw IllegalStateException(
                        "No wayland socket under $xdg — is '${de.spec.id}' fully up?",
                    )
                mapOf("XDG_RUNTIME_DIR" to xdg, "WAYLAND_DISPLAY" to sock)
            }
            is LaunchSpec.NativeCompositor -> {
                // The native compositor binds cacheDir/wayland-xdg at
                // /tmp/xdg-runtime inside ITS OWN proot; a shell that only binds
                // cacheDir→/tmp sees the same dir at /tmp/wayland-xdg. The Wayland
                // socket is the fixed wayland-0. For X11 apps, DISPLAY is whatever
                // X socket labwc's Xwayland created under the shared /tmp/.X11-unix.
                val env = mutableMapOf(
                    "XDG_RUNTIME_DIR" to "/tmp/wayland-xdg",
                    "WAYLAND_DISPLAY" to "wayland-0",
                )
                resolveSock("/tmp/.X11-unix", Regex("^X[0-9]+$"))?.let {
                    env["DISPLAY"] = ":" + it.removePrefix("X")
                }
                env
            }
        }
    }

    /**
     * Discover a socket filename under [dir] (inside the active proot)
     * matching [pattern], via a one-shot `ls`. Filters to trimmed lines that
     * match so any proot-warning prefix on stdout is ignored. Null if none.
     */
    private suspend fun resolveSock(dir: String, pattern: Regex): String? {
        val (out, _) = prootManager.runCommandInProot("ls $dir 2>/dev/null")
        return out.lineSequence()
            .map { it.trim() }
            .firstOrNull { pattern.matches(it) }
    }

    /**
     * Enumerate visible top-level windows on a running X11 desktop using
     * `xdotool`. Each window is emitted as a single pipe-delimited line
     * (window names have '|' and newlines squashed to spaces) so the
     * output parses unambiguously. Installs the capture toolset on first
     * use via [ProotManager.ensureCaptureTools].
     */
    suspend fun listWindows(de: ProotManager.DesktopEnvironment): List<WindowInfo> =
        when (de.spec.launch) {
            is LaunchSpec.X11Vnc -> listWindowsX11(de)
            is LaunchSpec.NestedWayland -> listWindowsWayland(de)
            else -> throw IllegalStateException(
                "Window enumeration is supported for X11/VNC and Sway desktops; " +
                    "'${de.spec.id}' is ${de.spec.launch::class.simpleName}",
            )
        }

    private suspend fun listWindowsX11(de: ProotManager.DesktopEnvironment): List<WindowInfo> {
        val display = requireX11Display(de)
        val (ready, detail) = prootManager.ensureCaptureTools()
        if (!ready) throw IllegalStateException(detail)
        // For each visible named window: eval the --shell geometry (sets
        // X/Y/WIDTH/HEIGHT), squash the name to one field, emit one line.
        val script = buildString {
            append("export DISPLAY=:$display; export XAUTHORITY=/root/.Xauthority; ")
            append("for id in \$(xdotool search --onlyvisible --name '.*' 2>/dev/null); do ")
            append("g=\$(xdotool getwindowgeometry --shell \$id 2>/dev/null) || continue; ")
            append("eval \"\$g\"; ")
            append("n=\$(xdotool getwindowname \$id 2>/dev/null | tr '|\\n' '  '); ")
            append("echo \"WIN|\$id|\$X|\$Y|\$WIDTH|\$HEIGHT|\$n\"; ")
            append("done")
        }
        val (out, _) = prootManager.runCommandInProot(script)
        return out.lineSequence()
            .filter { it.startsWith("WIN|") }
            .mapNotNull { line ->
                val p = line.split("|")
                if (p.size < 7) return@mapNotNull null
                val x = p[2].toIntOrNull() ?: return@mapNotNull null
                val y = p[3].toIntOrNull() ?: return@mapNotNull null
                val w = p[4].toIntOrNull() ?: return@mapNotNull null
                val h = p[5].toIntOrNull() ?: return@mapNotNull null
                WindowInfo(
                    id = p[1],
                    title = p.drop(6).joinToString("|").trim(),
                    x = x, y = y, width = w, height = h,
                )
            }
            .toList()
    }

    /**
     * Enumerate windows on a running nested-Wayland desktop. There's no
     * portable wlroots window list, so this is compositor-specific: Sway
     * exposes its layout tree over `swaymsg -t get_tree` (shipped with the
     * sway package), which we walk for leaf view nodes. Other nested-Wayland
     * compositors (Hyprland / niri / cage) aren't wired up yet — for those,
     * use capture_desktop (whole output) which needs no enumeration. The
     * returned id is the Sway container id and the rect is in output pixels
     * (1x scale on the headless backend), so it doubles as a crop rect for
     * capture_desktop.
     */
    private suspend fun listWindowsWayland(de: ProotManager.DesktopEnvironment): List<WindowInfo> {
        val launch = de.spec.launch as? LaunchSpec.NestedWayland
            ?: throw IllegalStateException("'${de.spec.id}' is not a nested-Wayland desktop")
        val compositor = launch.compositorCmd.substringBefore(' ').substringAfterLast('/')
        if (compositor != "sway") {
            throw IllegalStateException(
                "Window enumeration for '$compositor' isn't supported yet (Sway is); " +
                    "use capture_desktop for a whole-output screenshot.",
            )
        }
        val instance = _desktops.value[de]
            ?: throw IllegalStateException("Desktop '${de.spec.id}' is not running")
        val xdg = "/tmp/xdg-runtime-${instance.displayNumber}"
        val script = buildString {
            append("export XDG_RUNTIME_DIR=$xdg; ")
            append("WL=\$(ls $xdg 2>/dev/null | grep -E '^wayland-[0-9]+\$' | head -1); ")
            append("export WAYLAND_DISPLAY=\$WL; ")
            append("swaymsg -t get_tree -r 2>/dev/null")
        }
        val (out, _) = prootManager.runCommandInProot(script)
        // Strip any proot warning prefix before the JSON object.
        val start = out.indexOf('{')
        if (start < 0) return emptyList()
        val views = mutableListOf<WindowInfo>()
        fun walk(node: org.json.JSONObject) {
            val nodes = node.optJSONArray("nodes")
            val floating = node.optJSONArray("floating_nodes")
            val childCount = (nodes?.length() ?: 0) + (floating?.length() ?: 0)
            // A view leaf has a pid and no child containers.
            val isView = !node.isNull("pid") && childCount == 0 &&
                (node.optString("app_id").isNotEmpty() || node.optString("name").isNotEmpty())
            if (isView) {
                val rect = node.optJSONObject("rect")
                views.add(
                    WindowInfo(
                        id = node.optInt("id").toString(),
                        title = node.optString("name").ifEmpty { node.optString("app_id") },
                        x = rect?.optInt("x") ?: 0,
                        y = rect?.optInt("y") ?: 0,
                        width = rect?.optInt("width") ?: 0,
                        height = rect?.optInt("height") ?: 0,
                    ),
                )
            }
            nodes?.let { for (i in 0 until it.length()) walk(it.getJSONObject(i)) }
            floating?.let { for (i in 0 until it.length()) walk(it.getJSONObject(i)) }
        }
        try {
            walk(org.json.JSONObject(out.substring(start)))
        } catch (e: Exception) {
            Log.w(TAG, "swaymsg tree parse failed: ${e.message}")
        }
        return views
    }

    /**
     * Capture the whole root window of a running X11 desktop as PNG bytes
     * via ImageMagick's `import`. Window-level cropping is done by the
     * caller (which has the window geometry from [listWindows]) so this
     * stays a single, reliable code path — `import -window root` always
     * works on bare Xvnc, whereas per-window-id capture is finicky.
     *
     * The PNG is written to `/tmp` (bound to the app cacheDir), read back
     * directly off the app's filesystem, then deleted.
     */
    suspend fun capture(de: ProotManager.DesktopEnvironment): ByteArray =
        when (de.spec.launch) {
            is LaunchSpec.X11Vnc -> captureX11(de)
            is LaunchSpec.NestedWayland -> captureNestedWayland(de)
            else -> throw IllegalStateException(
                "Capture is supported for X11/VNC and nested-Wayland desktops; " +
                    "'${de.spec.id}' is ${de.spec.launch::class.simpleName}",
            )
        }

    private suspend fun captureX11(de: ProotManager.DesktopEnvironment): ByteArray {
        val display = requireX11Display(de)
        val (ready, detail) = prootManager.ensureCaptureTools()
        if (!ready) throw IllegalStateException(detail)
        val fname = "haven-cap-${System.currentTimeMillis()}.png"
        val script =
            "export DISPLAY=:$display; export XAUTHORITY=/root/.Xauthority; " +
                "rm -f /tmp/$fname; " +
                "import -window root +repage /tmp/$fname > /tmp/$fname.log 2>&1; echo EXIT:\$?"
        return runCaptureScript(script, fname, tool = "import")
    }

    /**
     * Capture a running nested-Wayland desktop (Sway / Hyprland / niri / cage)
     * as PNG bytes via `grim`. grim runs as a fresh wayland client — without
     * the wayvnc shim — so it uses the wlr-screencopy path the wlroots
     * headless backend actually supports (the ext-image-copy path the shim
     * blocks reports zero buffer formats, #246). It connects to the
     * compositor's socket under `XDG_RUNTIME_DIR=/tmp/xdg-runtime-<display>`,
     * which is reachable here because runCommandInProot binds the same
     * cacheDir at /tmp as the compositor launch.
     */
    private suspend fun captureNestedWayland(de: ProotManager.DesktopEnvironment): ByteArray {
        val instance = _desktops.value[de]
            ?: throw IllegalStateException("Desktop '${de.spec.id}' is not running")
        val (ready, detail) = prootManager.ensureWaylandCaptureTools()
        if (!ready) throw IllegalStateException(detail)
        val xdg = "/tmp/xdg-runtime-${instance.displayNumber}"
        val fname = "haven-cap-${System.currentTimeMillis()}.png"
        val script = buildString {
            append("export XDG_RUNTIME_DIR=$xdg; ")
            // The socket number isn't fixed (cage→wayland-0, Sway→wayland-1),
            // so resolve whichever the compositor created, same as launch.
            append("WL=\$(ls $xdg 2>/dev/null | grep -E '^wayland-[0-9]+\$' | head -1); ")
            append("if [ -z \"\$WL\" ]; then echo 'no wayland socket in '$xdg; exit 1; fi; ")
            append("export WAYLAND_DISPLAY=\$WL; ")
            append("rm -f /tmp/$fname; ")
            append("grim /tmp/$fname > /tmp/$fname.log 2>&1; echo EXIT:\$?")
        }
        return runCaptureScript(script, fname, tool = "grim")
    }

    /** Shared tail of the capture paths: run the script, read the PNG written
     *  to /tmp (bound to cacheDir), surface the tool log on failure, clean up. */
    private suspend fun runCaptureScript(script: String, fname: String, tool: String): ByteArray {
        val (out, _) = prootManager.runCommandInProot(script)
        val file = File(context.cacheDir, fname)
        val logFile = File(context.cacheDir, "$fname.log")
        try {
            if (!file.exists() || file.length() == 0L) {
                val log = if (logFile.exists()) logFile.readText() else ""
                throw IllegalStateException(
                    "Capture produced no image ($tool: ${log.take(400).trim()}; $out)",
                )
            }
            return file.readBytes()
        } finally {
            file.delete()
            logFile.delete()
        }
    }

    // Apps launched into a running desktop via launch_app_in_desktop,
    // keyed by an opaque appId. We hold the Process so its reader thread
    // keeps draining the combined stdout+stderr (so a chatty GL app never
    // blocks on a full pipe); proot stays alive for the app's lifetime
    // because the command runs in the foreground (exec), so --kill-on-exit
    // doesn't reap the GUI app.
    private val appProcesses = java.util.concurrent.ConcurrentHashMap<String, Process>()

    /**
     * Launch a GUI [command] into a running desktop [de] with the right
     * display env and the software-GL fallback exported, so GPU-less GL apps
     * (KiCad/eeschema) don't crash their canvas. Returns an opaque appId.
     * Fire-and-forget: callers poll [listWindows] to learn when the window
     * appears (X11 and Sway support enumeration; other nested-Wayland
     * compositors don't, so the caller just won't get a windowId back).
     *
     * X11Vnc desktops get DISPLAY/XAUTHORITY; nested-Wayland desktops get
     * XDG_RUNTIME_DIR + WAYLAND_DISPLAY (resolving the compositor's
     * `wayland-N` socket, which isn't a fixed number). Throws if [de] is not
     * a running X11/VNC or nested-Wayland desktop.
     */
    fun launchApp(
        de: ProotManager.DesktopEnvironment,
        command: String,
        gpu: Boolean = false,
    ): String {
        val instance = _desktops.value[de]
            ?: throw IllegalStateException("Desktop '${de.spec.id}' is not running")
        val rootfsDir = prootManager.activeRootfsDir
        val configuredUser = prootManager.ensureGuestUser(rootfsDir, prootManager.activeDistroId)
        val guestUser = when (de.spec.launch) {
            is LaunchSpec.NestedWayland -> ensureNestedWaylandUser(rootfsDir, configuredUser)
            else -> configuredUser
        }
        // Default: force software GL so GPU-less GL apps (KiCad/eeschema) don't
        // crash their canvas. gpu=true instead routes through the venus/virpipe
        // passthrough env (the gl_smoke_test path) so we can exercise the real
        // GPU present pipeline rather than llvmpipe.
        val glEnv = if (gpu) {
            "export HOME=${guestUser.home}; " + gpuPassthroughEnv("; ")
        } else {
            "export HOME=${guestUser.home}; export LIBGL_ALWAYS_SOFTWARE=1; export GALLIUM_DRIVER=llvmpipe; "
        }
        val displayLabel: String
        val launchCmd: String
        when (de.spec.launch) {
            is LaunchSpec.X11Vnc -> {
                val display = requireX11Display(de)
                displayLabel = ":$display"
                launchCmd =
                    "export DISPLAY=:$display; export XAUTHORITY=${guestUser.home}/.Xauthority; $glEnv exec $command"
            }
            is LaunchSpec.NestedWayland -> {
                val xdg = "/tmp/xdg-runtime-${instance.displayNumber}"
                displayLabel = "wayland@$xdg"
                launchCmd = "export XDG_RUNTIME_DIR=$xdg; " +
                    "WL=\$(ls $xdg 2>/dev/null | grep -E '^wayland-[0-9]+\$' | head -1); " +
                    "export WAYLAND_DISPLAY=\$WL; $glEnv exec $command"
            }
            else -> throw IllegalStateException(
                "launch_app_in_desktop supports X11/VNC and nested-Wayland desktops; " +
                    "'${de.spec.id}' is ${de.spec.launch::class.simpleName}",
            )
        }
        val appId = "deapp-${System.currentTimeMillis()}"
        val proc = prootManager.startCommandInProot(launchCmd, guestUser)
        appProcesses[appId] = proc
        Thread({
            try {
                proc.inputStream.bufferedReader().forEachLine { line ->
                    Log.d(TAG, "$appId[$displayLabel]: $line")
                }
            } catch (_: Exception) {
            } finally {
                appProcesses.remove(appId)
            }
        }, appId).apply { isDaemon = true }.start()
        return appId
    }

    // ---- X11/VNC desktop launch (software rendering, no virgl) ----

    /**
     * `/usr/bin/env -i` prefix giving guest desktop sessions a clean,
     * guest-semantic environment. ProcessBuilder.environment() inherits the
     * whole Android process env, and proot copies the outer env into the
     * tracee — so every desktop session carried BOOTCLASSPATH, ANDROID_*,
     * zygote sockets etc. and no LANG (#373; 13 leaked vars measured on
     * device). Resetting inside the guest matches the terminal path
     * (LocalSessionManager env array) and the one-shot path
     * (ProotManager.runCommandInProot's `env -i`). Launch scripts re-export
     * their own DISPLAY/XDG_RUNTIME_DIR/etc. on top of this base.
     */
    private fun cleanGuestEnv(
        guestUser: ProotManager.GuestUserSpec = ProotManager.GuestUserSpec.ROOT,
    ): List<String> {
        val locale = runBlocking { userPreferencesRepository.terminalLocale.first() }
        return listOf(
            "/usr/bin/env", "-i",
            "HOME=${guestUser.home}",
            "USER=${guestUser.username}",
            "LOGNAME=${guestUser.username}",
            "TERM=xterm-256color",
            "LANG=$locale",
            "LC_ALL=$locale",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "SHELL=/bin/sh",
            "TMPDIR=/tmp",
            "XDG_RUNTIME_DIR=/tmp",
            "${ShizukuBridgeProtocol.SOCKET_ENV_VAR}=${ShizukuBridgeProtocol.GUEST_SOCKET_PATH}",
            "${OciBridgeProtocol.SOCKET_ENV_VAR}=${OciBridgeProtocol.GUEST_SOCKET_PATH}",
            "${OciBridgeProtocol.DISTRO_ENV_VAR}=${prootManager.activeDistroId}",
            "XDG_DATA_HOME=${guestUser.home}/.local/share",
            "XDG_DATA_DIRS=/usr/local/share:/usr/share",
            "XDG_CONFIG_HOME=${guestUser.home}/.config",
            "XDG_CACHE_HOME=${guestUser.home}/.cache",
            // #718 / #780 / #827: disable bubblewrap (glycin SVG loader),
            // Chromium/Electron user-namespace, and Mozilla seccomp child sandboxes inside PRoot.
            *ProotManager.PROOT_SANDBOX_ENV.toTypedArray(),
            *prootManager.guestTunnelEnvVars().map { (k, v) -> "$k=$v" }.toTypedArray(),
        )
    }

    private fun launchX11Desktop(
        de: ProotManager.DesktopEnvironment,
        display: Int,
        shellCommand: String,
    ): Process {
        val prootBin = prootManager.prootBinary
            ?: throw IllegalStateException("PRoot not available")
        val loaderPath = File(
            context.applicationInfo.nativeLibraryDir, "libproot_loader.so",
        ).absolutePath
        val rootfsDir = prootManager.activeRootfsDir
        prootManager.applyResolvConf(rootfsDir)
        val rootHome = File(rootfsDir, "root").apply { mkdirs() }
        val guestUser = prootManager.ensureGuestUser(rootfsDir, prootManager.activeDistroId)
        val userHomeDir = File(rootfsDir, guestUser.home.trimStart('/')).apply { mkdirs() }

        val launch = de.spec.launch as LaunchSpec.X11Vnc

        // #361: the Custom DE's startCommands placeholder is empty — the real
        // session command is the user's preference, read here at launch so
        // edits apply on the next start without reinstalling. `; ` (not the
        // catalog entries' trailing `&`) separates it from the shell's `wait`,
        // so a blocking command like `dbus-launch startxfce4` doesn't swallow
        // `wait` as an argument. Blank = misconfigured: fail loudly into the
        // DE row's error state rather than render an empty desktop.
        val startCommands = if (de == ProotManager.DesktopEnvironment.CUSTOM_X11) {
            val cmd = runBlocking { userPreferencesRepository.customDesktopCommand.first() }
            if (cmd.isBlank()) {
                throw IllegalStateException("No custom desktop command set — configure it in the Desktops view")
            }
            // #550/#551: the user's command IS the session. Without the kill,
            // a command that dies instantly (bad flags, broken guest libs)
            // leaves Xvnc holding `wait` — the launch shell never exits, the
            // VNC port checks out, and the row turns RUNNING over a corpse
            // that Stop-then-restart is the only way out of. Killing Xvnc on
            // command exit makes the shell exit, and the exit thread does the
            // right thing: ERROR with the command's own output during
            // startup, a clean row removal later.
            "$cmd ; kill \$XVNC_PID 2>/dev/null ; "
        } else {
            launch.startCommands
        }

        // Clean lock files for this display
        File(context.cacheDir, ".X${display}-lock").delete()
        File(rootHome, ".ICEauthority").apply { if (!exists()) createNewFile() }
        File(rootHome, ".Xauthority").apply { if (!exists()) createNewFile() }
        if (!guestUser.isRoot) {
            File(userHomeDir, ".ICEauthority").apply { if (!exists()) createNewFile() }
            File(userHomeDir, ".Xauthority").apply { if (!exists()) createNewFile() }
        }

        val passwdFile = File(rootfsDir, "root/.vnc/passwd")
        val useAuth = passwdFile.exists() && passwdFile.length() >= 8
        val securityArg = if (useAuth) {
            "-SecurityTypes VncAuth -PasswordFile /root/.vnc/passwd"
        } else {
            "-SecurityTypes None"
        }
        // uid, not the username: the guest name is user-chosen (#718) and must not
        // reach logcat (#518). uid says the same debugging thing — root vs the
        // unprivileged identity Xvnc launches under — without the PII.
        Log.d(TAG, "Starting Xvnc :$display: useAuth=$useAuth uid=${guestUser.uid}")

        val shellCmd =
            // `;` not `&&` before the backgrounded Xvnc: with `&&` the `&`
            // backgrounds the whole `rm && Xvnc` list as a subshell, so `\$!`
            // is the SUBSHELL's pid — the custom-command kill then reaped the
            // subshell, orphaned Xvnc, and proot (alive while any tracee
            // lives) never exited: the RUNNING-forever zombie of #550/#551.
            "rm -f /tmp/.X${display}-lock /tmp/.X11-unix/X${display} ; " +
                "mkdir -p /tmp/.X11-unix ; chmod 1777 /tmp/.X11-unix 2>/dev/null || true ; " +
                "${buildXvncCommand(display, securityArg)} & " +
                // The Custom-X11 tail kills this PID when the session command
                // exits (#550/#551); catalog DEs never reference it.
                "XVNC_PID=\$! ; " +
                // #718: under qemu-user emulation (e.g. archlinux-x86_64 on ARM64),
                // Xvnc can take > 3 s to bind `/tmp/.X11-unix/X<display>`. Poll up
                // to 15 s (75 * 0.2 s) so xfwm4/xfce4-panel never race the X socket.
                "i=0; while [ ! -S /tmp/.X11-unix/X${display} ] && [ \$i -lt 75 ]; do sleep 0.2; i=\$((i + 1)); done; " +
                "export DISPLAY=:${display}; " +
                "export HOME=${guestUser.home}; " +
                "export USER=${guestUser.username}; " +
                "export LOGNAME=${guestUser.username}; " +
                ProotManager.PROOT_SANDBOX_ENV.joinToString("; ") { "export $it" } + "; " +
                // #718: TigerVNC's Xvnc requires `vncconfig` running on the X
                // display to bridge X11 CLIPBOARD/PRIMARY selections to RFB
                // CutText messages for bidirectional copy/paste.
                "{ command -v vncconfig >/dev/null 2>&1 && vncconfig -nowin & } 2>/dev/null || true; " +
                // #370 / #718: establish a session dbus bus so desktop components
                // (Xfce4's xfconfd/xfce4-panel/xfwm4) find DBUS_SESSION_BUS_ADDRESS.
                // Arch Linux builds `dbus-launch` without X11 support, so
                // `dbus-launch --sh-syntax --exit-with-x11` exits 1 ("Session
                // lifetime based on X11 requested, but X11 support not compiled in");
                // fall back to plain `dbus-launch --sh-syntax` when `--exit-with-x11`
                // is unsupported (`--kill-on-exit` on proot still reaps the daemon).
                "{ command -v dbus-launch >/dev/null 2>&1 && eval \"\$(dbus-launch --sh-syntax --exit-with-x11 2>/dev/null || dbus-launch --sh-syntax)\"; } || true; " +
                "[ -n \"\${DBUS_SESSION_BUS_PID:-}\" ] && trap 'kill \"\$DBUS_SESSION_BUS_PID\" 2>/dev/null || true' EXIT; " +
                "[ -f /etc/profile.d/pulse.sh ] && . /etc/profile.d/pulse.sh; " +
                "[ -f /etc/profile.d/haven-tunnel.sh ] && . /etc/profile.d/haven-tunnel.sh; " +
                // NO virgl — software rendering for VNC desktops. Force the
                // Mesa software rasteriser so GPU-less GL apps (KiCad/eeschema)
                // don't crash their OpenGL canvas, and paint a solid root so a
                // never-drawn desktop isn't a pure-black capture. Both
                // best-effort — never fail the launch if the tool is absent.
                "export LIBGL_ALWAYS_SOFTWARE=1; export GALLIUM_DRIVER=llvmpipe; " +
                "xsetroot -solid '#202830' 2>/dev/null || true; " +
                "$startCommands " +
                "wait"

        val netPolicy = prootManager.netPolicyArgs(prootManager.activeDistroId)
        val chrootNgBin = prootManager.resolveChrootNgBinaryIfEligible(
            distroId = prootManager.activeDistroId,
            hasNetPolicy = netPolicy.isNotEmpty(),
            allowPortRemapFallback = true,
        )
        if (chrootNgBin != null) {
            val inv = buildChrootNgCommand(
                chrootNgBinary = chrootNgBin,
                rootfsDir = rootfsDir,
                guestUser = guestUser,
                workdir = guestUser.home,
                rawBindSpecs = buildList {
                    add("/sys:/sys")
                    add(prootManager.selinuxMaskBind(rootfsDir))
                    add("${context.cacheDir.absolutePath}:/tmp")
                    addAll(prootManager.shizukuGuestBindArgs(rootfsDir, longForm = false))
                    addAll(prootManager.ociGuestBindArgs(rootfsDir, longForm = false))
                    prootManager.deviceModelDevicetreeBind()?.let(::add)
                    addAll(prootManager.androidSystemBindArgs(longForm = false))
                    addAll(prootManager.storageBindShortArgs())
                    addAll(prootManager.customBindShortArgs(prootManager.activeDistroId))
                },
                guestEnv = cleanGuestEnv(guestUser).drop(2),
                programAndArgs = listOf("/bin/sh", "-c", shellCmd),
                cngTmpDir = prootManager.ensureChrootNgTmpDir(),
            )
            return ProcessBuilder(inv.args).apply {
                environment().apply {
                    inv.hostEnv.forEach { (k, v) -> put(k, v) }
                }
                redirectErrorStream(true)
            }.start()
        }

        val identityArgs = if (guestUser.isRoot) {
            listOf("-0")
        } else {
            listOf("-i", "${guestUser.uid}:${guestUser.gid}")
        }
        val prootArgs = mutableListOf(
            prootBin, *identityArgs.toTypedArray(), "--kernel-release=6.2.1", "--link2symlink", "--sysvipc",
            // #550/#551: when the launch script exits, kill every remaining
            // tracee. Without this, the dbus-daemon that `dbus-launch` forks
            // outlives the session, proot stays alive tracing it, the host
            // Process never exits — and the exit thread that would surface
            // the failure (or clear the row) never runs. Also stops each
            // desktop start from leaking one dbus-daemon forever.
            "--kill-on-exit",
            // #325: foreign-arch rootfs runs through the bundled qemu-user loader.
            *prootManager.qemuUserArgs(prootManager.activeDistroId).toTypedArray(),
            *netPolicy.toTypedArray(),
            "-r", rootfsDir.absolutePath,
            "-b", "/dev",
            "-b", "/dev/urandom:/dev/random",
            "-b", "/proc",
            "-b", "/proc/self/fd:/dev/fd",
            "-b", "/proc/self/fd/0:/dev/stdin",
            "-b", "/proc/self/fd/1:/dev/stdout",
            "-b", "/proc/self/fd/2:/dev/stderr",
            "-b", "/sys",
            *prootManager.fakeProcBindArgs(rootfsDir, longForm = false),
            // Mask /sys/fs/selinux (Android enforces SELinux; exposing enforce=1
            // breaks guest cp -Z/restorecon in package postinst scripts, #283).
            "-b", prootManager.selinuxMaskBind(rootfsDir),
            // Writable /dev/shm (Android /dev is read-only, no shm) so GL/Mono
            // desktop apps that use POSIX shared memory work. See ProotManager.
            "-b", "${prootManager.ensureDevShm()}:/dev/shm",
            "-b", "${context.cacheDir.absolutePath}:/tmp",
            *prootManager.shizukuGuestBindArgs(rootfsDir, longForm = false),
            *prootManager.ociGuestBindArgs(rootfsDir, longForm = false),
            // #304: surface the device model at the devicetree path fastfetch reads.
            *(prootManager.deviceModelDevicetreeBind()?.let { arrayOf("-b", it) } ?: emptyArray()),
            // #304 part 2: optionally expose Android's system partitions (opt-in).
            *prootManager.androidSystemBindArgs(longForm = false),
        )
        // #300: remap privileged binds (<1024) up by +2000 when opted in.
        if (prootManager.remapLowPorts) prootArgs.add("-p")
        // #420: expose the user's shared storage (/storage, /sdcard) — same binds
        // the interactive shell uses, gated on the same opt-out. Without this the
        // desktop file manager saw an empty /sdcard.
        prootArgs.addAll(prootManager.storageBindShortArgs())
        // #301: per-distro user-defined extra binds.
        prootArgs.addAll(prootManager.customBindShortArgs(prootManager.activeDistroId))
        // /bin/sh works on both Alpine (symlink to busybox) and Debian
        // (symlink to dash). See ProotManager.runCommandInProot.
        prootArgs.addAll(listOf("-w", guestUser.home) + cleanGuestEnv(guestUser) + listOf("/bin/sh", "-c", shellCmd))

        return ProcessBuilder(prootArgs).apply {
            environment().apply {
                put("HOME", guestUser.home)
                put("USER", guestUser.username)
                put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
                // Pin TMPDIR to the cacheDir-backed /tmp bind; else the desktop
                // session (and terminals opened from it) inherit the Android
                // process TMPDIR (app cache host path), unreachable inside proot
                // → mktemp fails in desktop-environment terminals (#283).
                put("TMPDIR", "/tmp")
                put("PROOT_TMP_DIR", context.cacheDir.absolutePath)
                put("PROOT_LOADER", loaderPath)
                put("PROOT_L2S_DIR", prootManager.l2sEnvValue(prootManager.activeDistroId))
            }
            redirectErrorStream(true)
        }.start()
    }

    // ---- Nested Wayland (wlroots headless backend + wayvnc) ----

    /**
     * GPU passthrough env vars for accelerated Wayland/cage GL, shared by the
     * cage and native-compositor launch paths. Default (off) is virgl/virpipe —
     * GL 2.1, but present works on every path. When the experimental
     * `gpu_use_venus` pref is on, route Mesa through venus (guest Vulkan → vtest
     * → host Mali) + zink (modern GL, ~3.2 core), and force Mesa's wl_shm
     * CPU-copy WSI present path (`MESA_VK_WSI_DEBUG=sw`): no Android-EGL wlroots
     * compositor can import dma-bufs, so the GPU device must present over wl_shm.
     * Native Vulkan apps present fully (a visible cube); GL-via-zink renders at
     * GL 3.2 core (glmark2 ~180 fps) once BOTH fence AND semaphore feedback are
     * disabled — over vtest+AHB on Mali the guest never observes the feedback
     * writes and spins "stuck in fence wait" / "stuck in semaphore wait" (the
     * latter is the first-draw blocker fixed here; device-verified 2026-06-16).
     * Note: zink GL is fine OFFSCREEN (FBO/compute — verified by glReadPixels)
     * but a zink GL *window* doesn't present over these compositors. Root-caused
     * (2026-06-16): the cage/native compositors advertise only wl_shm (pixman, no
     * linux-dmabuf), so Mesa's EGL can't route zink+venus onto the kopper
     * (Vulkan-WSI-sw) present that DOES work — it falls back to zink-on-swrast,
     * whose drisw present never copies the rendered pixels into the committed
     * wl_shm buffer (flicker / stale frames). Not a venus or WSI bug: native
     * Vulkan (vkcube) presents fully over the identical path. Windowed GL needs
     * a dmabuf/GPU-capable compositor (deferred Phase C) or an upstream Mesa fix;
     * any guest-Mesa patch is per-distro and non-shippable. The flags are a no-op
     * for virpipe. [sep] is the per-site statement separator (" ; " for the cage
     * builder, "; " for the native buildString).
     */
    private fun gpuPassthroughEnv(sep: String): String =
        if (runBlocking { userPreferencesRepository.gpuUseVenus.first() }) {
            "export VTEST_SOCKET=/tmp/.virgl_test$sep" +
                "export VN_DEBUG=vtest$sep" +
                // Prefer the mesa-venus-fix venus ICD (libvulkan_virtio) if the
                // guest built+cached it: it writes back the guest CPU cache for
                // mapped host-visible memory before each submit so geometry-
                // animating GL (streamed vertex/uniform data) stops flickering
                // over vtest (project_virgl_cage_gpu_accel R6). Else the stock ICD.
                "if [ -f /usr/local/lib/haven/mesa-venus-fix/virtio_icd.json ]; then " +
                "export VK_DRIVER_FILES=/usr/local/lib/haven/mesa-venus-fix/virtio_icd.json; " +
                "else export VK_DRIVER_FILES=/usr/share/vulkan/icd.d/virtio_icd.json; fi$sep" +
                "export GALLIUM_DRIVER=zink$sep" +
                "export MESA_LOADER_DRIVER_OVERRIDE=zink$sep" +
                "export VN_PERF=no_fence_feedback,no_semaphore_feedback$sep" +
                "export MESA_VK_WSI_DEBUG=sw$sep" +
                // If the guest built+cached the patched zink (libgallium) via the
                // mesa-venus-fix build, LD_PRELOAD it so the per-frame UBO is
                // re-issued through the command stream — venus host-visible memory
                // isn't reliably GPU-visible over vtest, so without this the model
                // flickers off-screen ~2/3 of frames (project_virgl_cage_gpu_accel
                // R5). Absent cache => empty `preload` test fails => stock zink.
                // Path mirrors build.sh's PREFIX; see ProotManager.stageMesaVenusFix.
                "if [ -s /usr/local/lib/haven/mesa-venus-fix/preload ]; then " +
                "export LD_PRELOAD=\"\$(cat /usr/local/lib/haven/mesa-venus-fix/preload)\"; fi$sep"
        } else {
            "export GALLIUM_DRIVER=virpipe$sep" +
                "export VTEST_SOCKET=/tmp/.virgl_test$sep" +
                "export VN_PERF=no_fence_feedback$sep"
        }

    /**
     * Launch a wlroots-based compositor (Sway / Hyprland / niri) on
     * the headless backend inside the proot rootfs, exposed to the
     * outside world via `wayvnc` listening on [port]. The in-app VNC
     * client connects to localhost:port through the same path it uses
     * for Xvnc desktops, so the connect-side UI is unchanged.
     *
     * Auth model: this initial Phase 4 launches wayvnc with no
     * password (matches the existing X11 "-SecurityTypes None" fallback
     * when no .vnc/passwd exists). wayvnc's username/password auth
     * landed in 0.7+; supported distro packages range from 0.5 to 0.9,
     * so wiring auth is deferred until the version floor lifts.
     *
     * Singleton-friendly: each running NestedWayland DE gets its own
     * XDG_RUNTIME_DIR under `/tmp/xdg-runtime-<display>`. Multiple
     * nested compositors can run concurrently as long as their
     * displays differ.
     */
    private fun launchNestedWayland(
        compositorCmd: String,
        label: String,
        display: Int,
        port: Int,
    ): Process {
        val prootBin = prootManager.prootBinary
            ?: throw IllegalStateException("PRoot not available")
        val loaderPath = File(
            context.applicationInfo.nativeLibraryDir, "libproot_loader.so",
        ).absolutePath
        val rootfsDir = prootManager.activeRootfsDir
        prootManager.applyResolvConf(rootfsDir)
        File(rootfsDir, "root").mkdirs()
        val guestUser = ensureNestedWaylandUser(
            rootfsDir,
            prootManager.ensureGuestUser(rootfsDir, prootManager.activeDistroId),
        )
        File(rootfsDir, guestUser.home.trimStart('/')).mkdirs()

        val xdgInProot = "/tmp/xdg-runtime-$display"
        // Clear stale per-display debris from any prior unclean stop (a crash
        // that skipped stopDesktop) before this session repopulates the dir.
        cleanupDisplayRuntime(display)

        // wlroots' SHM allocator (the only buffer path on the headless
        // backend with WLR_RENDERER=pixman) calls POSIX shm_open() which
        // glibc maps to "/dev/shm/<random>". Android's /dev tmpfs has no
        // /dev/shm entry, so every buffer allocation fails:
        //   [wlr] [render/swapchain.c:105] Failed to allocate buffer
        // and the headless output never moves out of OUTPUT_POWER_OFF —
        // wayvnc connects but "Pauses frame capture" and the VNC client
        // sees only a grey rectangle. Bind a writable directory from
        // the app cache as /dev/shm inside the proot.
        val devShmHost = File(context.cacheDir, "dev-shm").apply {
            mkdirs()
            setReadable(true, false)
            setWritable(true, false)
            setExecutable(true, false)
        }

        // Wlroots headless setup:
        //  - WLR_BACKENDS=headless: skip DRM/libinput entirely.
        //  - WLR_HEADLESS_OUTPUTS=1: create one virtual output at boot.
        //    Without this, wlroots starts with zero outputs and the
        //    compositor's config-time `output HEADLESS-1 ...` directive
        //    has nothing to apply to.
        //  - WLR_LIBINPUT_NO_DEVICES=1: belt-and-braces for the input
        //    side; headless backend already provides virtual seat.
        //  - XKB_DEFAULT_LAYOUT=us: avoid xkbcommon falling back to
        //    /etc/default/keyboard which proot environments lack.
        //
        // niri uses smithay rather than wlroots and reads only some of
        // the above; passing them is harmless and the niri-specific
        // setup (auto-detect headless when no Wayland/DRM is found)
        // does the rest.
        //
        // Script structure: statements are separated by `;`, NOT `&&`.
        // An `&&`-chain that ends with `& ` (background operator) is
        // parsed by POSIX sh as "background the whole list", which would
        // background the env exports as well — so wayvnc would later run
        // with no XDG_RUNTIME_DIR. The semicolons keep each statement in
        // the foreground; only the compositor itself is backgrounded.
        // GPU broker: point the cage app's Mesa at Haven's virgl_test_server
        // (a surfaceless EGL/GLES2 context on the Android GPU, forked into
        // Haven's own process where libEGL reaches Mali). Idempotent — the JNI
        // tracks a single global server, so this shares the one already used by
        // the native compositor. Gated on the .so being present (only arm64
        // ships it) AND on the labwc JNI lib having loaded — calling the
        // native method without it throws UnsatisfiedLinkError and killed
        // the whole cage/present_app start (#469). Either way the skip is
        // soft: the cage stays on llvmpipe. The compositor itself stays on
        // pixman; only the app's GL is accelerated.
        val virglBin = File(
            context.applicationInfo.nativeLibraryDir, "libvirgl_test_server.so",
        )
        val virglEnv = if (WaylandBridge.available && virglBin.canExecute()) {
            WaylandBridge.nativeStartVirglServer(
                virglBin.absolutePath, File(context.cacheDir, ".virgl_test").absolutePath,
            )
            gpuPassthroughEnv(" ; ")
        } else {
            if (!WaylandBridge.available) {
                Log.w(TAG, "virgl skipped — labwc lib unavailable (${WaylandBridge.loadError}); cage app stays on llvmpipe")
            }
            ""
        }

        val shellCmd = buildString {
            append("set -e ; ")
            // The compositor proot runs as uid 1000 (`-i 1000:1000`, so
            // Sway/Hyprland's anti-root check passes), but no distro rootfs
            // ships a uid-1000 user. getpwuid(1000) then returns NULL,
            // which foot survives ("falling back to 'sh'") but fuzzel
            // dereferenced and segfaulted (#162 grey screen). Ensure a
            // uid-1000 passwd/group entry exists — idempotent (grep-guarded)
            // so it appends once and works for existing installs too. The
            // real Android app uid owns the rootfs, so the guest can write.
            append("grep -q ':x:${guestUser.uid}:' /etc/passwd 2>/dev/null || echo '${guestUser.username}:x:${guestUser.uid}:${guestUser.gid}:Haven:${guestUser.home}:/bin/bash' >> /etc/passwd ; ")
            append("grep -q ':x:${guestUser.gid}:' /etc/group 2>/dev/null || echo '${guestUser.username}:x:${guestUser.gid}:' >> /etc/group ; ")
            append("mkdir -p $xdgInProot ${guestUser.home}/.cache ${guestUser.home}/.config ; chmod 700 $xdgInProot ; ")
            append("export XDG_RUNTIME_DIR=$xdgInProot ; ")
            append("export HOME=${guestUser.home} ; ")
            append("export USER=${guestUser.username} ; ")
            append("export LOGNAME=${guestUser.username} ; ")
            append("[ -f /etc/profile.d/pulse.sh ] && . /etc/profile.d/pulse.sh ; ")
            append("[ -f /etc/profile.d/haven-sandbox.sh ] && . /etc/profile.d/haven-sandbox.sh ; ")
            append("[ -f /etc/profile.d/haven-tunnel.sh ] && . /etc/profile.d/haven-tunnel.sh ; ")
            append("export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:${guestUser.home}/.local/bin:${guestUser.home}/.cargo/bin ; ")
            for (entry in ProotManager.PROOT_SANDBOX_ENV) {
                append("export $entry ; ")
            }
            append("export WLR_BACKENDS=headless ; ")
            append("export WLR_HEADLESS_OUTPUTS=1 ; ")
            append("export WLR_LIBINPUT_NO_DEVICES=1 ; ")
            // Proot environments don't have DRM nodes, so the GLES2
            // renderer can't allocate DMA-buf-backed framebuffers and
            // wayvnc fails with "No supported buffer formats were found"
            // on the ext-image-copy-capture-v1 protocol. The pixman
            // software renderer exposes plain SHM buffers (ARGB8888 /
            // XRGB8888) that wayvnc can capture without GPU help.
            append("export WLR_RENDERER=pixman ; ")
            // App-level GPU accel for cage GL apps (see virglEnv above). Empty
            // string when the virgl server isn't available, so the cage falls
            // back to the unchanged llvmpipe software path.
            append(virglEnv)
            // Some wlroots versions also honour WLR_NO_HARDWARE_CURSORS
            // and refuse to start without it when running headless on
            // a system that lacks DRM nodes.
            append("export WLR_NO_HARDWARE_CURSORS=1 ; ")
            append("export XKB_DEFAULT_LAYOUT=us ; ")
            append("export XKB_DEFAULT_RULES=evdev ; ")
            append("export XDG_SESSION_TYPE=wayland ; ")
            // XWayland (started eagerly by some compositors, e.g. cage)
            // refuses to bind unless /tmp/.X11-unix carries the sticky bit.
            // proot's /tmp is the app cacheDir (ext4, honours S_ISVTX), so
            // create it 1777 up front. Harmless for compositors that don't
            // touch XWayland (Sway/Hyprland/niri here run Wayland-only).
            append("mkdir -p /tmp/.X11-unix ; chmod 1777 /tmp/.X11-unix 2>/dev/null ; ")
            // Clean any stale wayland sockets from a previous launch so the
            // wait loop polls for a fresh one and the "did the compositor
            // start?" branch is honest. Clean ALL wayland-N, not just -1:
            // different compositors land on different socket numbers
            // (Sway → wayland-1, cage → wayland-0).
            append("rm -f $xdgInProot/wayland-[0-9]* ; ")
            // `set +e` around the compositor launch so a non-zero exit
            // doesn't kill the script before the wait/diagnostic block.
            append("set +e ; ")
            append("$compositorCmd > $xdgInProot/compositor.log 2>&1 & ")
            append("comp_pid=\$! ; ")
            // Wait up to ~30 s for ANY wayland-N socket to appear, then bind
            // wayvnc to whichever one the compositor actually created
            // (cage → wayland-0, Sway → wayland-1), rather than assuming -1.
            // 60 * 0.5 s accommodates foreign-arch (qemu-user) compositors
            // on Arch/Debian x86_64 which take >10 s to initialize (#814).
            append("i=0 ; while [ -z \"\$(ls $xdgInProot 2>/dev/null | grep -E '^wayland-[0-9]+\$')\" ] && [ \$i -lt 60 ]; do sleep 0.5; i=\$((i+1)); done ; ")
            append("WL_SOCK=\$(ls $xdgInProot 2>/dev/null | grep -E '^wayland-[0-9]+\$' | head -1) ; ")
            append("if [ -z \"\$WL_SOCK\" ]; then ")
            append("echo '[haven] compositor did not create a wayland socket in $xdgInProot — log tail:' ; ")
            append("tail -n 50 $xdgInProot/compositor.log 2>&1 ; ")
            append("kill \$comp_pid 2>/dev/null ; ")
            append("exit 1 ; ")
            append("fi ; ")
            append("echo \"[haven] compositor up (socket \$WL_SOCK), starting wayvnc on $port\" ; ")
            append("export WAYLAND_DISPLAY=\$WL_SOCK ; ")
            // ~2 s grace period after the wayland socket appears, then
            // launch wayvnc. wayvnc 0.5 (Debian Bookworm) doesn't accept
            // --max-fps; restrict to flags supported across 0.5–0.9.
            // wayvnc exits when the compositor dies.
            append("sleep 2 ; ")
            // Capture-fallback shim: hides ext-image-copy-capture-v1
            // from wayvnc so it falls back to zwlr_screencopy_manager_v1.
            // The wlroots-0.19 headless backend reports zero buffer
            // formats on the ext path and wayvnc would bail with
            // "No supported buffer formats were found". The shim is
            // extracted in ProotManager.setupDesktop when a nested
            // Wayland DE is installed; a missing file does not block
            // the launch (LD_PRELOAD silently ignores nonexistent
            // libraries via the ld.so error path — wayvnc will still
            // come up, just back on the ext path that may grey-screen).
            append("export LD_PRELOAD=/usr/local/lib/haven/libhaven_wayvnc_shim.so ; ")
            append("exec wayvnc --render-cursor 0.0.0.0 $port")
        }

        // Present a non-root uid/gid (1000) instead of the usual `-0`
        // fake-root. Sway's drop_permissions() refuses to start unless
        // `setuid(0)` FAILS (proof that root can't be regained); under
        // `-0` setuid(0) is a no-op success, so Sway bails with "Unable
        // to drop root … refusing to start" (sway/main.c:170) — the #162
        // bug-B failure. `-i 1000:1000` makes the guest a normal user so
        // setuid(0) fails and the check passes. proot doesn't enforce DAC
        // (the real Android app uid owns the whole rootfs), so /root + the
        // seeded config stay readable, and the headless wlroots/pixman
        // path needs no real privileges. Verified: Sway now boots and
        // creates its HEADLESS-1 output.
        val netPolicy = prootManager.netPolicyArgs(prootManager.activeDistroId)
        val chrootNgBin = prootManager.resolveChrootNgBinaryIfEligible(
            distroId = prootManager.activeDistroId,
            hasNetPolicy = netPolicy.isNotEmpty(),
            allowPortRemapFallback = true,
        )
        if (chrootNgBin != null) {
            val inv = buildChrootNgCommand(
                chrootNgBinary = chrootNgBin,
                rootfsDir = rootfsDir,
                guestUser = guestUser,
                workdir = guestUser.home,
                rawBindSpecs = buildList {
                    add("/sys:/sys")
                    add(prootManager.selinuxMaskBind(rootfsDir))
                    add("${context.cacheDir.absolutePath}:/tmp")
                    addAll(prootManager.shizukuGuestBindArgs(rootfsDir, longForm = false))
                    addAll(prootManager.ociGuestBindArgs(rootfsDir, longForm = false))
                    prootManager.deviceModelDevicetreeBind()?.let(::add)
                    addAll(prootManager.androidSystemBindArgs(longForm = false))
                    addAll(prootManager.storageBindShortArgs())
                    addAll(prootManager.customBindShortArgs(prootManager.activeDistroId))
                },
                guestEnv = cleanGuestEnv(guestUser).drop(2),
                programAndArgs = listOf("/bin/sh", "-c", shellCmd),
                cngTmpDir = prootManager.ensureChrootNgTmpDir(),
            )
            Log.d(TAG, "Starting $label (nested wayland, chroot-ng) on port $port (display $display)")
            return ProcessBuilder(inv.args).apply {
                environment().apply {
                    inv.hostEnv.forEach { (k, v) -> put(k, v) }
                }
                redirectErrorStream(true)
            }.start()
        }

        val prootArgs = mutableListOf(
            prootBin, "-i", "${guestUser.uid}:${guestUser.gid}", "--kernel-release=6.2.1", "--link2symlink", "--sysvipc",
            "--kill-on-exit",
            // #325: foreign-arch rootfs runs through the bundled qemu-user loader.
            *prootManager.qemuUserArgs(prootManager.activeDistroId).toTypedArray(),
            *netPolicy.toTypedArray(),
            "-r", rootfsDir.absolutePath,
            "-b", "/dev",
            "-b", "/dev/urandom:/dev/random",
            "-b", "/proc",
            "-b", "/proc/self/fd:/dev/fd",
            "-b", "/proc/self/fd/0:/dev/stdin",
            "-b", "/proc/self/fd/1:/dev/stdout",
            "-b", "/proc/self/fd/2:/dev/stderr",
            "-b", "/sys",
            *prootManager.fakeProcBindArgs(rootfsDir, longForm = false),
            // Mask /sys/fs/selinux (Android enforces SELinux; exposing enforce=1
            // breaks guest cp -Z/restorecon in package postinst scripts, #283).
            "-b", prootManager.selinuxMaskBind(rootfsDir),
            "-b", "${context.cacheDir.absolutePath}:/tmp",
            "-b", "${devShmHost.absolutePath}:/dev/shm",
            *prootManager.shizukuGuestBindArgs(rootfsDir, longForm = false),
            *prootManager.ociGuestBindArgs(rootfsDir, longForm = false),
            // #304: surface the device model at the devicetree path fastfetch reads.
            *(prootManager.deviceModelDevicetreeBind()?.let { arrayOf("-b", it) } ?: emptyArray()),
            // #304 part 2: optionally expose Android's system partitions (opt-in).
            *prootManager.androidSystemBindArgs(longForm = false),
        )
        // #300: remap privileged binds (<1024) up by +2000 when opted in.
        if (prootManager.remapLowPorts) prootArgs.add("-p")
        // #420: expose the user's shared storage (/storage, /sdcard) — same binds
        // the interactive shell uses, gated on the same opt-out. Without this the
        // desktop file manager saw an empty /sdcard.
        prootArgs.addAll(prootManager.storageBindShortArgs())
        // #301: per-distro user-defined extra binds.
        prootArgs.addAll(prootManager.customBindShortArgs(prootManager.activeDistroId))
        prootArgs.addAll(listOf("-w", guestUser.home) + cleanGuestEnv(guestUser) + listOf("/bin/sh", "-c", shellCmd))

        Log.d(TAG, "Starting $label (nested wayland) on port $port (display $display)")

        return ProcessBuilder(prootArgs).apply {
            environment().apply {
                put("HOME", guestUser.home)
                put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
                // Pin TMPDIR to the cacheDir-backed /tmp bind; else the desktop
                // session (and terminals opened from it) inherit the Android
                // process TMPDIR (app cache host path), unreachable inside proot
                // → mktemp fails in desktop-environment terminals (#283).
                put("TMPDIR", "/tmp")
                put("PROOT_TMP_DIR", context.cacheDir.absolutePath)
                put("PROOT_LOADER", loaderPath)
                put("PROOT_L2S_DIR", prootManager.l2sEnvValue(prootManager.activeDistroId))
            }
            redirectErrorStream(true)
        }.start()
    }

    // ---- App windows: one GUI app in a cage kiosk, surfaced in the
    //      present_media overlay (not a full desktop). Reuses the nested-
    //      Wayland launch path with a per-call compositor command and is
    //      tracked by an opaque sessionId in a parallel registry, so it
    //      needs no compile-time DesktopEnvironment enum entry. ----

    /** State of one single-app cage kiosk surfaced as an overlay window. */
    data class AppWindowSession(
        val sessionId: String,
        /** The app command cage runs, e.g. "imv /root/x.png". */
        val command: String,
        val displayNumber: Int,
        val vncPort: Int,
        val state: DesktopState,
        val errorMessage: String? = null,
        /** Current sway output scale (updated live by [setAppWindowScale]). */
        val scale: Float = 1f,
    )

    private val _appWindows = MutableStateFlow<Map<String, AppWindowSession>>(emptyMap())
    val appWindows: StateFlow<Map<String, AppWindowSession>> = _appWindows.asStateFlow()
    private val _appWindowExits = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 16)
    /** Emits the sessionId of an app window when its in-guest process exits on its own. */
    val appWindowExits: kotlinx.coroutines.flow.SharedFlow<String> = _appWindowExits
    private val appWindowProcesses = java.util.concurrent.ConcurrentHashMap<String, Process>()

    /**
     * Make the active guest able to run a cage app as root: install `fakeroot`
     * (whose `fakeroot-tcp` works under proot — the default sysv variant needs
     * SysV IPC, which Android lacks) and confirm `fakeroot-tcp` is on PATH.
     * Returns true if it's available, so the caller passes the result as
     * [startAppWindow]'s `runAsRoot` (only wrap when the wrapper really exists).
     *
     * APT-only today (synaptic's use case is verified there); other families
     * package `fakeroot` differently and aren't validated under proot yet.
     */
    suspend fun ensureRunAsRoot(): Boolean {
        if (isUmlCageAvailable) return true
        val installCmd = when (prootManager.activeDistro.family) {
            PackageFamily.APT -> "DEBIAN_FRONTEND=noninteractive apt-get install -y fakeroot"
            else -> return false
        }
        // The install runs as root (runCommandInProot uses --root-id); the cage
        // that later wraps the app in fakeroot-tcp stays the non-root user.
        val (_, code) = prootManager.runCommandInProot(
            "command -v fakeroot-tcp >/dev/null 2>&1 || { $installCmd >/dev/null 2>&1; }; " +
                "command -v fakeroot-tcp >/dev/null 2>&1",
        )
        return code == 0
    }

    /**
     * True when the cage runtime (`sway` + `wayvnc`) is installed in the UML
     * guest (when UML is available) or in the active proot distro.
     */
    fun isCageRuntimeReady(): Boolean {
        val uml = umlDesktop
        if (uml != null && uml.isAvailable) return uml.isCageRuntimeReady()
        return prootManager.isDesktopInstalled(ProotManager.DesktopEnvironment.SWAY)
    }

    /**
     * Ensure the cage runtime is installed before [startAppWindow]. Uses the
     * fast UML guest runtime when available (and keeps the booted guest warm
     * for the upcoming launch), falling back to PRoot's Sway DE otherwise.
     */
    suspend fun ensureCageRuntime(): Boolean {
        val uml = umlDesktop
        if (uml != null && uml.isAvailable) return uml.ensureCageRuntime()
        if (isCageRuntimeReady()) return true
        prootManager.setupDesktop(vncPassword = "", de = ProotManager.DesktopEnvironment.SWAY)
        return isCageRuntimeReady()
    }

    /**
     * Launch [command] as a single-app `cage` kiosk and expose it over
     * wayvnc. Uses the UML guest cage when available (~3s cold boot, <1s warm
     * reuse), falling back to PRoot when UML is unavailable or when an app is
     * only installed inside the active PRoot distro (e.g. APT-only packs).
     */
    fun startAppWindow(
        command: String,
        resolution: String = "auto",
        scale: Float = 1f,
        runAsRoot: Boolean = false,
        multiWindow: Boolean = false,
        swayRules: List<String> = emptyList(),
        timeoutMs: Long = 15_000,
    ): AppWindowSession {
        val dm = context.resources.displayMetrics
        val (outW, outH) = resolveCageResolution(resolution, dm.widthPixels, dm.heightPixels)

        val uml = umlDesktop
        if (uml != null && uml.isAvailable) {
            val umlSession = uml.startCageWindow(
                command = command,
                outW = outW,
                outH = outH,
                scale = scale,
                multiWindow = multiWindow,
                swayRules = swayRules,
                timeoutMs = timeoutMs.coerceAtLeast(20_000L),
                onSessionExit = { exitedId ->
                    _appWindows.update { it - exitedId }
                    _appWindowExits.tryEmit(exitedId)
                },
            )
            if (umlSession.state == DesktopState.RUNNING) {
                _appWindows.update { it + (umlSession.sessionId to umlSession) }
                return umlSession
            }
            val missingInUml = umlSession.errorMessage?.contains("not found in UML guest") == true
            if (!missingInUml || !prootManager.isRootfsInstalled) {
                _appWindows.update { it + (umlSession.sessionId to umlSession) }
                return umlSession
            }
            // App isn't in Alpine APK (e.g. an APT-only pack installed in PRoot) ->
            // ensure PRoot's Sway runtime and fall through to the PRoot launcher.
            if (!prootManager.isDesktopInstalled(ProotManager.DesktopEnvironment.SWAY)) {
                runBlocking {
                    prootManager.setupDesktop(vncPassword = "", de = ProotManager.DesktopEnvironment.SWAY)
                }
            }
        }

        val sessionId = "appwin-${System.currentTimeMillis()}"
        // The cage runs the compositor as a non-root user (sway refuses to start
        // as root), so the app inherits uid 1000 and system tools (synaptic) go
        // read-only. `fakeroot-tcp` (LD_PRELOAD) makes the app's getuid() report
        // 0; proot doesn't enforce DAC so the writes still land. Caller passes
        // runAsRoot=true only after ensureRunAsRoot() confirmed fakeroot-tcp.
        val execCommand = resolveAppWindowExecCommand(command, runAsRoot)
        val display = allocateDisplay()
        val port = 5900 + display
        val scaleStr = formatCageScale(scale)
        val kioskRun = File(context.cacheDir, "haven-kiosk-$display.run")
        kioskRun.writeText(buildProotKioskRunScript(execCommand, display))
        val kioskConfig = File(context.cacheDir, "haven-kiosk-$display.config")
        kioskConfig.writeText(
            """
            |output HEADLESS-1 mode ${outW}x${outH}@60Hz
            |output HEADLESS-1 scale $scaleStr
            |output HEADLESS-1 enable
            |default_border none
            |default_floating_border none
            |hide_edge_borders both
            |gaps inner 0
            |gaps outer 0
            |${
                if (multiWindow) {
                    """for_window [app_id=".*"] floating enable
                      |for_window [class=".*"] floating enable""".trimMargin()
                } else {
                    """for_window [app_id=".*"] fullscreen enable
                      |for_window [class=".*"] fullscreen enable""".trimMargin()
                }
            }
            |${
                swayRules.joinToString("\n") { it.replace('\n', ' ') }
            }
            |exec sh /tmp/haven-kiosk-$display.run
            |""".trimMargin(),
        )
        val compositorCmd = "sway -c /tmp/haven-kiosk-$display.config"
        var session = AppWindowSession(sessionId, command, display, port, DesktopState.STARTING, scale = scale)
        _appWindows.update { it + (sessionId to session) }

        val process = try {
            launchNestedWayland(compositorCmd, "app:$command", display, port)
        } catch (e: Exception) {
            releaseDisplay(display)
            session = session.copy(state = DesktopState.ERROR, errorMessage = e.message)
            _appWindows.update { it + (sessionId to session) }
            return session
        }
        appWindowProcesses[sessionId] = process

        Thread({
            try {
                process.inputStream.bufferedReader().forEachLine { line ->
                    Log.d(TAG, "$sessionId[:$display]: $line")
                }
            } catch (_: Exception) {}
            val code = process.waitFor()
            Log.d(TAG, "$sessionId launch process exited: $code")
            appWindowProcesses.remove(sessionId)
            releaseDisplay(display)
            var exitedRunning = false
            _appWindows.update { current ->
                val s = current[sessionId] ?: return@update current
                when (s.state) {
                    DesktopState.STARTING -> current + (sessionId to s.copy(
                        state = DesktopState.ERROR,
                        errorMessage = "cage kiosk exited during startup (code $code)",
                    ))
                    DesktopState.RUNNING -> {
                        exitedRunning = true
                        current - sessionId
                    }
                    else -> current
                }
            }
            if (exitedRunning) _appWindowExits.tryEmit(sessionId)
        }, "appwin-$sessionId").apply { isDaemon = true }.start()

        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            _appWindows.value[sessionId]?.let { if (it.state == DesktopState.ERROR) return it }
            if (isPortListening(port)) {
                session = session.copy(state = DesktopState.RUNNING)
                _appWindows.update { it + (sessionId to session) }
                return session
            }
            Thread.sleep(300)
        }
        stopAppWindow(sessionId)
        val errored = AppWindowSession(
            sessionId, command, display, port, DesktopState.ERROR,
            errorMessage = "VNC port $port never came up within ${timeoutMs}ms",
        )
        _appWindows.update { it + (sessionId to errored) }
        return errored
    }

    /** Stop an app-window kiosk and release its display/slot. Idempotent. */
    fun stopAppWindow(sessionId: String) {
        if (sessionId.startsWith("uml-appwin-")) {
            umlDesktop?.stopCageWindow(sessionId)
            _appWindows.update { it - sessionId }
            return
        }
        val session = _appWindows.value[sessionId] ?: return
        appWindowProcesses[sessionId]?.destroyForcibly()
        appWindowProcesses.remove(sessionId)
        killAppWindowSession(session.displayNumber)
        releaseDisplay(session.displayNumber)
        _appWindows.update { it - sessionId }
    }

    /**
     * Live-change a running app window's sway output scale (the 3-finger pinch
     * gesture).
     */
    suspend fun setAppWindowScale(sessionId: String, scale: Float) {
        val session = _appWindows.value[sessionId] ?: return
        if (sessionId.startsWith("uml-appwin-")) {
            umlDesktop?.setCageScale(sessionId, scale)
            _appWindows.update { it + (sessionId to session.copy(scale = scale)) }
            return
        }
        val xdg = "/tmp/xdg-runtime-${session.displayNumber}"
        val s = formatCageScale(scale)
        val cmd = buildString {
            append("export XDG_RUNTIME_DIR=$xdg; ")
            append("for k in $xdg/sway-ipc.*.sock; do ")
            append("swaymsg -s \"\$k\" -t get_version >/dev/null 2>&1 && { ")
            append("swaymsg -s \"\$k\" output HEADLESS-1 scale $s >/dev/null 2>&1; break; }; ")
            append("done")
        }
        prootManager.runCommandInProot(cmd)
        _appWindows.update { it + (sessionId to session.copy(scale = scale)) }
    }

    /**
     * Refit a running app window to a screen area of [screenW]x[screenH].
     */
    suspend fun setAppWindowResolution(sessionId: String, screenW: Int, screenH: Int) {
        val session = _appWindows.value[sessionId] ?: return
        if (sessionId.startsWith("uml-appwin-")) {
            umlDesktop?.setCageResolution(sessionId, screenW, screenH)
            return
        }
        val (w, h) = computeAutoResolution(screenW, screenH)
        val xdg = "/tmp/xdg-runtime-${session.displayNumber}"
        val cmd = buildString {
            append("export XDG_RUNTIME_DIR=$xdg; ")
            append("for k in $xdg/sway-ipc.*.sock; do ")
            append("swaymsg -s \"\$k\" -t get_version >/dev/null 2>&1 && { ")
            append("swaymsg -s \"\$k\" output HEADLESS-1 mode ${w}x${h}@60Hz >/dev/null 2>&1; break; }; ")
            append("done")
        }
        prootManager.runCommandInProot(cmd)
    }

    private fun killAppWindowSession(display: Int) {
        val xdg = "/tmp/xdg-runtime-$display"
        try {
            val pids = findAppWindowSessionPids(xdg)
            if (pids.isNotEmpty()) {
                Log.d(TAG, "Killing app-window session (display $display): ${pids.joinToString(" ")}")
                terminateThenKillPids(pids)
            } else {
                Log.d(TAG, "No app-window processes for display $display")
            }
        } catch (e: Exception) {
            Log.w(TAG, "killAppWindowSession($display) failed: ${e.message}")
        }
    }

    /** Compositor log for an app-window session (grey-screen diagnostics). */
    fun appWindowCompositorLog(sessionId: String): String? {
        if (sessionId.startsWith("uml-appwin-")) {
            return umlDesktop?.cageCompositorLog(sessionId)
        }
        val display = _appWindows.value[sessionId]?.displayNumber ?: return null
        val logFile = File(context.cacheDir, "xdg-runtime-$display/compositor.log")
        return if (logFile.exists()) logFile.readText() else null
    }

    /**
     * Newest app-window compositor log across UML cage slots and PRoot displays.
     */
    fun latestAppWindowLog(): Pair<Int, File>? {
        val umlLatest = umlDesktop?.latestCageLog()
        val prootLatest = context.cacheDir.listFiles { f -> f.isDirectory && f.name.startsWith("xdg-runtime-") }
            ?.mapNotNull { dir ->
                val log = File(dir, "compositor.log")
                val display = dir.name.removePrefix("xdg-runtime-").toIntOrNull()
                if (log.exists() && display != null) display to log else null
            }
            ?.maxByOrNull { it.second.lastModified() }
        return listOfNotNull(umlLatest, prootLatest).maxByOrNull { it.second.lastModified() }
    }

    /**
     * Scan installed GUI applications across the UML guest (when available)
     * and the active PRoot rootfs (when installed), preferring PRoot entries
     * on name collision so host-accessible icon paths are preserved.
     */
    suspend fun scanInstalledApps(): AppScanResult {
        val uml = umlDesktop
        val umlApps = if (uml != null && uml.isAvailable) {
            runCatching { uml.scanInstalledApps().apps }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val prootResult = if (prootManager.isRootfsInstalled) {
            GuestAppScanner(prootManager).scan()
        } else {
            AppScanResult(emptyList(), 0, 0)
        }
        val byName = LinkedHashMap<String, InstalledApp>()
        for (app in umlApps) byName[app.name.lowercase()] = app
        for (app in prootResult.apps) byName[app.name.lowercase()] = app
        val merged = byName.values.sortedBy { it.name.lowercase() }
        return AppScanResult(
            apps = merged,
            iconsResolved = merged.count { it.iconPath != null },
            total = merged.size,
        )
    }

    /** True when something accepts a TCP connection on 127.0.0.1:[port]. */
    private fun isPortListening(port: Int): Boolean = try {
        java.net.Socket().use {
            it.connect(java.net.InetSocketAddress("127.0.0.1", port), 500)
            true
        }
    } catch (_: Exception) {
        false
    }

    // ---- Native Wayland compositor (uses JNI + virgl) ----

    private fun startNativeCompositor(
        de: ProotManager.DesktopEnvironment,
        shellCommand: String = "/bin/sh -l",
    ) {
        _desktops.update { it + (de to DesktopInstance(de, 0, 0, DesktopState.STARTING)) }

        try {
            val bridge = WaylandBridge

            // Prepare XDG runtime dir (must be mode 0700, owned by app)
            val xdgDir = File(context.cacheDir, "wayland-xdg").apply {
                mkdirs()
                setReadable(true, true)
                setWritable(true, true)
                setExecutable(true, true)
            }
            // Clean stale sockets
            File(xdgDir, "wayland-0").delete()
            File(xdgDir, "wayland-0.lock").delete()

            // Extract XKB data from assets on first use
            val xkbDir = File(context.filesDir, "xkb")
            if (!File(xkbDir, "rules/evdev").exists()) {
                Log.d(TAG, "Extracting XKB data...")
                extractAssetsDir(context, "xkb", xkbDir)
            }

            // Fontconfig pointing to system fonts
            val fontconfFile = File(context.cacheDir, "fonts.conf")
            if (!fontconfFile.exists()) {
                fontconfFile.writeText("""
                    <?xml version="1.0"?>
                    <!DOCTYPE fontconfig SYSTEM "urn:fontconfig:fonts.dtd">
                    <fontconfig>
                      <dir>/system/fonts</dir>
                      <cachedir>${context.cacheDir.absolutePath}/fontconfig-cache</cachedir>
                    </fontconfig>
                """.trimIndent())
                File(context.cacheDir, "fontconfig-cache").mkdirs()
            }

            // Set up native XWayland wrapper binary
            val xwaylandWrapper = File(
                context.applicationInfo.nativeLibraryDir, "libxwayland_wrapper.so",
            )
            val loaderPathXw = File(
                context.applicationInfo.nativeLibraryDir, "libproot_loader.so",
            ).absolutePath
            val rootfsDir = prootManager.activeRootfsDir
            prootManager.applyResolvConf(rootfsDir)
            android.system.Os.setenv("WLR_XWAYLAND", xwaylandWrapper.absolutePath, true)
            android.system.Os.setenv("HAVEN_PROOT_BIN", prootManager.prootBinary ?: "", true)
            android.system.Os.setenv("HAVEN_PROOT_LOADER", loaderPathXw, true)
            android.system.Os.setenv("HAVEN_PROOT_ROOTFS", rootfsDir.absolutePath, true)
            android.system.Os.setenv("HAVEN_CACHE_DIR", context.cacheDir.absolutePath, true)
            android.system.Os.setenv("HAVEN_XDG_DIR", xdgDir.absolutePath, true)
            // Clean stale X11 sockets before compositor starts XWayland
            val x11UnixDir = File(context.cacheDir, ".X11-unix")
            x11UnixDir.deleteRecursively()
            x11UnixDir.mkdirs()
            Log.d(TAG, "Starting native compositor: XDG_RUNTIME_DIR=${xdgDir.absolutePath}")
            bridge.nativeStart(
                xdgRuntimeDir = xdgDir.absolutePath,
                xkbConfigRoot = xkbDir.absolutePath,
                fontconfigFile = fontconfFile.absolutePath,
            )
            bridge.refreshCompositorState()

            // Wait for socket to appear
            val socket = File(xdgDir, "wayland-0")
            var waited = 0
            while (!socket.exists() && waited < 10) {
                Thread.sleep(500)
                waited++
            }
            if (socket.exists()) {
                Log.d(TAG, "Native compositor started, socket: ${socket.absolutePath}")
                WaylandSocketHelper.tryCreateSymlink(socket.absolutePath)
            } else {
                Log.e(TAG, "Native compositor socket not created after ${waited * 500}ms")
            }

            // Start virgl_test_server for GPU-accelerated OpenGL in PRoot apps
            val virglBin = File(context.applicationInfo.nativeLibraryDir, "libvirgl_test_server.so")
            val virglSocket = File(context.cacheDir, ".virgl_test")
            virglSocket.delete()
            if (virglBin.canExecute()) {
                Log.d(TAG, "Starting virgl_test_server...")
                bridge.nativeStartVirglServer(virglBin.absolutePath, virglSocket.absolutePath)
            }

            // Start PRoot with Wayland clients, bind-mounting the native socket
            val prootBin = prootManager.prootBinary ?: run {
                _desktops.update { it + (de to DesktopInstance(
                    de, 0, 0, DesktopState.ERROR,
                    errorMessage = "PRoot not available",
                )) }
                return
            }
            val loaderPath = File(
                context.applicationInfo.nativeLibraryDir, "libproot_loader.so",
            ).absolutePath
            val rootHome = File(rootfsDir, "root").apply { mkdirs() }

            // Autostart differs by native DE: the X11 desktop (#268) lands the
            // user in an X terminal via Xwayland (DISPLAY is exported below);
            // labwc manages the rootless-Xwayland windows, so no in-guest X WM
            // is needed. The Wayland native desktop autostarts its
            // waybar/thunar/foot set instead.
            val nativeAutostart = if (de.id == "x11-native") {
                "if command -v xterm >/dev/null 2>&1; then xterm -e $shellCommand 2>&1; " +
                    "else $shellCommand 2>&1; fi; "
            } else {
                "if [ -x /usr/bin/waybar ]; then " +
                    "dbus-run-session waybar >/tmp/waybar.log 2>&1 & sleep 2; " +
                    "fi; " +
                    "[ -x /usr/bin/thunar ] && thunar --daemon & " +
                    "foot -e $shellCommand 2>&1; "
            }

            // #300: remap privileged binds (<1024) up by +2000 when opted in.
            val portRemap = if (prootManager.remapLowPorts) arrayOf("-p") else emptyArray()
            // #301: per-distro user-defined extra binds.
            val customBinds = prootManager.customBindShortArgs(prootManager.activeDistroId).toTypedArray()
            val process = ProcessBuilder(
                prootBin, "-0", "--kernel-release=6.2.1", "--link2symlink", "--sysvipc",
                // #325: foreign-arch rootfs runs through the bundled qemu-user loader.
                *prootManager.qemuUserArgs(prootManager.activeDistroId).toTypedArray(),
                *prootManager.netPolicyArgs(prootManager.activeDistroId).toTypedArray(),
                *portRemap,
                "-r", rootfsDir.absolutePath,
                "-b", "/dev",
                "-b", "/dev/urandom:/dev/random",
                "-b", "${prootManager.ensureDevShm()}:/dev/shm",
                "-b", "/proc",
                "-b", "/proc/self/fd:/dev/fd",
                "-b", "/proc/self/fd/0:/dev/stdin",
                "-b", "/proc/self/fd/1:/dev/stdout",
                "-b", "/proc/self/fd/2:/dev/stderr",
                "-b", "/sys",
                *prootManager.fakeProcBindArgs(rootfsDir, longForm = false),
                // Mask /sys/fs/selinux (#283) — see ProotManager.selinuxMaskBind.
                "-b", prootManager.selinuxMaskBind(rootfsDir),
                "-b", "${context.cacheDir.absolutePath}:/tmp",
                "-b", "${xdgDir.absolutePath}:/tmp/xdg-runtime",
                *prootManager.shizukuGuestBindArgs(rootfsDir, longForm = false),
                *prootManager.ociGuestBindArgs(rootfsDir, longForm = false),
                // #304: surface the device model at the devicetree path fastfetch reads.
                *(prootManager.deviceModelDevicetreeBind()?.let { arrayOf("-b", it) } ?: emptyArray()),
                // #304 part 2: optionally expose Android's system partitions (opt-in).
                *prootManager.androidSystemBindArgs(longForm = false),
                // #420: expose the user's shared storage (/storage, /sdcard), same
                // as the shell — else the desktop file manager sees an empty /sdcard.
                *prootManager.storageBindShortArgs().toTypedArray(),
                *customBinds,
                "-w", "/root",
                *cleanGuestEnv().toTypedArray(),
                "/bin/sh", "-c",
                "export HOME=/root; " +
                    // Audio bridge (#257): pick up PULSE_SERVER if the bridge
                    // is running (it writes this file); harmless no-op otherwise.
                    "[ -f /etc/profile.d/pulse.sh ] && . /etc/profile.d/pulse.sh; " +
                    "[ -f /etc/profile.d/haven-sandbox.sh ] && . /etc/profile.d/haven-sandbox.sh; " +
                    "[ -f /etc/profile.d/haven-tunnel.sh ] && . /etc/profile.d/haven-tunnel.sh; " +
                    ProotManager.PROOT_SANDBOX_ENV.joinToString("; ") { "export $it" } + "; " +
                    "export XDG_RUNTIME_DIR=/tmp/xdg-runtime; " +
                    "export XDG_DATA_HOME=/root/.local/share; " +
                    "export XDG_DATA_DIRS=/usr/local/share:/usr/share; " +
                    "export GDK_BACKEND=wayland,x11; " +
                    "export WAYLAND_DISPLAY=wayland-0; " +
                    "unset FONTCONFIG_FILE; " +
                    "unset XKB_CONFIG_ROOT; " +
                    "export TERM=xterm-256color; " +
                    "export SHELL=${shellCommand.split(" ").first()}; " +
                    // GPU passthrough env (virpipe default, or venus+zink when the
                    // gpu_use_venus pref is on) — see gpuPassthroughEnv.
                    gpuPassthroughEnv("; ") +
                    // App launcher wrapper — invoked via fuzzel's
                    // `launch-prefix=/usr/local/bin/launch` and by labwc's
                    // menu Execute actions. Records each invocation +
                    // launched PID + the spawned command's own stderr to
                    // /tmp/haven-launch.log so we can diagnose tap-launch
                    // failures (see GlassHaven/Haven#161 follow-up: blank
                    // glyphs / fuzzel-doesn't-launch-on-tap). Without
                    // this, fuzzel forks the prefix script with no record
                    // of whether the click was even received.
                    "mkdir -p /usr/local/bin; cat > /usr/local/bin/launch <<'LAUNCHEOF'\n#!/bin/sh\nLOG=/tmp/haven-launch.log\necho \"[\$(date +%H:%M:%S)] launch \$*\" >> \"\$LOG\" 2>/dev/null\n\"\$@\" >> \"\$LOG\" 2>&1 &\necho \"[\$(date +%H:%M:%S)] launched pid=\$!\" >> \"\$LOG\" 2>/dev/null\nLAUNCHEOF\nchmod +x /usr/local/bin/launch; " +
                    // Set up XWayland for X11 app compatibility
                    "mkdir -p /tmp/.X11-unix; " +
                    "i=0; while ! ls /tmp/.X11-unix/X* >/dev/null 2>&1 && [ \$i -lt 5 ]; do sleep 1; i=\$((i+1)); done; " +
                    "if ls /tmp/.X11-unix/X* >/dev/null 2>&1; then " +
                        "XDISP=\$(ls /tmp/.X11-unix/ | sort -r | head -1 | sed 's/X//'); " +
                        "export DISPLAY=:\$XDISP; " +
                        "mkdir -p /etc/profile.d; echo \"export DISPLAY=:\$XDISP\" > /etc/profile.d/display.sh; " +
                    "fi; " +
                    // Auto-start desktop components (DE-specific — see nativeAutostart)
                    nativeAutostart +
                    "wait",
            ).apply {
                environment().apply {
                    put("HOME", "/root")
                    put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
                    // Pin TMPDIR to the cacheDir-backed /tmp bind (see #283):
                    // without it the native desktop session and its terminals
                    // inherit the Android app-cache TMPDIR, unreachable in proot.
                    put("TMPDIR", "/tmp")
                    put("PROOT_TMP_DIR", context.cacheDir.absolutePath)
                    put("PROOT_LOADER", loaderPath)
                    put("PROOT_L2S_DIR", prootManager.l2sEnvValue(prootManager.activeDistroId))
                    remove("FONTCONFIG_FILE")
                    remove("XKB_CONFIG_ROOT")
                }
                redirectErrorStream(true)
            }.start()

            processes[de] = process
            _desktops.update { it + (de to DesktopInstance(de, 0, 0, DesktopState.RUNNING)) }

            Thread({
                try {
                    process.inputStream.bufferedReader().forEachLine { line ->
                        Log.d(TAG, "NativeWayland: $line")
                    }
                } catch (_: Exception) {}
                Log.d(TAG, "NativeWayland PRoot exited: ${process.waitFor()}")
                processes.remove(de)
                _desktops.update { it - de }
            }, "native-wayland-log").apply { isDaemon = true }.start()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start native compositor", e)
            _desktops.update { it + (de to DesktopInstance(
                de, 0, 0, DesktopState.ERROR,
                errorMessage = e.message,
            )) }
        }
    }

    // ---- Helpers ----

    /** Kill orphaned Xvnc process for a specific display number. */
    private fun killOrphanedXvnc(display: Int) {
        killPids("Xvnc[:$display]", scanCmdlines().filter { xvncMatches(it.cmdline, display) }.map { it.pid })
    }

    /**
     * Sweep the rootfs's compositor + wayvnc + foot leftovers after the
     * proot launcher has been destroyForcibly()'d. Without this they
     * survive as orphans and block the next start_desktop on the
     * wayvncctl control socket. compositorCmd is the binary name from
     * LaunchSpec.NestedWayland (sway / Hyprland / niri); foot is the
     * auto-launched terminal; swaynag pops up on sway config errors.
     *
     * Matched via /proc/<pid>/cmdline rather than COMM because Android's
     * toybox `ps -A -o comm` wraps proot-launched binaries in [brackets]
     * (the kernel sees libproot_loader.so as the loaded ELF and only
     * sets the comm via prctl), so an exact equality match on COMM
     * misses them. cmdline always reflects the program's own argv[0]
     * (e.g. "/usr/sbin/wayvnc --render-cursor 0.0.0.0 5901").
     */
    private fun killOrphanedNestedWayland(compositorCmd: String) {
        // Match against the basename of cmdline argv[0]. The targets
        // include both the active compositor and its standard children
        // (wayvnc, foot, swaynag) so the next launch starts clean.
        // PREFIX match (`token*`) so wrapper binaries are caught too — e.g.
        // the `imv` launcher execs `imv-wayland`, which an exact match misses.
        val targets = listOf(compositorCmd, "wayvnc", "foot", "swaynag")
        try {
            val pids = findNestedWaylandPids(targets)
            if (pids.isNotEmpty()) {
                Log.d(TAG, "Killing nested-wayland orphans ($compositorCmd tree): ${pids.joinToString(" ")}")
                terminateThenKillPids(pids)
            } else {
                Log.d(TAG, "No nested-wayland orphans for $compositorCmd")
            }
        } catch (e: Exception) {
            Log.w(TAG, "killOrphanedNestedWayland($compositorCmd) failed: ${e.message}")
        }
    }

    /** Kill all orphaned Xvnc processes. */
    fun killAllOrphanedXvnc() {
        killPids("Xvnc", scanCmdlines().filter { xvncMatches(it.cmdline, display = null) }.map { it.pid })
    }

    /**
     * Every readable process as (pid, full command line), argv separated by
     * spaces, read directly in-process from `/proc/<pid>/cmdline` without
     * spawning `sh` or `tr` child processes (#501, #893).
     */
    private fun scanCmdlines(): List<ProcessCmdline> = try {
        scanProcCmdlines()
    } catch (e: Exception) {
        Log.w(TAG, "scanCmdlines failed: ${e.message}")
        emptyList()
    }

    private fun killPids(label: String, pids: List<String>) {
        if (pids.isEmpty()) {
            Log.d(TAG, "No $label processes to kill")
            return
        }
        Log.d(TAG, "Killing $label PIDs: ${pids.joinToString(" ")}")
        terminateThenKillPids(pids)
    }

    /**
     * Send SIGTERM first so GUI applications (Firefox, Chromium, LibreOffice)
     * can flush state and unlink profile lock files before SIGKILL sweeps any
     * processes still alive after the grace window (#812).
     */
    private fun terminateThenKillPids(pids: List<String>) {
        val clean = pids.map { it.trim() }.filter { it.isNotEmpty() }
        if (clean.isEmpty()) return
        for (pid in clean) {
            try {
                ProcessBuilder("kill", "-TERM", pid).start().waitFor()
            } catch (_: Exception) {}
        }
        val deadline = System.currentTimeMillis() + 600L
        while (System.currentTimeMillis() < deadline) {
            if (clean.none { File("/proc/$it").exists() }) return
            try {
                Thread.sleep(100)
            } catch (_: InterruptedException) {
                break
            }
        }
        for (pid in clean) {
            if (!File("/proc/$pid").exists()) continue
            try {
                ProcessBuilder("kill", "-9", pid).start().waitFor()
            } catch (_: Exception) {}
        }
    }

    /** Recursively extract an assets directory to the filesystem. */
    private fun extractAssetsDir(ctx: Context, assetPath: String, destDir: File) {
        val assets = ctx.assets
        val list = assets.list(assetPath) ?: return
        if (list.isEmpty()) {
            destDir.parentFile?.mkdirs()
            assets.open(assetPath).use { input ->
                destDir.outputStream().use { output -> input.copyTo(output) }
            }
        } else {
            destDir.mkdirs()
            for (child in list) {
                extractAssetsDir(ctx, "$assetPath/$child", File(destDir, child))
            }
        }
    }
}

// --- Cage headless-output geometry (pure, unit-tested) ---

/** Round up to the nearest even integer (encoders/VNC prefer even dimensions). */
private fun evenUp(n: Int): Int = if (n % 2 == 0) n else n + 1

/**
 * Resolve a cage [resolution] token to an even (width, height) for the sway
 * headless output. `"WxH"` is parsed (clamped, even); anything else (incl.
 * `"auto"`) derives a framebuffer matching the device aspect via
 * [computeAutoResolution].
 */
internal fun resolveCageResolution(
    resolution: String,
    deviceW: Int,
    deviceH: Int,
    shortEdgeBudget: Int = 720,
    longEdgeCap: Int = 1600,
): Pair<Int, Int> =
    parseWxH(resolution) ?: computeAutoResolution(deviceW, deviceH, shortEdgeBudget, longEdgeCap)

/**
 * A framebuffer matching the device aspect with the **short edge** at
 * [shortEdgeBudget] (capping the long edge at [longEdgeCap]), preserving the
 * device's orientation. Matching the aspect lets the VNC viewer fill the screen
 * without letterboxing; the modest budget keeps the pixman software renderer light.
 */
internal fun computeAutoResolution(
    deviceW: Int,
    deviceH: Int,
    shortEdgeBudget: Int = 720,
    longEdgeCap: Int = 1600,
): Pair<Int, Int> {
    val w = if (deviceW > 0) deviceW else 1080
    val h = if (deviceH > 0) deviceH else 1920
    val shortPx = minOf(w, h).toDouble()
    val longPx = maxOf(w, h).toDouble()
    var shortOut = shortEdgeBudget
    var longOut = Math.round(shortEdgeBudget * longPx / shortPx).toInt()
    if (longOut > longEdgeCap) {
        longOut = longEdgeCap
        shortOut = Math.round(longEdgeCap * shortPx / longPx).toInt()
    }
    val es = evenUp(shortOut)
    val el = evenUp(longOut)
    // Portrait device (h >= w) → (width=short, height=long); landscape → swapped.
    return if (h >= w) es to el else el to es
}

/** Parse a `"WxH"` token to a clamped, even (w, h), or null if not that shape. */
internal fun parseWxH(token: String): Pair<Int, Int>? {
    val m = Regex("""^(\d{2,5})x(\d{2,5})$""").matchEntire(token.trim()) ?: return null
    val w = evenUp(m.groupValues[1].toInt().coerceIn(160, 4096))
    val h = evenUp(m.groupValues[2].toInt().coerceIn(160, 4096))
    return w to h
}

/** Format a wlroots output scale for the sway config (`1`, `1.5`, `2`). */
internal fun formatCageScale(scale: Float): String {
    val c = scale.coerceIn(0.5f, 3f)
    return if (c == c.toInt().toFloat()) c.toInt().toString() else c.toString()
}

private val MOZILLA_BINARIES = setOf("firefox", "firefox-esr", "librewolf")
private val COMPOUND_SHELL_CHARS = charArrayOf(';', '&', '|', '\n', '`', '$', '(', ')', '<', '>')

/**
 * Sway and Hyprland refuse to start when `setuid(0)` succeeds (`proot -0`), so
 * nested-Wayland compositors always run under PRoot `-i 1000:1000` (#162).
 *
 * - When the user configured a non-root guest username (#718), honour that
 *   [ProotManager.GuestUserSpec] (`uid 1000`, `/home/<user>`, `USER=<user>`).
 * - When the guest is still configured as default `root`, synthesize the `haven`
 *   `uid 1000` identity rooted at `/root` so `USER` and `LOGNAME` match `/etc/passwd`
 *   instead of leaking `USER=root` into Sway terminals and child processes (#827).
 */
internal fun resolveNestedWaylandUser(
    configuredUser: ProotManager.GuestUserSpec,
): ProotManager.GuestUserSpec =
    if (!configuredUser.isRoot) {
        configuredUser
    } else {
        ProotManager.GuestUserSpec(
            username = "haven",
            uid = 1000,
            gid = 1000,
            home = "/root",
        )
    }

/**
 * Resolve the nested-Wayland guest identity and provision passwordless `sudo`,
 * unlocked `shadow`, PAM `su`, and `S_ISUID` bits on `su`/`sudo` when default
 * root mode synthesizes the uid-1000 `haven` user (discussion #1010).
 */
internal fun ensureNestedWaylandUser(
    rootfsDir: File,
    configuredUser: ProotManager.GuestUserSpec,
): ProotManager.GuestUserSpec {
    val resolved = resolveNestedWaylandUser(configuredUser)
    if (!configuredUser.isRoot || !rootfsDir.isDirectory) return resolved
    return ProotManager.provisionGuestUser(
        rootfsDir = rootfsDir,
        rawUsername = resolved.username,
        homeOverride = resolved.home,
    )
}

/**
 * True when [command] is a non-compound invocation of Firefox / LibreWolf (#812, #827).
 * Compound shell pipelines return false so arguments or wrappers are never altered
 * across shell control operators.
 */
internal fun isMozillaBrowserCommand(command: String): Boolean {
    val trimmed = command.trim()
    if (trimmed.isEmpty() || trimmed.any { it in COMPOUND_SHELL_CHARS }) return false
    val tokens = trimmed.split(Regex("\\s+"))
    for (t in tokens) {
        if (t == "env" || t == "fakeroot-tcp" || t == "fakeroot" || t == "exec") continue
        if (t.contains('=') && !t.startsWith('/')) continue
        return t.substringAfterLast('/') in MOZILLA_BINARIES
    }
    return false
}

/**
 * True when [command] is a simple invocation of Firefox / LibreWolf without an
 * explicit `--profile` or `-P` flag (#812). Compound shell pipelines return
 * false so arguments are never appended onto a shell control operator.
 */
internal fun isSimpleMozillaBrowserCommand(command: String): Boolean {
    if (!isMozillaBrowserCommand(command)) return false
    val tokens = command.trim().split(Regex("\\s+"))
    return tokens.none { it == "--profile" || it.startsWith("--profile=") || it == "-P" }
}

/**
 * Resolve the command to execute inside a PRoot Sway kiosk app window (#827).
 *
 * Mozilla browsers (`firefox`, `firefox-esr`, `librewolf`) refuse to start in
 * `nsAppRunner.cpp` whenever `geteuid() == 0` while `$XDG_RUNTIME_DIR` is owned
 * by the non-root Sway compositor (`uid 1000`):
 *   `Running Firefox as root in a regular user's session is not supported.`
 * Wrapping them in `fakeroot-tcp` also injects `libfakeroot.so` via `LD_PRELOAD`,
 * whose SysV `semop` IPC calls trip Firefox's seccomp filter. Strip any leading
 * `fakeroot-tcp` / `fakeroot` wrapper and ignore [runAsRoot] for Mozilla browsers.
 */
internal fun resolveAppWindowExecCommand(command: String, runAsRoot: Boolean): String {
    if (isMozillaBrowserCommand(command)) {
        val tokens = command.trim().split(Regex("\\s+"))
        val filtered = tokens.filterIndexed { index, token ->
            !(token == "fakeroot-tcp" || token == "fakeroot") ||
                tokens.take(index).any { prev ->
                    prev != "env" && prev != "fakeroot-tcp" && prev != "fakeroot" && prev != "exec" &&
                        !(prev.contains('=') && !prev.startsWith('/'))
                }
        }
        return filtered.joinToString(" ")
    }
    return if (runAsRoot) "fakeroot-tcp $command" else command
}

/**
 * Shell block that prevents Firefox / LibreWolf `"already running, but is not
 * responding"` dialogs when launching an Application window (#812):
 *  - If another Firefox / LibreWolf instance is live on another display (e.g.
 *    inside a running Xfce4 desktop), launches with `--no-remote --profile`
 *    pointed at a per-slot directory so both windows run concurrently.
 *  - Otherwise removes any stale `lock` / `.parentlock` files stranded by an
 *    unclean shutdown before launching the user's default profile.
 */
internal fun buildMozillaKioskLaunchBlock(execCommand: String, profileTag: String): String = """
    moz_live=0
    for p in /proc/[0-9]*; do
        [ -r "${'$'}p/cmdline" ] || continue
        [ "${'$'}{p##*/}" = "${'$'}${'$'}" ] && continue
        first=${'$'}(tr '\0' ' ' < "${'$'}p/cmdline" 2>/dev/null | awk '{print ${'$'}1}')
        case "${'$'}{first##*/}" in
            firefox|firefox-esr|firefox-bin|librewolf|librewolf-bin)
                moz_live=1
                break
                ;;
        esac
    done
    if [ "${'$'}moz_live" = "1" ]; then
        prof="${'$'}{HOME:-/root}/.cache/haven-kiosk-mozilla-$profileTag"
        mkdir -p "${'$'}prof"
        $execCommand --no-remote --profile "${'$'}prof"
    else
        rm -f "${'$'}{HOME:-/root}"/.mozilla/firefox/*/lock "${'$'}{HOME:-/root}"/.mozilla/firefox/*/.parentlock "${'$'}{HOME:-/root}"/.librewolf/*/lock "${'$'}{HOME:-/root}"/.librewolf/*/.parentlock 2>/dev/null || true
        $execCommand
    fi
""".trimIndent()

/** Build `/tmp/haven-kiosk-<display>.run` for PRoot single-app windows (#812). */
internal fun buildProotKioskRunScript(execCommand: String, display: Int): String {
    val body = if (isSimpleMozillaBrowserCommand(execCommand)) {
        buildMozillaKioskLaunchBlock(execCommand, "proot-$display")
    } else {
        execCommand
    }
    return "$body\nswaymsg exit\n"
}

/**
 * True when at least one PRoot distro rootfs exists on disk or is registered
 * in [prootManager] (#893). Used to skip the startup orphaned-Xvnc `/proc`
 * sweep on devices where Local Linux has never been installed.
 */
internal fun hasInstalledProotRootfs(filesDir: File, prootManager: ProotManager): Boolean =
    File(filesDir, "proot/rootfs").listFiles()?.any { it.isDirectory } == true ||
        prootManager.installedDistros.isNotEmpty()

/**
 * Read every readable `/proc/<pid>/cmdline` directly in-process in Kotlin
 * without forking `sh` or `tr` subprocesses (#893). Kernel threads (empty
 * `cmdline`) and processes whose `/proc/<pid>/cmdline` is unreadable or exits
 * mid-scan are skipped silently.
 */
internal fun scanProcCmdlines(procRoot: File = File("/proc")): List<ProcessCmdline> {
    val entries = procRoot.listFiles() ?: return emptyList()
    val result = ArrayList<ProcessCmdline>()
    for (entry in entries) {
        val pid = entry.name
        if (pid.isEmpty() || !pid.all { it.isDigit() }) continue
        val raw = runCatching { File(entry, "cmdline").readBytes() }.getOrNull() ?: continue
        if (raw.isEmpty()) continue
        for (i in raw.indices) {
            if (raw[i] == 0.toByte()) raw[i] = ' '.code.toByte()
        }
        val cmdline = String(raw, Charsets.UTF_8).trim()
        if (cmdline.isNotEmpty()) {
            result.add(ProcessCmdline(pid, cmdline))
        }
    }
    return result
}

/**
 * PIDs whose `/proc/<pid>/environ` contains an exact NUL-delimited
 * `XDG_RUNTIME_DIR=<xdg>` entry (#893).
 */
internal fun findAppWindowSessionPids(
    xdg: String,
    procRoot: File = File("/proc"),
): List<String> {
    val needle = "XDG_RUNTIME_DIR=$xdg".toByteArray(Charsets.UTF_8)
    val entries = procRoot.listFiles() ?: return emptyList()
    val matches = ArrayList<String>()
    for (entry in entries) {
        val pid = entry.name
        if (pid.isEmpty() || !pid.all { it.isDigit() }) continue
        val raw = runCatching { File(entry, "environ").readBytes() }.getOrNull() ?: continue
        if (raw.isEmpty()) continue
        if (containsNullDelimitedEntry(raw, needle)) {
            matches.add(pid)
        }
    }
    return matches
}

private fun containsNullDelimitedEntry(haystack: ByteArray, needle: ByteArray): Boolean {
    var start = 0
    while (start < haystack.size) {
        var end = start
        while (end < haystack.size && haystack[end] != 0.toByte()) {
            end++
        }
        if (end - start == needle.size) {
            var eq = true
            for (i in needle.indices) {
                if (haystack[start + i] != needle[i]) {
                    eq = false
                    break
                }
            }
            if (eq) return true
        }
        start = end + 1
    }
    return false
}

/**
 * PIDs whose `argv[0]` basename starts with any of [targets] (#893).
 *
 * Prefix match catches wrapper binaries too (e.g. `imv` execs `imv-wayland`).
 */
internal fun findNestedWaylandPids(
    targets: List<String>,
    procRoot: File = File("/proc"),
): List<String> {
    if (targets.isEmpty()) return emptyList()
    return scanProcCmdlines(procRoot).mapNotNull { proc ->
        val firstToken = proc.cmdline.trimStart().takeWhile { !it.isWhitespace() }
        val basename = firstToken.substringAfterLast('/')
        if (basename.isNotEmpty() && targets.any { target -> target.isNotEmpty() && basename.startsWith(target) }) {
            proc.pid
        } else {
            null
        }
    }
}

/** A process id paired with its full command line, argv separated by spaces. */
internal data class ProcessCmdline(val pid: String, val cmdline: String)

/**
 * Whether [cmdline] is an Xvnc serving [display] (any display when null).
 *
 * Matching on argv rather than on the process name is the point (#501): the
 * display only ever appears as an argument, so the previous `ps -A` filter —
 * which prints names and no arguments — could not match one and silently
 * killed nothing, leaving Xvnc running after the user pressed stop.
 *
 * The display is compared as a whole argument, not a substring, or stopping
 * `:1` would take `:10` and `:11` down with it.
 */
/**
 * Build the TigerVNC `Xvnc` command line for display `:display` (#605).
 *
 * Includes `-listen tcp -ac` so local and SSH reverse-forwarded X11 clients
 * (`-R 127.0.0.1:6010:127.0.0.1:<6000+display>`, `DISPLAY=localhost:10.0`)
 * can open windows on the display without copying `.Xauthority` to the remote
 * host.
 */
internal fun buildXvncCommand(display: Int, securityArg: String): String =
    "Xvnc :$display -geometry 1280x720 " +
        "$securityArg " +
        "-BlacklistThreshold 10000 " +
        "-localhost 0 -listen tcp -ac"

internal fun xvncMatches(cmdline: String, display: Int?): Boolean {
    // Two shapes are kill candidates: a plain Xvnc argv, and a proot HOST
    // process — whose argv[0] is libproot.so with the whole guest launch
    // script embedded, which is how every proot-launched Xvnc appears on the
    // host side (the old argv[0]-only match made the orphan sweep a silent
    // no-op for them, #551). Anything else that merely mentions Xvnc (a grep,
    // an echo) fails the argv[0] gate and is left alone.
    val argv = cmdline.trim().split(' ').filter { it.isNotEmpty() }
    val program = argv.firstOrNull()?.substringAfterLast('/') ?: return false
    val isPlainXvnc = program.startsWith("Xvnc")
    val isProotHost = program.contains("libproot") || program.contains("libchrootng")
    if (!isPlainXvnc && !isProotHost) return false
    if (display == null) return isPlainXvnc || cmdline.contains("Xvnc")
    // Whole-token display compare: ":1" must not claim ":10".
    val token = "Xvnc :$display"
    val idx = cmdline.indexOf(token)
    if (idx < 0) return false
    val after = idx + token.length
    return after >= cmdline.length || !cmdline[after].isDigit()
}
