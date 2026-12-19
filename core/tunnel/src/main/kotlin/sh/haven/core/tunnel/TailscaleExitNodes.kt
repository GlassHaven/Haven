package sh.haven.core.tunnel

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import sh.haven.rclone.binding.tsbridge.Tsbridge
import java.io.File

/**
 * One tailnet node that offers exit-node capability (#985): the
 * Kotlin-side decoding of the Go bridge's `ListExitNodes` JSON array
 * (fields: id, hostName, dnsName, online). The bridge returns JSON
 * instead of a bound struct list because gobind does not map
 * slice-of-struct returns across JNI.
 */
data class TailscaleExitNode(
    val id: String,
    val hostName: String,
    val dnsName: String,
    val online: Boolean,
)

/**
 * Lists the tailnet's exit nodes for the tunnel editor's dropdown.
 *
 * Joins the tailnet as a short-lived ephemeral node on a background
 * dispatcher (the native call blocks for seconds — join + a
 * netmap-convergence grace, bounded at ~45 s). The ephemeral join has
 * no persistent identity and no state-dir conflict with a live tunnel;
 * a temporary device ("haven-exitnode-list") is visible in the admin
 * console for the duration of the call.
 *
 * @param tempBaseDir app-writable directory for the bridge's ephemeral
 *   logs/state subdir (pass a cache dir — the Go process default
 *   /data/local/tmp is not writable by Android apps, found on-device
 *   during #985 testing).
 * @throws Exception when the join or the netmap fetch fails (bad
 *   authkey, unreachable control plane, offline device) — the UI shows
 *   the message inline.
 */
suspend fun listTailscaleExitNodes(
    authKey: String,
    controlURL: String = "",
    tempBaseDir: File,
): List<TailscaleExitNode> = withContext(Dispatchers.IO) {
    val array = JSONArray(Tsbridge.listExitNodes(authKey, controlURL, tempBaseDir.absolutePath))
    (0 until array.length()).map { i ->
        val node = array.getJSONObject(i)
        TailscaleExitNode(
            id = node.optString("id"),
            hostName = node.optString("hostName"),
            dnsName = node.optString("dnsName"),
            online = node.optBoolean("online"),
        )
    }
}