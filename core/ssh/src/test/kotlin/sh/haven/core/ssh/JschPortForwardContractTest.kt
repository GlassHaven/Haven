package sh.haven.core.ssh

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.ServerSocket
import kotlin.concurrent.thread

/** [PortForwardContractTest] on the JSch engine — the behaviour sshlib must match. */
class JschPortForwardContractTest : PortForwardContractTest() {

    private var client: SshClient? = null

    override fun connect(host: String, port: Int, username: String, password: String) {
        val c = SshClient()
        client = c
        runBlocking {
            c.connect(
                ConnectionConfig(
                    host = host,
                    port = port,
                    username = username,
                    authMethod = ConnectionConfig.AuthMethod.Password(password),
                ),
            )
        }
    }

    private fun client() = client ?: error("not connected")

    override fun setLocal(bindAddress: String, localPort: Int, remoteHost: String, remotePort: Int): Int =
        client().setPortForwardingL(bindAddress, localPort, remoteHost, remotePort)

    override fun delLocal(bindAddress: String, localPort: Int) =
        client().delPortForwardingL(bindAddress, localPort)

    override fun setDynamic(bindAddress: String, bindPort: Int): Int =
        client().setPortForwardingDynamic(bindAddress, bindPort)

    override fun setRemote(bindAddress: String, remotePort: Int, localHost: String, localPort: Int) =
        client().setPortForwardingR(bindAddress, remotePort, localHost, localPort)

    override fun delRemote(remotePort: Int) = client().delPortForwardingR(remotePort)

    override fun disconnect() { client?.disconnect() }

    @After
    fun closeClient() {
        try { client?.close() } catch (_: Exception) {}
    }

    /**
     * #958: DNS over TCP is a short exchange where the client half-closes as
     * soon as the query is out (the `nc -N` shape). The bridge has to relay the
     * answer before the EOF-driven teardown takes the tunnel down, which is
     * what the comment at the upstream bridge claims (#208 finding 4). This
     * responder answers only after it sees the FIN, so the test is race-free:
     * the answer cannot be written before the half-close, and a teardown that
     * closes on client EOF loses it outright.
     *
     * This sits on the JSch subclass rather than in the shared contract because
     * sshlib 0.6.11's built-in SOCKS5 measurably fails it (read 0 of 7 bytes)
     * while DynamicForwardServer passes. sshlib is a dependency and not one of
     * Haven's forks, so the gap is recorded publicly on #958 instead of being
     * papered over with an ignored override, which reported a vacuous pass.
     */
    @Test
    fun `half close after the query still delivers the answer`() {
        val responder = ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        val responderPort = responder.localPort
        // No flag needed to stop this: closing the ServerSocket in the finally
        // block makes accept() throw, which breaks the loop.
        thread(isDaemon = true, name = "query-responder") {
            while (true) {
                val c = try { responder.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) {
                    c.use { s ->
                        try {
                            val input = s.getInputStream()
                            val buf = ByteArray(1024)
                            var total = 0
                            while (total < buf.size) {
                                val n = input.read(buf, total, buf.size - total)
                                if (n < 0) break
                                total += n
                            }
                            s.getOutputStream().write("answer\n".toByteArray())
                            s.getOutputStream().flush()
                        } catch (_: Exception) { /* torn down with the test */ }
                    }
                }
            }
        }
        try {
            val bound = setDynamic("127.0.0.1", 0)
            val (socket, reply) = socks5Connect(bound, 0x01, ipv4Loopback(), responderPort)
            socket.use { s ->
                assertEquals("CONNECT must succeed", 0, reply[1].toInt())
                val out = s.getOutputStream()
                out.write("query\n".toByteArray())
                out.flush()
                s.shutdownOutput() // FIN before reading anything back
                val buf = ByteArray("answer\n".length)
                val got = readUntilEnd(s.getInputStream(), buf)
                assertArrayEquals(
                    "the answer must survive the client half-close (read $got of ${buf.size})",
                    "answer\n".toByteArray(),
                    buf.copyOf(got),
                )
            }
        } finally {
            try { responder.close() } catch (_: Exception) {}
        }
    }
}
