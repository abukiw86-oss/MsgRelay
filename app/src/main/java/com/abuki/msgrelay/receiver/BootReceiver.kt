package com.abuki.msgrelay.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.abuki.msgrelay.core.preferences.PreferencesManager
import com.abuki.msgrelay.core.security.Vault
import com.abuki.msgrelay.worker.CommandPollWorker
import com.abuki.msgrelay.worker.SyncWorker

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            Log.i("BootReceiver", "Device reboot detected. Checking pending SMS queue...")
            val prefs = PreferencesManager.getInstance(context)
            if (Vault.getInstance(context).isBound && prefs.isForwardingEnabled) {
                SyncWorker.enqueuePeriodic(context)
                SyncWorker.enqueueImmediate(context)
                CommandPollWorker.enqueuePeriodic(context)
                CommandPollWorker.enqueueOnce(context)
            }
        }
    }
}
