package sh.haven.core.local

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import sh.haven.core.data.db.entities.ConnectionLog
import sh.haven.core.data.db.entities.ConnectionProfile
import sh.haven.core.data.preferences.UserPreferencesRepository
import sh.haven.core.data.repository.ConnectionLogRepository
import java.util.UUID
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "LocalSessionManager"

/**
 * The `sh -c` wrapper that launches the picked session manager ([cmd], whose
 * first word is [bin]) and degrades gracefully so the tab never dies silently
 * (#294 — "pick tmux, open a proot shell, it exits instantly"). Two failure
 * modes are handled:
 *  - binary not installed → fall straight to a login shell.
 *  - installed but exits non-zero — tmux can't create its socket under proot,
 *    an unknown option on an old build, etc. — leave the error on screen (it's
 *    also captured in the connection log) and drop to a login shell instead of
 *    ejecting the user. tmux/zellij/screen/byobu all exit 0 on a normal detach
 *    or quit, so the fallback only trips on a real startup failure, not on the
 *    user ending the session.
 *
 * [cmd] is run (not exec'd) so the `||` fallback can fire; on a clean exit the
 * wrapper simply ends and the PTY closes as before.
 */
/**
 * Exec a login shell in the guest, preferring `bash` when the distro ships one.
 *
 * `/bin/sh` was execed unconditionally, which on Debian is dash and on
 * Alpine/Void is busybox — so a guest with bash installed still dropped the
 * user into a minimal shell every time (#501). The test is made in the guest
 * rather than by looking for a binary from the app, so it holds for any distro
 * added under #162 without a per-distro table, and it falls back to exactly
 * the previous behaviour when there is no bash.
 */
internal const val GUEST_LOGIN_SHELL: String =
    "exec \"${'$'}(command -v bash 2>/dev/null || echo /bin/sh)\" -l"

internal fun sessionManagerWrapper(bin: String, cmd: String): String =
    "if command -v $bin >/dev/null 2>&1; then " +
        "$cmd || { echo \"[haven] $bin exited unexpectedly - falling back to a shell\" >&2; $GUEST_LOGIN_SHELL; }; " +
        "else $GUEST_LOGIN_SHELL; fi"

/**
 * Merge [overlay] into [base] env entries with KEY-OVERRIDE semantics: an
 * overlay key replaces the matching base `KEY=...` entry rather than relying on
 * execve duplicate-key ordering (which is libc-defined). New keys append. Used
 * to point a local shell at a running desktop's display sockets (#285).
 */
internal fun mergeEnv(base: Array<String>, overlay: Map<String, String>): Array<String> {
    val merged = LinkedHashMap<String, String>(base.size + overlay.size)
    for (entry in base) {
        val eq = entry.indexOf('=')
        if (eq < 0) merged[entry] = "" else merged[entry.substring(0, eq)] = entry.substring(eq + 1)
    }
    overlay.forEach { (k, v) -> merged[k] = v }
    return merged.map { (k, v) -> "$k=$v" }.toTypedArray()
}

private val ANDROID_SHELL_FALLBACK_DIRS = listOf(
    "/system/bin",
    "/system/xbin",
    "/sbin",
    "/su/bin",
    "/debug_ramdisk",
    "/vendor/bin",
)

private fun shSingleQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

/**
 * Startup script sourced via `ENV` by interactive Android `mksh` (`/system/bin/sh`)
 * sessions (#896, #897).
 *
 * Written in portable POSIX syntax so `sh -n` and non-`mksh` `/bin/sh` shells
 * parse it cleanly:
 * 1. Sources `/system/etc/mkshrc` first (if readable) to preserve Android's
 *    `HOSTNAME`, `USER`, `PS1`, `precmd`, and convenience aliases.
 * 2. Under `mksh` (`KSH_VERSION` non-empty), binds `^L` (`Ctrl+L`, `0x0C`) to
 *    `clear-screen` (`mksh` defaults `^L` to `redraw` and `^[L` to `clear-screen`).
 * 3. Applies [customPs1] (when non-blank) or an ANSI-colored prompt wrapped in
 *    `mksh`'s `\001\r` non-printing escape delimiters (when [colorPrompt] is true)
 *    so line wrapping never miscounts ANSI colour bytes.
 * 4. Sources `$HOME/.mkshrc` last (if readable) so user dotfiles can override.
 */
internal fun buildAndroidMkshrcContent(
    colorPrompt: Boolean = false,
    customPs1: String? = null,
): String = buildString {
    appendLine("[ -r /system/etc/mkshrc ] && . /system/etc/mkshrc")
    appendLine("if [ -n \"\${KSH_VERSION:-}\" ]; then")
    appendLine("  bind '^L=clear-screen' 2>/dev/null || true")
    appendLine("fi")
    val effectiveCustomPs1 = customPs1?.takeIf { it.isNotEmpty() }
    if (effectiveCustomPs1 != null) {
        appendLine("PS1=${shSingleQuote(effectiveCustomPs1)}")
        appendLine("export PS1")
    } else if (colorPrompt) {
        appendLine("if [ -n \"\${KSH_VERSION:-}\" ]; then")
        appendLine("  : \"\${HOSTNAME:=\$(getprop ro.product.device 2>/dev/null)}\"")
        appendLine("  : \"\${HOSTNAME:=android}\"")
        appendLine("  : \"\${USER:=\$(id -un 2>/dev/null || echo shell)}\"")
        appendLine("  _hc_soh=\$(printf '\\001')")
        appendLine("  _hc_cr=\$(printf '\\r')")
        appendLine("  _hc_esc=\$(printf '\\033')")
        appendLine("  _haven_precmd() {")
        appendLine("    _he=\$?")
        appendLine("    _hc_cols=\${COLUMNS:-80}")
        appendLine("    if [ \"\$_hc_cols\" -ge 1 ] && [ \"\$_hc_cols\" -le 500 ] 2>/dev/null; then")
        appendLine("      printf '%s%*s%s' \"\${_hc_soh}\" \"\$_hc_cols\" \"\" \"\${_hc_cr}\${_hc_esc}[K\${_hc_soh}\"")
        appendLine("    fi")
        appendLine("    if [ \"\$_he\" -ne 0 ]; then")
        appendLine("      printf '%s' \"\${_hc_soh}\${_hc_esc}[1;33m\${_hc_soh}[\${_he}] \${_hc_soh}\${_hc_esc}[0m\${_hc_soh}\"")
        appendLine("    fi")
        appendLine("  }")
        appendLine("  _hc_uid=\"\${USER_ID:-\$(id -u 2>/dev/null || echo 1)}\"")
        appendLine("  if [ \"\$_hc_uid\" -eq 0 ] 2>/dev/null; then")
        appendLine("    PS1=\"\${_hc_soh}\${_hc_cr}\\\$(_haven_precmd)\${_hc_soh}\${_hc_esc}[1;31m\${_hc_soh}\\\$USER@\\\$HOSTNAME\${_hc_soh}\${_hc_esc}[0m\${_hc_soh}:\${_hc_soh}\${_hc_esc}[1;34m\${_hc_soh}\\\${PWD:-?}\${_hc_soh}\${_hc_esc}[0m\${_hc_soh} # \"")
        appendLine("  else")
        appendLine("    PS1=\"\${_hc_soh}\${_hc_cr}\\\$(_haven_precmd)\${_hc_soh}\${_hc_esc}[1;32m\${_hc_soh}\\\$USER@\\\$HOSTNAME\${_hc_soh}\${_hc_esc}[0m\${_hc_soh}:\${_hc_soh}\${_hc_esc}[1;34m\${_hc_soh}\\\${PWD:-?}\${_hc_soh}\${_hc_esc}[0m\${_hc_soh} \\\$ \"")
        appendLine("  fi")
        appendLine("  unset _hc_uid")
        appendLine("  export HOSTNAME USER PS1")
        appendLine("fi")
    }
    appendLine("[ -n \"\${HOME:-}\" ] && [ -r \"\$HOME/.mkshrc\" ] && . \"\$HOME/.mkshrc\"")
}

