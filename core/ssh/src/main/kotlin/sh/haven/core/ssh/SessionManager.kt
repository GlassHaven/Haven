package sh.haven.core.ssh

import org.json.JSONObject

/**
 * Prefix for the list / kill / rename commands, which run over an SSH exec
 * channel rather than the interactive shell. sshd gives that non-login `sh` a
 * bare PATH (macOS: /usr/bin:/bin:/usr/sbin:/sbin), so a Homebrew-installed
 * manager was "not found" (exit 127) there even though the login shell had
 * just started it: the attach probe reported "tmux not running" over a live
 * tmux session and the picker listed nothing. Append (never prepend) the
 * Homebrew bin directories so a binary already on PATH keeps winning. The
 * start commands are typed into the login shell and already see its PATH.
 */
private const val EXEC_SH = "sh -c 'PATH=\"\$PATH:/opt/homebrew/bin:/usr/local/bin:\$HOME/.local/bin:\$HOME/.cargo/bin\"; "

/**
 * Session manager options for wrapping SSH shells in persistent sessions.
 * @param label Display name for logging.
 * @param command Template that produces an attach-or-create shell command given a session name,
 *                or null for no session manager.
 * @param listCommand Shell command to list existing sessions, or null if not applicable.
 * @param killCommand Template that produces a command to kill/delete a session by name.
 */
