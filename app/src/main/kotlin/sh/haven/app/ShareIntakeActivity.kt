package sh.haven.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import sh.haven.core.data.agent.AgentUiCommand
import sh.haven.core.data.agent.AgentUiCommandBus
import sh.haven.feature.sftp.SftpStreamServer
import java.io.FileInputStream
import java.util.UUID
import javax.inject.Inject

/**
 * Share-intake endpoint (#959): receives ACTION_SEND / SEND_MULTIPLE from any
 * app (ZArchiver, file managers, browsers), copies the streams into the public
 * Downloads directory, then hands the result to MainActivity, which opens the
 * Files tab there and shows a snackbar.
 *
 * For a single seekable `content://` video with a known byte size (#961), it
 * skips the pre-copy, publishes the descriptor on [SftpStreamServer], and opens
 * the Convert dialog directly against the loopback URL. The descriptor and any
 * persistable SAF grant taken for that share are dropped when the bridge entry
 * is released or [SftpStreamServer.stop] runs. Non-seekable, unknown-size, or
 * unreadable videos fall back cleanly to the copy-to-Downloads path.
 *
 * Translucent + excludeFromRecents like [DeepLinkActivity]: the user never
 * sees this Activity itself, only the copy (or Convert dialog) that follows.
 * The copy runs on this Activity's lifecycle scope — it stays alive (no UI)
 * until the write finishes, so large archives are not cut short by the
 * chooser handing off.
 */
@AndroidEntryPoint
class ShareIntakeActivity : ComponentActivity() {

