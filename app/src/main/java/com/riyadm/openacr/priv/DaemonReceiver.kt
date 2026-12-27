package com.riyadm.openacr.priv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Receives the daemon's connection. The manifest only lets senders with shell rights reach this. */
class DaemonReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val binder = intent.getBundleExtra("daemon")?.getBinder("binder") ?: return
        Privileged.onBinder(IRecorderDaemon.Stub.asInterface(binder), null)
    }

    companion object { const val ACTION = "com.riyadm.openacr.DAEMON_READY" }
}
