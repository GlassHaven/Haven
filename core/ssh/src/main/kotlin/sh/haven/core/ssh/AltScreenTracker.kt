package sh.haven.core.ssh

/**
 * Follows a terminal output stream and reports whether the program on the
 * other end has switched to the alternate screen — DEC private modes 47, 1047
 * and 1049, which every full-screen program (tmux, zellij, screen, herdr, vim,
 * a TUI agent) sets on entry and resets on exit.
 *
 * [TerminalSession] uses it to tell a shell waiting at a prompt from a
 * full-screen program that is already running: only the first is somewhere a
 * queued command can be typed.
 *
 * A byte-at-a-time state machine so a sequence split across two reads is still
 * seen; it recognises `ESC [ ? Pm h` / `ESC [ ? Pm l` and nothing else.
 */
internal class AltScreenTracker {

    @Volatile
    var active: Boolean = false
        private set

    private var state = TEXT
    private var param = 0
    private var matched = false

    fun reset() {
        active = false
        state = TEXT
    }

    fun feed(data: ByteArray, offset: Int, length: Int) {
        for (i in offset until offset + length) {
            val b = data[i].toInt()
            when {
                b == ESC -> state = ESCAPE
                state == ESCAPE -> state = if (b == '['.code) CSI else TEXT
                state == CSI -> if (b == '?'.code) {
                    state = PRIVATE
                    param = 0
                    matched = false
                } else {
                    state = TEXT
                }
                state == PRIVATE -> when {
                    b in '0'.code..'9'.code -> param = (param * 10 + (b - '0'.code)).coerceAtMost(99_999)
                    b == ';'.code -> endParam()
                    b == 'h'.code || b == 'l'.code -> {
                        endParam()
                        if (matched) active = b == 'h'.code
                        state = TEXT
                    }
                    else -> state = TEXT
                }
            }
        }
    }

    private fun endParam() {
        if (param == 47 || param == 1047 || param == 1049) matched = true
        param = 0
    }

    private companion object {
        const val ESC = 0x1b
        const val TEXT = 0
        const val ESCAPE = 1
        const val CSI = 2
        const val PRIVATE = 3
    }
}
