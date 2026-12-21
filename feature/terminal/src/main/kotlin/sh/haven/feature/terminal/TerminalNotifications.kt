package sh.haven.feature.terminal

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.Lifecycle
import java.security.MessageDigest

private const val TAG = "TerminalNotifications"
private const val CHANNEL_ID = "haven_terminal_notifications"
private const val CHANNEL_NAME = "Terminal Notifications"
internal const val TAG_BELL = "terminal.bell"
internal const val GROUP_BELL = "sh.haven.terminal.BELL"
internal const val TAG_ALERT = "terminal.alert"
internal const val GROUP_ALERT = "sh.haven.terminal.ALERTS"
internal const val SUMMARY_ID = 0
private const val SUMMARY_INBOX_LINES = 5

private val repeatCounter = RepeatNotificationCounter()

/**
 * Pure repeat-counter and deterministic ID helpers for collapsing repeated
 * terminal bell / alert notifications without flooding the Android shade.
 */
internal class RepeatNotificationCounter {
    private val counts = HashMap<Pair<String, Int>, Int>()

    @Synchronized
    fun nextCount(tag: String, id: Int, activeKeys: Set<Pair<String?, Int>>): Int {
        // Drop counts for notifications the user has already dismissed or cleared
        // so the next event starts fresh at 1.
        counts.keys.retainAll { (kTag, kId) -> (kTag to kId) in activeKeys }
        val key = tag to id
        val next = (counts[key] ?: 0) + 1
        counts[key] = next
        return next
    }
}

internal fun stableNotificationId(vararg parts: String): Int {
    val digest = MessageDigest.getInstance("SHA-256")
    for (part in parts) {
        digest.update(part.toByteArray(Charsets.UTF_8))
        digest.update(0)
    }
    val bytes = digest.digest()
    val raw = ((bytes[0].toInt() and 0x7F) shl 24) or
        ((bytes[1].toInt() and 0xFF) shl 16) or
        ((bytes[2].toInt() and 0xFF) shl 8) or
        (bytes[3].toInt() and 0xFF)
    return if (raw == SUMMARY_ID) 1 else raw
}

internal fun bellNotificationId(tabLabel: String): Int =
    stableNotificationId("bell", tabLabel)

internal fun alertNotificationId(title: String, body: String, tabLabel: String): Int =
    stableNotificationId("alert", tabLabel, title, body)

internal fun formatRepeatedBody(baseBody: String, count: Int): String =
    if (count <= 1) baseBody else "$baseBody (\u00D7$count)"

internal fun shouldPostGroupSummary(activeChildCount: Int): Boolean =
    activeChildCount >= 2

/**
 * Show a terminal notification. Foreground: Toast. Background: Android notification.
 */
fun showTerminalNotification(context: Context, title: String, body: String, tabLabel: String) {
    Log.d(TAG, "showTerminalNotification: title='$title' body='$body' tab='$tabLabel'")

    val toastText = if (title.isNotEmpty()) "$title: $body" else body

    // Always show a toast (works regardless of foreground state)
    Handler(Looper.getMainLooper()).post {
        Toast.makeText(context, toastText, Toast.LENGTH_LONG).show()
    }

    // Also post a system notification when in background
    if (!shouldPostBackgroundTerminalAlert(isAppForeground())) return
    val displayTitle = title.ifEmpty { tabLabel }
    postSystemNotification(
        context = context,
        title = displayTitle,
        body = body,
        tag = TAG_ALERT,
        notificationId = alertNotificationId(displayTitle, body, tabLabel),
        groupKey = GROUP_ALERT,
        summaryTitle = displayTitle.ifEmpty { context.getString(R.string.terminal_bell_notification_title) },
    )
}

/** Pure background gate for OSC 9/777 terminal alerts (regression from 15d2d4fed). */
internal fun shouldPostBackgroundTerminalAlert(isForeground: Boolean): Boolean = !isForeground

/**
 * #753: whether a BEL should raise a system notification. Pure so the policy
 * is unit-testable without a Context: only when the setting is on and Haven
 * is not in the foreground. Foreground BEL stays silent either way — shells
 * ring BEL for ordinary things (backspace at an empty prompt, ambiguous
 * completion) and a toast per bell would be noise.
 */
