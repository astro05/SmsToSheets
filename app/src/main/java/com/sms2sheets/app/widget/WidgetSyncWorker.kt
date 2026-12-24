package com.sms2sheets.app.widget

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.text.format.DateFormat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.sms2sheets.app.SmsToSheetsApp
import java.util.Date
import kotlinx.coroutines.CancellationException

/** Runs "Sync All rules" on the inbox when the home screen widget's sync button is tapped. */
class WidgetSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        var status = "Sync interrupted — tap to retry"
        try {
            status = runSync()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            status = "Sync failed: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            SyncWidgetProvider.setFinished(applicationContext, status)
        }
        return Result.success()
    }

    private suspend fun runSync(): String {
        val app = applicationContext as SmsToSheetsApp

        val hasSmsPermission = ContextCompat.checkSelfPermission(
            app, Manifest.permission.READ_SMS
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasSmsPermission) {
            return "Open the app to grant SMS permission"
        }

        if (app.database.routingRuleDao().getEnabledRules().isEmpty()) {
            return "No active rules — add one in the app"
        }

        val messages = app.smsReaderRepository.loadInboxMessages(limit = 500)
        val summary = app.syncOrchestrator.syncAllRules(messages)
        val time = DateFormat.getTimeFormat(app).format(Date())

        return when {
            summary.failedCount > 0 && summary.uploadedCount > 0 ->
                "${summary.uploadedCount} uploaded, ${summary.failedCount} failed · $time"
            summary.failedCount > 0 ->
                "Failed to upload ${summary.failedCount} message(s) · $time"
            summary.uploadedCount > 0 ->
                "Uploaded ${summary.uploadedCount} new message(s) · $time"
            else ->
                "Up to date · $time"
        }
    }
}
