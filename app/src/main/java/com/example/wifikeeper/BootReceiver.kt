package com.example.wifikeeper

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/** Starts the service after boot or an app update, and revives it from the watchdog alarm. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != "android.intent.action.QUICKBOOT_POWERON" &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != Watchdog.ACTION
        ) return

        EventLog.init(context)
        val prefs = Prefs.of(context)
        if (!prefs.getBoolean(Prefs.ENABLED, false)) return

        if (action == Watchdog.ACTION) {
            Watchdog.arm(context)
            val ageMs = System.currentTimeMillis() - prefs.getLong(Prefs.HEARTBEAT, 0L)
            val staleMs = Prefs.probeSeconds(prefs) * 3_000L + 60_000L
            if (ageMs < staleMs) return
            EventLog.add("Watchdog: no heartbeat for ${ageMs / 1000}s, restarting the service")
        } else {
            EventLog.add("Started by $action")
        }

        try {
            val i = Intent(context, KeepAliveService::class.java)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
        } catch (e: Exception) {
            EventLog.add("Could not start service from $action: ${e.javaClass.simpleName}")
        }
    }
}
