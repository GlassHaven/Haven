package sh.haven.core.zerotier

/** For accept [value] is the new descriptor; for recvfrom it is the byte count. */
internal class PeerResult(val value: Int, val host: String, val port: Int)

/**
 * The only boundary with libzt. Operations are nonblocking except bounded poll and
 * joined stop. Native errors become IOExceptions on the calling thread; a socket
 * that would block returns -1 (or null), never an ambiguous EOF or empty datagram.
 */
internal interface ZeroTierNativeApi {
    fun start(home: String, planet: ByteArray)
    fun stop()
    fun nodeId(): Long
    fun online(): Boolean
    fun join(network: Long)
    fun status(network: Long): Int
    fun address(network: Long): String?

    fun open(ipv6: Boolean, datagram: Boolean): Int
    fun connect(fd: Int, host: String, port: Int): Boolean
    fun finishConnect(fd: Int)
    fun shutdownOutput(fd: Int)
    fun bind(fd: Int, host: String, port: Int, listen: Boolean)
    fun accept(fd: Int): PeerResult?
    fun poll(fd: Int, writing: Boolean, timeoutMs: Int): Boolean
    fun read(fd: Int, buffer: ByteArray, offset: Int, length: Int): Int
    fun write(fd: Int, buffer: ByteArray, offset: Int, length: Int): Int
    fun send(fd: Int, buffer: ByteArray, host: String, port: Int): Int
    fun receive(fd: Int, buffer: ByteArray): PeerResult?
    fun close(fd: Int)
}

internal object JniZeroTier : ZeroTierNativeApi {
    init { System.loadLibrary("haven_zerotier_jni") }

    external override fun start(home: String, planet: ByteArray)
    external override fun stop()
    external override fun nodeId(): Long
    external override fun online(): Boolean
    external override fun join(network: Long)
    external override fun status(network: Long): Int
    external override fun address(network: Long): String?
    external override fun open(ipv6: Boolean, datagram: Boolean): Int
    external override fun connect(fd: Int, host: String, port: Int): Boolean
    external override fun finishConnect(fd: Int)
    external override fun shutdownOutput(fd: Int)
    external override fun bind(fd: Int, host: String, port: Int, listen: Boolean)
    external override fun accept(fd: Int): PeerResult?
    external override fun poll(fd: Int, writing: Boolean, timeoutMs: Int): Boolean
    external override fun read(fd: Int, buffer: ByteArray, offset: Int, length: Int): Int
    external override fun write(fd: Int, buffer: ByteArray, offset: Int, length: Int): Int
    external override fun send(fd: Int, buffer: ByteArray, host: String, port: Int): Int
    external override fun receive(fd: Int, buffer: ByteArray): PeerResult?
    external override fun close(fd: Int)
}
