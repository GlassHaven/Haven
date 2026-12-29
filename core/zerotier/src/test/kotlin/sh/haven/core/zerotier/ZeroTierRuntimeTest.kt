package sh.haven.core.zerotier

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ZeroTierRuntimeTest {
    @get:Rule val temp = TemporaryFolder()
    private val planet = byteArrayOf(1, 0, -1)
    private val network = 0xfedcba9876543210UL.toLong()
    private val api = mockk<ZeroTierNativeApi>(relaxUnitFun = true) {
        every { nodeId() } returns 0x123abcdefL
        every { online() } returns true
        every { status(network) } returns 1
        every { address(network) } returns "10.12.34.56"
    }
    private var clock = 0L
    private val runtime = ZeroTierRuntime(api, { clock }, { clock += it * 1_000_000L })
    private fun open() = runtime.open(temp.root, network, planet)

    @Test fun waitingForMembershipRollsBackOnDenialAndReusesTheSameIdentity() {
        every { api.status(network) } returnsMany listOf(-4, 0, 2, 1)
        val error = assertThrows(IOException::class.java) { open() }
        assertTrue(error.message!!.contains("0123abcdef"))
        verify(exactly = 1) { api.stop() }
        val node = open()
        assertEquals("10.12.34.56", node.localAddress)
        assertThrows(IOException::class.java) { runtime.open(temp.newFolder(), 12, planet) }
        verify(exactly = 2) { api.start(temp.root.absolutePath, planet) }
        verify(exactly = 2) { api.join(network) }
        node.close()
        node.close()
        verify(exactly = 2) { api.stop() }
    }

    @Test fun failedNodeCloseLeavesStopRetryableForTheNextOpen() {
        var stops = 0
        every { api.stop() } answers {
            if (stops++ == 0) throw IOException("stop failed")
        }
        val first = open()
        assertThrows(IOException::class.java) { first.close() }
        open().use { node -> assertEquals("10.12.34.56", node.localAddress) }
        verify(exactly = 3) { api.stop() }
        verify(exactly = 2) { api.start(temp.root.absolutePath, planet) }
    }

    @Test fun failedStartCleansUpAndAllowsLaterOpen() {
        var starts = 0
        every { api.start(any(), any()) } answers {
            if (starts++ == 0) throw IOException("start failed")
        }
        assertThrows(IOException::class.java) { open() }
        verify(exactly = 1) { api.stop() }
        open().use { node -> assertEquals("10.12.34.56", node.localAddress) }
        verify(exactly = 2) { api.start(temp.root.absolutePath, planet) }
        verify(exactly = 2) { api.stop() }
    }

    @Test fun offlineAndUnassignedNodesHaveBoundedWaitAndDoNotPoisonReconnection() {
        every { api.online() } returns false
        assertThrows(SocketTimeoutException::class.java) { open() }
        verify(exactly = 0) { api.join(any()) }
        every { api.online() } returns true
        every { api.address(network) } returns null
        val error = assertThrows(SocketTimeoutException::class.java) { open() }
        assertTrue(error.message!!.contains("0123abcdef"))
        every { api.address(network) } returns "fd00::1234"
        open().use { assertEquals("fd00::1234", it.localAddress) }
        verify(exactly = 3) { api.stop() }
    }

    @Test fun partialWritesAndReadTimeoutDoNotLoseDataOrTurnIntoEof() {
        every { api.open(false, false) } returns 42
        every { api.connect(42, "10.0.0.1", 22) } returns false
        every { api.poll(42, true, any()) } returns true
        every { api.poll(42, false, any()) } answers { throw SocketTimeoutException() }
        val sent = ByteArrayOutputStream()
        every { api.write(42, any(), any(), any()) } answers {
            val n = minOf(2, arg<Int>(3))
            sent.write(arg<ByteArray>(1), arg(2), n)
            n
        }
        every { api.read(42, any(), any(), any()) } returns -1
        open().use { node ->
            val stream = node.dial("10.0.0.1", 22, 1000)
            stream.timeoutMs = 1000
            stream.outputStream.write("!abcde?".toByteArray(), 1, 5)
            assertArrayEquals("abcde".toByteArray(), sent.toByteArray())
            assertThrows(SocketTimeoutException::class.java) { stream.inputStream.read() }
            every { api.read(42, any(), any(), any()) } answers {
                arg<ByteArray>(1)[arg(2)] = -1
                1
            }
            assertEquals(255, stream.inputStream.read())
            every { api.read(42, any(), any(), any()) } returns 0
            assertEquals(-1, stream.inputStream.read())
            stream.close()
            assertThrows(SocketException::class.java) { stream.inputStream.read() }
        }
        verify(exactly = 1) { api.close(42) }
    }

    @Test fun closingAnAcceptWaitsForPollAndDoesNotCloseTheNextSocketWithTheSameFd() {
        val polling = CountDownLatch(1)
        val closed = CountDownLatch(1)
        every { api.open(true, false) } returns 7
        every { api.accept(7) } returns null
        every { api.poll(7, false, any()) } answers {
            polling.countDown()
            assertFalse(closed.await(10, TimeUnit.MILLISECONDS))
            false
        }
        every { api.close(7) } answers { closed.countDown() }
        val worker = Executors.newSingleThreadExecutor()
        try {
            open().use { node ->
                val listener = node.listen(1234)
                val accepted = worker.submit<Throwable?> { runCatching { listener.accept() }.exceptionOrNull() }
                assertTrue(polling.await(2, TimeUnit.SECONDS))
                listener.close()
                assertTrue(accepted.get(2, TimeUnit.SECONDS) is SocketException)
                val replacement = node.listen(1234)
                listener.close()
                assertThrows(SocketException::class.java) { listener.accept() }
                verify(exactly = 1) { api.close(7) }
                replacement.close()
            }
            verify(exactly = 2) { api.close(7) }
        } finally {
            worker.shutdownNow()
        }
    }
}
