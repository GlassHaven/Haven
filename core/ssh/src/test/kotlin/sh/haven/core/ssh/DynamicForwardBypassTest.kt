package sh.haven.core.ssh

import com.jcraft.jsch.Session
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Test
import sh.haven.core.data.network.ProxyBypassRules
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Verifies #966 / #958: destinations matching [ProxyBypassRules] connect
 * directly from [DynamicForwardServer] instead of opening an SSH
 * `direct-tcpip` channel (breaking catch-all loopback loops like `127.0.0.1:5354`).
 */
class DynamicForwardBypassTest {

    @Test
    fun `bypassed loopback host port connects directly without touching SSH session`() {
        val echoServer = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val echoPort = echoServer.localPort
        val echoThread = thread(isDaemon = true) {
            runCatching {
                echoServer.accept().use { peer ->
                    val line = peer.getInputStream().bufferedReader().readLine()
                    peer.getOutputStream().write("DIRECT:$line\n".toByteArray(Charsets.UTF_8))
                    peer.getOutputStream().flush()
                }
            }
        }

        val mockSession = mockk<Session>(relaxed = true)
        val rules = ProxyBypassRules.parse("127.0.0.1:$echoPort")
        val forwarder = DynamicForwardServer(
            session = mockSession,
            bindAddress = "127.0.0.1",
            requestedPort = 0,
            bypassMatcher = { h, p -> rules.isBypassed(h, p) },
        )

        try {
            val socksPort = forwarder.start()
            Socket("127.0.0.1", socksPort).use { client ->
                client.soTimeout = 5_000
                val out = DataOutputStream(client.getOutputStream())
                val ins = DataInputStream(client.getInputStream())

                // SOCKS5 greeting: VER=5, NMETHODS=1, NO_AUTH=0
                out.write(byteArrayOf(0x05, 0x01, 0x00))
                out.flush()
                assertEquals(0x05, ins.readUnsignedByte())
                assertEquals(0x00, ins.readUnsignedByte())

                // SOCKS5 CONNECT 127.0.0.1:<echoPort>
                out.write(
                    byteArrayOf(
                        0x05, 0x01, 0x00, 0x01,
                        127, 0, 0, 1,
                        ((echoPort ushr 8) and 0xFF).toByte(),
                        (echoPort and 0xFF).toByte(),
                    ),
                )
                out.flush()
                assertEquals(0x05, ins.readUnsignedByte())
                assertEquals(0x00, ins.readUnsignedByte()) // succeeded
                ins.readUnsignedByte() // RSV
                val atyp = ins.readUnsignedByte()
                val skip = when (atyp) {
                    0x01 -> 4 + 2
                    0x04 -> 16 + 2
                    else -> ins.readUnsignedByte() + 2
                }
                ins.readFully(ByteArray(skip))

                out.write("ping-bypass\n".toByteArray(Charsets.UTF_8))
                out.flush()
                val reply = client.getInputStream().bufferedReader().readLine()
                assertEquals("DIRECT:ping-bypass", reply)
            }

            verify(exactly = 0) { mockSession.openChannel(any()) }
        } finally {
            forwarder.close()
            runCatching { echoServer.close() }
            echoThread.join(1_000)
        }
    }
}
