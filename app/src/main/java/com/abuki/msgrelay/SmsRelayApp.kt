package com.abuki.msgrelay

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import com.abuki.msgrelay.core.database.LocalDatabase
import com.abuki.msgrelay.core.preferences.PreferencesManager
import com.abuki.msgrelay.core.security.Vault
import com.abuki.msgrelay.worker.CommandPollWorker
import com.abuki.msgrelay.worker.SyncForegroundService
import com.abuki.msgrelay.worker.SyncWorker

class SmsRelayApp : Application() {

    companion object {
        private const val TAG = "SmsRelayApp"
    }

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "Initializing SMS Relay Application...")

        // Crash recovery: requeue anything that was mid-delivery (SENDING)
        // when a previous process died. Safe only because this runs before
        // any dispatch path can start in a fresh process.
        LocalDatabase.getInstance(this).recoverInterruptedMessages()

        if (Vault.getInstance(this).isBound) {
            // Schedule guaranteed 15-minute periodic background sync safety net
            SyncWorker.enqueuePeriodic(this)
            // Background command polling safety net + immediate catch-up
            // (own-bot mode only; no-ops for the shared-bot mode).
            CommandPollWorker.enqueuePeriodic(this)
            CommandPollWorker.enqueueOnce(this)
        }

        // Register dynamic network callback for instant zero-latency recovery when online
        registerNetworkCallback()
    }

    private fun registerNetworkCallback() {
        try {
            val connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return

            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()

            connectivityManager.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val prefs = PreferencesManager.getInstance(this@SmsRelayApp)
                    if (!Vault.getInstance(this@SmsRelayApp).isBound || !prefs.isForwardingEnabled) return

                    // Catch up on bot commands missed while offline (own-bot mode only)
                    CommandPollWorker.enqueueOnce(this@SmsRelayApp)

                    val db = LocalDatabase.getInstance(this@SmsRelayApp)
                    if (db.getPendingCount() > 0) {
                        Log.i(TAG, "Network became available! Flushing pending offline SMS queue in real-time...")
                        SyncForegroundService.start(this@SmsRelayApp)
                        SyncWorker.enqueueImmediate(this@SmsRelayApp)
                    }
                }
            })
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register NetworkCallback: ${e.message}")
        }
    }
}
