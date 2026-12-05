package sh.haven.core.usb

import android.hardware.usb.UsbConstants
import android.util.Log
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLong
import com.sun.jna.Pointer
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Per-`usbfs`-fd asynchronous bulk/interrupt IN URB dispatcher (#854).
 *
 * Submitting standing interrupt-IN and bulk-IN URBs directly via
 * `USBDEVFS_SUBMITURB` on [android.hardware.usb.UsbDeviceConnection.getFileDescriptor]
 * and reaping completions via `poll(POLLOUT)` + `USBDEVFS_REAPURBNDELAY` (matching
 * `libusb`'s `linux_usbfs` backend and Linux `drivers/usb/core/devio.c`) solves both
 * limits of synchronous `bulkTransfer` slice polling:
 *
 * 1. **Zero slice-gap short-packet race:** Each URB stays continuously queued in
 *    the USB host controller (`ps->async_pending`) with no `250 ms` timeout/yield
 *    gap, so a device short packet (such as `libiio`'s 6-byte `PRINT` length line)
 *    terminates the active URB immediately instead of coalescing into a stream
 *    buffer while no URB is pending.
 * 2. **Zero connection-monitor / `udev->dev.mutex` hold & clean teardown:** Waiting
 *    happens in `usbdev_poll` (`POLLOUT` on `ps->wait`, which takes neither
 *    `synchronized(connection)` nor `usb_lock_device`), `USB/IP` `CMD_UNLINK`
 *    discards an idle standing IN URB immediately via `USBDEVFS_DISCARDURB`, and
 *    when `inflight` is empty the reaper parks on a JVM condition rather than
 *    holding a blocking `fget(fd)` inside `USBDEVFS_REAPURB` across `closeDevice`.
 */
internal class UsbfsUrbDispatcher(
    private val fd: Int,
    private val pointerSize: Int = Native.POINTER_SIZE,
    private val ioctlFn: UsbfsIoctl = DefaultUsbfsSys,
    private val pollFn: UsbfsPoll = DefaultUsbfsSys,
    private val errnoFn: () -> Int = { Native.getLastError() },
) : AutoCloseable {

    internal fun interface UsbfsIoctl {
        fun ioctl(fd: Int, request: Long, arg: Pointer?): Int
    }

    /**
     * Wait up to [timeoutMs] for `usbfs` [fd] to signal `POLLOUT` (completed URB
     * in `ps->async_completed`) or `POLLHUP`/`POLLERR`/`POLLNVAL` (disconnect).
     * Returns positive revents bitmask, `0` on timeout, or `-1` on `errno`.
     */
    internal fun interface UsbfsPoll {
        fun poll(fd: Int, timeoutMs: Int): Int
    }

    private interface LibC : Library {
        fun ioctl(fd: Int, request: NativeLong, arg: Pointer?): Int
        fun poll(fds: Pointer, nfds: NativeLong, timeout: Int): Int
    }

    private object DefaultUsbfsSys : UsbfsIoctl, UsbfsPoll {
        private val libc: LibC by lazy { Native.load("c", LibC::class.java) }

        override fun ioctl(fd: Int, request: Long, arg: Pointer?): Int =
            libc.ioctl(fd, NativeLong(request), arg)

        override fun poll(fd: Int, timeoutMs: Int): Int {
            val pfd = Memory(8L) // struct pollfd: int fd (0), short events (4), short revents (6)
            pfd.setInt(0L, fd)
            pfd.setShort(4L, POLLOUT.toShort())
            pfd.setShort(6L, 0)
            val rc = libc.poll(pfd, NativeLong(1L), timeoutMs)
            if (rc <= 0) return rc
            return pfd.getShort(6L).toInt() and 0xFFFF
        }
    }

    internal class UnsupportedException(val errno: Int) :
        IOException("USBDEVFS_SUBMITURB unsupported (errno=$errno)")

    private sealed interface UrbOutcome {
        class Completed(val data: ByteArray) : UrbOutcome
        data object Cancelled : UrbOutcome
        class Failed(val kernelStatus: Int) : UrbOutcome
    }

    private class PendingUrb(
        val urbMem: Memory,
        val dataBuf: Memory?,
        val requestedLength: Int,
    ) {
        val discarded = AtomicBoolean(false)
        val future = CompletableFuture<UrbOutcome>()
    }

    private val is64Bit = pointerSize >= 8
    internal val urbBaseSize: Long = if (is64Bit) 56L else 44L
    internal val submitUrbIoctl: Long = if (is64Bit) 0x8038550aL else 0x802c550aL
    internal val reapUrbNDelayIoctl: Long = if (is64Bit) 0x4008550dL else 0x4004550dL
    internal val discardUrbIoctl: Long = 0x0000550bL

    internal val offBuffer: Long = if (is64Bit) 16L else 12L
    internal val offBufferLength: Long = if (is64Bit) 24L else 16L
    internal val offActualLength: Long = if (is64Bit) 28L else 20L

    private val closed = AtomicBoolean(false)
    private val reaperStarted = AtomicBoolean(false)
    private val reapWakeLock = Object()
    private val inflight = ConcurrentHashMap<Long, PendingUrb>()
    @Volatile private var reapThread: Thread? = null

    internal fun isReaperAliveForTest(): Boolean = reapThread?.isAlive == true

    private fun wakeReaper() {
        synchronized(reapWakeLock) {
            reapWakeLock.notifyAll()
        }
    }

    private fun drainCompletedNonBlocking(reapedSlot: Memory): Boolean {
        while (true) {
            reapedSlot.clear()
            val rc = ioctlFn.ioctl(fd, reapUrbNDelayIoctl, reapedSlot)
            if (rc < 0) {
                val errno = errnoFn()
                if (errno == EAGAIN || errno == EINTR) return true
                if (errno == ENODEV || errno == EBADF || errno == ESHUTDOWN) return false
                Log.w(TAG, "USBDEVFS_REAPURBNDELAY(fd=$fd) failed: errno=$errno")
                return false
            }
            val reapedPtr = reapedSlot.getPointer(0) ?: continue
            completeReapedUrb(Pointer.nativeValue(reapedPtr))
        }
    }

    private fun ensureReaperStarted() {
        if (!reaperStarted.compareAndSet(false, true)) return
        reapThread = thread(name = "usbfs-urb-reap-fd$fd", isDaemon = true) {
            val reapedSlot = Memory(pointerSize.toLong())
            while (!closed.get() && !Thread.currentThread().isInterrupted) {
                if (inflight.isEmpty()) {
                    synchronized(reapWakeLock) {
                        if (!closed.get() && inflight.isEmpty()) {
                            try {
                                reapWakeLock.wait(IDLE_PARK_MS)
                            } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                            }
                        }
                    }
                    continue
                }
                if (!drainCompletedNonBlocking(reapedSlot)) break
                if (inflight.isEmpty() || closed.get()) continue

                val pollRes = pollFn.poll(fd, REAP_POLL_MS)
                if (pollRes < 0) {
                    val errno = errnoFn()
                    if (closed.get()) break
                    if (errno == EINTR || errno == EAGAIN) continue
                    Log.w(TAG, "poll(fd=$fd) failed: errno=$errno")
                    break
                }
                if ((pollRes and (POLLHUP or POLLERR or POLLNVAL)) != 0) {
                    drainCompletedNonBlocking(reapedSlot)
                    break
                }
            }
            drainCompletedNonBlocking(reapedSlot)
            for ((key, pending) in inflight) {
                if (inflight.remove(key, pending)) {
                    pending.future.complete(UrbOutcome.Cancelled)
                }
            }
        }
    }

    private fun completeReapedUrb(urbAddress: Long) {
        val pending = inflight.remove(urbAddress) ?: return
        val status = pending.urbMem.getInt(OFF_STATUS)
        val actualLen = pending.urbMem.getInt(offActualLength).coerceIn(0, pending.requestedLength)
        val outcome = when {
            pending.discarded.get() || status == -ENOENT || status == -ECONNRESET || status == -ESHUTDOWN ->
                UrbOutcome.Cancelled
            status == 0 -> {
                val bytes = if (actualLen > 0 && pending.dataBuf != null) {
                    pending.dataBuf.getByteArray(0, actualLen)
                } else {
                    ByteArray(0)
                }
                UrbOutcome.Completed(bytes)
            }
            else -> UrbOutcome.Failed(status)
        }
        pending.future.complete(outcome)
    }

    /**
     * Submit a continuous IN URB on [endpointAddress] (`endpointType` =
     * [UsbConstants.USB_ENDPOINT_XFER_BULK] or [UsbConstants.USB_ENDPOINT_XFER_INT])
     * and wait until the kernel HCD completes it or [onCancelReady]'s cancel
     * callback (or [close] / thread interrupt) discards it.
     *
     * Returns the received payload (which may be empty on a zero-length packet),
     * or `null` if cancelled via `UNLINK` / teardown. Throws [UnsupportedException]
     * if the kernel rejects `USBDEVFS_SUBMITURB` (e.g. buffer above `usbfs` memory
     * cap), allowing the caller to fall back to chunked `bulkTransfer`.
     */
    fun submitIn(
        endpointAddress: Int,
        endpointType: Int,
        length: Int,
        onCancelReady: ((() -> Unit) -> Unit)? = null,
    ): ByteArray? {
        if (fd < 0) throw UnsupportedException(EBADF)
        if (closed.get()) return null
        val safeLen = length.coerceAtLeast(0)
        val urbType: Byte = when (endpointType) {
            UsbConstants.USB_ENDPOINT_XFER_INT -> USBDEVFS_URB_TYPE_INTERRUPT
            UsbConstants.USB_ENDPOINT_XFER_BULK -> USBDEVFS_URB_TYPE_BULK
            else -> throw UnsupportedException(EINVAL)
        }

        ensureReaperStarted()

        val urbMem = Memory(urbBaseSize)
        val dataBuf = if (safeLen > 0) Memory(safeLen.toLong()) else null
        urbMem.clear()
        urbMem.setByte(OFF_TYPE, urbType)
        urbMem.setByte(OFF_ENDPOINT, (endpointAddress or 0x80).toByte())
        urbMem.setInt(OFF_STATUS, 0)
        urbMem.setInt(OFF_FLAGS, 0)
        if (dataBuf != null) {
            urbMem.setPointer(offBuffer, dataBuf)
        }
        urbMem.setInt(offBufferLength, safeLen)
        urbMem.setInt(offActualLength, 0)

        val urbKey = Pointer.nativeValue(urbMem)
        val pending = PendingUrb(urbMem, dataBuf, safeLen)
        inflight[urbKey] = pending

        val cancelFn: () -> Unit = {
            if (pending.discarded.compareAndSet(false, true)) {
                ioctlFn.ioctl(fd, discardUrbIoctl, urbMem)
                wakeReaper()
            }
        }

        val rc = ioctlFn.ioctl(fd, submitUrbIoctl, urbMem)
        if (rc < 0) {
            val errno = errnoFn()
            inflight.remove(urbKey)
            if (errno == EINVAL || errno == ENOTTY || errno == ENOMEM || errno == EOPNOTSUPP) {
                throw UnsupportedException(errno)
            }
            throw IOException("USBDEVFS_SUBMITURB(ep=0x${(endpointAddress or 0x80).toString(16)}, len=$safeLen) failed: errno=$errno")
        }
        wakeReaper()

        onCancelReady?.invoke(cancelFn)
        if (closed.get()) {
            cancelFn()
        }

        val outcome = try {
            pending.future.get()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            cancelFn()
            runCatching { pending.future.get(100, TimeUnit.MILLISECONDS) }
            return null
        } catch (e: ExecutionException) {
            throw (e.cause as? Exception) ?: IOException("URB execution failed", e)
        }

        return when (outcome) {
            is UrbOutcome.Completed -> outcome.data
            UrbOutcome.Cancelled -> null
            is UrbOutcome.Failed -> throw IOException("usbfs IN URB failed (status=${outcome.kernelStatus})")
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        for (pending in inflight.values) {
            if (pending.discarded.compareAndSet(false, true)) {
                ioctlFn.ioctl(fd, discardUrbIoctl, pending.urbMem)
            }
        }
        wakeReaper()
        reapThread?.interrupt()
        runCatching { reapThread?.join(500) }
        for ((key, pending) in inflight) {
            if (inflight.remove(key, pending)) {
                pending.future.complete(UrbOutcome.Cancelled)
            }
        }
    }

    companion object {
        private const val TAG = "UsbfsUrbDispatcher"

        const val USBDEVFS_URB_TYPE_INTERRUPT: Byte = 1
        const val USBDEVFS_URB_TYPE_BULK: Byte = 3

        private const val OFF_TYPE = 0L
        private const val OFF_ENDPOINT = 1L
        private const val OFF_STATUS = 4L
        private const val OFF_FLAGS = 8L

        internal const val POLLOUT = 0x0004
        internal const val POLLERR = 0x0008
        internal const val POLLHUP = 0x0010
        internal const val POLLNVAL = 0x0020

        private const val REAP_POLL_MS = 100
        private const val IDLE_PARK_MS = 200L

        private const val ENOENT = 2
        private const val EINTR = 4
        private const val EBADF = 9
        private const val EAGAIN = 11
        private const val ENOMEM = 12
        private const val ENODEV = 19
        private const val EINVAL = 22
        private const val ENOTTY = 25
        private const val EOPNOTSUPP = 95
        private const val ECONNRESET = 104
        private const val ESHUTDOWN = 108
    }
}
