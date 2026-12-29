package sh.haven.core.tunnel

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.net.UnknownHostException

class Socks5ConnectTest {
    @Test fun connectUsesOnlyTheSuppliedTunnelAndClosesItAfterTheBridge() {
        val input = ByteArrayInputStream(byteArrayOf(5, 1, 0, 5, 1, 0, 1, 10, 12, 0, 7, 1, -69, 42))
        val output = ByteArrayOutputStream()
        var closed = false
        val connection = object : TunneledConnection {
            override val inputStream = ByteArrayInputStream(byteArrayOf(43))
            override val outputStream = ByteArrayOutputStream()
            override fun close() { closed = true }
        }
        Socket().use { client ->
            serveSocks5Connect(client, input, output, { host, port ->
                assertEquals("10.12.0.7", host)
                assertEquals(443, port)
                connection
            }) { remote ->
                input.copyTo(remote.outputStream)
                remote.inputStream.copyTo(output)
            }
        }
        assertArrayEquals(byteArrayOf(42), connection.outputStream.toByteArray())
        assertArrayEquals(byteArrayOf(5, 0, 5, 0, 0, 1, 0, 0, 0, 0, 0, 0, 43), output.toByteArray())
        assertTrue(closed)
    }

    @Test fun tunnelRejectionIsReturnedToTheClientNotRetriedDirectly() {
        val input = ByteArrayInputStream(byteArrayOf(5, 1, 0, 5, 1, 0, 3, 9) + "localhost".toByteArray() + byteArrayOf(0, 22))
        val output = ByteArrayOutputStream()
        Socket().use { client ->
            serveSocks5Connect<TunneledConnection>(client, input, output, { host, _ ->
                assertEquals("localhost", host)
                throw UnknownHostException(host)
            }) { error("Unexpected relay") }
        }
        assertArrayEquals(byteArrayOf(5, 0, 5, 1, 0, 1, 0, 0, 0, 0, 0, 0), output.toByteArray())
    }

    @Test fun domainNamesCanBeRejectedWithoutDialing() {
        val input = ByteArrayInputStream(byteArrayOf(5, 1, 0, 5, 1, 0, 0, 3, 9) + "localhost".toByteArray() + byteArrayOf(0, 22))
        val output = ByteArrayOutputStream()
        var dialCalls = 0
        Socket().use { client ->
            serveSocks5Connect<TunneledConnection>(client, input, output, { _, _ ->
                dialCalls++
                error("Domain name must not be dialed")
            }, bridge = { error("Unexpected relay") }, allowDomainNames = false)
        }
        assertEquals(0, dialCalls)
        assertArrayEquals(byteArrayOf(5, 0, 5, 8, 0, 1, 0, 0, 0, 0, 0, 0), output.toByteArray())
    }
}
