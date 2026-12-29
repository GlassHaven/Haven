package sh.haven.core.zerotier

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

internal fun deadlineAfter(timeoutMs: Int): Long =
    if (timeoutMs <= 0) 0L else System.nanoTime() + timeoutMs * 1_000_000L

/**
 * lwIP is built without NETCONN_FULLDUPLEX. Serialize short nonblocking
 * operations per socket, but let the other direction make progress during
 * poll. An exclusive close cannot race a poll or a reused integer descriptor.
 */
internal class Descriptor(val node: ZeroTierNode, private val fd: Int) : Closeable {
    private val lifetime = ReentrantReadWriteLock(true)
    private var closed = false
    val api get() = node.api

    private fun checkOpen() {
        if (closed || node.closed) throw SocketException("ZeroTier socket closed")
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("ZeroTier I/O interrupted")
    }

    fun <T> call(block: (Int) -> T): T = lifetime.read {
        synchronized(this) {
            checkOpen()
            block(fd)
        }
    }

    fun await(writing: Boolean, deadline: Long) {
        while (true) {
            val ready = lifetime.read {
                checkOpen()
                val remaining = if (deadline == 0L) 50_000_000L else deadline - System.nanoTime()
                if (remaining <= 0) throw SocketTimeoutException("ZeroTier I/O timeout")
                // Poll in bounded slices so an indefinite accept/read is still cancellable.
                api.poll(fd, writing, minOf(50L, (remaining + 999_999) / 1_000_000).toInt())
            }
            if (ready) return
        }
    }

    override fun close() {
        lifetime.write {
            if (closed) return
            closed = true
            api.close(fd)
        }
        node.forget(this)
    }
}

class ZeroTierStream internal constructor(
    private val socket: Descriptor,
    val remoteAddress: String,
) : Closeable {
    @Volatile var timeoutMs: Int = 0

    fun shutdownOutput() = socket.call { socket.api.shutdownOutput(it) }

    val inputStream: InputStream = object : InputStream() {
        private val single = ByteArray(1)
        override fun read(): Int = if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 0xff

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            checkBounds(b, off, len)
            if (len == 0) return 0
            val deadline = deadlineAfter(timeoutMs)
            while (true) {
                val count = socket.call { socket.api.read(it, b, off, len) }
                if (count >= 0) return if (count == 0) -1 else count
                socket.await(writing = false, deadline)
            }
        }

        override fun close() = socket.close()
    }

    val outputStream: OutputStream = object : OutputStream() {
        private val single = ByteArray(1)
        override fun write(value: Int) {
            single[0] = value.toByte()
            write(single, 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            checkBounds(b, off, len)
            val deadline = deadlineAfter(timeoutMs)
            var pos = off
            while (pos < off + len) {
                if (deadline != 0L && System.nanoTime() - deadline >= 0) throw SocketTimeoutException("ZeroTier write timeout")
                val count = socket.call { socket.api.write(it, b, pos, off + len - pos) }
                if (count > 0) pos += count else socket.await(writing = true, deadline)
            }
        }

        override fun close() = socket.close()
    }

    private fun checkBounds(buffer: ByteArray, offset: Int, length: Int) {
        if (offset < 0 || length < 0 || offset > buffer.size - length) throw IndexOutOfBoundsException()
    }

    override fun close() = socket.close()
}

class ZeroTierListener internal constructor(private val socket: Descriptor) : Closeable {
    fun accept(): ZeroTierStream {
        while (true) {
            val stream = socket.call { fd ->
                socket.api.accept(fd)?.let { ZeroTierStream(socket.node.register(it.value), it.host) }
            }
            if (stream != null) return stream
            socket.await(writing = false, deadline = 0)
        }
    }

    override fun close() = socket.close()
}

class ZeroTierDatagrams internal constructor(private val socket: Descriptor) : Closeable {
    class Packet(val length: Int, val host: String, val port: Int)

    fun send(data: ByteArray, host: String, port: Int) {
        require(port in 1..65535)
        val ip = host.removeSurrounding("[", "]")
        val deadline = deadlineAfter(30_000)
        while (true) {
            val n = socket.call { socket.api.send(it, data, ip, port) }
            if (n == data.size) return
            if (n >= 0) throw IOException("Incomplete ZeroTier datagram")
            socket.await(writing = true, deadline)
        }
    }

    fun receive(buf: ByteArray, timeoutMs: Int): Packet? {
        val deadline = deadlineAfter(timeoutMs)
        while (true) {
            val packet = socket.call { socket.api.receive(it, buf) }
            if (packet != null) return Packet(packet.value, packet.host, packet.port)
            try {
                socket.await(writing = false, deadline)
            } catch (_: SocketTimeoutException) {
                return null
            }
        }
    }

    override fun close() = socket.close()
}
