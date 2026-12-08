package sh.haven.core.local

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import android.system.Os
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "OciBridgeServer"

data class OciBridgeRequest(
    val distroId: String,
    val cwd: String,
    val args: List<String>,
)

sealed class OciBridgeFrame {
    data class Stdout(val text: String) : OciBridgeFrame()
    data class Stderr(val text: String) : OciBridgeFrame()
    data class Exit(val exitCode: Int) : OciBridgeFrame()
}

/**
 * Framed binary wire protocol between `/usr/local/bin/haven-docker` (`/usr/local/bin/docker`)
 * inside PRoot / `chroot-ng` and [OciBridgeServer] in Haven's process (#863).
 */
object OciBridgeProtocol {
    const val SOCKET_FILENAME = ".haven-oci.sock"
    const val GUEST_SOCKET_PATH = "/tmp/.haven-oci.sock"
    const val SOCKET_ENV_VAR = "HAVEN_OCI_SOCK"
    const val DISTRO_ENV_VAR = "HAVEN_DISTRO_ID"

    private val MAGIC = byteArrayOf('H'.code.toByte(), 'O'.code.toByte(), 'C'.code.toByte(), 'I'.code.toByte())
    private const val VERSION: Int = 1

    const val MSG_STDOUT: Int = 0x11
    const val MSG_STDERR: Int = 0x12
    const val MSG_EXIT: Int = 0x14

    private const val MAX_ARGS = 512
    private const val MAX_FIELD_BYTES = 65536
    private const val MAX_FRAME_BYTES = 1024 * 1024

    fun writeRequest(out: OutputStream, request: OciBridgeRequest) {
        val dos = DataOutputStream(out)
        dos.write(MAGIC)
        dos.writeByte(VERSION)
        val distroBytes = request.distroId.toByteArray(Charsets.UTF_8)
        val cwdBytes = request.cwd.toByteArray(Charsets.UTF_8)
        require(distroBytes.size <= 4096) { "distroId too long" }
        require(cwdBytes.size <= MAX_FIELD_BYTES) { "cwd too long" }
        require(request.args.size <= MAX_ARGS) { "too many arguments" }

        dos.writeShort(distroBytes.size)
        dos.write(distroBytes)
        dos.writeShort(cwdBytes.size)
        dos.write(cwdBytes)
        dos.writeShort(request.args.size)
        for (arg in request.args) {
            val argBytes = arg.toByteArray(Charsets.UTF_8)
            require(argBytes.size <= MAX_FIELD_BYTES) { "argument exceeds $MAX_FIELD_BYTES bytes" }
            dos.writeInt(argBytes.size)
            dos.write(argBytes)
        }
        dos.flush()
    }

    fun readRequest(input: InputStream): OciBridgeRequest {
        val dis = DataInputStream(input)
        val magic = ByteArray(4)
        dis.readFully(magic)
        if (!magic.contentEquals(MAGIC)) {
            throw IOException("Invalid OCI bridge magic header.")
        }
        val ver = dis.readUnsignedByte()
        if (ver != VERSION) {
            throw IOException("Unsupported OCI bridge protocol version: $ver")
        }
        val distroLen = dis.readUnsignedShort()
        if (distroLen > 4096) throw IOException("distroId length $distroLen exceeds cap")
        val distroBytes = ByteArray(distroLen).also { dis.readFully(it) }

        val cwdLen = dis.readUnsignedShort()
        if (cwdLen > MAX_FIELD_BYTES) throw IOException("cwd length $cwdLen exceeds cap")
        val cwdBytes = ByteArray(cwdLen).also { dis.readFully(it) }

        val argc = dis.readUnsignedShort()
        if (argc > MAX_ARGS) throw IOException("argc $argc exceeds cap $MAX_ARGS")
        val args = ArrayList<String>(argc)
        for (i in 0 until argc) {
            val len = dis.readInt()
            if (len < 0 || len > MAX_FIELD_BYTES) {
                throw IOException("arg[$i] length $len out of bounds")
            }
            val argBytes = ByteArray(len).also { dis.readFully(it) }
            args.add(String(argBytes, Charsets.UTF_8))
        }
        return OciBridgeRequest(
            distroId = String(distroBytes, Charsets.UTF_8),
            cwd = String(cwdBytes, Charsets.UTF_8),
            args = args,
        )
    }

    fun writeStdout(out: OutputStream, text: String) {
        if (text.isEmpty()) return
        writeBytesChunked(out, MSG_STDOUT, text.toByteArray(Charsets.UTF_8))
    }

    fun writeStderr(out: OutputStream, text: String) {
        if (text.isEmpty()) return
        writeBytesChunked(out, MSG_STDERR, text.toByteArray(Charsets.UTF_8))
    }

    fun writeExit(out: OutputStream, exitCode: Int) {
        val dos = DataOutputStream(out)
        dos.writeByte(MSG_EXIT)
        dos.writeInt(4)
        dos.writeInt(exitCode)
        dos.flush()
    }

