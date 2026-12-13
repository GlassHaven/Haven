package sh.haven.feature.sftp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Characterisation of the batch-download plan (#962): a selection becomes one
 * document per file in listing order, directories are skipped and counted, and
 * the MIME resolver is asked once per file that will actually be written.
 */
class BatchDownloadPlanTest {

    private fun file(path: String, size: Long = 1) =
        SftpEntry(path.substringAfterLast('/'), path, false, size, 0, "")

    private fun dir(path: String) =
        SftpEntry(path.substringAfterLast('/'), path, true, 0, 0, "")

    private val mimeOf: (SftpEntry) -> String = { "application/octet-stream" }

    @Test fun keepsFilesInListingOrderAndSkipsDirectories() {
        val plan = planBatchDownload(
            listOf(file("/d/b.txt"), dir("/d/sub"), file("/d/a.txt")),
            mimeOf,
        )
        assertEquals(listOf("/d/b.txt", "/d/a.txt"), plan.targets.map { it.entry.path })
        assertEquals(1, plan.skippedDirectories)
        assertTrue(!plan.isEmpty)
    }

    @Test fun allDirectoriesPlanIsEmptyAndCountsSkips() {
        val plan = planBatchDownload(listOf(dir("/d/one"), dir("/d/two")), mimeOf)
        assertTrue(plan.isEmpty)
        assertEquals(2, plan.skippedDirectories)
        assertEquals(0L, plan.totalBytes)
    }

    @Test fun emptySelectionYieldsEmptyPlan() {
        val plan = planBatchDownload(emptyList(), mimeOf)
        assertTrue(plan.isEmpty)
        assertEquals(0, plan.skippedDirectories)
    }

    @Test fun totalBytesSumsFileSizesOnly() {
        val plan = planBatchDownload(
            listOf(file("/d/a.txt", 300), dir("/d/sub"), file("/d/b.txt", 120)),
            mimeOf,
        )
        assertEquals(420L, plan.totalBytes)
    }

    @Test fun mimeResolverIsAskedOncePerFile() {
        val asked = mutableListOf<String>()
        val plan = planBatchDownload(
            listOf(file("/d/a.txt", 300), dir("/d/sub"), file("/d/b.txt", 120)),
            { entry -> asked.add(entry.name); "text/plain" },
        )
        assertEquals(listOf("a.txt", "b.txt"), asked)
        assertEquals(listOf("text/plain", "text/plain"), plan.targets.map { it.mimeType })
    }
}