enum class SessionManager(
    val label: String,
    val command: ((String) -> String)?,
    val listCommand: String?,
    val killCommand: ((String) -> String)? = null,
    val renameCommand: ((old: String, new: String) -> String)? = null,
) {
    NONE("None", null, null),
    TMUX("tmux",
        { name -> val safe = requireSafeMuxName(name); "exec sh -c 'if ! command -v tmux >/dev/null 2>&1; then echo \"Haven: tmux not found. Install it (e.g. apt install tmux) or change session manager in connection settings.\"; elif tmux -T sync -V >/dev/null 2>&1; then exec tmux -T sync new-session -A -s $safe \\; set -gq allow-passthrough on \\; set -gq mouse on \\; set -asq terminal-features \",xterm*:sync\" \\; set -q set-titles on \\; set -q status-interval 1 \\; set -q set-titles-string \"#T [haven-mux:alt=#{alternate_on},panes=#{window_panes}]\"; else exec tmux new-session -A -s $safe \\; set -gq allow-passthrough on \\; set -gq mouse on \\; set -q set-titles on \\; set -q status-interval 1 \\; set -q set-titles-string \"#T [haven-mux:alt=#{alternate_on},panes=#{window_panes}]\"; fi'" },
        "${EXEC_SH}tmux ls -F \"#{session_name}\" 2>/dev/null'",
        { name -> val safe = requireSafeMuxName(name); "${EXEC_SH}tmux kill-session -t $safe'" },
        { old, new -> val safeOld = requireSafeMuxName(old); val safeNew = requireSafeMuxName(new); "${EXEC_SH}tmux rename-session -t $safeOld $safeNew'" },
    ),
    ZELLIJ("zellij",
        { name -> val safe = requireSafeMuxName(name); "exec sh -c 'if ! command -v zellij >/dev/null 2>&1; then echo \"Haven: zellij not found. See https://zellij.dev/documentation/installation or change session manager in connection settings.\"; else exec zellij attach $safe --create; fi'" },
        "${EXEC_SH}zellij ls 2>/dev/null'",
        { name -> val safe = requireSafeMuxName(name); "${EXEC_SH}zellij kill-session $safe 2>/dev/null; zellij delete-session $safe 2>/dev/null'" },
        { old, new -> val safeOld = requireSafeMuxName(old); val safeNew = requireSafeMuxName(new); "${EXEC_SH}zellij delete-session $safeNew 2>/dev/null; zellij --session $safeOld action rename-session $safeNew'" },
    ),
    SCREEN("screen",
        { name -> val safe = requireSafeMuxName(name); "exec sh -c 'if ! command -v screen >/dev/null 2>&1; then echo \"Haven: screen not found. Install it (e.g. apt install screen) or change session manager in connection settings.\"; else exec screen -dRR $safe; fi'" },
        "${EXEC_SH}screen -ls 2>/dev/null'",
        { name -> val safe = requireSafeMuxName(name); "${EXEC_SH}screen -S $safe -X quit'" },
        { old, new -> val safeOld = requireSafeMuxName(old); val safeNew = requireSafeMuxName(new); "${EXEC_SH}screen -S $safeOld -X sessionname $safeNew'" },
    ),
    BYOBU("byobu",
        { name -> val safe = requireSafeMuxName(name); "exec sh -c 'if ! command -v byobu >/dev/null 2>&1; then echo \"Haven: byobu not found. Install it (e.g. apt install byobu) or change session manager in connection settings.\"; else exec byobu new-session -A -s $safe \\; set -gq mouse on \\; set -asq terminal-features \",xterm*:sync\" \\; set -q set-titles on \\; set -q status-interval 1 \\; set -q set-titles-string \"#T [haven-mux:alt=#{alternate_on},panes=#{window_panes}]\"; fi'" },
        "${EXEC_SH}byobu ls -F \"#{session_name}\" 2>/dev/null'",
        { name -> val safe = requireSafeMuxName(name); "${EXEC_SH}byobu kill-session -t $safe'" },
        { old, new -> val safeOld = requireSafeMuxName(old); val safeNew = requireSafeMuxName(new); "${EXEC_SH}byobu rename-session -t $safeOld $safeNew'" },
    ),
    HERDR("herdr",
        { name -> val safe = requireSafeMuxName(name); "exec sh -c 'if ! command -v herdr >/dev/null 2>&1; then echo \"Haven: Herdr not found. See https://herdr.dev or change session manager in connection settings.\"; else exec herdr --session $safe; fi'" },
        "${EXEC_SH}herdr session list --json 2>/dev/null'",
        { name -> val safe = requireSafeMuxName(name); "${EXEC_SH}herdr session stop $safe --json >/dev/null 2>&1 || true; herdr session delete $safe --json >/dev/null 2>&1'" },
    ),
    // psmux's CLI differs from tmux twice: `ls` prints "NAME: N windows
    // (created ...)" unless asked for -F, and `rename-session` takes only the
    // new name and acts on the current session, so no target-based rename.
    PSMUX("psmux",
        { name -> val safe = requireSafeMuxName(name); "exec sh -c 'if ! command -v psmux >/dev/null 2>&1; then echo \"Haven: psmux not found. See https://github.com/psmux/psmux or change session manager in connection settings.\"; else exec psmux attach -t $safe || exec psmux new-session -s $safe; fi'" },
        "${EXEC_SH}psmux ls -F \"#{session_name}\" 2>/dev/null'",
        { name -> val safe = requireSafeMuxName(name); "${EXEC_SH}psmux kill-session -t $safe'" },
    ),
    RMUX("rmux",
        { name -> val safe = requireSafeMuxName(name); "exec sh -c 'PATH=\"\$PATH:\$HOME/.local/bin:\$HOME/.cargo/bin\"; if ! command -v rmux >/dev/null 2>&1; then echo \"Haven: rmux not found. See https://github.com/Helvesec/rmux or change session manager in connection settings.\"; elif rmux -T sync -V >/dev/null 2>&1; then exec rmux -T sync new-session -A -s $safe \\; set -gq allow-passthrough on \\; set -gq mouse on \\; set -asq terminal-features \",xterm*:sync\"; else exec rmux new-session -A -s $safe \\; set -gq allow-passthrough on \\; set -gq mouse on \\; set -gaq terminal-features \",xterm*:sync\"; fi'" },
        "${EXEC_SH}rmux ls -F \"#{session_name}\" 2>/dev/null'",
        { name -> val safe = requireSafeMuxName(name); "${EXEC_SH}rmux kill-session -t $safe'" },
        { old, new -> val safeOld = requireSafeMuxName(old); val safeNew = requireSafeMuxName(new); "${EXEC_SH}rmux rename-session -t $safeOld $safeNew'" },
    );

    /**
     * True only for multiplexers that have distinct `cmd.exe` / PowerShell
     * templates on Windows OpenSSH ([HERDR], [PSMUX]). POSIX-only managers and
     * [NONE] produce identical commands regardless of [RemotePlatform] and
     * must not waste (or risk, on single-channel appliances — #938) an `exec`
     * channel probe just to learn [RemotePlatform].
     */
    val usesWindowsPlatformSyntax: Boolean
        get() = this == HERDR || this == PSMUX

    /**
     * Attach-or-create command for [platform]'s shell. Windows-native managers
     * (Herdr, psmux) get cmd / PowerShell syntax there; everything else keeps
     * the POSIX template, which is also what [RemotePlatform.UNKNOWN] uses.
     */
    fun startCommand(name: String, platform: RemotePlatform): String? = when (platform) {
        RemotePlatform.WINDOWS_CMD -> when (this) {
            // cmd has no `command -v`; `where /q` sets ERRORLEVEL instead.
            // The echo text must stay free of parentheses (they close the
            // `if (…)` block).
            HERDR -> "where /q herdr & if errorlevel 1 (echo Haven: Herdr not found. See https://herdr.dev or change session manager in connection settings.) else herdr --session $name"
            PSMUX -> "where /q psmux & if errorlevel 1 (echo Haven: psmux not found. See https://github.com/psmux/psmux or change session manager in connection settings.) else psmux attach -t $name || psmux new-session -s $name"
            else -> command?.invoke(name)
        }
        RemotePlatform.WINDOWS_POWERSHELL -> when (this) {
            HERDR -> "if (Get-Command herdr -ErrorAction SilentlyContinue) { herdr --session $name } else { echo 'Haven: Herdr not found. See https://herdr.dev or change session manager in connection settings.' }"
            // Windows PowerShell 5.1 has no `||`; branch on $LASTEXITCODE.
            PSMUX -> "if (Get-Command psmux -ErrorAction SilentlyContinue) { psmux attach -t $name; if (\$LASTEXITCODE -ne 0) { psmux new-session -s $name } } else { echo 'Haven: psmux not found. See https://github.com/psmux/psmux or change session manager in connection settings.' }"
            else -> command?.invoke(name)
        }
        else -> command?.invoke(name)
    }

    /**
     * Session list command for [platform]. On Windows the exec channel runs
     * through the same cmd / PowerShell as the login, so the POSIX
     * `sh -c '…'` wrapper fails there even when the manager is installed.
     */
    fun listCommandFor(platform: RemotePlatform): String? = when {
        platform == RemotePlatform.WINDOWS_CMD && this == HERDR -> "herdr session list --json 2>nul"
        platform == RemotePlatform.WINDOWS_POWERSHELL && this == HERDR -> "herdr session list --json 2>\$null"
        platform == RemotePlatform.WINDOWS_CMD && this == PSMUX -> "psmux ls -F \"#{session_name}\" 2>nul"
        platform == RemotePlatform.WINDOWS_POWERSHELL && this == PSMUX -> "psmux ls -F '#{session_name}' 2>\$null"
        else -> listCommand
    }

    /** Kill/delete command for [platform]; see [listCommandFor]. */
    fun killCommandFor(name: String, platform: RemotePlatform): String? = when {
        platform == RemotePlatform.WINDOWS_CMD && this == HERDR ->
            "herdr session stop $name --json >nul 2>&1 & herdr session delete $name --json >nul 2>&1"
        platform == RemotePlatform.WINDOWS_POWERSHELL && this == HERDR ->
            "herdr session stop $name --json *> \$null; herdr session delete $name --json *> \$null"
        platform.isWindowsShell && this == PSMUX -> "psmux kill-session -t $name"
        else -> killCommand?.invoke(name)
    }

    companion object {
        /** Strict portable mux session name: starts with alnum/underscore (never '-' option injection), max 64 chars. */
        private val SAFE_MUX_NAME = Regex("""^[A-Za-z0-9_][A-Za-z0-9_-]{0,63}$""")

        fun isSafeMuxName(name: String): Boolean = SAFE_MUX_NAME.matches(name)

        /** Rejects shell metacharacters, whitespace, empty/overlong values, and leading hyphens before shell interpolation. */
        fun requireSafeMuxName(name: String): String {
            require(SAFE_MUX_NAME.matches(name)) {
                "Invalid multiplexer session name (must match [A-Za-z0-9_][A-Za-z0-9_-]{0,63})"
            }
            return name
        }

        /**
         * Sanitize a raw label for use as a tmux/screen/zellij session name.
         * No '.' or ':' — tmux treats them as session:window.pane separators,
         * so an auto-name derived from user@host with an IP host
         * ("user-10.0.0.5") fails to attach and the exec'd shell closes (#358).
         * Strips leading hyphens to prevent CLI option injection (`--force`).
         */
        fun sanitizeSessionName(name: String): String {
            val cleaned = name.replace(Regex("[^A-Za-z0-9_-]"), "-")
                .trimStart('-')
                .take(64)
            return cleaned.ifEmpty { "haven" }
        }

        /** Strip ANSI escape sequences (colors, bold, etc.) from a string. */
        private val ANSI_REGEX = Regex("\\x1B\\[[0-9;]*[a-zA-Z]")
        private fun stripAnsi(s: String): String = s.replace(ANSI_REGEX, "")

        /**
         * Parse session list output into session names.
         * Returns empty list if output is blank or unparseable.
         */
        fun parseSessionList(manager: SessionManager, output: String): List<String> {
            val clean = stripAnsi(output)
            if (clean.isBlank()) return emptyList()
            return when (manager) {
                NONE -> emptyList()
                TMUX, BYOBU, PSMUX, RMUX -> clean.lines().filter { it.isNotBlank() }
                ZELLIJ -> clean.lines()
                    .filter { it.isNotBlank() && !it.contains("EXITED") }
                    .map { it.trim().split(Regex("\\s+")).first() }
                    .filter { it.isNotBlank() && !it.startsWith("No ") }
                    .sorted()
                SCREEN -> clean.lines()
                    .map { it.trim() }
                    .filter { it.contains(".") && (it.contains("Detached") || it.contains("Attached")) }
                    .mapNotNull { line ->
                        val firstPart = line.split(Regex("\\s+")).firstOrNull() ?: return@mapNotNull null
                        val dotIdx = firstPart.indexOf('.')
                        if (dotIdx >= 0) firstPart.substring(dotIdx + 1) else null
                    }
                HERDR -> {
                    // `herdr session list --json` prints {"sessions":[{"name":…,
                    // "default":…,"running":…,"socket_path":…,"session_dir":…}]}
                    // (herdrdev/herdr src/cli.rs session_list). Parse it as JSON —
                    // a regex over the whole document would also match "name"
                    // fields if the shape ever nests workspaces/tabs/panes.
                    val sessions = try {
                        JSONObject(clean).getJSONArray("sessions")
                    } catch (_: Exception) {
                        return emptyList()
                    }
                    buildList {
                        for (i in 0 until sessions.length()) {
                            val name = sessions.optJSONObject(i)?.optString("name") ?: continue
                            // Mirror Herdr's validate_name: ASCII alnum . _ -, max 64.
                            if (name.isNotEmpty() && name.length <= 64 &&
                                name.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in "._-" }
                            ) {
                                add(name)
                            }
                        }
                    }
                }
            }
        }
    }
}
