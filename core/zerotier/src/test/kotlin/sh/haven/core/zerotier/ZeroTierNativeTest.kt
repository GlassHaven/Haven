package sh.haven.core.zerotier

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Host JNI integration: run JUnitCore with -Dhaven.test.libzt=true and the
 * host CMake output on java.library.path. Uses lwIP loopback, not an Android
 * or host socket, and a synthetic Planet pointing only at the local machine.
 * Controller authorization and a real peer are covered by ZeroTierDeviceTunnelTest.
 */
class ZeroTierNativeTest {
    @get:Rule val temp = TemporaryFolder()
    @Before fun hostOnly() = assumeTrue(java.lang.Boolean.getBoolean("haven.test.libzt"))
    private val planet = ByteArray(257).apply {
        this[0] = 1; this[8] = 1; this[177] = 1; this[178] = 1
        this[249] = 1; this[250] = 4; this[251] = 127; this[254] = 1; this[255] = 0x27; this[256] = 9
    }

    private fun start(): ZeroTierNode {
        val api = JniZeroTier
        api.start(temp.root.absolutePath, planet)
        // The JNI tests deliberately bypass network admission. No real
        // network is joined or needed for the stack's private loopback.
        val node = ZeroTierNode(ZeroTierRuntime(api), api, 1, "127.0.0.1")
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (api.nodeId() == 0L && System.nanoTime() < limit) Thread.sleep(10)
        if (api.nodeId() <= 0) {
            node.close()
            throw IOException("Local test node did not start")
        }
        return node
    }

    @Test fun badWorldNeverStartsAndRepeatedStartKeepsDeviceIdentity() {
        for (bytes in listOf(planet.copyOf(220), planet + 0.toByte(), planet.clone().apply { this[0] = 127 })) {
            assertThrows(IOException::class.java) { JniZeroTier.start(temp.root.absolutePath, bytes) }
        }
        val first = start().use { JniZeroTier.nodeId() }
        start().use { assertEquals(first, JniZeroTier.nodeId()) }
    }

    @Test(timeout = 25_000) fun privateStackTransfersTcpAndDatagramsWithoutPlatformDns() {
        start().use { node ->
            assertThrows(UnknownHostException::class.java) { node.dial("localhost", 22, 500) }
            val listener = node.listen(23456)
            val client = node.dial("127.0.0.1", 23456, 2000)
            val server = listener.accept()
            assertEquals("127.0.0.1", server.remoteAddress)
            server.timeoutMs = 25
            assertThrows(SocketTimeoutException::class.java) { server.inputStream.read() }
            client.outputStream.write(0xff)
            server.timeoutMs = 1000
            assertEquals(255, server.inputStream.read())
            client.shutdownOutput()
            assertEquals(-1, server.inputStream.read())
            val udp = node.datagrams()
            assertThrows(UnknownHostException::class.java) { udp.send(byteArrayOf(1), "localhost", 1234) }
            val peer = node.register(JniZeroTier.open(true, true))
            peer.call { JniZeroTier.bind(it, "::", 23457, false) }
            val receiver = ZeroTierDatagrams(peer)
            val buf = ByteArray(2)
            assertNull(receiver.receive(buf, 20))
            udp.send(byteArrayOf(8, 9, 10), "127.0.0.1", 23457)
            val message = receiver.receive(buf, 1000)!!
            assertEquals(2, message.length)
            assertEquals("127.0.0.1", message.host)
            assertTrue(message.port > 0)
            assertArrayEquals(byteArrayOf(8, 9), buf)
            receiver.send(byteArrayOf(11), message.host, message.port)
            assertEquals(23457, udp.receive(buf, 1000)!!.port)
            val worker = Executors.newSingleThreadExecutor()
            try {
                val result = worker.submit<Throwable?> { runCatching { listener.accept() }.exceptionOrNull() }
                listener.close()
                assertTrue(result.get(2, TimeUnit.SECONDS) is SocketException)
            } finally {
                worker.shutdownNow()
            }
        }
    }
}
