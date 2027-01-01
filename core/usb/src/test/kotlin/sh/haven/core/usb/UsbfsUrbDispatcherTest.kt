package sh.haven.core.usb

import android.hardware.usb.UsbConstants
import com.sun.jna.Native
import com.sun.jna.Pointer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class UsbfsUrbDispatcherTest {

    /**
     * In-memory kernel `usbfs` simulator (`USBDEVFS_SUBMITURB`, `poll(POLLOUT)`,
     * `USBDEVFS_REAPURBNDELAY`, `USBDEVFS_DISCARDURB`) operating on the real JNA
     * `Memory` `struct usbdevfs_urb` buffers allocated by [UsbfsUrbDispatcher].
     */
    private class FakeKernelUsbfs(
        private val pointerSize: Int = Native.POINTER_SIZE,
        private val postSubmitDelayMs: Long = 0L,
    ) {
        private val is64 = pointerSize >= 8
        val submitReq = if (is64) 0x8038550aL else 0x802c550aL
        val reapNDelayReq = if (is64) 0x4008550dL else 0x4004550dL
        val discardReq = 0x0000550bL
        private val offBuffer = if (is64) 16L else 12L
        private val offBufferLen = if (is64) 24L else 16L
        private val offActualLen = if (is64) 28L else 20L

        val submittedByEp = ConcurrentHashMap<Int, Pointer>()
        val completedQueue = LinkedBlockingQueue<Pointer>()
        private val pollLock = Object()
        val submitCount = AtomicInteger(0)
        val discardCount = AtomicInteger(0)
        @Volatile var lastErrno: Int = 0
        @Volatile var disconnected: Boolean = false
        val epSubmittedLatches = ConcurrentHashMap<Int, CountDownLatch>()

        private fun signalPoll() {
            synchronized(pollLock) {
                pollLock.notifyAll()
            }
        }

        fun awaitSubmitted(ep: Int): Pointer {
            val latch = epSubmittedLatches.getOrPut(ep) { CountDownLatch(1) }
            assertTrue("URB on ep 0x${ep.toString(16)} not submitted in time", latch.await(1, TimeUnit.SECONDS))
            return submittedByEp[ep]!!
        }

        fun completeDevicePacket(ep: Int, payload: ByteArray, status: Int = 0) {
            val urbPtr = submittedByEp.remove(ep) ?: error("No pending URB on ep 0x${ep.toString(16)}")
            val reqLen = urbPtr.getInt(offBufferLen)
            val copyLen = minOf(payload.size, reqLen)
            if (copyLen > 0) {
                val bufPtr = urbPtr.getPointer(offBuffer)!!
                bufPtr.write(0, payload, 0, copyLen)
            }
            urbPtr.setInt(4L, status) // OFF_STATUS
            urbPtr.setInt(offActualLen, copyLen)
            completedQueue.put(urbPtr)
            signalPoll()
        }

        val poll = UsbfsUrbDispatcher.UsbfsPoll { _, timeoutMs ->
            synchronized(pollLock) {
                if (completedQueue.isEmpty() && !disconnected && timeoutMs > 0) {
                    try {
                        pollLock.wait(timeoutMs.toLong())
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        lastErrno = 4 // EINTR
                        return@UsbfsPoll -1
                    }
                }
                var revents = 0
                if (completedQueue.isNotEmpty()) revents = revents or UsbfsUrbDispatcher.POLLOUT
                if (disconnected) revents = revents or UsbfsUrbDispatcher.POLLHUP
                revents
            }
        }

        val ioctl = UsbfsUrbDispatcher.UsbfsIoctl { _, request, arg ->
            when (request) {
                submitReq -> {
                    val urb = arg!!
                    val ep = urb.getByte(1L).toInt() and 0xFF
                    submitCount.incrementAndGet()
                    submittedByEp[ep] = urb
                    epSubmittedLatches.getOrPut(ep) { CountDownLatch(1) }.countDown()
                    if (ep == 0x81 && postSubmitDelayMs > 0L) {
                        Thread.sleep(postSubmitDelayMs)
                    }
                    0
                }
                discardReq -> {
                    val urb = arg!!
                    discardCount.incrementAndGet()
                    val ep = urb.getByte(1L).toInt() and 0xFF
                    if (submittedByEp.remove(ep, urb)) {
                        urb.setInt(4L, -2 /* -ENOENT */)
                        urb.setInt(offActualLen, 0)
                        completedQueue.put(urb)
                        signalPoll()
                    }
                    0
                }
                reapNDelayReq -> {
                    val done = completedQueue.poll()
                    if (done == null) {
                        lastErrno = if (disconnected) 19 /* ENODEV */ else 11 /* EAGAIN */
                        -1
                    } else {
                        arg!!.setPointer(0, done)
                        0
                    }
                }
                else -> {
                    lastErrno = 22
                    -1
                }
            }
        }
    }

    @Test
    fun `delivers 6-byte short packet in a single continuous URB and multiplexes standing interrupt IN (#854)`() {
        val kernel = FakeKernelUsbfs(postSubmitDelayMs = 25L)
        val dispatcher = UsbfsUrbDispatcher(
            fd = 42,
            ioctlFn = kernel.ioctl,
            pollFn = kernel.poll,
            errnoFn = { kernel.lastErrno },
        )

        try {
            // Standing interrupt-IN on 0x81 stays continuously pending while bulk-IN on 0x82
            // completes a 6-byte short packet ("5120\r\n" libiio PRINT length line) inside a 1024-byte URB.
            val cancelStanding = CompletableFuture<() -> Unit>()
            var standingResult: ByteArray? = byteArrayOf(1)
            val standingThread = Thread {
                standingResult = dispatcher.submitIn(
                    endpointAddress = 0x81,
                    endpointType = UsbConstants.USB_ENDPOINT_XFER_INT,
                    length = 64,
                    onCancelReady = { cancelStanding.complete(it) },
                )
            }.apply { start() }

            val standingUrb = kernel.awaitSubmitted(0x81)
            assertEquals(UsbfsUrbDispatcher.USBDEVFS_URB_TYPE_INTERRUPT, standingUrb.getByte(0L))

            var shortPacketResult: ByteArray? = null
            val bulkThread = Thread {
                shortPacketResult = dispatcher.submitIn(
                    endpointAddress = 0x82,
                    endpointType = UsbConstants.USB_ENDPOINT_XFER_BULK,
                    length = 1024,
                )
            }.apply { start() }

            val bulkUrb = kernel.awaitSubmitted(0x82)
            assertEquals(UsbfsUrbDispatcher.USBDEVFS_URB_TYPE_BULK, bulkUrb.getByte(0L))

            val printHeader = "5120\r\n".toByteArray()
            kernel.completeDevicePacket(0x82, printHeader)
            bulkThread.join(1000)

            assertArrayEquals(printHeader, shortPacketResult)
            assertEquals("no slice re-polling should happen", 2, kernel.submitCount.get())

            // Now UNLINK the standing interrupt-IN URB -> DISCARDURB cancels it cleanly and returns null.
            cancelStanding.get(1, TimeUnit.SECONDS).invoke()
            standingThread.join(1000)
            assertNull(standingResult)
            assertEquals(1, kernel.discardCount.get())
        } finally {
            dispatcher.close()
        }
        // Verify reaper exits cleanly on close() even when inflight is empty and device is still plugged in!
        assertFalse("reaper thread must exit on close() without waiting for USB unplug", dispatcher.isReaperAliveForTest())
    }

    @Test
    fun `completes zero-length packet with empty ByteArray and exits reaper cleanly while idle (#854)`() {
        val kernel = FakeKernelUsbfs()
        val dispatcher = UsbfsUrbDispatcher(
            fd = 43,
            ioctlFn = kernel.ioctl,
            pollFn = kernel.poll,
            errnoFn = { kernel.lastErrno },
        )
        try {
            var zlpResult: ByteArray? = null
            val t = Thread {
                zlpResult = dispatcher.submitIn(
                    endpointAddress = 0x82,
                    endpointType = UsbConstants.USB_ENDPOINT_XFER_BULK,
                    length = 512,
                )
            }.apply { start() }

            kernel.awaitSubmitted(0x82)
            kernel.completeDevicePacket(0x82, ByteArray(0), status = 0)
            t.join(1000)

            assertArrayEquals(ByteArray(0), zlpResult)
        } finally {
            // Note: kernel.disconnected remains FALSE — device is still plugged in when export stops!
            dispatcher.close()
        }
        assertFalse("reaper thread must exit promptly on close() while device stays connected", dispatcher.isReaperAliveForTest())
    }
}
