package sh.haven.app.agentsign

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import sh.haven.app.R
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.window.DialogProperties
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.fragment.app.FragmentActivity
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import sh.haven.app.MainActivity
import sh.haven.core.data.preferences.UserPreferencesRepository
import sh.haven.core.data.preferences.UserPreferencesRepository.AgentSignConfirm
import sh.haven.core.security.BiometricAuthenticator
import sh.haven.core.ssh.AgentSignConfirmer
import sh.haven.core.ssh.AgentSignPurpose
import sh.haven.core.ssh.AgentSignRequest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "AgentSignApprover"

/**
 * Answers [AgentSignConfirmer] for every SSH connection (installed into
 * [sh.haven.core.ssh.AgentSignConfirmation] by HavenApp.onCreate).
 *
 * Each forwarded-agent signature blocks the JSch session thread here until
 * the user answers in [AgentSignHost] (foreground) or on the notification
 * (background), or until the chosen wait time passes, which refuses. Mode
 * and wait time are read from preferences on every request, so a fresh
 * process can never sign before the setting is known.
 */
@Singleton
class AgentSignApprover @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferences: UserPreferencesRepository,
) : AgentSignConfirmer {

    data class Pending(
        val id: Long,
        val request: AgentSignRequest,
        val mode: AgentSignConfirm,
        val timeoutSeconds: Int,
    )

    private val nextId = AtomicLong(1)
    private val waiters = ConcurrentHashMap<Long, CompletableFuture<Boolean>>()
    private val _pending = MutableStateFlow<List<Pending>>(emptyList())
    val pending: StateFlow<List<Pending>> = _pending.asStateFlow()

    @Volatile
    private var foreground = false

    private fun currentMode(): AgentSignConfirm = try {
        runBlocking { withTimeout(5_000) { preferences.agentSignConfirm.first() } }
    } catch (e: Exception) {
        // Unknown setting: ask, with the stricter prompt.
        Log.w(TAG, "Could not read agent sign setting, asking anyway: ${e.message}")
        AgentSignConfirm.BIOMETRIC
    }

    private fun currentTimeoutSeconds(): Int = try {
        runBlocking { withTimeout(5_000) { preferences.agentSignTimeoutSeconds.first() } }
    } catch (e: Exception) {
        UserPreferencesRepository.AGENT_SIGN_TIMEOUT_DEFAULT
    }

    override fun confirm(request: AgentSignRequest): Boolean {
        val mode = currentMode()
        if (mode == AgentSignConfirm.OFF) return true
        val timeoutSeconds = currentTimeoutSeconds()

        val id = nextId.getAndIncrement()
        val future = CompletableFuture<Boolean>()
        waiters[id] = future
        val item = Pending(id, request, mode, timeoutSeconds)
        _pending.update { it + item }
        if (!foreground) postNotification(item)
        Log.i(TAG, "Sign request #$id: ${request.keyName} on ${request.sessionLabel} ($mode)")

        val allowed = try {
            future.get(timeoutSeconds.toLong(), TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            Log.i(TAG, "Sign request #$id timed out, refused")
            false
        } catch (e: Exception) {
            false
        } finally {
            waiters.remove(id)
            _pending.update { list -> list.filterNot { it.id == id } }
            NotificationManagerCompat.from(context).cancel(notifId(id))
        }
        Log.i(TAG, "Sign request #$id ${if (allowed) "allowed" else "refused"}")
        return allowed
    }

    fun respond(id: Long, allow: Boolean) {
        waiters[id]?.complete(allow)
    }

    /**
     * MainActivity onStart/onStop. Going to background re-posts open requests
     * as notifications; coming back (e.g. by tapping one) removes them, since
     * [AgentSignHost] now shows the request in the app.
     */
    fun setForegroundActive(active: Boolean) {
        foreground = active
        if (active) {
            val nm = NotificationManagerCompat.from(context)
            _pending.value.forEach { nm.cancel(notifId(it.id)) }
        } else {
            _pending.value.forEach { postNotification(it) }
        }
    }

    private fun postNotification(item: Pending) {
        val mgr = NotificationManagerCompat.from(context)
        if (!mgr.areNotificationsEnabled()) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.agent_sign_channel_name),
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = context.getString(R.string.agent_sign_channel_desc, item.timeoutSeconds)
                    enableVibration(true)
                    lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
                },
            )
        }
        val nid = notifId(item.id)
        val open = Intent(context, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP,
            )
        }
        val contentPi = PendingIntent.getActivity(
            context, nid, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        fun actionPi(allow: Boolean): PendingIntent = PendingIntent.getBroadcast(
            context,
            nid * 2 + if (allow) 0 else 1,
            Intent(context, AgentSignActionReceiver::class.java).apply {
                action = if (allow) AgentSignActionReceiver.ACTION_ALLOW else AgentSignActionReceiver.ACTION_DENY
                putExtra(AgentSignActionReceiver.EXTRA_REQUEST_ID, item.id)
                putExtra(AgentSignActionReceiver.EXTRA_NOTIF_ID, nid)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val r = item.request
        val line = context.getString(
            if (item.mode == AgentSignConfirm.TAP) R.string.agent_sign_notif_tap else R.string.agent_sign_notif_verify,
            r.keyName,
        )
        val body = purposeText(context, r.purpose) + "\n" +
            context.getString(R.string.agent_sign_from, r.sessionLabel) + "\n" +
            context.getString(R.string.agent_sign_key, r.keyName) + "\n" + r.fingerprint + "\n\n" +
            context.getString(R.string.agent_sign_notif_timeout, item.timeoutSeconds)
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle(context.getString(R.string.agent_sign_notif_title, r.sessionLabel))
            .setContentText(line)
            .setStyle(NotificationCompat.BigTextStyle().bigText("$line\n\n$body"))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setDefaults(NotificationCompat.DEFAULT_SOUND or NotificationCompat.DEFAULT_VIBRATE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_lock_lock)
                    .setContentTitle(context.getString(R.string.agent_sign_notif_public_title))
                    .setContentText(context.getString(R.string.agent_sign_notif_public_text))
                    .build(),
            )
            .setAutoCancel(true)
            .setOngoing(true)
            .setTimeoutAfter(item.timeoutSeconds * 1000L)
            .setContentIntent(contentPi)
        if (item.mode == AgentSignConfirm.TAP) {
            // Allow needs the phone unlocked (API 31+), so nobody can approve from the lock screen.
            builder.addAction(
                NotificationCompat.Action.Builder(0, context.getString(R.string.agent_sign_allow), actionPi(true))
                    .apply { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setAuthenticationRequired(true) }
                    .build(),
            )
        }
        builder.addAction(
            NotificationCompat.Action.Builder(0, context.getString(R.string.agent_sign_deny), actionPi(false)).build(),
        )
        try {
            mgr.notify(nid, builder.build())
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS revoked; the request still times out and is refused.
        }
    }

    companion object {
        const val CHANNEL_ID = "haven-agent-sign"
        fun notifId(requestId: Long): Int = 0x5A60000 + (requestId % 0xFFFF).toInt()
    }
}

