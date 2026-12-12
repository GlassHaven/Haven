package sh.haven.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

/**
 * Share-intake endpoint (#959): receives ACTION_SEND / SEND_MULTIPLE from any
 * app (ZArchiver, file managers, browsers), copies the streams into the public
 * Downloads directory, then hands the result to MainActivity, which opens the
 * Files tab there and shows a snackbar.
 *
 * Translucent + excludeFromRecents like [DeepLinkActivity]: the user never
 * sees this Activity itself, only the copy and the Files tab that follows.
 * The copy runs on this Activity's lifecycle scope — it stays alive (no UI)
 * until the write finishes, so large archives are not cut short by the
 * chooser handing off.
 */
class ShareIntakeActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uris = collectUris(intent)
        if (uris.isEmpty()) {
            finish()
            return
        }
        val declaredType = intent?.type
        lifecycleScope.launch {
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