/**
 * Build `(command, args)` for `LocalShellMode.ANDROID_SHELL` (#270, #894, #896, #897).
 *
 * - Default (`startAsRoot = false`, `workingDir = null`, `mkshrcPath = null`,
 *   `customShell = null`): changes into [defaultHomeDir] and `exec`s an interactive
 *   login shell (`-l`).
 * - [mkshrcPath]: exports `ENV` pointing at Haven's generated `mkshrc` wrapper
 *   (including inside `su -c`, falling back to `/data/local/tmp/.haven-mkshrc` if
 *   SELinux restricts `su` from reading the app cache dir).
 * - [customShell]: resolves the requested shell executable (`command -v` + `-x`,
 *   evaluated inside `su -c` when [startAsRoot] is true), updates `SHELL`, unsets
 *   the `mksh`-specific `ENV` file for non-`sh`/`mksh` shells (such as `zsh` or
 *   `bash`) so their own startup files/history/completions run natively, and falls
 *   back to [shellBinary] with a stderr notice if the binary is unavailable.
 */
/**
 * Wrap a root shell launch script so it enters Android init (PID 1)'s mount
 * namespace via `nsenter -t 1 -m --` when available and permitted (#909).
 * Probes with a no-op shell before `exec` so missing `nsenter` or SELinux
 * denial prints a notice and continues cleanly in the current mount namespace.
 */
private fun wrapRootLaunchInInitMountNamespace(
    launchStep: String,
    shellBinary: String,
): String {
    val escapedShell = shellBinary.replace("'", "'\\''")
    val nsPayload = shSingleQuote(launchStep)
    val nsNotice = shSingleQuote(
        "[haven] nsenter -t 1 -m unavailable or denied; continuing in current mount namespace"
    )
    return "if command -v nsenter >/dev/null 2>&1 && nsenter -t 1 -m -- '$escapedShell' -c : 2>/dev/null; then " +
        "exec nsenter -t 1 -m -- '$escapedShell' -c $nsPayload; " +
        "else echo $nsNotice >&2; $launchStep; fi"
}

private fun buildBashPromptEnvSetup(
    colorPrompt: Boolean,
    customPs1: String?,
): String {
    val bashPromptCommand =
        "_he=\$?; shopt -s checkwinsize 2>/dev/null; " +
            "if [ \"\$_he\" -ne 0 ]; then _haven_ec=\"[\$_he] \"; else _haven_ec=\"\"; fi; " +
            "_hc_c=\${COLUMNS:-}; " +
            "[ -z \"\$_hc_c\" ] && _hc_c=\$(stty size 2>/dev/null | { read _ _w && printf %s \"\$_w\"; }); " +
            "[ \"\${_hc_c:-0}\" -ge 1 ] && [ \"\${_hc_c:-0}\" -le 500 ] 2>/dev/null && " +
            "printf '%*s\\r\\033[K' \"\$_hc_c\" \"\"; " +
            "(exit \$_he)"
    val effectiveCustomPs1 = customPs1?.takeIf { it.isNotEmpty() }
    val ps1Setup = when {
        effectiveCustomPs1 != null -> "export PS1=${shSingleQuote(effectiveCustomPs1)}; "
        colorPrompt -> {
            val rootPs1 = """\[\e[1;33m\]${'$'}{_haven_ec}\[\e[1;31m\]${'$'}{USER}@${'$'}{HOSTNAME}\[\e[0m\]:\[\e[1;34m\]${'$'}{PWD:-?}\[\e[0m\] # """
            val userPs1 = """\[\e[1;33m\]${'$'}{_haven_ec}\[\e[1;32m\]${'$'}{USER}@${'$'}{HOSTNAME}\[\e[0m\]:\[\e[1;34m\]${'$'}{PWD:-?}\[\e[0m\] \$ """
            ": \"\${HOSTNAME:=\$(getprop ro.product.device 2>/dev/null)}\"; " +
                ": \"\${HOSTNAME:=android}\"; " +
                ": \"\${USER:=\$(id -un 2>/dev/null || echo shell)}\"; " +
                "export HOSTNAME USER; " +
                "if [ \"\${USER_ID:-\$(id -u 2>/dev/null || echo 1)}\" -eq 0 ] 2>/dev/null; then " +
                "export PS1=${shSingleQuote(rootPs1)}; " +
                "else export PS1=${shSingleQuote(userPs1)}; fi; "
        }
        else -> ""
    }
    return "export PROMPT_COMMAND=${shSingleQuote(bashPromptCommand)}; $ps1Setup"
}

internal fun buildAndroidShellInvocation(
    defaultHomeDir: String,
    startAsRoot: Boolean = false,
    workingDir: String? = null,
    shellBinary: String = "/system/bin/sh",
    mkshrcPath: String? = null,
    customShell: String? = null,
    customPs1: String? = null,
    colorPrompt: Boolean = false,
    useInitMountNamespace: Boolean = false,
): Pair<String, Array<String>> {
    val targetDir = workingDir?.trim()?.takeIf { it.isNotEmpty() } ?: defaultHomeDir
    val escapedDir = targetDir.replace("'", "'\\''")
    val trimmedCustom = customShell?.trim()?.takeIf { it.isNotEmpty() }
    val trimmedMkshrc = mkshrcPath?.trim()?.takeIf { it.isNotEmpty() }

    if (trimmedCustom == null && trimmedMkshrc == null) {
        return if (!startAsRoot) {
            val plainCmd = "cd '$escapedDir' 2>/dev/null; exec $shellBinary -l"
            shellBinary to arrayOf(shellBinary, "-c", plainCmd)
        } else {
            val escapedShell = shellBinary.replace("'", "'\\''")
            val baseInnerCmd = "cd '$escapedDir' 2>/dev/null; exec '$escapedShell' -l"
            val innerCmd = if (useInitMountNamespace) {
                wrapRootLaunchInInitMountNamespace(baseInnerCmd, shellBinary)
            } else {
                baseInnerCmd
            }
            val suPayload = innerCmd.replace("'", "'\\''")
            val rootScript = "if command -v su >/dev/null 2>&1; then exec su -c '$suPayload'; " +
                "else echo '[haven] su not found on PATH; falling back to unprivileged shell' >&2; " +
                "cd '$escapedDir' 2>/dev/null; exec $shellBinary -l; fi"
            shellBinary to arrayOf(shellBinary, "-c", rootScript)
        }
    }

    val mkshEnvSetup = if (trimmedMkshrc != null) {
        val qPath = shSingleQuote(trimmedMkshrc)
        val fallbackContent = shSingleQuote(buildAndroidMkshrcContent(colorPrompt = colorPrompt, customPs1 = customPs1))
        "if [ -r $qPath ]; then export ENV=$qPath; " +
            "elif [ -d /data/local/tmp ]; then " +
            "printf '%s' $fallbackContent > /data/local/tmp/.haven-mkshrc 2>/dev/null && export ENV=/data/local/tmp/.haven-mkshrc; fi; "
    } else {
        ""
    }

    val escapedFallback = shellBinary.replace("'", "'\\''")
    val launchStep = if (trimmedCustom == null) {
        "${mkshEnvSetup}cd '$escapedDir' 2>/dev/null; exec '$escapedFallback' -l"
    } else {
        val qCustom = shSingleQuote(trimmedCustom)
        val customNotice = shSingleQuote("[haven] Custom shell not found: $trimmedCustom; falling back to $shellBinary")
        val nonMkshPs1 = customPs1?.takeIf { it.isNotEmpty() }
            ?.let { "export PS1=${shSingleQuote(it)}; " }
            .orEmpty()
        val bashPromptSetup = buildBashPromptEnvSetup(colorPrompt = colorPrompt, customPs1 = customPs1)
        "cd '$escapedDir' 2>/dev/null; " +
            "_haven_sh=\$(command -v $qCustom 2>/dev/null || true); " +
            "if [ -n \"\$_haven_sh\" ] && [ -x \"\$_haven_sh\" ]; then " +
            "case \"\${_haven_sh##*/}\" in sh|mksh) $mkshEnvSetup;; *bash*) unset ENV; $bashPromptSetup;; *) unset ENV; $nonMkshPs1;; esac; " +
            "export SHELL=\"\$_haven_sh\"; exec \"\$_haven_sh\" -l; " +
            "else echo $customNotice >&2; ${mkshEnvSetup}export SHELL='$escapedFallback'; exec '$escapedFallback' -l; fi"
    }

    return if (!startAsRoot) {
        shellBinary to arrayOf(shellBinary, "-c", launchStep)
    } else {
        val rootInner = if (useInitMountNamespace) {
            wrapRootLaunchInInitMountNamespace(launchStep, shellBinary)
        } else {
            launchStep
        }
        val suPayload = rootInner.replace("'", "'\\''")
        val rootScript = "if command -v su >/dev/null 2>&1; then exec su -c '$suPayload'; " +
            "else echo '[haven] su not found on PATH; falling back to unprivileged shell' >&2; " +
            "$launchStep; fi"
        shellBinary to arrayOf(shellBinary, "-c", rootScript)
    }
}