fun shouldNotifyOnBell(settingEnabled: Boolean, isForeground: Boolean): Boolean =
    settingEnabled && !isForeground

/**
 * #753: post the background BEL notification, naming the tab that rang. The
 * caller gates on the [shouldNotifyOnBell] setting; this checks the
 * foreground state itself so a bell that lands while the user is looking at
 * the terminal never posts. Repeated bells for the same tab update one
 * notification in place with a repeat count and `setOnlyAlertOnce(true)`;
 * multiple tabs bundle under [GROUP_BELL] with a group summary.
 */
fun showBellNotification(context: Context, tabLabel: String) {
    if (isAppForeground()) return
    Log.d(TAG, "showBellNotification: tab='$tabLabel'")
    postSystemNotification(
        context = context,
        title = tabLabel.ifEmpty { context.getString(R.string.terminal_bell_notification_title) },
        body = context.getString(R.string.terminal_bell_notification_body),
        tag = TAG_BELL,
        notificationId = bellNotificationId(tabLabel),
        groupKey = GROUP_BELL,
        summaryTitle = context.getString(R.string.terminal_bell_notification_title),
    )
}

private fun isAppForeground(): Boolean =
    ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

private fun postSystemNotification(
    context: Context,
    title: String,
    body: String,
    tag: String,
    notificationId: Int,
    groupKey: String,
    summaryTitle: String,
) {
    try {
        val notificationManager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        if (notificationManager.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_DEFAULT,
            )
            notificationManager.createNotificationChannel(channel)
        }

        val active = runCatching { notificationManager.activeNotifications.orEmpty() }
            .getOrDefault(emptyArray())
        val activeKeys = active.map { it.tag to it.id }.toSet()
        val count = repeatCounter.nextCount(tag, notificationId, activeKeys)
        val formattedBody = formatRepeatedBody(body, count)

        // Tapping brings Haven to the front — the OSC 9/BEL notifications had
        // no contentIntent, so taps did nothing (#753 reporter follow-up).
        // feature:terminal can't name MainActivity (app module), so launch via
        // the package launcher intent; CLEAR_TOP + SINGLE_TOP reorders the
        // existing task instead of spawning a duplicate.
        val contentIntent = context.packageManager
            .getLaunchIntentForPackage(context.packageName)
            ?.let { launch ->
                PendingIntent.getActivity(
                    context,
                    0,
                    launch.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(formattedBody)
            .setNumber(count)
            .setGroup(groupKey)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .build()

        notificationManager.notify(tag, notificationId, notification)

        // Collect all currently active children under this tag (including the
        // one just posted) and publish a group summary once 2+ are present so
        // Android collapses them into one card instead of waiting for 4+.
        val children = linkedMapOf<Int, Pair<String, String>>()
        for (sbn in active) {
            if (sbn.tag != tag || sbn.id == SUMMARY_ID) continue
            val extras = sbn.notification.extras
            val childTitle = extras?.getCharSequence(NotificationCompat.EXTRA_TITLE)?.toString().orEmpty()
            val childText = extras?.getCharSequence(NotificationCompat.EXTRA_TEXT)?.toString().orEmpty()
            children[sbn.id] = childTitle to childText
        }
        children[notificationId] = title to formattedBody
        if (shouldPostGroupSummary(children.size)) {
            val style = NotificationCompat.InboxStyle()
            children.values.take(SUMMARY_INBOX_LINES).forEach { (cTitle, cText) ->
                val line = if (cTitle.isNotEmpty()) "$cTitle: $cText" else cText
                style.addLine(line)
            }
            if (children.size > SUMMARY_INBOX_LINES) {
                style.setSummaryText("+${children.size - SUMMARY_INBOX_LINES}")
            }
            val summary = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("$summaryTitle (${children.size})")
                .setContentText(formattedBody)
                .setStyle(style)
                .setGroup(groupKey)
                .setGroupSummary(true)
                .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
                .setOnlyAlertOnce(true)
                .setContentIntent(contentIntent)
                .setAutoCancel(true)
                .build()
            notificationManager.notify(tag, SUMMARY_ID, summary)
        }
    } catch (e: Exception) {
        Log.w(TAG, "Background notification failed", e)
    }
}
