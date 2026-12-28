package com.riyadm.openacr.priv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Receives the daemon's connection. The manifest only lets senders with shell rights reach this. */
class DaemonReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        take(intent)
    }

    companion object {
        const val ACTION = "com.riyadm.openacr.DAEMON_READY"

        /** Connects to the daemon whose binder travels in [intent], if there is one. */
        fun take(intent: Intent) {
            val binder = runCatching { intent.getBundleExtra("daemon")?.getBinder("binder") }.getOrNull() ?: return
            Privileged.onBinder(IRecorderDaemon.Stub.asInterface(binder), null)
        }
    }
}
