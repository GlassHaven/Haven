package sh.haven.feature.terminal

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InputCoalescerTest {

    @Test
    fun `Vietnamese IME replacement preserves two DEL bytes`() {
        val input = listOf(
            0x7F.toByte(),
            0x7F.toByte(),
        )

        val output = normalizeCoalescedInput(input)

        assertArrayEquals(
            byteArrayOf(
                0x7F.toByte(),
                0x7F.toByte(),
            ),
            output,
        )
    }

    @Test
    fun `genuine repeated printable ASCII is preserved`() {
        val input = listOf(
            'a'.code.toByte(),
            'a'.code.toByte(),
        )

        val output = normalizeCoalescedInput(input)

        assertArrayEquals(
            byteArrayOf(
                'a'.code.toByte(),
                'a'.code.toByte(),
            ),
            output,
        )
    }

    @Test
    fun `repeated control bytes are never deduplicated`() {
        val controls = listOf(
            0x03, // Ctrl-C
            0x09, // TAB
            0x0D, // CR / Enter
            0x1B, // ESC
            0x7F, // DEL / Backspace
        )

        for (value in controls) {
            val b = value.toByte()

            assertArrayEquals(
                "control byte 0x%02X must be preserved twice".format(value),
                byteArrayOf(b, b),
                normalizeCoalescedInput(listOf(b, b)),
            )
        }
    }

    @Test
    fun `different printable bytes are preserved`() {
        val input = listOf(
            'a'.code.toByte(),
            'b'.code.toByte(),
        )

        assertArrayEquals(
            byteArrayOf(
                'a'.code.toByte(),
                'b'.code.toByte(),
            ),
            normalizeCoalescedInput(input),
        )
    }

    @Test
    fun `three identical printable bytes are preserved`() {
        val a = 'a'.code.toByte()

        assertArrayEquals(
            byteArrayOf(a, a, a),
            normalizeCoalescedInput(listOf(a, a, a)),
        )
    }

    private class ManualFlushScheduler : InputFlushScheduler {
        private var pending: Runnable? = null
        override fun schedule(runnable: Runnable) {
            pending = runnable
        }

        override fun cancel(runnable: Runnable) {
            if (pending === runnable) pending = null
        }

        fun drain() {
            val r = pending ?: return
            pending = null
            r.run()
        }
    }

    @Test
    fun `multi-line IME paste with UTF-8 CJK characters coalesces into a single write (#911)`() {
        val scheduler = ManualFlushScheduler()
        val writes = mutableListOf<ByteArray>()
        val coalescer = InputCoalescer(sink = { writes.add(it) }, scheduler = scheduler)

        val script = "echo \"=== 进程 ===\"\rps -A\recho \"=== 脚本语法 ===\"\rsh -n /tmp/a.sh\r"
        // Simulate KeyboardHandler.sendText emitting one codepoint at a time:
        // ASCII/CR as 1-byte chunks and CJK characters as 3-byte UTF-8 chunks.
        var i = 0
        while (i < script.length) {
            val cp = script.codePointAt(i)
            val bytes = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)
            coalescer.send(bytes)
            i += Character.charCount(cp)
        }
        assertEquals("must not flush mid-paste on multi-byte UTF-8 characters", 0, writes.size)

        scheduler.drain()
        assertEquals("entire multi-line UTF-8 paste must land in one atomic write", 1, writes.size)
        assertEquals(script, writes[0].toString(Charsets.UTF_8))
    }

    @Test
    fun `multi-byte escape sequences still flush pending text and dispatch immediately`() {
        val scheduler = ManualFlushScheduler()
        val writes = mutableListOf<ByteArray>()
        val coalescer = InputCoalescer(sink = { writes.add(it) }, scheduler = scheduler)

        assertTrue(shouldCoalesceInputChunk("进".toByteArray(Charsets.UTF_8)))
        assertFalse(shouldCoalesceInputChunk("\u001b[A".toByteArray(Charsets.UTF_8)))

        coalescer.send("a".toByteArray())
        coalescer.send("进".toByteArray(Charsets.UTF_8))
        assertEquals(0, writes.size)

        coalescer.send("\u001b[A".toByteArray(Charsets.UTF_8))
        assertEquals(2, writes.size)
        assertEquals("a进", writes[0].toString(Charsets.UTF_8))
        assertEquals("\u001b[A", writes[1].toString(Charsets.UTF_8))

        scheduler.drain()
        assertEquals(2, writes.size)
    }
}