/**
 * Construct `PATH` for native Android local shells (`LocalShellMode.ANDROID_SHELL`, #842).
 * Preserves Android's `init.environ.rc` directories (`System.getenv("PATH")`, e.g.
 * `/product/bin`, `/apex/.../bin`, `/system_ext/bin`) in order while ensuring standard
 * command and root-manager (`su`) paths (`/system/xbin`, `/sbin`, `/su/bin`,
 * `/debug_ramdisk`) remain reachable on custom ROMs and Magisk/KernelSU/SuperSU setups.
 */
internal fun buildAndroidShellPath(inheritedPath: String? = System.getenv("PATH")): String {
    val ordered = LinkedHashSet<String>()
    inheritedPath?.split(':')
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?.forEach { ordered.add(it) }
    ANDROID_SHELL_FALLBACK_DIRS.forEach { ordered.add(it) }
    return ordered.joinToString(":")
}

/**
 * Resolve the effective locale to export into [rootfsDir] (#721).
 * On glibc distros (where `usr/lib/locale` exists), exporting `LC_ALL=en_US.UTF-8`
 * before `locale-gen` has generated `/usr/lib/locale/locale-archive` (or
 * `/usr/lib/locale/en_US.utf8`) causes bash and every child tool to emit
 * `setlocale: LC_ALL: cannot change locale (en_US.UTF-8): No such file or directory`.
 * Fall back to `C.UTF-8` (built into glibc) until the requested locale is present.
 * Non-glibc rootfses (e.g. Alpine musl, no `usr/lib/locale`) return [requestedLocale] unchanged.
 */
internal fun resolveGuestLocale(rootfsDir: java.io.File, requestedLocale: String): String {
    if (
        requestedLocale.isBlank() ||
        requestedLocale.equals("C.UTF-8", ignoreCase = true) ||
        requestedLocale.equals("C", ignoreCase = true) ||
        requestedLocale.equals("POSIX", ignoreCase = true)
    ) {
        return requestedLocale
    }
    val localeRoot = java.io.File(rootfsDir, "usr/lib/locale")
    if (!localeRoot.isDirectory) return requestedLocale
    if (java.io.File(localeRoot, "locale-archive").exists()) return requestedLocale
    val normalized = requestedLocale.replace("UTF-8", "utf8").replace("utf-8", "utf8")
    if (
        java.io.File(localeRoot, requestedLocale).exists() ||
        java.io.File(localeRoot, normalized).exists()
    ) {
        return requestedLocale
    }
    return "C.UTF-8"
}

/**
 * Manages active local terminal sessions.
 * Follows the same lifecycle pattern as MoshSessionManager.
 */
