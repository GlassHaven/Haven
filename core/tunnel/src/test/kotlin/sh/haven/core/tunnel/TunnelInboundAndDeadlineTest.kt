package sh.haven.core.tunnel

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.util.ArrayDeque

class TunnelInboundAndDeadlineTest {

    @Test
    fun tailscaleTunnelExposesListenTcpLocalAddressAndDeadlineTimeout() {
        val fakeAcceptedConn = FakeTsConn(
            remoteHost = "100.64.0.42",
            reads = ArrayDeque<Any>().apply {
                add(Exception("read tcp 100.64.0.1:8730->100.64.0.42:55112: i/o timeout"))
                add("ping".toByteArray())
                add(Exception("EOF"))
            },
        )
        val fakeListener = object : TsNativeListener {
            var closed = false
            override fun accept(): TsNativeConn = fakeAcceptedConn
            override fun close() {
                closed = true
            }
        }
        val fakeDevice = object : TsNativeDevice {
            var listenedPort: Long = -1
            override fun dial(host: String, port: Long, timeoutMs: Long): TsNativeConn = fakeAcceptedConn
            override fun listenUdp(): TsNativeUdpConn = throw UnsupportedOperationException()
            override fun startSocksListener(): Long = 1080L
            override fun listenTcp(port: Long): TsNativeListener {
                listenedPort = port
                return fakeListener
            }
            override fun localAddress(): String = "100.64.0.1"
            override fun close() {}
        }

        val tunnel = TailscaleTunnel(native = fakeDevice)
        assertEquals("100.64.0.1", tunnel.localAddress())

        val server = tunnel.listenTcp(8730)
        assertNotNull(server)
        assertEquals(8730L, fakeDevice.listenedPort)

        val accepted = server!!.accept()
        assertEquals("100.64.0.42", accepted.remoteAddress)

        accepted.setSoTimeoutMs(5_000)
        assertEquals(5_000L, fakeAcceptedConn.lastDeadlineMs)

        // First read hits Go i/o timeout -> must throw SocketTimeoutException and NOT poison EOF!
        val buf = ByteArray(16)
        try {
            accepted.inputStream.read(buf, 0, buf.size)
            fail("expected SocketTimeoutException on i/o timeout")
        } catch (_: SocketTimeoutException) {
            // expected
        }

        // Subsequent read on the same stream must still succeed!
        val n = accepted.inputStream.read(buf, 0, buf.size)
        assertEquals(4, n)
        assertArrayEquals("ping".toByteArray(), buf.copyOfRange(0, n))

        // Third read hits normal Go EOF -> returns -1 cleanly.
        assertEquals(-1, accepted.inputStream.read(buf, 0, buf.size))
    }

    @Test
    fun wireguardTunnelForwardsDeadlineAndThrowsSocketTimeoutWithoutPoisoningStream() {
        var lastDeadlineMs = -1L
        val reads = ArrayDeque<Any>().apply {
            add(Exception("context deadline exceeded"))
            add("ok".toByteArray())
        }
        val fakeConn = object : WgNativeConn {
            override fun read(size: Int): ByteArray? {
                return when (val next = reads.pollFirst()) {
                    null -> null
                    is Exception -> throw next
                    is ByteArray -> next
                    else -> null
                }
            }
            override fun write(data: ByteArray) {}
            override fun remoteAddrHost(): String = "10.99.0.2"
            override fun setDeadlineMs(timeoutMs: Long) {
                lastDeadlineMs = timeoutMs
            }
            override fun close() {}
        }
        val fakeDevice = object : WgNativeDevice {
            override fun dial(host: String, port: Long, timeoutMs: Long): WgNativeConn = fakeConn
            override fun listenUdp(): WgNativeUdpConn = throw UnsupportedOperationException()
            override fun startSocksListener(): Long = 1080L
            override fun listenTcp(port: Long): WgNativeListener = object : WgNativeListener {
                override fun accept(): WgNativeConn = fakeConn
                override fun close() {}
            }
            override fun bindAddr(): String = "10.99.0.1"
            override fun close() {}
        }

        val wg = WireguardTunnel(
            configText = "[Interface]\nPrivateKey = k\nAddress = 10.99.0.1/32\n",
            nativeStarter = { fakeDevice },
        )
        val conn = wg.listenTcp(8730)!!.accept()
        conn.setSoTimeoutMs(3_500)
        assertEquals(3_500L, lastDeadlineMs)

        val buf = ByteArray(8)
        try {
            conn.inputStream.read(buf)
            fail("expected SocketTimeoutException on deadline exceeded")
        } catch (_: SocketTimeoutException) {
            // expected
        }

        val n = conn.inputStream.read(buf)
        assertEquals(2, n)
        assertEquals("ok", String(buf, 0, n))
    }

    @Test
    fun tunneledSocketDelegatesSetSoTimeoutToConnection() {
        var recordedTimeout = -1
        val conn = object : TunneledConnection {
            override val inputStream: InputStream = ByteArrayInputStream(ByteArray(0))
            override val outputStream: OutputStream = ByteArrayOutputStream()
            override fun setSoTimeoutMs(timeoutMs: Int) {
                recordedTimeout = timeoutMs
            }
            override fun close() {}
        }
        val socket = TunneledSocket(conn, "10.0.0.2", 8730)
        socket.soTimeout = 7_500
        assertEquals(7_500, recordedTimeout)
        assertEquals(7_500, socket.soTimeout)
    }

    private class FakeTsConn(
        private val remoteHost: String,
        private val reads: ArrayDeque<Any>,
    ) : TsNativeConn {
        var lastDeadlineMs: Long = -1L
        val written = ByteArrayOutputStream()

        override fun read(size: Long): ByteArray? {
            return when (val next = reads.pollFirst()) {
                null -> null
                is Exception -> throw next
                is ByteArray -> next
                else -> null
            }
        }

        override fun write(data: ByteArray) {
            written.write(data)
        }

        override fun remoteAddrHost(): String = remoteHost

        override fun setDeadlineMs(timeoutMs: Long) {
            lastDeadlineMs = timeoutMs
        }

        override fun close() {}
    }
}
