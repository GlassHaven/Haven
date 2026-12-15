package sh.haven.app

import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Device gate for the #959 intake MediaStore fallback: share intake while
 * All-files access is denied must copy through MediaStore.Downloads, not a
 * path write. Runs [ShareIntakeCopier.import] in process with a file Uri from
 * the app sandbox (readable without any storage permission, so the only
 * variable under test is the grant state).
 *
 * Skips rather than passes when the grant is active: the direct-write branch
 * runs then, and a green run would not mean the fallback works.
 *
 * Rig note (measured 2026-12-15, OnePlus CPH2655 / ColorOS): `am start --eu`
 * does not deliver a parcelable Uri under EXTRA_STREAM to
 * ShareIntakeActivity (two firings, zero intake effect, task lifetime ~0.26s
 * consistent with the empty-uris finish), and app_process with a custom dex
 * is SIGKILLed on this build, so an external intent rig cannot reach the
 * contract on this device; hence in-process.
 */
@RunWith(AndroidJUnit4::class)
class ShareIntakeMediaStoreDeviceTest {

    @Test
    fun intakeLandsByteExactCopyViaMediaStoreUnderOptOut() = runBlocking {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(
            Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
                !Environment.isExternalStorageManager(),
        )

        val body = "intake probe ${System.currentTimeMillis()}"
        val src = File(context.filesDir, "intake-probe-device.txt")
        src.writeText(body)
        val resolver = context.contentResolver
        var saved: List<String> = emptyList()
        var downloadsDir: String = ""
        var rowId: Long? = null
        try {
            val result = ShareIntakeCopier(context).import(listOf(Uri.fromFile(src)), "text/plain")
            saved = result.savedNames
            downloadsDir = result.downloadsDir
            assertEquals("import reported errors: ${result.errors}", 1, saved.size)
            assertEquals(0, result.errors.size)

            val copied = File(downloadsDir, saved.single())
            assertTrue("copied file missing at ${copied.path}", copied.exists())
            assertEquals(body, copied.readText())

            // The copy must be a MediaStore row, not a stray path write.
            resolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Downloads._ID),
                "${MediaStore.Downloads.DISPLAY_NAME} = ?",
                arrayOf(copied.name),
                null,
            )?.use { c ->
                assertTrue("copied file is not in MediaStore Downloads", c.moveToFirst())
                rowId = c.getLong(0)
            }

            // Clean up by _id and prove it: a residue row or file here would
            // outlive the test on a daily-driver phone, so the assertion is
            // part of the test, not of manual follow-up.
            assertEquals(1, resolver.delete(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                "${MediaStore.Downloads._ID} = ?",
                arrayOf(rowId.toString()),
            ))
            assertEquals(0, countRows(resolver, copied.name))
            assertTrue("copied file survived the MediaStore delete", !copied.exists())
        } finally {
            rowId?.let {
                resolver.delete(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    "${MediaStore.Downloads._ID} = ?",
                    arrayOf(it.toString()),
                )
            }
            src.delete()
        }
    }

    private fun countRows(resolver: android.content.ContentResolver, name: String): Int {
        var rows = 0
        resolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Downloads._ID),
            "${MediaStore.Downloads.DISPLAY_NAME} = ?",
            arrayOf(name),
            null,
        )?.use { c ->
            while (c.moveToNext()) rows += 1
        }
        return rows
    }
}