    @Inject lateinit var sftpStreamServer: SftpStreamServer
    @Inject lateinit var agentUiCommandBus: AgentUiCommandBus

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uris = collectUris(intent)
        if (uris.isEmpty()) {
            finish()
            return
        }
        val declaredType = intent?.type
        val intentFlags = intent?.flags ?: 0
        lifecycleScope.launch {
            if (uris.size == 1 && tryOpenSharedVideoBridge(uris.first(), declaredType, intentFlags)) {
                val mainIntent = Intent(this@ShareIntakeActivity, MainActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP,
                    )
                }
                startActivity(mainIntent)
                finish()
                return@launch
            }
            val result = ShareIntakeCopier(this@ShareIntakeActivity).import(uris, declaredType)
            result.errors.forEach { Log.w(TAG, "share intake failure: $it") }
            // One Intent for both delivery paths: the direct call into a live
            // instance (ColorOS does not reliably deliver onNewIntent — same
            // reasoning as DeepLinkActivity) consumes the extras, so the
            // forwarded Intent — the cold-start path — then no-ops instead of
            // double-firing.
            val resultIntent = buildResultIntent(result)
            MainActivity.getActiveInstance()?.handleShareIntakeResult(resultIntent)
            startActivity(resultIntent)
            finish()
        }
    }

    /**
     * Try to expose a single shared `content://` video on [sftpStreamServer]
     * without copying it to Downloads first (#961). Returns true once the
     * [AgentUiCommand.OpenSharedVideoConvert] command has been emitted; false
     * leaves no grant or descriptor held and falls back to [ShareIntakeCopier].
     */
    private suspend fun tryOpenSharedVideoBridge(
        uri: Uri,
        declaredType: String?,
        intentFlags: Int,
    ): Boolean = withContext(Dispatchers.IO) {
        val resolver = applicationContext.contentResolver
        val rawName = queryDisplayName(uri) ?: uri.lastPathSegment
        val safeName = ShareIntakeNames.sanitize(rawName)
        val resolvedMime = runCatching { resolver.getType(uri) }.getOrNull() ?: declaredType
        if (!ShareIntakeVideo.isVideo(safeName, resolvedMime)) return@withContext false
        if (!uri.scheme.equals("content", ignoreCase = true)) return@withContext false

        val tookPersistableGrant = tryTakePersistableReadGrant(uri, intentFlags)
        var pfd: android.os.ParcelFileDescriptor? = null
        var channel: java.nio.channels.FileChannel? = null
        var published = false
        try {
            pfd = resolver.openFileDescriptor(uri, "r") ?: return@withContext false
            val size = pfd.statSize.takeIf { it > 0L } ?: queryOpenableSize(uri)
            val seekable = try {
                Os.lseek(pfd.fileDescriptor, 0L, OsConstants.SEEK_CUR)
                true
            } catch (_: ErrnoException) {
                false
            }
            if (!ShareIntakeVideo.shouldUseZeroCopyVideoBridge(
                    uriCount = 1,
                    scheme = uri.scheme,
                    isVideo = true,
                    size = size,
                    seekable = seekable,
                )
            ) {
                return@withContext false
            }

            val ownedPfd = pfd
            val ownedChannel = FileInputStream(ownedPfd.fileDescriptor).channel
            channel = ownedChannel
            val contentType = ShareIntakeVideo.contentTypeFor(safeName, resolvedMime)
            val port = sftpStreamServer.start()
            val releasePath = sftpStreamServer.publish(
                path = "/shared/${UUID.randomUUID()}/$safeName",
                size = size,
                contentType = contentType,
                opener = SftpStreamServer.Opener { offset ->
                    SftpStreamServer.openChannelAt(ownedChannel, offset)
                },
                concurrentSafe = true,
                onRelease = {
                    runCatching { ownedChannel.close() }
                    runCatching { ownedPfd.close() }
                    if (tookPersistableGrant) {
                        runCatching {
                            resolver.releasePersistableUriPermission(
                                uri,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION,
                            )
                        }
                    }
                },
            )
            published = true
            val streamUrl = "http://127.0.0.1:$port$releasePath"
            agentUiCommandBus.emit(
                AgentUiCommand.OpenSharedVideoConvert(
                    name = safeName,
                    size = size,
                    streamUrl = streamUrl,
                    releasePath = releasePath,
                    contentType = contentType,
                ),
            )
            true
        } catch (e: Exception) {
            Log.d(TAG, "zero-copy video bridge unavailable; falling back to copy: ${e.javaClass.simpleName}")
            false
        } finally {
            if (!published) {
                runCatching { channel?.close() }
                runCatching { pfd?.close() }
                if (tookPersistableGrant) {
                    runCatching {
                        resolver.releasePersistableUriPermission(
                            uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION,
                        )
                    }
                }
            }
        }
    }

    private fun tryTakePersistableReadGrant(uri: Uri, intentFlags: Int): Boolean {
        if (intentFlags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION == 0) return false
        val alreadyPersisted = runCatching {
            contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
        }.getOrDefault(false)
        if (alreadyPersisted) return false
        return runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            true
        }.getOrDefault(false)
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
        }
    }.getOrNull()

    private fun queryOpenableSize(uri: Uri): Long = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L
        } ?: -1L
    }.getOrDefault(-1L)

    private fun buildResultIntent(result: ShareIntakeCopier.Result): Intent {
        val total = result.savedNames.size + result.errors.size
        val message = when {
            result.savedNames.isEmpty() -> getString(R.string.share_intake_failed)
            result.errors.isNotEmpty() ->
                getString(R.string.share_intake_partial, result.savedNames.size, total)
            result.savedNames.size == 1 ->
                getString(R.string.share_intake_saved_one, result.savedNames.first())
            else -> getString(R.string.share_intake_saved_many, result.savedNames.size)
        }
        return Intent(this, MainActivity::class.java).apply {
            putExtra(EXTRA_SHARE_RESULT_DIR, result.downloadsDir)
            putExtra(EXTRA_SHARE_RESULT_MESSAGE, message)
            putExtra(EXTRA_SHARE_RESULT_NAMES, result.savedNames.toTypedArray())
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP,
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun collectUris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        val uris = mutableListOf<Uri>()
        intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris += it }
        // SEND_MULTIPLE reuses the same EXTRA_STREAM key with an array value.
        intent.getParcelableArrayExtra(Intent.EXTRA_STREAM)
            ?.filterIsInstance<Uri>()
            ?.forEach { uris += it }
        return uris
    }

    companion object {
        private const val TAG = "ShareIntake"

        /** Parent directory the files landed in; consumed once by MainActivity. */
        const val EXTRA_SHARE_RESULT_DIR = "sh.haven.app.extra.SHARE_RESULT_DIR"

        /** Localized snackbar text describing the outcome; consumed once. */
        const val EXTRA_SHARE_RESULT_MESSAGE = "sh.haven.app.extra.SHARE_RESULT_MESSAGE"

        /**
         * Saved file names (#959 step 7); consumed once. MainActivity
         * auto-presents the extraction overlay when exactly one is an
         * archive; multiple or non-archive shares keep the Files-tab
         * navigation + snackbar behavior.
         */
        const val EXTRA_SHARE_RESULT_NAMES = "sh.haven.app.extra.SHARE_RESULT_NAMES"
    }
}