/** Allow / Deny buttons on the key-use notification. Internal only. */
@AndroidEntryPoint
class AgentSignActionReceiver : BroadcastReceiver() {

    @Inject lateinit var approver: AgentSignApprover

    override fun onReceive(context: Context, intent: Intent) {
        val notifId = intent.getIntExtra(EXTRA_NOTIF_ID, -1)
        if (notifId != -1) NotificationManagerCompat.from(context).cancel(notifId)
        val id = intent.getLongExtra(EXTRA_REQUEST_ID, -1L)
        if (id < 0) return
        approver.respond(id, intent.action == ACTION_ALLOW)
    }

    companion object {
        const val ACTION_ALLOW = "sh.haven.app.agentsign.ALLOW"
        const val ACTION_DENY = "sh.haven.app.agentsign.DENY"
        const val EXTRA_REQUEST_ID = "request_id"
        const val EXTRA_NOTIF_ID = "notif_id"
    }
}

@HiltViewModel
internal class AgentSignHostViewModel @Inject constructor(
    private val approver: AgentSignApprover,
    val authenticator: BiometricAuthenticator,
) : ViewModel() {
    val pending: StateFlow<List<AgentSignApprover.Pending>> = approver.pending
    fun respond(id: Long, allow: Boolean) = approver.respond(id, allow)
}

