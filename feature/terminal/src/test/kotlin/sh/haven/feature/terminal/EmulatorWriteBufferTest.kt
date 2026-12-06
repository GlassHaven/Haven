package sh.haven.feature.terminal

import io.mockk.every
import io.mockk.mockk
import org.connectbot.terminal.TerminalEmulator
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class EmulatorWriteBufferTest {

    @Test
    fun `burst output drains in frame-budgeted slices with high-water backpressure and exact byte fidelity (#928)`() {
        val delivered = ByteArrayOutputStream()
        val sliceSizes = ConcurrentLinkedQueue<Int>()
        val emulator = mockk<TerminalEmulator>(relaxed = true)
        val fakeClockNs = AtomicLong(0L)
        every { emulator.writeInput(any(), any(), any()) } answers {
            val bytes = firstArg<ByteArray>()
            val off = secondArg<Int>()
            val len = thirdArg<Int>()
            sliceSizes.add(len)
            synchronized(delivered) {
                delivered.write(bytes, off, len)
            }
            // Simulate 3.5 ms of libvterm + scrollback work per 16 KiB slice.
            fakeClockNs.addAndGet(3_500_000L)
        }

        val immediateQueue = ConcurrentLinkedQueue<Runnable>()
        val nextFrameQueue = ConcurrentLinkedQueue<Runnable>()
        val onMain = ThreadLocal.withInitial { false }

        val maxSlice = 16 * 1024
        val maxFrameBytes = 32 * 1024
        val highWater = 64 * 1024
        val lowWater = 32 * 1024

        val wb = EmulatorWriteBuffer(
            emulator = { emulator },
            recorder = null,
            maxBytesPerSlice = maxSlice,
            maxBytesPerFrame = maxFrameBytes,
            maxSliceNanos = 6_000_000L,
            highWaterBytes = highWater,
            lowWaterBytes = lowWater,
            isMainThread = { onMain.get() },
            scheduleImmediate = { immediateQueue.add(it) },
            scheduleNextFrame = { nextFrameQueue.add(it) },
            nanoTime = { fakeClockNs.get() },
        )

        // Generate 256 KiB deterministic payload (4x high-water mark).
        val totalBytes = 256 * 1024
        val expected = ByteArray(totalBytes) { i -> ((i * 31 + 17) and 0xFF).toByte() }
        val maxObservedBuffered = AtomicInteger(0)
        val producerBlockedAtLeastOnce = AtomicBoolean(false)
        val producerDone = CountDownLatch(1)

        val producer = Thread({
            var offset = 0
            val chunk = 8 * 1024
            while (offset < totalBytes) {
                val n = minOf(chunk, totalBytes - offset)
                val t0 = System.nanoTime()
                wb.append(expected, offset, n)
                if (System.nanoTime() - t0 > 5_000_000L) {
                    producerBlockedAtLeastOnce.set(true)
                }
                maxObservedBuffered.accumulateAndGet(wb.bufferedBytesForTest(), ::maxOf)
                offset += n
            }
            producerDone.countDown()
        }, "pty-burst-producer").apply { start() }

        // Wait briefly so the producer hits the high-water backpressure ceiling before any frame drains.
        Thread.sleep(30)
        assertEquals("Producer must block on high-water backpressure while UI has not drained", 1L, producerDone.count)
        assertTrue(
            "Buffered bytes (${wb.bufferedBytesForTest()}) must not exceed high-water ($highWater)",
            wb.bufferedBytesForTest() <= highWater,
        )

        // Drive frame ticks on the "main thread" until producer completes and buffer drains empty.
        onMain.set(true)
        var frames = 0
        while (producerDone.count > 0 || wb.bufferedBytesForTest() > 0 || immediateQueue.isNotEmpty() || nextFrameQueue.isNotEmpty()) {
            var r = immediateQueue.poll() ?: nextFrameQueue.poll()
            if (r == null) {
                Thread.sleep(5)
                r = immediateQueue.poll() ?: nextFrameQueue.poll()
            }
            if (r != null) {
                r.run()
                frames++
            }
            assertTrue("Expected burst to drain in bounded frames, got $frames", frames < 500)
        }
        assertTrue(producerDone.await(2, TimeUnit.SECONDS))
        producer.join(2_000)

        assertTrue("Expected multiple frame-paced slices (> 4 frames), got $frames", frames > 4)
        assertTrue("Every writeInput slice must obey maxBytesPerSlice", sliceSizes.all { it in 1..maxSlice })
        assertTrue("Buffered bytes never exceeded highWater", maxObservedBuffered.get() <= highWater)
        assertArrayEquals(expected, delivered.toByteArray())
        wb.close()
    }

    @Test
    fun `close wakes a blocked background producer immediately (#928)`() {
        val emulator = mockk<TerminalEmulator>(relaxed = true)
        val wb = EmulatorWriteBuffer(
            emulator = { emulator },
            maxBytesPerSlice = 4096,
            maxBytesPerFrame = 8192,
            highWaterBytes = 8192,
            lowWaterBytes = 4096,
            isMainThread = { false },
            scheduleImmediate = { /* never drains */ },
            scheduleNextFrame = { /* never drains */ },
        )

        val unblocked = CountDownLatch(1)
        val t = Thread {
            // Write 3x highWater without any consumer draining -> blocks in append() until close() runs.
            wb.append(ByteArray(24 * 1024), 0, 24 * 1024)
            unblocked.countDown()
        }.apply { start() }

        Thread.sleep(30)
        assertEquals(1L, unblocked.count)
        wb.close()
        assertTrue("close() must unblock waiting producer promptly", unblocked.await(1, TimeUnit.SECONDS))
        t.join(1_000)
    }
}
