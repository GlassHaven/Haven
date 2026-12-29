package sh.haven.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import sh.haven.core.data.db.entities.TunnelConfig
import sh.haven.core.data.db.entities.TunnelConfigType
import sh.haven.core.tunnel.DefaultTunnelFactory
import sh.haven.core.tunnel.SystemVpnAddressProbe
import sh.haven.core.tunnel.TunnelAuthBroker
import sh.haven.core.tunnel.ZeroTierConfigBlob
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket

/** Supply ztPlanetBase64, ztNetworkId, ztPeerIp, ztTcpEchoPort and ztUdpEchoPort via am instrument -e. */
@RunWith(AndroidJUnit4::class)
class ZeroTierDeviceTunnelTest {
    @Test fun authorizedPlanetCarriesDirectTcpUdpAndSocks() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("ztPlanetBase64"))
        val blob = requireNotNull(ZeroTierConfigBlob.fromBase64(
            args.getString("ztNetworkId").orEmpty(), args.getString("ztPlanetBase64").orEmpty(),
        ))
        val peer = requireNotNull(args.getString("ztPeerIp"))
        val tcpEchoPort = requireNotNull(args.getString("ztTcpEchoPort")).toInt()
        val udpEchoPort = requireNotNull(args.getString("ztUdpEchoPort")).toInt()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val factory = DefaultTunnelFactory(context, OkHttpClient(), TunnelAuthBroker(context), SystemVpnAddressProbe(context))
        val config = TunnelConfig(id = "device-zerotier", label = "Test", type = TunnelConfigType.ZEROTIER.name, configText = blob.encode())
        val tunnel = factory.create(config)
        try {
            assertTrue(!tunnel.localAddress().isNullOrEmpty())
            val bytes = "haven-zerotier".toByteArray()
            val buf = ByteArray(bytes.size)
            val connection = tunnel.dial(peer, tcpEchoPort, 5000)
            try {
                connection.setSoTimeoutMs(5000)
                connection.outputStream.write(bytes)
                DataInputStream(connection.inputStream).readFully(buf)
                assertArrayEquals(bytes, buf)
            } finally { connection.close() }
            val udp = checkNotNull(tunnel.listenUdp())
            try {
                buf.fill(0)
                udp.send(bytes, peer, udpEchoPort)
                val packet = checkNotNull(udp.receive(buf, 5000))
                assertEquals(bytes.size, packet.length)
                assertEquals(udpEchoPort, packet.srcPort)
                assertArrayEquals(bytes, buf)
            } finally { udp.close() }
            val address = checkNotNull(tunnel.socksAddress())
            assertTrue(address.address.isLoopbackAddress)
            assertEquals(address, tunnel.socksAddress())
            Socket(Proxy(Proxy.Type.SOCKS, address)).use {
                buf.fill(0)
                it.soTimeout = 5000
                it.connect(InetSocketAddress.createUnresolved(peer, tcpEchoPort), 5000)
                it.getOutputStream().write(bytes)
                DataInputStream(it.getInputStream()).readFully(buf)
                assertArrayEquals(bytes, buf)
            }
        } finally { tunnel.close() }
    }
}