    fun readFrame(input: InputStream): OciBridgeFrame? {
        val dis = DataInputStream(input)
        val type = try {
            dis.readUnsignedByte()
        } catch (_: EOFException) {
            return null
        }
        val len = dis.readInt()
        if (len < 0 || len > MAX_FRAME_BYTES) {
            throw IOException("Invalid OCI frame length: $len")
        }
        return when (type) {
            MSG_STDOUT -> {
                val payload = ByteArray(len).also { dis.readFully(it) }
                OciBridgeFrame.Stdout(String(payload, Charsets.UTF_8))
            }
            MSG_STDERR -> {
                val payload = ByteArray(len).also { dis.readFully(it) }
                OciBridgeFrame.Stderr(String(payload, Charsets.UTF_8))
            }
            MSG_EXIT -> {
                if (len != 4) throw IOException("Expected 4-byte exit payload, got $len")
                OciBridgeFrame.Exit(dis.readInt())
            }
            else -> throw IOException("Unknown OCI frame type: 0x${type.toString(16)}")
        }
    }

    private fun writeBytesChunked(out: OutputStream, type: Int, bytes: ByteArray) {
        val dos = DataOutputStream(out)
        var offset = 0
        val chunkMax = 32 * 1024
        while (offset < bytes.size) {
            val n = minOf(chunkMax, bytes.size - offset)
            dos.writeByte(type)
            dos.writeInt(n)
            dos.write(bytes, offset, n)
            offset += n
        }
        dos.flush()
    }
}

/**
 * App-private `SO_PEERCRED`-authenticated filesystem `AF_UNIX` server (`cacheDir/.haven-oci.sock`,
 * visible inside PRoot / `chroot-ng` at `/tmp/.haven-oci.sock`) backing in-guest
 * `docker` / `haven-docker` commands (`docker build`, `docker compose up -d`, `docker ps`, etc., #863).
 */
class OciBridgeServer(
    private val context: Context,
    private val containerManager: OciContainerManager,
) {
    private val started = AtomicBoolean(false)
    private val clientPool = Executors.newCachedThreadPool { r ->
        Thread(r, "oci-bridge-client").apply { isDaemon = true }
    }

    @Volatile
    private var serverSocket: LocalServerSocket? = null

    @Volatile
    private var serverFd: FileDescriptor? = null

    val hostSocketFile: File
        get() = File(context.cacheDir, OciBridgeProtocol.SOCKET_FILENAME)

    fun ensureStarted() {
        if (started.get() && hostSocketFile.exists()) return
        synchronized(this) {
            if (started.get() && hostSocketFile.exists()) return
            stopLocked()
            val sockFile = hostSocketFile
            sockFile.parentFile?.mkdirs()
            runCatching { Os.remove(sockFile.absolutePath) }

            try {
                val bindSock = LocalSocket(LocalSocket.SOCKET_STREAM)
                bindSock.bind(
                    LocalSocketAddress(
                        sockFile.absolutePath,
                        LocalSocketAddress.Namespace.FILESYSTEM,
                    ),
                )
                runCatching { Os.chmod(sockFile.absolutePath, 384 /* 0600 */) }
                val rawFd = Os.dup(bindSock.fileDescriptor)
                bindSock.close()
                val srv = LocalServerSocket(rawFd)
                serverFd = rawFd
                serverSocket = srv
                started.set(true)

                Thread({ acceptLoop(srv) }, "oci-bridge-accept").apply {
                    isDaemon = true
                    start()
                }
                Log.d(TAG, "OCI Unix bridge listening at ${sockFile.absolutePath}")
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to start OCI Unix bridge: ${t.message}", t)
                started.set(false)
            }
        }
    }

    private fun stopLocked() {
        started.set(false)
        serverSocket?.let { runCatching { it.close() } }
        serverSocket = null
        serverFd?.let { runCatching { Os.close(it) } }
        serverFd = null
        runCatching { Os.remove(hostSocketFile.absolutePath) }
    }

    private fun acceptLoop(srv: LocalServerSocket) {
        while (started.get()) {
            val clientSock = try {
                srv.accept()
            } catch (t: Throwable) {
                if (started.get()) {
                    Log.w(TAG, "OCI bridge accept ended: ${t.message}")
                }
                break
            }
            clientPool.execute { handleClient(clientSock) }
        }
    }

    private fun handleClient(sock: LocalSocket) {
        sock.use { client ->
            val peerUid = runCatching { client.peerCredentials.uid }.getOrElse { -1 }
            if (peerUid != Process.myUid()) {
                Log.w(TAG, "Rejected OCI bridge connection from foreign UID=$peerUid")
                return
            }
            val writeLock = Any()
            val out = client.outputStream
            try {
                val req = OciBridgeProtocol.readRequest(client.inputStream)
                val callerDistro = req.distroId.ifBlank { containerManager.defaultDistroId() }
                val exitCode = runBlocking(Dispatchers.IO) {
                    containerManager.executeCli(
                        callerDistroId = callerDistro,
                        guestCwd = req.cwd.ifBlank { "/" },
                        args = req.args,
                        onStdout = { chunk ->
                            synchronized(writeLock) {
                                runCatching { OciBridgeProtocol.writeStdout(out, chunk) }
                            }
                        },
                        onStderr = { chunk ->
                            synchronized(writeLock) {
                                runCatching { OciBridgeProtocol.writeStderr(out, chunk) }
                            }
                        },
                    )
                }
                synchronized(writeLock) {
                    OciBridgeProtocol.writeExit(out, exitCode)
                }
            } catch (t: Throwable) {
                synchronized(writeLock) {
                    runCatching {
                        OciBridgeProtocol.writeStderr(out, "docker: ${t.message ?: t.javaClass.simpleName}\n")
                        OciBridgeProtocol.writeExit(out, 1)
                    }
                }
            }
        }
    }
}