/**
 * Shows the oldest open key-use request over whatever screen is active:
 * an Allow / Deny dialog in Tap mode, the system fingerprint / screen-lock
 * prompt in Fingerprint mode. Mounted in MainActivity next to BiometricGateHost.
 */
@Composable
internal fun AgentSignHost(viewModel: AgentSignHostViewModel = hiltViewModel()) {
    val pending by viewModel.pending.collectAsStateWithLifecycle()
    val current = pending.firstOrNull() ?: return
    val r = current.request

    val promptTitle = stringResource(R.string.agent_sign_title)
    val promptSubtitle = stringResource(R.string.agent_sign_prompt_subtitle, r.sessionLabel, r.keyName)
    val purpose = purposeText(r.purpose)
    val promptDescription = purpose + "\n" + r.fingerprint
    // Fingerprint mode needs a screen lock or enrolled biometric. If it was
    // removed after the setting was chosen, ask with the Tap dialog instead
    // of refusing every signature with nothing on screen.
    val canAuthenticate = viewModel.authenticator.checkAvailability(LocalContext.current) ==
        BiometricAuthenticator.Availability.AVAILABLE
    if (current.mode == AgentSignConfirm.BIOMETRIC && canAuthenticate) {
        val activity = LocalActivity.current as? FragmentActivity ?: return
        LaunchedEffect(current.id) {
            val result = viewModel.authenticator.authenticate(
                activity = activity,
                title = promptTitle,
                subtitle = promptSubtitle,
                description = promptDescription,
            )
            viewModel.respond(current.id, result is BiometricAuthenticator.AuthResult.Success)
        }
        return
    }

    AlertDialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
        title = { Text(promptTitle) },
        text = {
            Column {
                Text(stringResource(R.string.agent_sign_from, r.sessionLabel))
                Text(purpose)
                Text(stringResource(R.string.agent_sign_key, r.keyName))
                Text(r.fingerprint)
                Spacer(Modifier.height(12.dp))
                Text(stringResource(R.string.agent_sign_explain))
            }
        },
        confirmButton = {
            TextButton(onClick = { viewModel.respond(current.id, true) }) {
                Text(stringResource(R.string.agent_sign_allow))
            }
        },
        dismissButton = {
            TextButton(onClick = { viewModel.respond(current.id, false) }) {
                Text(stringResource(R.string.agent_sign_deny))
            }
        },
    )
}

/** "Purpose: log in as git" etc., for the notification. */
private fun purposeText(context: Context, purpose: AgentSignPurpose): String = when (purpose) {
    is AgentSignPurpose.Login -> context.getString(R.string.agent_sign_purpose_login, purpose.user)
    is AgentSignPurpose.SshSig -> context.getString(R.string.agent_sign_purpose_sshsig, purpose.namespace)
    AgentSignPurpose.Unknown -> context.getString(R.string.agent_sign_purpose_unknown)
}

/** Same text inside Compose. */
@Composable
private fun purposeText(purpose: AgentSignPurpose): String = when (purpose) {
    is AgentSignPurpose.Login -> stringResource(R.string.agent_sign_purpose_login, purpose.user)
    is AgentSignPurpose.SshSig -> stringResource(R.string.agent_sign_purpose_sshsig, purpose.namespace)
    AgentSignPurpose.Unknown -> stringResource(R.string.agent_sign_purpose_unknown)
}
