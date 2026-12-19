package com.abuki.msgrelay.worker

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkerParameters
import androidx.work.WorkManager
import com.abuki.msgrelay.core.commands.CommandPoller
import com.abuki.msgrelay.core.relay.RelayMode
import com.abuki.msgrelay.core.security.Vault
import java.util.concurrent.TimeUnit

/**
 * Background command polling safety net.
 *
 * Commands are answered instantly while the pairing screen or a sync cycle is
 * running; this worker guarantees they are also consumed at least every
 * 15 minutes when the phone is idle, plus immediately on boot / app open /
 * network recovery (via [enqueueOnce]).
 */
class CommandPollWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    companion object {
        private const val TAG = "CommandPollWorker"
        private const val WORK_NAME_ONCE = "telegram_command_poll_once"
        private const val WORK_NAME_PERIODIC = "telegram_command_poll_periodic"
        private const val PERIODIC_INTERVAL_MINUTES = 15L

        private fun networkConstraints() = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        /** Background safety net: consume bot commands at least every 15 minutes. */
        fun enqueuePeriodic(context: Context) {
            // Shared-bot mode: the server owns the bot, no local polling needed.
            if (Vault.getInstance(context).mode != RelayMode.OWN_BOT) return

            val request = PeriodicWorkRequestBuilder<CommandPollWorker>(
                PERIODIC_INTERVAL_MINUTES, TimeUnit.MINUTES
            )
                .setConstraints(networkConstraints())
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME_PERIODIC,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
            Log.d(TAG, "Enqueued periodic command poll safety net (every 15 min).")
        }

        /** Immediate poll on boot, app open, network recovery, or pairing. */
        fun enqueueOnce(context: Context) {
            // Shared-bot mode: the server owns the bot, no local polling needed.
            if (Vault.getInstance(context).mode != RelayMode.OWN_BOT) return

            val request = OneTimeWorkRequestBuilder<CommandPollWorker>()
                .setConstraints(networkConstraints())
                .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.SECONDS)
                .build()

            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME_ONCE,
                ExistingWorkPolicy.REPLACE,
                request
            )
            Log.d(TAG, "Enqueued immediate command poll.")
        }

        /** Stops all command polling (unpair). */
        fun cancel(context: Context) {
            val workManager = WorkManager.getInstance(context)
            workManager.cancelUniqueWork(WORK_NAME_ONCE)
            workManager.cancelUniqueWork(WORK_NAME_PERIODIC)
        }
    }

    override suspend fun doWork(): Result {
        val vault = Vault.getInstance(applicationContext)
        val token = vault.botToken

        // Shared-bot mode: the server owns the bot, nothing to poll here.
        if (vault.mode != RelayMode.OWN_BOT || token.isNullOrBlank()) {
            return Result.success()
        }

        CommandPoller.pollOnce(applicationContext, token, timeoutSeconds = 25)
        return Result.success()
    }
}
