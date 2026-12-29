package sh.haven.core.tunnel

import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket

/**
 * Loopback SOCKS5 CONNECT only. Names are passed to the tunnel when allowed;
 * this helper never resolves them or silently falls back to a direct socket.
 */
internal fun <T : TunneledConnection> serveSocks5Connect(
    client: Socket,
    input: InputStream,
    output: OutputStream,
    dial: (String, Int) -> T,
    allowDomainNames: Boolean = true,
    bridge: (T) -> Unit,
) {
    val source = DataInputStream(input)
    fun bytes(size: Int) = ByteArray(size).also { source.readFully(it) }
    fun reply(code: Int) {
        output.write(byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0))
        output.flush()
    }
    if (source.readUnsignedByte() != 5) return
    val noAuth = bytes(source.readUnsignedByte()).any { it.toInt() == 0 }
    output.write(byteArrayOf(5, if (noAuth) 0 else -1))
    output.flush()
    if (!noAuth) return

    val version = source.readUnsignedByte()
    val command = source.readUnsignedByte()
    source.readUnsignedByte() // reserved
    val type = source.readUnsignedByte()
    if (version != 5 || command != 1) return reply(7)
    val host = when (type) {
        1 -> InetAddress.getByAddress(bytes(4)).hostAddress!!
        3 -> {
            if (!allowDomainNames) return reply(8)
            String(bytes(source.readUnsignedByte()), Charsets.UTF_8)
        }
        4 -> InetAddress.getByAddress(bytes(16)).hostAddress!!
        else -> return reply(8)
    }
    val port = source.readUnsignedShort()
    if (port == 0 || host.isEmpty()) return reply(1)
    val remote = try {
        dial(host, port)
    } catch (e: IOException) {
        return reply(when {
            e.message?.contains("refused", ignoreCase = true) == true -> 5
            e.message?.contains("unreachable", ignoreCase = true) == true -> 3
            else -> 1
        })
    }
    try {
        reply(0)
        client.soTimeout = 0
        bridge(remote)
    } finally {
        remote.close()
    }
}
