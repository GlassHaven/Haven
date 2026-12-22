package sh.haven.feature.connections

import androidx.annotation.StringRes
import sh.haven.core.data.ProcessExitKind
import sh.haven.core.data.ProcessExitRecord

/**
 * Whether a recovered process kill should raise the Connections banner (#494, #991).
 *
 * Plain `FORCE_STOPPED` (`REASON_USER_REQUESTED` without the debug-app marker)
 * is also emitted when a user swipes Haven from Recents on HyperOS and several
 * other ROMs, so announcing it creates a false "Android killed Haven" banner on
 * every relaunch. Those records remain in [sh.haven.core.data.ProcessExitLog]
 * for `get_process_exits`. Actionable `DEBUG_APP_FORCE_STOP` and system kills
 * remain announced.
 */
internal fun shouldAnnounceProcessExit(kind: ProcessExitKind): Boolean =
    kind != ProcessExitKind.FORCE_STOPPED

/** Newest unnotified kill eligible for the Connections banner, or null when the banner is disabled (#991). */
internal fun latestProcessExitToAnnounce(
    fresh: List<ProcessExitRecord>,
    bannerEnabled: Boolean = true,
): ProcessExitRecord? {
    if (!bannerEnabled) return null
    return fresh.filter { shouldAnnounceProcessExit(it.kind) }.maxByOrNull { it.timestampMs }
}

/**
 * User-facing cause for a recovered process kill (#494). Kinds that differ
 * only technically share a string — the user's next step is what matters:
 * the debug-app setting is specifically actionable, a force stop points at
 * settings/ROM policy, and the rest group into memory / not-responding /
 * system policy.
 */
@StringRes
internal fun processExitCauseRes(kind: ProcessExitKind): Int = when (kind) {
    ProcessExitKind.DEBUG_APP_FORCE_STOP -> R.string.process_exit_cause_debug_app
    ProcessExitKind.FORCE_STOPPED -> R.string.process_exit_cause_force_stop
    ProcessExitKind.LOW_MEMORY -> R.string.process_exit_cause_memory
    ProcessExitKind.ANR -> R.string.process_exit_cause_anr
    ProcessExitKind.FROZEN,
    ProcessExitKind.SIGNALED,
    ProcessExitKind.EXCESSIVE_RESOURCE_USAGE,
    ProcessExitKind.OTHER_KILL,
    -> R.string.process_exit_cause_system
}
