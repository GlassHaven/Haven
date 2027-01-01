package sh.haven.core.ssh

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Pin the deterministic connect outcome (#215 follow-up): a shell that closes
 * immediately (no session manager on the host) must report [ShellOutcome.ShellClosed]
 * rather than reading as a successful connect, so the caller surfaces an error
 * and never navigates to a phantom terminal tab.
 */
class SshSessionManagerShellOutcomeTest {

    private fun newManager() = SshSessionManager(mockk(relaxed = true), mockk(relaxed = true))

    private fun mockChannel(
        input: InputStream,
        connected: Boolean,
        closed: Boolean = !connected,
        exit: Int = 0,
    ): ShellChannel {
        // Streams are bound before connect and carried on the ShellChannel (#382).
        return ShellChannel(
            input = input,
            output = ByteArrayOutputStream(),
            resizeFn = { _, _ -> },
            disconnectFn = {},
            connectedProbe = { connected },
            closedProbe = { closed },
            exitStatusProbe = { exit },
        )
    }

    @Test
    fun `ShellClosed when the remote shell EOFs immediately`() = runBlocking {
        val mgr = newManager()
        val client = mockk<SshClient>(relaxed = true)
        // Empty stream => read() returns -1 at once (EOF); channel closed with a
        // clean exit status => the "no session manager" shell-closed case.
        every { client.openTerminalChannel(any(), any()) } returns mockChannel(
            input = ByteArrayInputStream(ByteArray(0)),
            connected = false, closed = true, exit = 0,
        )
        val sessionId = mgr.registerSession("p1", "S", client)

        val outcome = mgr.openShellAndAwaitReady(sessionId, settleMs = 2000)

        assertTrue("expected ShellClosed, got $outcome", outcome is ShellOutcome.ShellClosed)
        assertEquals(
            SshSessionManager.SessionState.Status.ERROR,
            mgr.getSession(sessionId)!!.status,
        )
    }

    @Test
    fun `Failed when openShellChannel throws`() = runBlocking {
        val mgr = newManager()
        val client = mockk<SshClient>(relaxed = true)
        every { client.openTerminalChannel(any(), any()) } throws RuntimeException("channel refused")
        val sessionId = mgr.registerSession("p1", "S", client)

        val outcome = mgr.openShellAndAwaitReady(sessionId)

        assertTrue("expected Failed, got $outcome", outcome is ShellOutcome.Failed)
        assertEquals("channel refused", (outcome as ShellOutcome.Failed).reason)
        assertEquals(
            SshSessionManager.SessionState.Status.ERROR,
            mgr.getSession(sessionId)!!.status,
        )
    }

    @Test
    fun `Ready when the reader stays alive past the settle window`() = runBlocking {
        val mgr = newManager()
        val client = mockk<SshClient>(relaxed = true)
        // A reader that blocks (no EOF) models a healthy interactive shell.
        val blocking = object : InputStream() {
            override fun read(): Int { Thread.sleep(5_000); return -1 }
            override fun read(b: ByteArray): Int { Thread.sleep(5_000); return -1 }
        }
        every { client.openTerminalChannel(any(), any()) } returns mockChannel(input = blocking, connected = true)
        val sessionId = mgr.registerSession("p1", "S", client)

        val outcome = mgr.openShellAndAwaitReady(sessionId, settleMs = 300)

        assertTrue("expected Ready, got $outcome", outcome is ShellOutcome.Ready)
    }

    @Test
    fun `Failed when session does not exist`() = runBlocking {
        val mgr = newManager()
        val outcome = mgr.openShellAndAwaitReady("nope")
        assertTrue("expected Failed, got $outcome", outcome is ShellOutcome.Failed)
    }

    @Test
    fun `Ready returns promptly after live shell output without waiting full settleMs`() = runBlocking {
        val mgr = newManager()
        val client = mockk<SshClient>(relaxed = true)
        val promptBytes = "user@host:~$ ".toByteArray()
        val liveShell = object : InputStream() {
            private var emitted = false
            override fun read(): Int {
                val buf = ByteArray(1)
                val n = read(buf, 0, 1)
                return if (n < 0) -1 else buf[0].toInt() and 0xFF
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (!emitted) {
                    emitted = true
                    val n = minOf(len, promptBytes.size)
                    System.arraycopy(promptBytes, 0, b, off, n)
                    return n
                }
                Thread.sleep(5_000)
                return -1
            }
        }
        every { client.openTerminalChannel(any(), any()) } returns mockChannel(input = liveShell, connected = true)
        val sessionId = mgr.registerSession("p1", "S", client)

        val startMs = System.nanoTime()
        val outcome = mgr.openShellAndAwaitReady(sessionId, settleMs = 3_000)
        val elapsedMs = (System.nanoTime() - startMs) / 1_000_000L

        assertTrue("expected Ready, got $outcome", outcome is ShellOutcome.Ready)
        assertTrue(
            "expected openShellAndAwaitReady to complete promptly after live output (<800ms), took ${elapsedMs}ms",
            elapsedMs < 800L,
        )
    }

    @Test
    fun `ShellClosed when remote prints nologin banner and immediately EOFs`() = runBlocking {
        val mgr = newManager()
        val client = mockk<SshClient>(relaxed = true)
        val banner = "This account is currently not available.\r\n".toByteArray()
        val isConnected = java.util.concurrent.atomic.AtomicBoolean(true)
        val nologinStream = object : InputStream() {
            private var step = 0
            override fun read(): Int {
                val buf = ByteArray(1)
                val n = read(buf, 0, 1)
                return if (n < 0) -1 else buf[0].toInt() and 0xFF
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                return when (step++) {
                    0 -> {
                        val n = minOf(len, banner.size)
                        System.arraycopy(banner, 0, b, off, n)
                        n
                    }
                    else -> {
                        Thread.sleep(10)
                        isConnected.set(false)
                        -1
                    }
                }
            }
        }
        every { client.openTerminalChannel(any(), any()) } returns ShellChannel(
            input = nologinStream,
            output = ByteArrayOutputStream(),
            resizeFn = { _, _ -> },
            disconnectFn = {},
            connectedProbe = { isConnected.get() },
            closedProbe = { !isConnected.get() },
            exitStatusProbe = { 1 },
        )
        val sessionId = mgr.registerSession("p1", "S", client)

        val outcome = mgr.openShellAndAwaitReady(sessionId, settleMs = 2_000)

        assertTrue("expected ShellClosed after nologin banner + EOF, got $outcome", outcome is ShellOutcome.ShellClosed)
        assertEquals(1, (outcome as ShellOutcome.ShellClosed).exitStatus)
        assertEquals(
            SshSessionManager.SessionState.Status.ERROR,
            mgr.getSession(sessionId)!!.status,
        )
    }
}
