package sh.haven.app.widget

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.RequiresApi
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import sh.haven.app.MainActivity
import sh.haven.app.R
import sh.haven.app.launcher.LauncherShortcutManager
import sh.haven.core.data.db.entities.ConnectionProfile

private const val TAG = "ConnectionsWidget"

internal fun buildRowRemoteViews(packageName: String, row: WidgetConnectionRow): RemoteViews =
    RemoteViews(packageName, R.layout.widget_connection_item).apply {
        setTextViewText(R.id.widget_item_badge, row.badge)
        setTextViewText(R.id.widget_item_label, row.label)
        if (row.subtitle.isNotBlank()) {
            setTextViewText(R.id.widget_item_subtitle, row.subtitle)
            setViewVisibility(R.id.widget_item_subtitle, View.VISIBLE)
        } else {
            setViewVisibility(R.id.widget_item_subtitle, View.GONE)
        }
        val fillIn = Intent().apply {
            putExtra(LauncherShortcutManager.EXTRA_CONNECTION_ID, row.profileId)
        }
        setOnClickFillInIntent(R.id.widget_item_root, fillIn)
    }

/**
 * Home-screen saved-connections launcher widget (#852).
 *
 * Uses inline `RemoteViews.RemoteCollectionItems` on API 31+ (up to
 * [ConnectionsWidgetModel.MAX_INLINE_ROWS] rows) so the list does not depend on
 * cross-process `RemoteViewsService` binding on Android 15–17, and falls back
 * to [ConnectionsWidgetService] on older APIs or oversized lists. Row taps
 * route to [MainActivity] (`ACTION_LAUNCH_CONNECTION`), matching
 * [LauncherShortcutManager] shortcuts.
 */
class ConnectionsAppWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        val pendingResult = goAsync()
        val appContext = context.applicationContext
        val ids = appWidgetIds.copyOf()
        widgetScope.launch {
            try {
                val profiles = loadProfiles(appContext)
                for (appWidgetId in ids) {
                    updateAppWidget(appContext, appWidgetManager, appWidgetId, profiles)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        for (appWidgetId in appWidgetIds) {
            ConnectionsWidgetModel.deleteConfig(context, appWidgetId)
        }
    }

    companion object {
        private val widgetScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        suspend fun loadProfiles(context: Context): List<ConnectionProfile> = try {
            val entryPoint = EntryPointAccessors.fromApplication(
                context.applicationContext,
                ConnectionsWidgetEntryPoint::class.java,
            )
            entryPoint.connectionDao().getAll()
        } catch (e: Exception) {
            Log.w(TAG, "failed to load connections: ${e.message}")
            emptyList()
        }

        fun updateAppWidget(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetId: Int,
            profiles: List<ConnectionProfile>? = null,
        ) {
            val config = ConnectionsWidgetModel.loadConfig(context, appWidgetId)
            val title = config.groupLabel?.takeIf { it.isNotBlank() }
                ?: context.getString(R.string.widget_connections_title)

            val openAppIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val openAppPi = PendingIntent.getActivity(
                context,
                appWidgetId,
                openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                activityStartBundle(),
            )

            val configIntent = Intent(context, ConnectionsWidgetConfigActivity::class.java).apply {
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                data = Uri.parse("haven-widget://configure/$appWidgetId")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val configPi = PendingIntent.getActivity(
                context,
                appWidgetId + 100_000,
                configIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                activityStartBundle(),
            )

            val rowTemplateIntent = Intent(context, MainActivity::class.java).apply {
                action = LauncherShortcutManager.ACTION_LAUNCH_CONNECTION
                data = Uri.parse("haven-widget://connect/$appWidgetId")
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val mutableFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE
            } else {
                0
            }
            val rowTemplatePi = PendingIntent.getActivity(
                context,
                appWidgetId + 200_000,
                rowTemplateIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or mutableFlag,
                activityStartBundle(),
            )

            val rows = profiles?.let { ConnectionsWidgetModel.buildRows(it, config) }
            if (rows != null &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ConnectionsWidgetModel.shouldUseInlineCollection(rows.size, Build.VERSION.SDK_INT)
            ) {
                val inlineViews = buildBaseViews(context, title, openAppPi, configPi)
                if (rows.isEmpty()) {
                    inlineViews.setViewVisibility(R.id.widget_connections_list, View.GONE)
                    inlineViews.setViewVisibility(R.id.widget_empty_text, View.VISIBLE)
                } else {
                    inlineViews.setViewVisibility(R.id.widget_connections_list, View.VISIBLE)
                    inlineViews.setViewVisibility(R.id.widget_empty_text, View.GONE)
                    inlineViews.setRemoteAdapter(
                        R.id.widget_connections_list,
                        buildInlineCollection(context.packageName, rows),
                    )
                    inlineViews.setPendingIntentTemplate(R.id.widget_connections_list, rowTemplatePi)
                }
                try {
                    appWidgetManager.updateAppWidget(appWidgetId, inlineViews)
                    return
                } catch (e: Exception) {
                    Log.w(TAG, "inline widget update failed, falling back to service: ${e.message}")
                }
            }

            applyLegacyAdapter(
                context = context,
                appWidgetManager = appWidgetManager,
                appWidgetId = appWidgetId,
                title = title,
                openAppPi = openAppPi,
                configPi = configPi,
                rowTemplatePi = rowTemplatePi,
            )
        }

        private fun buildBaseViews(
            context: Context,
            title: String,
            openAppPi: PendingIntent,
            configPi: PendingIntent,
        ): RemoteViews = RemoteViews(context.packageName, R.layout.widget_connections).apply {
            setTextViewText(R.id.widget_header_title, title)
            setOnClickPendingIntent(R.id.widget_header_title, openAppPi)
            setOnClickPendingIntent(R.id.widget_header_config, configPi)
        }

        @RequiresApi(Build.VERSION_CODES.S)
        private fun buildInlineCollection(
            packageName: String,
            rows: List<WidgetConnectionRow>,
        ): RemoteViews.RemoteCollectionItems =
            RemoteViews.RemoteCollectionItems.Builder().apply {
                setHasStableIds(true)
                setViewTypeCount(1)
                for (row in rows) {
                    addItem(row.profileId.hashCode().toLong(), buildRowRemoteViews(packageName, row))
                }
            }.build()

        @Suppress("DEPRECATION")
        private fun applyLegacyAdapter(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetId: Int,
            title: String,
            openAppPi: PendingIntent,
            configPi: PendingIntent,
            rowTemplatePi: PendingIntent,
        ) {
            val serviceIntent = Intent(context, ConnectionsWidgetService::class.java).apply {
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                data = Uri.parse(toUri(Intent.URI_INTENT_SCHEME))
            }
            val views = buildBaseViews(context, title, openAppPi, configPi).apply {
                setViewVisibility(R.id.widget_connections_list, View.VISIBLE)
                setViewVisibility(R.id.widget_empty_text, View.GONE)
                setRemoteAdapter(R.id.widget_connections_list, serviceIntent)
                setEmptyView(R.id.widget_connections_list, R.id.widget_empty_text)
                setPendingIntentTemplate(R.id.widget_connections_list, rowTemplatePi)
            }
            appWidgetManager.updateAppWidget(appWidgetId, views)
            appWidgetManager.notifyAppWidgetViewDataChanged(appWidgetId, R.id.widget_connections_list)
        }

        fun notifyDataChanged(context: Context, profiles: List<ConnectionProfile>? = null) {
            try {
                val mgr = AppWidgetManager.getInstance(context) ?: return
                val ids = mgr.getAppWidgetIds(
                    ComponentName(context, ConnectionsAppWidgetProvider::class.java),
                )
                if (ids.isEmpty()) return
                if (profiles != null) {
                    for (id in ids) {
                        updateAppWidget(context, mgr, id, profiles)
                    }
                    return
                }
                val appContext = context.applicationContext
                widgetScope.launch {
                    val loaded = loadProfiles(appContext)
                    for (id in ids) {
                        updateAppWidget(appContext, mgr, id, loaded)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "notifyDataChanged failed: ${e.message}")
            }
        }

        private fun activityStartBundle(): Bundle? =
            activityStartBundleForSdk(Build.VERSION.SDK_INT) { ActivityOptions.makeBasic() }

        @SuppressLint("NewApi")
        @Suppress("DEPRECATION")
        internal fun activityStartBundleForSdk(
            sdkInt: Int,
            optionsFactory: () -> ActivityOptions = { ActivityOptions.makeBasic() },
        ): Bundle? =
            when {
                sdkInt >= Build.VERSION_CODES.BAKLAVA ->
                    optionsFactory()
                        .setPendingIntentCreatorBackgroundActivityStartMode(
                            ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS,
                        )
                        .toBundle()
                sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                    optionsFactory()
                        .setPendingIntentCreatorBackgroundActivityStartMode(
                            ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED,
                        )
                        .toBundle()
                else -> null
            }
    }
}
