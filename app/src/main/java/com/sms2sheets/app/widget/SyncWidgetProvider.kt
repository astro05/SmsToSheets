package com.sms2sheets.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.sms2sheets.app.MainActivity
import com.sms2sheets.app.R

/**
 * Home screen widget with a sync button. Tapping the button runs "Sync All rules"
 * in the background (via [WidgetSyncWorker]) without opening the app.
 */
class SyncWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        refreshAll(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_SYNC) {
            startSync(context)
        }
    }

    companion object {
        const val ACTION_SYNC = "com.sms2sheets.app.widget.ACTION_SYNC"

        private const val PREFS = "sync_widget"
        private const val KEY_STATUS = "status"
        private const val KEY_SYNC_STARTED_AT = "sync_started_at"
        private const val UNIQUE_WORK = "widget_sync_all"

        // If a sync was interrupted (e.g. process killed), stop showing the spinner after this long.
        private const val SYNC_STALE_MS = 5 * 60 * 1000L

        private fun startSync(context: Context) {
            val appContext = context.applicationContext
            setSyncing(appContext)
            WorkManager.getInstance(appContext).enqueueUniqueWork(
                UNIQUE_WORK,
                ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<WidgetSyncWorker>().build()
            )
        }

        private fun setSyncing(context: Context) {
            prefs(context).edit()
                .putLong(KEY_SYNC_STARTED_AT, System.currentTimeMillis())
                .apply()
            refreshAll(context)
        }

        fun setFinished(context: Context, status: String) {
            prefs(context).edit()
                .putString(KEY_STATUS, status)
                .remove(KEY_SYNC_STARTED_AT)
                .apply()
            refreshAll(context)
        }

        fun refreshAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(
                ComponentName(context, SyncWidgetProvider::class.java)
            )
            if (ids.isEmpty()) return
            manager.updateAppWidget(ids, buildViews(context))
        }

        private fun buildViews(context: Context): RemoteViews {
            val prefs = prefs(context)
            val startedAt = prefs.getLong(KEY_SYNC_STARTED_AT, 0L)
            val syncing = startedAt > 0L &&
                System.currentTimeMillis() - startedAt < SYNC_STALE_MS
            val status = if (syncing) {
                context.getString(R.string.widget_status_syncing)
            } else {
                prefs.getString(KEY_STATUS, null)
                    ?: context.getString(R.string.widget_status_idle)
            }

            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val syncIntent = PendingIntent.getBroadcast(
                context,
                0,
                Intent(context, SyncWidgetProvider::class.java).setAction(ACTION_SYNC),
                flags
            )
            val openAppIntent = PendingIntent.getActivity(
                context,
                1,
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                flags
            )

            return RemoteViews(context.packageName, R.layout.widget_sync).apply {
                setTextViewText(R.id.widget_status, status)
                setViewVisibility(R.id.widget_sync_button, if (syncing) View.GONE else View.VISIBLE)
                setViewVisibility(R.id.widget_progress, if (syncing) View.VISIBLE else View.GONE)
                setOnClickPendingIntent(R.id.widget_sync_button, syncIntent)
                setOnClickPendingIntent(R.id.widget_text_area, openAppIntent)
            }
        }

        private fun prefs(context: Context) =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }
}
