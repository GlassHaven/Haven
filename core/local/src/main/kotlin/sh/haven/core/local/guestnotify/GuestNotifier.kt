package sh.haven.core.local.guestnotify

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import sh.haven.core.local.R
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Posts Android notifications on behalf of Linux guest programs (#851,
 * command-first bridge). The [NotifyGuestServer] reads a `haven-notify`
 * request off the abstract socket and calls [post].
 *
 * Uses a dedicated [CHANNEL_ID] so the user can mute guest notifications
 * without silencing Haven's own connection/renewal/agent notifications —
 * posting on the agent-test channel would repeat the regression documented
 * in `MailRuleNotifier` (muting spam would mute real agent notifications).
 *
 * Deliberately NO content `PendingIntent`: the title/body are guest-supplied,
 * so a blind launch intent would be a phishing surface (fake system dialogs).
 * `setAutoCancel(true)` lets a tap dismiss the notification without routing
 * anywhere. Model: [sh.haven.core.stepca.RenewalNotifier] / `MailRuleNotifier`.
 */
@Singleton
class GuestNotifier @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    sealed interface PostResult {
        data class Posted(val id: Int) : PostResult
        data object Disabled : PostResult
        data class Failed(val error: String) : PostResult
    }

    private val nextId = AtomicInteger(50_000)

    // POST_NOTIFICATIONS is guarded at runtime: areNotificationsEnabled() below
    // returns false when the permission (or the channel) is off, and a revocation
    // between that check and notify() is caught as SecurityException. Lint does
    // not recognise areNotificationsEnabled() as a permission guard for
    // NotificationManagerCompat.notify, hence the suppression.
    @SuppressLint("MissingPermission")
    fun post(title: String, body: String): PostResult {
        val mgr = NotificationManagerCompat.from(context)
        if (!mgr.areNotificationsEnabled()) return PostResult.Disabled
        ensureChannel()
        val id = nextId.getAndIncrement()
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_guest_notify)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setGroup(GROUP_GUEST)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setAutoCancel(true)
            .build()
        return try {
            mgr.notify(TAG_GUEST, id, notification)
            maybePostGroupSummary(mgr, title, body, id)
            PostResult.Posted(id)
        } catch (e: SecurityException) {
            // POST_NOTIFICATIONS revoked between the check and notify.
            PostResult.Failed(e.message ?: "permission denied")
        }
    }

    @SuppressLint("MissingPermission")
    private fun maybePostGroupSummary(
        mgr: NotificationManagerCompat,
        latestTitle: String,
        latestBody: String,
        latestId: Int,
    ) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val active = runCatching { nm.activeNotifications.orEmpty() }.getOrDefault(emptyArray())
        val children = linkedMapOf<Int, Pair<String, String>>()
        for (sbn in active) {
            if (sbn.tag != TAG_GUEST || sbn.id == SUMMARY_ID) continue
            val extras = sbn.notification.extras
            val cTitle = extras?.getCharSequence(NotificationCompat.EXTRA_TITLE)?.toString().orEmpty()
            val cText = extras?.getCharSequence(NotificationCompat.EXTRA_TEXT)?.toString().orEmpty()
            children[sbn.id] = cTitle to cText
        }
        children[latestId] = latestTitle to latestBody
        if (children.size < 2) return
        val style = NotificationCompat.InboxStyle()
        children.values.take(SUMMARY_INBOX_LINES).forEach { (cTitle, cText) ->
            style.addLine(if (cTitle.isNotEmpty()) "$cTitle: $cText" else cText)
        }
        if (children.size > SUMMARY_INBOX_LINES) {
            style.setSummaryText("+${children.size - SUMMARY_INBOX_LINES}")
        }
        val summary = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_guest_notify)
            .setContentTitle("Guest notifications (${children.size})")
            .setContentText(latestBody)
            .setStyle(style)
            .setGroup(GROUP_GUEST)
            .setGroupSummary(true)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .build()
        runCatching { mgr.notify(TAG_GUEST, SUMMARY_ID, summary) }
    }

    private fun ensureChannel() {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Guest notifications", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Notifications posted by Linux guest programs via haven-notify (#851)."
            },
        )
    }

    companion object {
        const val CHANNEL_ID: String = "guest.notifications"
        private const val TAG_GUEST = "guest.notifications"
        private const val GROUP_GUEST = "sh.haven.guest.NOTIFICATIONS"
        private const val SUMMARY_ID = 49_999
        private const val SUMMARY_INBOX_LINES = 5
    }
}