@Singleton
class LocalSessionManager @Inject constructor(
    @ApplicationContext private val context: Context,
    val prootManager: ProotManager,
    val desktopManager: DesktopManager,
    val systemVmManager: SystemVmManager,
    val guestServiceManager: GuestServiceManager,
    val guestRecipeRepository: sh.haven.core.local.proot.GuestRecipeRepository,
    val audioBridge: AudioBridge,
    private val preferences: UserPreferencesRepository,
    private val connectionLog: ConnectionLogRepository,
    private val shizukuPtyClient: ShizukuPtyClient,
    private val notifyBridge: sh.haven.core.local.guestnotify.GuestNotifyBridge,
) {

    /**
     * Latest user-configured session manager (tmux/zellij/screen/byobu/none).
     * Cached from the preferences flow on a private scope so [buildCommand]
     * can read it synchronously. Defaults to NONE until the first emission.
     *
     * Why this matters: when Haven is killed (process crash, force-stop,
     * Android lifecycle), every PRoot child dies — including any agent
     * the user was running inside the local session. Wrapping the shell
     * in a tmux/zellij/screen session means the next time Haven launches
     * the same profile, `tmux new-session -A` re-attaches if the server
     * survived (it does in some lifecycles) or starts cleanly otherwise,
     * preserving scrollback and process state across restarts.
     */
    @Volatile
    private var sessionManager: UserPreferencesRepository.SessionManager =
        UserPreferencesRepository.SessionManager.NONE

    /** LANG exported into newly-opened local shells (#282). */
    @Volatile
    private var terminalLocale: String = UserPreferencesRepository.DEFAULT_TERMINAL_LOCALE

    /** Opt-in: enter PID 1's mount namespace inside rooted Android Shell sessions (#909). */
    @Volatile
    private var rootShellInitMountNamespace: Boolean = false

    private val prefScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        prefScope.launch {
            preferences.sessionManager.collect { sessionManager = it }
        }
        prefScope.launch {
            preferences.terminalLocale.collect { terminalLocale = it }
        }
        prefScope.launch {
            preferences.rootShellInitMountNamespace.collect { rootShellInitMountNamespace = it }
        }
    }

    /**
     * Auto-start the guest notification bridge (#851) when a local session
     * opens and the master opt-in is enabled, so `haven-notify` "just works"
     * without an explicit MCP attach. Stages the helper (re-copy idiom) and
     * binds the abstract socket; both are idempotent. The bridge is cheap (no
     * hardware engine), so it simply runs while started; detach/pref-off stops
     * it. Async on [prefScope] so session start is never blocked on DataStore.
     */
    private fun maybeStartNotifyBridge() {
        prefScope.launch {
            if (!preferences.notifyGuestExposureEnabled.first()) return@launch
            prootManager.stageHavenNotifyArtifacts()
            runCatching { notifyBridge.start() }
        }
    }

    data class SessionState(
        val sessionId: String,
        val profileId: String,
        val label: String,
        val status: Status,
        val localSession: LocalSession? = null,
        val useAndroidShell: Boolean = false,
        val localShellMode: ConnectionProfile.LocalShellMode =
            if (useAndroidShell) ConnectionProfile.LocalShellMode.ANDROID_SHELL
            else ConnectionProfile.LocalShellMode.PROOT,
        val localShellRoot: Boolean = false,
        val localWorkingDir: String? = null,
        val localColorPrompt: Boolean = false,
        val localCustomPs1: String? = null,
        val localShellCommand: String? = null,
        /** Distro to open the proot shell in; null = the active distro. */
        val prootDistroId: String? = null,
        /**
         * Extra env merged (key-override) into the proot launch so this shell
         * joins a running desktop session — DISPLAY / WAYLAND_DISPLAY /
         * XDG_RUNTIME_DIR (#285). Null = a plain shell. Resolved by the
         * suspend caller via [resolveDesktopEnv]; ignored for Android shells.
         */
        val desktopEnv: Map<String, String>? = null,
    ) {
        enum class Status { CONNECTING, CONNECTED, DISCONNECTED, ERROR }
    }

    private val _sessions = MutableStateFlow<Map<String, SessionState>>(emptyMap())
    val sessions: StateFlow<Map<String, SessionState>> = _sessions.asStateFlow()

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "local-session-io").apply { isDaemon = true }
    }

    val activeSessions: List<SessionState>
        get() = _sessions.value.values.filter {
            it.status == SessionState.Status.CONNECTED ||
                it.status == SessionState.Status.CONNECTING
        }

    fun registerSession(
        profileId: String,
        label: String,
        useAndroidShell: Boolean = false,
        prootDistroId: String? = null,
        desktopEnv: Map<String, String>? = null,
        localShellMode: ConnectionProfile.LocalShellMode =
            if (useAndroidShell) ConnectionProfile.LocalShellMode.ANDROID_SHELL
            else ConnectionProfile.LocalShellMode.PROOT,
        localShellRoot: Boolean = false,
        localWorkingDir: String? = null,
        localColorPrompt: Boolean = false,
        localCustomPs1: String? = null,
        localShellCommand: String? = null,
    ): String {
        // Reap any superseded dead shells for this profile before minting a
        // fresh one. A local shell never reconnects, so a DISCONNECTED entry is
        // dead forever — its only value is letting the agent read the final
        // output, which is moot once a new shell opens on the same profile.
        // Without this, every disconnect→reconnect (or a proot stream drop that
        // exits the PTY via LocalSession.onExited) leaves the old DISCONNECTED
        // session and its ring behind, piling up in list_sessions.
        reapDeadSessionsForProfile(profileId)
        val sessionId = UUID.randomUUID().toString()
        _sessions.update { map ->
            map + (sessionId to SessionState(
                sessionId = sessionId,
                profileId = profileId,
                label = label,
                status = SessionState.Status.CONNECTING,
                useAndroidShell = localShellMode == ConnectionProfile.LocalShellMode.ANDROID_SHELL,
                localShellMode = localShellMode,
                localShellRoot = localShellRoot,
                localWorkingDir = localWorkingDir,
                localColorPrompt = localColorPrompt,
                localCustomPs1 = localCustomPs1,
                localShellCommand = localShellCommand,
                prootDistroId = prootDistroId,
                desktopEnv = desktopEnv,
            ))
        }
        return sessionId
    }

    /**
     * Validate that Shizuku is running, authorized, and bound before opening a
     * `SHIZUKU` local terminal (#837). Throws [ShizukuUnavailableException] or
     * [ShizukuPermissionDeniedException] with a clear diagnostic message.
     */
    suspend fun ensureShizukuReady() {
        shizukuPtyClient.ensureReady()
    }

    /**
     * Find or seed the canonical unpinned `LOCAL` carrier profile for [shellMode]
     * (never hijacking a distro-pinned PRoot profile, #863), and either reuse a
     * connected session matching [ProotManager.activeDistroId] or register a new
     * `CONNECTING` session ready for headless attachment (#555).
     */
    suspend fun resolveOrRegisterAgentShell(
        connectionRepository: sh.haven.core.data.repository.ConnectionRepository,
        shellMode: ConnectionProfile.LocalShellMode,
        reuse: Boolean,
        desktopEnv: Map<String, String>?,
    ): Triple<ConnectionProfile, String, SessionState?> {
        if (shellMode == ConnectionProfile.LocalShellMode.SHIZUKU) ensureShizukuReady()
        val defaultLabel = when (shellMode) {
            ConnectionProfile.LocalShellMode.SHIZUKU -> "Shizuku Shell"
            ConnectionProfile.LocalShellMode.ANDROID_SHELL -> "Android Shell"
            ConnectionProfile.LocalShellMode.PROOT -> "Local Shell"
        }
        val candidates = connectionRepository.getAll().filter {
            it.connectionType == "LOCAL" &&
                it.resolvedLocalShellMode == shellMode &&
                (shellMode != ConnectionProfile.LocalShellMode.PROOT || it.prootDistroId.isNullOrBlank())
        }
        val profile = candidates.firstOrNull { it.label == defaultLabel }
            ?: candidates.firstOrNull()
            ?: run {
                val seeded = ConnectionProfile(
                    label = defaultLabel,
                    host = "localhost",
                    username = "",
                    port = 0,
                    connectionType = "LOCAL",
                    useAndroidShell = shellMode == ConnectionProfile.LocalShellMode.ANDROID_SHELL,
                    localShellMode = shellMode.name,
                )
                connectionRepository.save(seeded)
                connectionRepository.getAll().firstOrNull {
                    it.connectionType == "LOCAL" &&
                        it.label == defaultLabel &&
                        it.resolvedLocalShellMode == shellMode &&
                        (shellMode != ConnectionProfile.LocalShellMode.PROOT || it.prootDistroId.isNullOrBlank())
                } ?: seeded
            }
        val activeDistroId = prootManager.activeDistroId
        val alive = if (reuse) {
            getSessionsForProfile(profile.id).firstOrNull { session ->
                session.status == SessionState.Status.CONNECTED &&
                    (
                        shellMode != ConnectionProfile.LocalShellMode.PROOT ||
                            (session.prootDistroId ?: activeDistroId) == activeDistroId
                        )
            }
        } else {
            null
        }
        val sessionId = alive?.sessionId ?: run {
            val sessionDistroId = if (shellMode == ConnectionProfile.LocalShellMode.PROOT) {
                profile.prootDistroId ?: activeDistroId.takeIf { it.isNotBlank() }
            } else {
                profile.prootDistroId
            }
            registerSession(
                profile.id,
                profile.label,
                shellMode == ConnectionProfile.LocalShellMode.ANDROID_SHELL,
                sessionDistroId,
                desktopEnv = desktopEnv,
                localShellMode = shellMode,
                localShellRoot = profile.localShellRoot,
                localWorkingDir = profile.localWorkingDir,
                localColorPrompt = profile.localColorPrompt,
                localCustomPs1 = profile.localCustomPs1,
                localShellCommand = profile.localShellCommand,
            )
        }
        return Triple(profile, sessionId, alive)
    }

    /**
     * Remove DISCONNECTED (process-exited) local sessions for [profileId] and
     * free their agent-scrollback rings. Live (CONNECTING / CONNECTED) sessions
     * are untouched. Called from [registerSession] so dead shells for the
     * profile being (re)opened don't accumulate in the session list.
     */
    private fun reapDeadSessionsForProfile(profileId: String) {
        val deadIds = _sessions.value.values
            .filter { it.profileId == profileId && it.status == SessionState.Status.DISCONNECTED }
            .map { it.sessionId }
        if (deadIds.isEmpty()) return
        _sessions.update { map -> map - deadIds.toSet() }
        deadIds.forEach { agentMirror.remove(it) }
    }

    /**
     * Mark a session as connected. The actual process starts when
     * [createTerminalSession] is called.
     */
    fun connectSession(sessionId: String) {
        _sessions.value[sessionId]
            ?: throw IllegalStateException("Session $sessionId not found")
        _sessions.update { map ->
            val existing = map[sessionId] ?: return@update map
            map + (sessionId to existing.copy(status = SessionState.Status.CONNECTED))
        }
    }

    /**
     * Returns the busybox sh argv for this session, optionally wrapped
     * in the user's chosen session manager. The wrapper uses
     * `command -v <bin>` so that picking tmux/zellij/etc without the
     * binary installed in the rootfs falls back to a plain login shell
     * instead of leaving the user with a dead PTY. The wrapper `exec`s
     * the session-manager binary so signals (SIGWINCH, SIGHUP) reach
     * tmux directly, not through an intermediate sh.
     *
     * When [plain] is true the user's `sessionManager` preference is
     * ignored entirely and a bare login shell is execed — needed for
     * agent-driven test sessions that depend on Haven's own scrollback
     * ring being filled (which a multiplexer's DECSTBM-based status bar
     * defeats).
     */
    private fun sessionManagerShellArgs(sessionName: String, plain: Boolean = false): Array<String> {
        // Use /bin/sh rather than /bin/busybox: Alpine's /bin/sh is a
        // symlink to busybox, Debian's is a symlink to dash, both
        // accept -l / -c with the same semantics. Hardcoding busybox
        // breaks any non-Alpine distro added under issue #162.
        if (plain) return arrayOf("/bin/sh", "-c", GUEST_LOGIN_SHELL)
        val mgr = sessionManager
        val template = mgr.command
        if (template == null) {
            return arrayOf("/bin/sh", "-c", GUEST_LOGIN_SHELL)
        }
        // No '.' or ':' — tmux treats them as session:window.pane separators (#358).
        val sanitizedName = sessionName.replace(Regex("[^A-Za-z0-9_-]"), "-")
        val cmd = template(sanitizedName)
        // First word of the command is the binary we test for. tmux,
        // zellij, screen, byobu — all single-word executables.
        val bin = cmd.substringBefore(' ')
        return arrayOf("/bin/sh", "-l", "-c", sessionManagerWrapper(bin, cmd))
    }

    /**
     * Build the shell command for a local session.
     * Uses proot if a rootfs is installed, otherwise falls back to /system/bin/sh.
     *
     * When [plain] is true the session-manager wrapper (tmux/zellij/screen/byobu)
     * is skipped and a bare login shell is execed — see
     * [sessionManagerShellArgs].
     */
    /**
     * `(id, label)` for every installed distro — the choices a LOCAL
     * profile's distro picker offers (#per-distro-local). Empty when no
     * rootfs is installed (the picker then just isn't shown).
     */
    fun installedDistros(): List<Pair<String, String>> =
        prootManager.installedDistros.map { it.id to it.label }

    fun buildCommand(
        useAndroidShell: Boolean = false,
        plain: Boolean = false,
        distroId: String? = null,
        startAsRoot: Boolean = false,
        workingDir: String? = null,
        colorPrompt: Boolean = false,
        customPs1: String? = null,
        customShell: String? = null,
    ): Triple<String, Array<String>, Array<String>> {
        val prootBinary = prootManager.prootBinary
        // A LOCAL profile may pin a specific distro; otherwise follow the
        // global active distro (the original behaviour). If the pinned
        // distro isn't installed, fall through to the Android-shell branch
        // rather than launching a broken rootfs.
        val targetDistro = distroId ?: prootManager.activeDistroId

        return if (!useAndroidShell && prootBinary != null && prootManager.isRootfsInstalledFor(targetDistro)) {
            // PRoot with the target distro's rootfs
            val rootfsDir = prootManager.rootfsDirFor(targetDistro)
            Log.d(
                TAG,
                "Preparing guest session: distro=$targetDistro rootfs=${rootfsDir.name} active=${prootManager.activeDistroId}",
            )

            // Android has no /etc/resolv.conf, so Haven owns the guest's. Rewrite it
            // on every launch from the configured DNS mode (#446) so changing the
            // setting takes effect without reinstalling the distro.
            prootManager.applyResolvConf(rootfsDir, targetDistro)
            prootManager.applyMirrorConfig(rootfsDir, targetDistro)
            val cmd = prootBinary
            // Append a session-manager wrapper if the user picked one
            // (tmux/zellij/screen/byobu). The wrapper falls back to a
            // plain login shell if the binary isn't installed in the
            // rootfs, so picking tmux without `apk add tmux` degrades
            // to today's behaviour rather than failing the session.
            val routingCfg = prootManager.routingConfig(targetDistro)
            val tunnelEnv = prootManager.guestTunnelEnvVars(targetDistro)
            val baseShellArgs: Array<String> = sessionManagerShellArgs("haven-local", plain = plain)
            val shellArgs: Array<String> = if (
                routingCfg.useProxychains &&
                tunnelEnv.containsKey("PROXYCHAINS_CONF_FILE") &&
                ProotRouting.isProxychainsInstalled(rootfsDir)
            ) {
                arrayOf("proxychains4", "-q", "-f", ProotRouting.GUEST_PROXYCHAINS_CONF_ABS) + baseShellArgs
            } else {
                baseShellArgs
            }
            // Writable /dev/shm overlay (Android's /dev is read-only with no shm),
            // matching the one-shot (runCommandInProot) and desktop launch paths.
            val devShm = prootManager.ensureDevShm()
            // #300: shift privileged (<1024) binds up by +2000 so guest
            // services on low ports are reachable despite Android blocking
            // the app uid from binding them. Opt-in (default off).
            val portRemap = if (prootManager.remapLowPorts) arrayOf("-p") else emptyArray()
            // #301: opt out of exposing the user's shared storage to the guest.
            // Same binds the desktop launchers use (#420) — see storageBindShortArgs.
            val storageBinds = prootManager.storageBindShortArgs().toTypedArray()
            // #301: per-distro user-defined extra binds (any Android path into
            // the guest). Keyed on the distro this session actually runs.
            val customBinds = prootManager.customBindShortArgs(targetDistro).toTypedArray()
            val guestUser = prootManager.ensureGuestUser(rootfsDir, targetDistro)
            ProotManager.ensureAptSandboxConfig(rootfsDir)
            val netPolicy = prootManager.netPolicyArgs(targetDistro)
            val effectiveLocale = resolveGuestLocale(rootfsDir, terminalLocale)
            val chrootNgBin = prootManager.resolveChrootNgBinaryIfEligible(
                distroId = targetDistro,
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
                        addAll(storageBinds)
                        addAll(customBinds)
                        add("${context.cacheDir.absolutePath}:/tmp")
                        addAll(prootManager.shizukuGuestBindArgs(rootfsDir, longForm = false))
                        addAll(prootManager.ociGuestBindArgs(rootfsDir, longForm = false))
                        prootManager.deviceModelDevicetreeBind()?.let(::add)
                        addAll(prootManager.androidSystemBindArgs(longForm = false))
                    },
                    guestEnv = buildList {
                        add("HOME=${guestUser.home}")
                        add("USER=${guestUser.username}")
                        add("LOGNAME=${guestUser.username}")
                        add("TERM=xterm-256color")
                        add("LANG=$effectiveLocale")
                        add("LC_ALL=$effectiveLocale")
                        add("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:${guestUser.home}/.local/bin:${guestUser.home}/.cargo/bin")
                        add("SHELL=/bin/sh")
                        add("TMPDIR=/tmp")
                        add("XDG_RUNTIME_DIR=/tmp")
                        add("XDG_DATA_HOME=${guestUser.home}/.local/share")
                        add("XDG_DATA_DIRS=/usr/local/share:/usr/share")
                        add("XDG_CONFIG_HOME=${guestUser.home}/.config")
                        add("XDG_CACHE_HOME=${guestUser.home}/.cache")
                        add("${ShizukuBridgeProtocol.SOCKET_ENV_VAR}=${ShizukuBridgeProtocol.GUEST_SOCKET_PATH}")
                        add("${OciBridgeProtocol.SOCKET_ENV_VAR}=${OciBridgeProtocol.GUEST_SOCKET_PATH}")
                        add("${OciBridgeProtocol.DISTRO_ENV_VAR}=$targetDistro")
                        addAll(ProotManager.PROOT_SANDBOX_ENV)
                        tunnelEnv.forEach { (k, v) -> add("$k=$v") }
                    },
                    programAndArgs = shellArgs.toList(),
                    cngTmpDir = prootManager.ensureChrootNgTmpDir(),
                )
                return Triple(
                    inv.binary,
                    inv.args.toTypedArray(),
                    inv.hostEnv.map { (k, v) -> "$k=$v" }.toTypedArray(),
                )
            }

            val identityArgs = if (guestUser.isRoot) {
                arrayOf("-0")
            } else {
                arrayOf("-i", "${guestUser.uid}:${guestUser.gid}")
            }
            val args = arrayOf(
                prootBinary,
                *identityArgs,           // #718: -0 (root) or -i 1000:1000 (non-root user)
                "--kernel-release=6.2.1",
                "--link2symlink",        // fix link() for X11 lock files
                "--sysvipc",             // #375: SysV IPC emulation (fakeroot/makepkg)
                // #325: foreign-arch rootfs runs through the bundled qemu-user
                // loader. Empty for host-arch rootfses.
                *prootManager.qemuUserArgs(targetDistro).toTypedArray(),
                *netPolicy.toTypedArray(),
                *portRemap,
                "-r", rootfsDir.absolutePath,
                "-b", "/dev",
                // Device nodes Android's read-only /dev lacks. Without these the
                // interactive shell can't do POSIX shared memory or /dev/fd I/O,
                // so apps (browsers, .NET/Mono, anything using shm_open) fail —
                // these are the same binds the one-shot/desktop paths already use
                // on this proot binary (#266).
                "-b", "/dev/urandom:/dev/random",
                "-b", "$devShm:/dev/shm",
                "-b", "/proc/self/fd:/dev/fd",
                "-b", "/proc/self/fd/0:/dev/stdin",
                "-b", "/proc/self/fd/1:/dev/stdout",
                "-b", "/proc/self/fd/2:/dev/stderr",
                "-b", "/proc",
                "-b", "/sys",
                // #780: overlay readable synthetic /proc files (/proc/version,
                // /proc/loadavg, /proc/stat, /proc/uptime, /proc/vmstat, sysctls)
                // after `-b /proc` so tools like VS Code (`grep /proc/version`),
                // `free`, `top`, and `ps` don't hit Android SELinux EACCES.
                *prootManager.fakeProcBindArgs(rootfsDir, longForm = false),
                // Mask the guest's /sys/fs/selinux: Android is SELinux-enforcing,
                // and exposing enforce=1 makes guest coreutils fail cp -Z/mkdir -Z/
                // restorecon in package postinst scripts (e.g. openssh-server → no
                // /etc/ssh/sshd_config, #283). Matches the one-shot install path.
                "-b", prootManager.selinuxMaskBind(rootfsDir),
                *storageBinds,
                *customBinds,
                "-b", "${context.cacheDir.absolutePath}:/tmp",
                *prootManager.shizukuGuestBindArgs(rootfsDir, longForm = false),
                *prootManager.ociGuestBindArgs(rootfsDir, longForm = false),
                // #304: surface the device model at the devicetree path fastfetch reads.
                *(prootManager.deviceModelDevicetreeBind()?.let { arrayOf("-b", it) } ?: emptyArray()),
                // #304 part 2: optionally expose Android's system partitions (opt-in).
                *prootManager.androidSystemBindArgs(longForm = false),
                "-w", guestUser.home,
            ) + shellArgs
            val env = arrayOf(
                "HOME=${guestUser.home}",
                "USER=${guestUser.username}",
                "LOGNAME=${guestUser.username}",
                "TERM=xterm-256color",
                "LANG=$effectiveLocale",
                // LC_ALL outranks LANG for every locale category, and older seeded
                // .profiles force LC_ALL=C.UTF-8 when unset — set it too so the
                // user's chosen locale actually takes effect (#374).
                "LC_ALL=$effectiveLocale",
                "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:${guestUser.home}/.local/bin:${guestUser.home}/.cargo/bin",
                "SHELL=/bin/sh",
                // XDG base dirs so desktop/X11 apps and `startx`/dbus-run-session
                // launched from the shell find their config/data and a writable
                // runtime dir instead of erroring (#261). RUNTIME_DIR == /tmp,
                // which is the cacheDir bind (writable).
                "XDG_RUNTIME_DIR=/tmp",
                "XDG_DATA_HOME=${guestUser.home}/.local/share",
                "XDG_DATA_DIRS=/usr/local/share:/usr/share",
                "XDG_CONFIG_HOME=${guestUser.home}/.config",
                "XDG_CACHE_HOME=${guestUser.home}/.cache",
                // #718 / #780 / #827: disable bubblewrap (glycin SVG loader),
                // Chromium/Electron user-namespace, and Mozilla seccomp child sandboxes inside PRoot.
                *ProotManager.PROOT_SANDBOX_ENV.toTypedArray(),
                *tunnelEnv.map { (k, v) -> "$k=$v" }.toTypedArray(),
                "PROOT_TMP_DIR=${context.cacheDir.absolutePath}",
                "${ShizukuBridgeProtocol.SOCKET_ENV_VAR}=${ShizukuBridgeProtocol.GUEST_SOCKET_PATH}",
                "${OciBridgeProtocol.SOCKET_ENV_VAR}=${OciBridgeProtocol.GUEST_SOCKET_PATH}",
                "${OciBridgeProtocol.DISTRO_ENV_VAR}=$targetDistro",
                "PROOT_LOADER=${java.io.File(context.applicationInfo.nativeLibraryDir, "libproot_loader.so").absolutePath}",
                "PROOT_L2S_DIR=${prootManager.l2sEnvValue(targetDistro)}",
            )
            Triple(cmd, args, env)
        } else {
            // Fallback / explicit Android shell (#270, #894, #896, #897)
            val home = context.filesDir.absolutePath
            val effectiveColorPrompt = useAndroidShell && colorPrompt
            val effectiveCustomPs1 = if (useAndroidShell) customPs1 else null
            val effectiveCustomShell = if (useAndroidShell) customShell else null
            val mkshrcContent = buildAndroidMkshrcContent(
                colorPrompt = effectiveColorPrompt,
                customPs1 = effectiveCustomPs1,
            )
            val hashSuffix = Integer.toUnsignedString(mkshrcContent.hashCode(), 16)
            val mkshrcFile = java.io.File(context.cacheDir, ".haven-mkshrc-$hashSuffix.sh")
            val stagedMkshrcPath = runCatching {
                context.cacheDir.mkdirs()
                mkshrcFile.writeText(mkshrcContent)
                mkshrcFile.setReadable(true, false)
                mkshrcFile.absolutePath
            }.getOrNull()
            val (cmd, args) = buildAndroidShellInvocation(
                defaultHomeDir = home,
                startAsRoot = useAndroidShell && startAsRoot,
                workingDir = if (useAndroidShell) workingDir else null,
                mkshrcPath = stagedMkshrcPath,
                customShell = effectiveCustomShell,
                customPs1 = effectiveCustomPs1,
                colorPrompt = effectiveColorPrompt,
                useInitMountNamespace = useAndroidShell && startAsRoot && rootShellInitMountNamespace,
            )
            val env = buildList {
                add("HOME=$home")
                add("TERM=xterm-256color")
                add("LANG=$terminalLocale")
                add("LC_ALL=$terminalLocale")
                add("PATH=${buildAndroidShellPath()}")
                add("SHELL=/system/bin/sh")
                add("TMPDIR=${context.cacheDir.absolutePath}")
                if (stagedMkshrcPath != null) add("ENV=$stagedMkshrcPath")
            }.toTypedArray()
            Triple(cmd, args, env)
        }
    }

    /**
     * Resolve the desktop client env (DISPLAY / WAYLAND_DISPLAY /
     * XDG_RUNTIME_DIR) for a running desktop [deId], for passing as
     * [registerSession]'s `desktopEnv` so the shell joins that desktop (#285).
     * Null when [deId] is null. Throws if the id is unknown or not running.
     * Suspend (the Wayland socket name is probed in-guest), so callers must be
     * suspend — done in the UI/MCP entry points, not [createTerminalSession].
     */
    suspend fun resolveDesktopEnv(deId: String?): Map<String, String>? {
        if (deId == null) return null
        val de = ProotManager.DesktopEnvironment.entries.firstOrNull { it.spec.id == deId }
            ?: throw IllegalArgumentException("Unknown desktop id: $deId")
        return desktopManager.resolveClientEnv(de)
    }

    /**
     * Serializes [createTerminalSession] and [startHeadlessShell] so concurrent
     * UI-tab sync and MCP `open_local_shell` callers can never both pass the
     * `session.localSession != null` check and fork two PTYs for one sessionId (#555).
     */
    private val sessionAttachLock = Any()

    /**
     * Create a [LocalSession] for a connected session.
     * The PTY process starts immediately and output flows via [onDataReceived].
     */
    fun createTerminalSession(
        sessionId: String,
        onDataReceived: (ByteArray, Int, Int) -> Unit,
        rows: Int = 24,
        cols: Int = 80,
        plain: Boolean = false,
    ): LocalSession? {
        synchronized(sessionAttachLock) {
            val session = _sessions.value[sessionId] ?: return null
            if (session.status != SessionState.Status.CONNECTED) return null
            if (session.localSession != null) return null

            maybeStartNotifyBridge()

        val isShizuku = session.localShellMode == ConnectionProfile.LocalShellMode.SHIZUKU
        val (cmd, args, baseEnv) = if (isShizuku) {
            val (shCmd, shArgs) = shizukuPtyClient.buildShellCommand()
            Triple(shCmd, shArgs, shizukuPtyClient.buildShellEnv(locale = terminalLocale))
        } else {
            buildCommand(
                useAndroidShell = session.localShellMode == ConnectionProfile.LocalShellMode.ANDROID_SHELL,
                plain = plain,
                distroId = session.prootDistroId,
                startAsRoot = session.localShellRoot,
                workingDir = session.localWorkingDir,
                colorPrompt = session.localColorPrompt,
                customPs1 = session.localCustomPs1,
                customShell = session.localShellCommand,
            )
        }
        // Join a running desktop session (#285): override DISPLAY / WAYLAND_DISPLAY
        // / XDG_RUNTIME_DIR so the shell can drive the desktop's apps. The desktop's
        // sockets are in the shared cacheDir (bound at /tmp), so only the env needs
        // pointing. Irrelevant for Android / Shizuku shells (no proot /tmp bind).
        val env = session.desktopEnv
            ?.takeIf { it.isNotEmpty() && session.localShellMode == ConnectionProfile.LocalShellMode.PROOT }
            ?.let { mergeEnv(baseEnv, it) }
            ?: baseEnv

        val customBackend = if (isShizuku) {
            shizukuPtyClient.createSessionBackend(locale = terminalLocale)
        } else {
            null
        }

        // Permanent agent-scope mirror of PTY stdout, wired here so EVERY local
        // shell — UI-opened or headless — feeds the ring that
        // read_terminal_scrollback consumes (matches SshSessionManager's
        // permanent onMirror tee). Previously only startHeadlessShell created
        // the ring, so a shell the user opened by tapping Terminal had no ring
        // and the agent saw "No scrollback available".
        val localSession = LocalSession(
            sessionId = sessionId,
            profileId = session.profileId,
            label = session.label,
            command = cmd,
            args = args,
            env = env,
            onDataReceived = agentMirror.mirror(sessionId, onDataReceived),
            customBackend = customBackend,
            onExited = { exitCode ->
                Log.d(TAG, "Session $sessionId process exited: $exitCode")
                // Mark DISCONNECTED and drop the dead LocalSession in one
                // update so sendInput / getActiveSession stop routing to a
                // closed fd (which would swallow writes and report a false
                // success). The agent ring is left intact so the
                // final output stays readable after the process exits.
                _sessions.update { map ->
                    val existing = map[sessionId] ?: return@update map
                    existing.localSession?.close()
                    map + (sessionId to existing.copy(
                        status = SessionState.Status.DISCONNECTED,
                        localSession = null,
                    ))
                }
                // Surface the exit in the connection log so an immediately
                // exiting local shell — e.g. a session manager that won't
                // start (#294) — is diagnosable via Settings → View connection
                // log, not just a release-stripped Log.d. The scrollback tail
                // usually carries the actual reason (a tmux/zellij error, a
                // "command not found", a broken profile script).
                val tail = agentMirror.tail(sessionId)
                prefScope.launch {
                    connectionLog.logEvent(
                        profileId = session.profileId,
                        status = if (exitCode == 0) ConnectionLog.Status.DISCONNECTED
                        else ConnectionLog.Status.FAILED,
                        details = "Local shell exited (exit code $exitCode)",
                        verboseLog = tail,
                    )
                }
            },
        )

        _sessions.update { map ->
            val existing = map[sessionId] ?: return@update map
            map + (sessionId to existing.copy(localSession = localSession))
        }

        return localSession
        }
    }

    fun isReadyForTerminal(sessionId: String): Boolean {
        val session = _sessions.value[sessionId] ?: return false
        return session.status == SessionState.Status.CONNECTED &&
            session.localSession == null
    }

    /**
     * The live [LocalSession] for [sessionId], or null if none is attached.
     * Distinct from [isReadyForTerminal]: this returns the session that's
     * *already* attached (e.g. an agent-side headless shell started by
     * `open_local_shell`), letting the UI tab adopt it instead of forking
     * a second PTY for the same session.
     */
    fun getActiveSession(sessionId: String): LocalSession? =
        _sessions.value[sessionId]?.localSession

    /**
     * Detach the terminal UI from a local session WITHOUT killing the proot
     * PTY. Called when the Activity (and its TerminalViewModel) is torn down
     * while the process stays alive — background under memory pressure, "Don't
     * keep activities", etc. Mirrors SSH, whose detach keeps the connection so
     * a new ViewModel can [reattachTerminalSession]; previously this closed the
     * PTY, so the shell + any running process were lost and the user came back
     * to a blank, freshly-spawned shell (#272).
     *
     * The live emulator is gone with the old ViewModel, so the output sink is
     * rewired to feed only the scrollback ring during the gap — those bytes are
     * replayed into the new emulator on reattach. localSession is kept non-null
     * (so [isReadyForTerminal] stays false and the next ViewModel reattaches
     * rather than forking a second shell).
     */
    fun detachTerminalSession(sessionId: String) {
        // No-op by design (#272): the proot PTY is intentionally kept running and
        // localSession kept non-null, so a new TerminalViewModel reattaches via
        // [reattachTerminalSession] instead of the shell being killed and
        // restarted blank. The old emulator's callback is left in place — it
        // harmlessly feeds the now-dead emulator (the PTY reader guards against
        // it throwing) and the persistent scrollback ring until reattach swaps
        // it. Agent-owned (headless) sessions are likewise undisturbed, so the
        // registry emulator the agent reads keeps updating.
    }

    /**
     * Rewire a detached [LocalSession] to a new emulator pipeline after the
     * Activity/ViewModel was recreated (#272). Same PTY/shell; re-establishes
     * the scrollback-ring mirror plus the new UI sink. Returns the live session,
     * or null if none is attached. Pair with [snapshotScrollback] to replay the
     * buffered output into the fresh emulator so the screen is restored.
     */
    fun reattachTerminalSession(
        sessionId: String,
        onDataReceived: (ByteArray, Int, Int) -> Unit,
    ): LocalSession? {
        val live = _sessions.value[sessionId]?.localSession ?: return null
        live.replaceDataCallback(agentMirror.mirror(sessionId, onDataReceived))
        return live
    }

    /**
     * The bytes buffered in [sessionId]'s scrollback ring (raw PTY output), or
     * null if empty — replayed into a fresh emulator on reattach (#272).
     */
    fun snapshotScrollback(sessionId: String): ByteArray? =
        agentMirror.snapshot(sessionId)

    fun updateStatus(sessionId: String, status: SessionState.Status) {
        _sessions.update { map ->
            val existing = map[sessionId] ?: return@update map
            map + (sessionId to existing.copy(status = status))
        }
    }

    fun removeSession(sessionId: String) {
        val session = _sessions.value[sessionId] ?: return
        _sessions.update { it - sessionId }
        agentMirror.remove(sessionId)
        ioExecutor.execute {
            try {
                session.localSession?.close()
            } catch (e: Exception) {
                Log.e(TAG, "tearDown failed for $sessionId", e)
            }
        }
    }

    // --- Agent transport entry points -----------------------------------
    //
    // The MCP open_local_shell tool wants to (a) start a real PTY without
    // a UI tab on top of it and (b) read/write that PTY through stable
    // sessionId-keyed APIs that mirror the SSH side. The trio below
    // (agent scrollback ring + headless start + sendInput) provides that;
    // each piece is intentionally narrow so a future first-class "shell
    // session that renders nowhere" mode can subsume them cleanly.

    // The ring + tee maps and their byte cap live in [AgentSessionMirror],
    // shared with UmlGuestManager so console-side UI features land once for
    // both PTY transports instead of being rediscovered per transport.
    private val agentMirror = AgentSessionMirror()

    /**
     * Spin up the PTY for [sessionId] without an attached UI surface,
     * mirroring stdout into [AgentSessionMirror] so
     * [readAgentScrollback] can return what the agent would see.
     * Idempotent — if a [LocalSession] already exists for [sessionId]
     * (e.g. the user opened a terminal tab for it), this is a no-op.
     *
     * [extraOnData], when non-null, is invoked for every chunk of PTY
     * output alongside the agent scrollback ring. Lets a caller
     * (notably the MCP `open_local_shell` handler) tee the stream
     * into a [TerminalEmulator] without losing the byte-ring that
     * `read_terminal_scrollback` consumes.
     */
    fun startHeadlessShell(
        sessionId: String,
        extraOnData: ((ByteArray, Int, Int) -> Unit)? = null,
        plain: Boolean = false,
    ) {
        synchronized(sessionAttachLock) {
            val session = _sessions.value[sessionId] ?: return
            if (session.status == SessionState.Status.CONNECTING) {
                connectSession(sessionId)
            }
            // The agent-emulator tee is registered in [AgentSessionMirror] so it
            // survives reattachTerminalSession's callback swap; the create/reattach
            // mirrors invoke it alongside the scrollback ring. Registered even when
            // a UI tab already owns the LocalSession (the early return below),
            // atomically replaying any buffered scrollback before live output
            // resumes (#555).
            extraOnData?.let { agentMirror.setTee(sessionId, it) }
            if (session.localSession != null) return
            val ls = createTerminalSession(
                sessionId,
                onDataReceived = { _, _, _ -> },
                plain = plain,
            ) ?: return
            // Default to a sensible PTY size; the UI will resize once a tab
            // attaches. 80x24 keeps line wrapping predictable for an agent
            // that's about to do `printf` glyph tests.
            ls.start(rows = 24, cols = 80)
        }
    }

    /**
     * Send [text] as UTF-8 to the PTY for [sessionId]. Throws when no
     * session exists or no [LocalSession] is attached — the agent
     * transport surfaces those as JSON-RPC errors.
     */
    fun sendInput(sessionId: String, text: String) {
        val session = _sessions.value[sessionId]
            ?: throw IllegalStateException("No local session: $sessionId")
        val localSession = session.localSession
            ?: throw IllegalStateException(
                "Local session $sessionId has ended — open_local_shell again")
        // The reader thread may have hit EOF (process exited) a beat before
        // onExited cleared the reference; reject loudly rather than writing
        // into a closed fd that swallows the bytes and reports false success.
        if (!localSession.isAlive()) {
            throw IllegalStateException(
                "Local session $sessionId has ended — open_local_shell again")
        }
        localSession.sendInput(text.toByteArray(Charsets.UTF_8))
    }

    /**
     * Suspend until the agent scrollback ring for [sessionId] has received
     * its first bytes (the shell printed its prompt/banner) or [timeoutMs]
     * elapses. Returns true if any output arrived. Lets `open_local_shell`
     * hand back a session that's immediately usable instead of racing the
     * asynchronously-started PTY reader thread.
     */
    suspend fun awaitFirstOutput(sessionId: String, timeoutMs: Long = 1500L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        fun hasOutput() = agentMirror.hasOutput(sessionId)
        while (System.currentTimeMillis() < deadline) {
            if (hasOutput()) return true
            // A shell that exits instantly (e.g. a broken env) never prints a
            // prompt — stop waiting once it's no longer connected.
            val status = _sessions.value[sessionId]?.status
            if (status != null && status != SessionState.Status.CONNECTED) break
            delay(40)
        }
        return hasOutput()
    }

    /**
     * Read the most recent [maxBytes] of stdout from the agent-scope
     * ring for [sessionId], or null if no ring exists yet (no headless
     * or UI tab has run on this session).
     */
    fun readAgentScrollback(sessionId: String, maxBytes: Int): ByteArray? =
        agentMirror.read(sessionId, maxBytes)

    fun removeAllSessionsForProfile(profileId: String) {
        val toRemove = _sessions.value.values.filter { it.profileId == profileId }
        _sessions.update { map -> map.filterValues { it.profileId != profileId } }
        ioExecutor.execute {
            toRemove.forEach { session ->
                try {
                    session.localSession?.close()
                } catch (e: Exception) {
                    Log.e(TAG, "tearDown failed for ${session.sessionId}", e)
                }
            }
        }
    }

    fun disconnectAll() {
        val snapshot = _sessions.value.values.toList()
        _sessions.update { emptyMap() }
        ioExecutor.execute {
            snapshot.forEach { session ->
                try {
                    session.localSession?.close()
                } catch (e: Exception) {
                    Log.e(TAG, "tearDown failed for ${session.sessionId}", e)
                }
            }
        }
    }

    /**
     * Kill every proot process tree this app launched that no live session
     * closed — the orphan a detached local shell leaves behind, and the root
     * of "proot is hard to kill" (#409/#411). proot launchers are forkpty
     * children of this process (comm `libproot.so`); each is signalled with its
     * ptrace tracees, which proot's own teardown doesn't reap.
     *
     * Reaps unconditionally, so the caller MUST first rule out anything
     * legitimately holding the guest up (a running guest service, System VM, or
     * desktop). Returns the number of proot trees reaped.
     */
    fun killOrphanedGuestProot(): Int {
        val myPid = android.os.Process.myPid()
        val launchers = descendantPidsOf(myPid).filter {
            val comm = commOf(it)
            comm == "libproot.so" || comm == "libchrootng.so"
        }
        for (pid in launchers) {
            val tracees = runCatching { descendantPidsOf(pid) }.getOrDefault(emptyList())
            runCatching { android.os.Process.killProcess(pid) }
            tracees.forEach { runCatching { android.os.Process.killProcess(it) } }
        }
        if (launchers.isNotEmpty()) Log.d(TAG, "reaped ${launchers.size} orphaned proot tree(s): $launchers")
        return launchers.size
    }

    /**
     * Send a VNC start command to an active PRoot session's PTY.
     */
    fun startVncInSession(profileId: String) {
        val session = _sessions.value.values
            .find { it.profileId == profileId && it.status == SessionState.Status.CONNECTED }
            ?: return
        session.localSession?.sendInput(
            "vncserver :1 2>&1 &\n".toByteArray()
        )
        Log.d(TAG, "Sent VNC start command to session ${session.sessionId}")
    }

    fun getSessionsForProfile(profileId: String): List<SessionState> =
        _sessions.value.values.filter { it.profileId == profileId }
}
