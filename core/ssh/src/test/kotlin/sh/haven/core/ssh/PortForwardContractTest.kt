package sh.haven.core.ssh

import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.AcceptAllPasswordAuthenticator
import org.apache.sshd.server.forward.AcceptAllForwardingFilter
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.io.ByteArrayOutputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import kotlin.concurrent.thread

/**
 * Engine-agnostic contract for SSH port forwarding (#58 phase 6): a local
 * (`-L`) forward carries TCP bytes end-to-end and is torn down by `del`, a
 * dynamic (`-D`) SOCKS5 forward reaches an arbitrary target, and a remote
 * (`-R`) forward carries bytes back — all against a real MINA sshd with
 * forwarding enabled, forwarding to an in-process echo server.
 *
 * [JschPortForwardContractTest] pins today's behaviour; the sshlib subclass
 * proves [sh.haven.core.ssh.sshlib.SshlibPortForwarders] (and sshlib's
 * built-in SOCKS, which replaces Haven's DynamicForwardServer) match it.
 */
abstract class PortForwardContractTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    protected lateinit var server: SshServer
    protected var serverPort: Int = 0

    private lateinit var echo: ServerSocket
    protected var echoPort: Int = 0
    @Volatile private var echoRunning = true

    /** Establish/authenticate the engine's connection to 127.0.0.1:[serverPort]. */
    protected abstract fun connect(host: String, port: Int, username: String, password: String)
    protected abstract fun setLocal(bindAddress: String, localPort: Int, remoteHost: String, remotePort: Int): Int
    protected abstract fun delLocal(bindAddress: String, localPort: Int)
    protected abstract fun setDynamic(bindAddress: String, bindPort: Int): Int
    protected abstract fun setRemote(bindAddress: String, remotePort: Int, localHost: String, localPort: Int)
    protected abstract fun delRemote(remotePort: Int)
    protected abstract fun disconnect()

    @Before
    fun setUp() {
        // Line-echo TCP server: reads a line, writes it straight back.
        echo = ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        echoPort = echo.localPort
        thread(isDaemon = true, name = "echo-server") {
            while (echoRunning) {
                val socket = try { echo.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) {
                    socket.use { s ->
                        try {
                            val input = s.getInputStream()
                            val output = s.getOutputStream()
                            val buf = ByteArray(1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                output.write(buf, 0, n)
                                output.flush()
                            }
                        } catch (_: Exception) { /* client closed */ }
                    }
                }
            }
        }

        server = SshServer.setUpDefaultServer().apply {
            port = 0
            keyPairProvider = SimpleGeneratorHostKeyProvider(Files.createTempFile("fwd-hostkey", ".ser"))
            passwordAuthenticator = AcceptAllPasswordAuthenticator.INSTANCE
            forwardingFilter = AcceptAllForwardingFilter.INSTANCE
        }
        server.start()
        serverPort = server.port
        connect("127.0.0.1", serverPort, "tester", "secret")
    }

    @After
    fun tearDown() {
        try { disconnect() } catch (_: Exception) {}
        echoRunning = false
        try { echo.close() } catch (_: Exception) {}
        if (::server.isInitialized) server.stop(true)
    }

    private fun roundtrip(socket: Socket): ByteArray {
        socket.use { s ->
            s.soTimeout = 10_000
            s.getOutputStream().apply { write("ping\n".toByteArray()); flush() }
            val buf = ByteArray(5)
            var read = 0
            while (read < 5) {
                val n = s.getInputStream().read(buf, read, 5 - read)
                if (n < 0) break
                read += n
            }
            return buf.copyOf(read)
        }
    }

    @Test
    fun `local forward carries data and del tears it down`() {
        val bound = setLocal("127.0.0.1", 0, "127.0.0.1", echoPort)
        assertArrayEquals("ping\n".toByteArray(), roundtrip(Socket("127.0.0.1", bound)))

        delLocal("127.0.0.1", bound)
        // Listener gone: a fresh connect is refused (allow a moment to unbind).
        Thread.sleep(300)
        assertThrows(ConnectException::class.java) {
            Socket("127.0.0.1", bound).use { it.getInputStream().read() }
        }
    }

    @Test
    fun `dynamic SOCKS5 forward reaches an arbitrary target`() {
        val bound = setDynamic("127.0.0.1", 0)
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", bound))
        val socket = Socket(proxy).apply { connect(InetSocketAddress("127.0.0.1", echoPort), 10_000) }
        assertArrayEquals("ping\n".toByteArray(), roundtrip(socket))
    }

    @Test
    fun `remote forward carries data back to a local target`() {
        // Pick a free port for the server-side bind, then forward it to the echo.
        val remotePort = ServerSocket(0).use { it.localPort }
        setRemote("127.0.0.1", remotePort, "127.0.0.1", echoPort)
        // The MINA server bound remotePort on 127.0.0.1 (same host in-process).
        Thread.sleep(300)
        assertArrayEquals("ping\n".toByteArray(), roundtrip(Socket("127.0.0.1", remotePort)))
        delRemote(remotePort)
    }

    // --- #958: the SOCKS5 wire, spoken raw. ---
    //
    // The dynamic test above goes through java.net.Proxy, which hides the
    // greeting, the address types and the reply framing, and it only ever
    // sends an IPv4 literal. A VPN driving this listener as a catch-all proxy
    // (RethinkDNS in tun2socks mode) resolves hostnames itself and speaks
    // DNS-over-TCP, so DOMAINNAME and the client half-close are load-bearing
    // for it too. These pin the wire rather than the Java API.

    /** Reads until [buf] is full or the stream ends; returns the byte count. */
    protected fun readUntilEnd(input: java.io.InputStream, buf: ByteArray): Int {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) break
            off += n
        }
        return off
    }

    /** RFC 1928 section 6 reply, returned verbatim so framing is asserted too. */
    private fun readReply(input: java.io.InputStream): ByteArray {
        val head = ByteArray(4)
        assertEquals("reply header short", 4, readUntilEnd(input, head))
        val bndLen = when (head[3].toInt()) {
            0x01 -> 4
            0x04 -> 16
            0x03 -> {
                val n = input.read()
                check(n in 0..255) { "truncated domain length" }
                n
            }
            else -> error("unexpected ATYP 0x${head[3].toString(16)}")
        }
        val tail = ByteArray(bndLen + 2)
        assertEquals("BND.ADDR/BND.PORT short", tail.size, readUntilEnd(input, tail))
        return head + tail
    }

    /** Greets, sends CONNECT, reads the reply. Returns the live socket and the raw reply. */
    protected fun socks5Connect(
        bound: Int,
        atyp: Int,
        addr: ByteArray,
        port: Int,
    ): Pair<Socket, ByteArray> {
        val s = Socket()
        s.connect(InetSocketAddress("127.0.0.1", bound), 10_000)
        s.soTimeout = 10_000
        val out = s.getOutputStream()
        out.write(byteArrayOf(0x05, 0x01, 0x00)) // VER=5, one method, NO-AUTH
        out.flush()
        val greet = ByteArray(2)
        assertEquals("method reply short", 2, readUntilEnd(s.getInputStream(), greet))
        assertEquals(5, greet[0].toInt())
        assertEquals("NO-AUTH must be selected", 0, greet[1].toInt())
        val req = ByteArrayOutputStream()
        req.write(byteArrayOf(0x05, 0x01, 0x00, atyp.toByte()))
        req.write(addr)
        req.write(byteArrayOf((port ushr 8).toByte(), (port and 0xFF).toByte()))
        out.write(req.toByteArray())
        out.flush()
        return s to readReply(s.getInputStream())
    }

    protected fun ipv4Loopback(): ByteArray = byteArrayOf(127, 0, 0, 1)

    @Test
    fun `socks5 domain-name connect reaches the target`() {
        val bound = setDynamic("127.0.0.1", 0)
        val name = "localhost".toByteArray(Charsets.US_ASCII)
        val (socket, reply) = socks5Connect(
            bound,
            0x03,
            byteArrayOf(name.size.toByte()) + name,
            echoPort,
        )
        socket.use {
            assertEquals("CONNECT must succeed", 0, reply[1].toInt())
            assertArrayEquals("ping\n".toByteArray(), roundtrip(it))
        }
    }

    @Test
    fun `socks5 reply is RFC 1928 shaped`() {
        val bound = setDynamic("127.0.0.1", 0)
        val (socket, reply) = socks5Connect(bound, 0x01, ipv4Loopback(), echoPort)
        socket.use {
            assertEquals(10, reply.size)
            assertEquals(5, reply[0].toInt()) // VER
            assertEquals(0, reply[1].toInt()) // REP success
            assertEquals(0, reply[2].toInt()) // RSV
            assertEquals(1, reply[3].toInt()) // ATYP IPv4
            assertArrayEquals(byteArrayOf(0, 0, 0, 0), reply.copyOfRange(4, 8))
            assertEquals(0, (reply[8].toInt() shl 8) or reply[9].toInt())
            assertArrayEquals("ping\n".toByteArray(), roundtrip(it))
        }
    }
}
