package com.abuki.msgrelay.worker

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.abuki.msgrelay.core.commands.CommandPoller
import com.abuki.msgrelay.core.preferences.PreferencesManager
import com.abuki.msgrelay.core.relay.MessageDispatcher
import com.abuki.msgrelay.core.relay.RelayMode
import com.abuki.msgrelay.core.security.Vault
import com.abuki.msgrelay.receiver.SyncAlarmReceiver
import java.util.concurrent.TimeUnit

class SyncWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    companion object {
        private const val TAG = "SyncWorker"
        private const val WORK_NAME_EXPEDITED = "sync_pending_sms_expedited"
        private const val WORK_NAME_PERIODIC = "sync_pending_sms_periodic"
        private const val NOTIFICATION_ID = 2002
        private const val CHANNEL_ID = "sync_worker_channel"

        fun enqueueImmediate(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(constraints)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.SECONDS)
                .build()

            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME_EXPEDITED,
                ExistingWorkPolicy.REPLACE,
                request
            )
            Log.d(TAG, "Enqueued immediate expedited sync worker.")
        }

        fun enqueue(context: Context) {
            enqueueImmediate(context)
        }

        fun enqueuePeriodic(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME_PERIODIC,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
            Log.d(TAG, "Enqueued periodic sync worker safety net (every 15 min).")
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        return createForegroundInfo(applicationContext)
    }

    private fun createForegroundInfo(context: Context): ForegroundInfo {
        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && notificationManager != null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Background Message Sync",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "Syncs queued messages with Telegram in the background"
                setShowBadge(false)
            }
            notificationManager.createNotificationChannel(channel)
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle("Forwarding to Telegram")
            .setContentText("Syncing queued messages...")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    override suspend fun doWork(): Result {
        val prefs = PreferencesManager.getInstance(applicationContext)
        val vault = Vault.getInstance(applicationContext)

        if (!vault.isBound || !prefs.isForwardingEnabled) {
            return Result.success()
        }

        // Drain the zero-loss queue through the shared delivery pipeline.
        val drain = MessageDispatcher.drainQueue(applicationContext)

        // Own-bot mode only: piggyback a command poll while we're online.
        if (vault.mode == RelayMode.OWN_BOT) {
            vault.botToken?.let { token ->
                CommandPoller.pollOnce(applicationContext, token, timeoutSeconds = 0)
            }
        }

        return if (drain.remaining > 0) {
            // Still work left (offline / rate limited): keep the fallbacks armed.
            SyncAlarmReceiver.scheduleNext(applicationContext, 15)
            SyncForegroundService.start(applicationContext)
            Result.retry()
        } else {
            SyncAlarmReceiver.cancel(applicationContext)
            Result.success()
        }
    }
}
