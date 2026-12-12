package sh.haven.feature.sftp

import android.content.Context
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import sh.haven.core.data.agent.AgentUiCommandBus
import sh.haven.core.data.db.PasteQueueDao
import sh.haven.core.data.db.entities.ConnectionProfile
import sh.haven.core.data.db.entities.PasteQueueEntry
import sh.haven.core.data.preferences.UserPreferencesRepository
import sh.haven.core.data.repository.ConnectionRepository
import sh.haven.core.local.LocalSessionManager
import sh.haven.core.ssh.SshSessionManager
import sh.haven.feature.sftp.transport.RemoteFileTransport
import sh.haven.feature.sftp.transport.TransportSelector
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regression tests for GH#903 (permanently failed paste rows must not loop
 * infinitely or overshoot the file counter) and GH#904 (queued SSH copies
 * must resolve through [TransportSelector] so SCP-only profiles succeed).
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PasteQueueReliabilityAndScpTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dispatcher = UnconfinedTestDispatcher()

    private class InMemoryPasteQueueDao : PasteQueueDao {
        private val rows = MutableStateFlow<List<PasteQueueEntry>>(emptyList())
        private var nextId = 1L

        override fun observeAll(): Flow<List<PasteQueueEntry>> = rows
        override suspend fun getAll(): List<PasteQueueEntry> = rows.value.sortedBy { it.indexInBatch }
        override suspend fun getByStatus(status: String): List<PasteQueueEntry> =
            rows.value.filter { it.status == status }.sortedBy { it.indexInBatch }
        override suspend fun countByStatus(status: String): Int =
            rows.value.count { it.status == status }
        override fun observeCountByStatus(status: String): Flow<Int> =
            rows.map { list -> list.count { it.status == status } }
        override fun observePendingBytes(status: String): Flow<Long> =
            rows.map { list -> list.filter { it.status == status }.sumOf { it.sourceSize - it.bytesTransferred } }

        override suspend fun insertAll(entries: List<PasteQueueEntry>): List<Long> {
            val assigned = entries.map { e ->
                val id = if (e.id > 0) e.id else nextId++
                e.copy(id = id)
            }
            rows.value = rows.value + assigned
            return assigned.map { it.id }
        }

        override suspend fun upsert(entry: PasteQueueEntry) {
            val id = if (entry.id > 0) entry.id else nextId++
            val next = entry.copy(id = id)
            rows.value = rows.value.filterNot { it.id == id } + next
        }

        override suspend fun updateBytesTransferred(id: Long, bytes: Long, now: Long) {
            rows.value = rows.value.map { if (it.id == id) it.copy(bytesTransferred = bytes, updatedAt = now) else it }
        }

        override suspend fun updateStatus(id: Long, status: String, bytes: Long, error: String?, now: Long) {
            rows.value = rows.value.map {
                if (it.id == id) it.copy(status = status, bytesTransferred = bytes, lastError = error, updatedAt = now) else it
            }
        }

        override suspend fun clear() { rows.value = emptyList() }
        override suspend fun clearByStatus(status: String) {
            rows.value = rows.value.filterNot { it.status == status }
        }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun buildVm(
        dao: PasteQueueDao,
        repo: ConnectionRepository,
        selector: TransportSelector,
        sshManager: SshSessionManager,
    ): SftpViewModel {
        val cacheDir = tmp.newFolder("cache")
        val app = mockk<Context>(relaxed = true) {
            every { this@mockk.cacheDir } returns cacheDir
        }
        val bus = mockk<AgentUiCommandBus>(relaxed = true) {
            every { commands } returns MutableSharedFlow()
        }
        val prefs = mockk<UserPreferencesRepository>(relaxed = true) {
            every { sftpSortMode } returns flowOf("NAME_ASC")
            every { rootFilesEnabled } returns flowOf(false)
        }
        return SftpViewModel(
            sessionManager = sshManager,
            moshSessionManager = mockk(relaxed = true) {
                every { sessions } returns MutableStateFlow(emptyMap())
                every { getSshClientForProfile(any()) } returns null
            },
            etSessionManager = mockk(relaxed = true) {
                every { sessions } returns MutableStateFlow(emptyMap())
                every { getSshClientForProfile(any()) } returns null
            },
            smbSessionManager = mockk(relaxed = true) {
                every { sessions } returns MutableStateFlow(emptyMap())
                every { isProfileConnected(any()) } returns false
            },
            rcloneSessionManager = mockk(relaxed = true) {
                every { sessions } returns MutableStateFlow(emptyMap())
                every { isProfileConnected(any()) } returns false
            },
            reticulumSessionManager = mockk(relaxed = true) {
                every { sessions } returns MutableStateFlow(emptyMap())
                every { isProfileConnected(any()) } returns false
            },
            rcloneClient = mockk(relaxed = true),
            repository = repo,
            connectionLogRepository = mockk(relaxed = true),
            syncProfileRepository = mockk(relaxed = true),
            ageIdentityRepository = mockk(relaxed = true),
            preferencesRepository = prefs,
            transportSelector = selector,
            ffmpegExecutor = mockk(relaxed = true),
            hlsStreamServer = mockk(relaxed = true),
            sftpStreamServer = mockk(relaxed = true),
            pasteQueueDao = dao,
            agentUiCommandBus = bus,
            attachCoordinator = mockk(relaxed = true),
            chatAttachBroker = mockk(relaxed = true),
            servedFileTracker = mockk(relaxed = true),
            rootFsClient = mockk(relaxed = true),
            localSessionManager = mockk(relaxed = true),
            appContext = app,
        )
    }

    private fun awaitIdle(vm: SftpViewModel) {
        val deadline = System.currentTimeMillis() + 5_000
        while (vm.loading.value) {
            if (System.currentTimeMillis() > deadline) {
                throw AssertionError("paste/resume did not finish within 5s (possible infinite retry loop)")
            }
            Thread.sleep(10)
        }
    }

    @Test
    fun `GH903 failed paste row terminates cleanly without infinite retry or progress overshoot`() = runBlocking {
        val dao = InMemoryPasteQueueDao()
        val destDir = tmp.newFolder("dest")
        val srcGood1 = File(tmp.root, "good1.txt").apply { writeText("alpha") }
        val srcMissing = File(tmp.root, "missing.txt") // does not exist -> permanent FileNotFoundException
        val srcGood2 = File(tmp.root, "good2.txt").apply { writeText("omega") }

        dao.insertAll(
            listOf(
                PasteQueueEntry(
                    indexInBatch = 0,
                    sourceBackendType = "LOCAL",
                    sourceProfileId = "local",
                    sourcePath = srcGood1.absolutePath,
                    sourceName = srcGood1.name,
                    sourceSize = srcGood1.length(),
                    destBackendType = "LOCAL",
                    destProfileId = "local",
                    destPath = File(destDir, "good1.txt").absolutePath,
                ),
                PasteQueueEntry(
                    indexInBatch = 1,
                    sourceBackendType = "LOCAL",
                    sourceProfileId = "local",
                    sourcePath = srcMissing.absolutePath,
                    sourceName = srcMissing.name,
                    sourceSize = 10,
                    destBackendType = "LOCAL",
                    destProfileId = "local",
                    destPath = File(destDir, "missing.txt").absolutePath,
                ),
                PasteQueueEntry(
                    indexInBatch = 2,
                    sourceBackendType = "LOCAL",
                    sourceProfileId = "local",
                    sourcePath = srcGood2.absolutePath,
                    sourceName = srcGood2.name,
                    sourceSize = srcGood2.length(),
                    destBackendType = "LOCAL",
                    destProfileId = "local",
                    destPath = File(destDir, "good2.txt").absolutePath,
                ),
            ),
        )

        val vm = buildVm(
            dao = dao,
            repo = mockk(relaxed = true),
            selector = mockk(relaxed = true),
            sshManager = mockk(relaxed = true) { every { sessions } returns MutableStateFlow(emptyMap()) },
        )

        val observedLabels = CopyOnWriteArrayList<String>()
        vm.resumePasteQueue()
        awaitIdle(vm)

        // Two good files completed; the single failing row stayed PENDING with lastError
        // for explicit Resume instead of spinning forever.
        assertEquals(2, dao.countByStatus(PasteQueueEntry.STATUS_DONE))
        assertEquals(1, dao.countByStatus(PasteQueueEntry.STATUS_PENDING))
        val remaining = dao.getByStatus(PasteQueueEntry.STATUS_PENDING).single()
        assertEquals("missing.txt", remaining.sourceName)
        assertFalse(remaining.lastError.isNullOrBlank())
        assertEquals("alpha", File(destDir, "good1.txt").readText())
        assertEquals("omega", File(destDir, "good2.txt").readText())
        assertEquals("Resumed 2 — 1 still pending", vm.message.value)
        assertTrue(observedLabels.none { it.contains("4 of 3") })
    }

    @Test
    fun `GH904 queued SSH paste resolves SCP profile through TransportSelector without opening SFTP`() = runBlocking {
        val dao = InMemoryPasteQueueDao()
        val destDir = tmp.newFolder("scp-dest")
        val scpProfile = ConnectionProfile(
            id = "scp-prof",
            label = "Legacy OpenWrt",
            host = "192.168.1.1",
            username = "root",
            fileTransport = ConnectionProfile.FileTransport.SCP.name,
        )
        val downloadCount = AtomicInteger(0)
        val fakeScp = object : RemoteFileTransport {
            override val label = "SCP"
            override suspend fun list(path: String): List<SftpEntry> = emptyList()
            override suspend fun delete(path: String, isDirectory: Boolean) {}
            override suspend fun mkdir(path: String) {}
            override suspend fun rename(from: String, to: String) {}
            override suspend fun stat(path: String): SftpEntry = throw FileNotFoundException(path)
            override suspend fun openInputStream(path: String, offset: Long): InputStream =
                "scp-payload".byteInputStream()
            override suspend fun upload(
                input: InputStream,
                sizeHint: Long,
                destPath: String,
                onBytes: (Long, Long) -> Unit,
            ) {}
            override suspend fun download(
                srcPath: String,
                output: OutputStream,
                sizeHint: Long,
                onBytes: (Long, Long) -> Unit,
            ) {
                downloadCount.incrementAndGet()
                val bytes = "scp-payload".toByteArray()
                output.write(bytes)
                onBytes(bytes.size.toLong(), bytes.size.toLong())
            }
            override suspend fun chmod(path: String, mode: Int) {}
            override suspend fun chown(path: String, owner: String) {}
        }

        val repo = mockk<ConnectionRepository>(relaxed = true)
        coEvery { repo.getById("scp-prof") } returns scpProfile
        val selector = mockk<TransportSelector>(relaxed = true)
        every { selector.resolve(scpProfile) } returns TransportSelector.Resolution(fakeScp)
        val sshManager = mockk<SshSessionManager>(relaxed = true) {
            every { sessions } returns MutableStateFlow(emptyMap())
            every { openSftpSession(any()) } returns null
        }

        dao.insertAll(
            listOf(
                PasteQueueEntry(
                    indexInBatch = 0,
                    sourceBackendType = "SFTP",
                    sourceProfileId = "scp-prof",
                    sourcePath = "/etc/config/network",
                    sourceName = "network",
                    sourceSize = 11L,
                    destBackendType = "LOCAL",
                    destProfileId = "local",
                    destPath = File(destDir, "network").absolutePath,
                ),
            ),
        )

        val vm = buildVm(dao = dao, repo = repo, selector = selector, sshManager = sshManager)
        vm.resumePasteQueue()
        awaitIdle(vm)

        assertEquals(1, downloadCount.get())
        assertEquals("scp-payload", File(destDir, "network").readText())
        assertEquals(0, dao.countByStatus(PasteQueueEntry.STATUS_PENDING))
        verify(exactly = 0) { sshManager.openSftpSession("scp-prof") }
    }
}
