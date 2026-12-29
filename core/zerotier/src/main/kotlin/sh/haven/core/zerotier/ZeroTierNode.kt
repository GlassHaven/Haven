package sh.haven.core.zerotier

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Base64

/**
 * libzt owns one process-global service and lwIP stack. Haven's TunnelManager
 * shares a node among profiles using the same saved tunnel. Never silently
 * join a second configuration on the first one's identity or Planet.
 */
internal class ZeroTierRuntime(
    private val api: ZeroTierNativeApi,
    private val now: () -> Long = System::nanoTime,
    private val sleep: (Long) -> Unit = Thread::sleep,
) {
    private enum class Lifecycle { IDLE, STARTING, ACTIVE, STOP_PENDING }

    private var lifecycle = Lifecycle.IDLE

    @Synchronized
    fun open(home: File, network: Long, planet: ByteArray): ZeroTierNode {
        // A failed stop must complete before another native service can start.
        if (lifecycle == Lifecycle.STOP_PENDING) stop()
        if (lifecycle != Lifecycle.IDLE) {
            throw IOException("Disconnect the active ZeroTier tunnel before using another configuration")
        }
        if (!home.isDirectory && !home.mkdirs()) throw IOException("Cannot create ZeroTier identity directory")
        lifecycle = Lifecycle.STARTING
        try {
            api.start(home.absolutePath, planet)
            val deadline = now() + 45_000_000_000L
            var joined = false
            while (true) {
                val id = api.nodeId()
                if (id < 0) throw IOException("ZeroTier node stopped during startup")
                val node = "ZeroTier node ${id.toString(16).padStart(10, '0')}"
                if (!joined && id != 0L && api.online()) {
                    api.join(network)
                    joined = true
                }
                if (joined) {
                    when (val status = api.status(network)) {
                        -4, 0 -> Unit // no config yet, or requesting configuration
                        1 -> {
                            val address = api.address(network)
                            if (address != null) {
                                lifecycle = Lifecycle.ACTIVE
                                return ZeroTierNode(this, api, network, address)
                            }
                        }
                        2 -> throw IOException("Access denied: authorize $node on the network controller and reconnect")
                        3 -> throw IOException("ZeroTier network not found for $node; check the network ID and Planet")
                        4 -> throw IOException("$node could not open the network port")
                        5 -> throw IOException("$node needs a newer ZeroTier client")
                        6 -> throw IOException("$node requires controller authentication")
                        else -> throw IOException("$node network failed (status $status)")
                    }
                }
                if (now() - deadline >= 0) {
                    val message = if (joined) "check authorization and managed IP assignment for $node"
                        else "check the Planet and root reachability"
                    throw SocketTimeoutException("ZeroTier connection timed out; $message")
                }
                try {
                    sleep(100)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException("ZeroTier connection interrupted")
                }
            }
        } catch (failure: Throwable) {
            try {
                stop()
            } catch (cleanup: Throwable) {
                failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }

    @Synchronized
    fun stop() {
        if (lifecycle == Lifecycle.IDLE) return
        // The pinned bridge joins the service worker before we hand out the slot.
        // zts_node_free would permanently disable libzt for this process.
        try {
            api.stop()
            lifecycle = Lifecycle.IDLE
        } catch (failure: Throwable) {
            lifecycle = Lifecycle.STOP_PENDING
            throw failure
        }
    }
}

class ZeroTierNode internal constructor(
    private val runtime: ZeroTierRuntime,
    internal val api: ZeroTierNativeApi,
    private val network: Long,
    val localAddress: String,
) : Closeable {
    companion object {
        private val runtime by lazy { ZeroTierRuntime(JniZeroTier) }

        fun open(noBackupDir: File, configId: String, network: Long, planet: ByteArray): ZeroTierNode {
            // IDs can come from a backup. Do not interpret arbitrary IDs as path components.
            val key = Base64.getUrlEncoder().withoutPadding().encodeToString(configId.toByteArray())
            require(key.isNotEmpty()) { "Missing ZeroTier configuration ID" }
            return runtime.open(File(noBackupDir, "zerotier/$key"), network, planet)
        }
    }

    private val sockets = mutableSetOf<Descriptor>()
    @Volatile internal var closed = false
        private set

    val isDead: Boolean
        @Synchronized get() = closed || api.nodeId() <= 0 || api.status(network) != 1

    @Synchronized
    private fun openSocket(ipv6: Boolean, datagram: Boolean = false): Descriptor {
        if (closed) throw SocketException("ZeroTier tunnel closed")
        return register(api.open(ipv6, datagram))
    }

    @Synchronized
    internal fun register(fd: Int): Descriptor {
        // An accept in flight can complete after close took its snapshot.
        if (closed) {
            api.close(fd)
            throw SocketException("ZeroTier tunnel closed")
        }
        return Descriptor(this, fd).also { sockets.add(it) }
    }

    @Synchronized
    internal fun forget(socket: Descriptor) {
        sockets.remove(socket)
    }

    fun dial(host: String, port: Int, timeoutMs: Int): ZeroTierStream {
        require(port in 1..65535)
        val ip = host.removeSurrounding("[", "]")
        val deadline = deadlineAfter(timeoutMs.takeIf { it > 0 } ?: 30_000)
        val socket = openSocket(':' in ip)
        try {
            if (!socket.call { api.connect(it, ip, port) }) {
                socket.await(writing = true, deadline)
                socket.call { api.finishConnect(it) }
            }
            return ZeroTierStream(socket, ip)
        } catch (failure: Throwable) {
            socket.close()
            throw failure
        }
    }

    // lwIP's IPv6 wildcard accepts mapped IPv4 too. This is a virtual bind,
    // never an Android wildcard listener or system-network route.
    private fun bind(port: Int, datagram: Boolean): Descriptor {
        val socket = openSocket(ipv6 = true, datagram)
        try {
            socket.call { api.bind(it, "::", port, !datagram) }
            return socket
        } catch (failure: Throwable) {
            socket.close()
            throw failure
        }
    }

    fun listen(port: Int): ZeroTierListener {
        require(port in 1..65535)
        return ZeroTierListener(bind(port, datagram = false))
    }

    fun datagrams() = ZeroTierDatagrams(bind(0, datagram = true))

    override fun close() {
        val pending = synchronized(this) {
            if (closed) emptyList() else {
                closed = true
                sockets.toList()
            }
        }
        var failure: Throwable? = null
        // close() waits for each outstanding poll. Do not hold the registry
        // monitor here: completion of an in-flight accept may need it.
        pending.forEach { socket ->
            try {
                socket.close()
            } catch (error: Throwable) {
                if (failure == null) failure = error else failure!!.addSuppressed(error)
            }
        }
        try {
            runtime.stop()
        } catch (error: Throwable) {
            if (failure == null) failure = error else failure!!.addSuppressed(error)
        }
        failure?.let { throw it }
    }
}
