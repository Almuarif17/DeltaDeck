package com.deltadeck.manager

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker.Result
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException

/** Manifest-only background check. It never starts an update or downloads a patch/APK. */
class UpdateCheckWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val settings = SettingsStore(applicationContext)
        return try {
            // Disabling the toggle also cancels the unique work; this closes the cancellation race.
            if (!settings.autoCheckEnabled()) {
                Result.success()
            } else {
                val result = Updater(applicationContext).loadAppUpdatesWithSources(
                    customIndexUrl = settings.customIndexUrl(),
                    savedSources = settings.savedLinkSources(),
                )
                if (result.rows.isNotEmpty()) {
                    showUpdateNotification(result.rows)
                }
                // No rows and no notification is a successful, silent check.
                Result.success()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Failures remain silent: no notification is posted for a failed check.
            Result.failure()
        }
    }

    private fun showUpdateNotification(rows: List<AppUpdateRow>) {
        if (!canPostNotifications()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_LOW,
            )
            NotificationManagerCompat.from(applicationContext).createNotificationChannel(channel)
        }

        val names = rows.take(3).map { row ->
            row.entry.displayName.ifBlank { row.entry.packageName }
        }
        val suffix = if (rows.size > 3) " +${rows.size - 3} more" else ""
        val text = names.joinToString(", ") + suffix
        val intent = Intent(applicationContext, MainActivity::class.java).apply {
            putExtra("open_updates", true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val contentIntent = PendingIntent.getActivity(
            applicationContext,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Updates available")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(applicationContext).notify(NOTIFICATION_ID, notification)
    }

    private fun canPostNotifications(): Boolean {
        if (!NotificationManagerCompat.from(applicationContext).areNotificationsEnabled()) {
            return false
        }
        return Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(
                applicationContext,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
    }

    private companion object {
        const val CHANNEL_ID = "update-reminders"
        const val CHANNEL_NAME = "Update reminders"
        const val NOTIFICATION_ID = 7301
    }
}
