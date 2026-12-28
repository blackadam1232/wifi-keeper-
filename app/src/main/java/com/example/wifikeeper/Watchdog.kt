package com.example.wifikeeper

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock

/**
 * Inexact repeating alarm that revives the service if Android killed the process and did not
 * restart it. The alarm is handled by [BootReceiver].
 */
object Watchdog {
    const val ACTION = "com.example.wifikeeper.WATCHDOG"
    private const val PERIOD_MS = 5 * 60_000L

    private fun pending(context: Context): PendingIntent {
        val flags = if (Build.VERSION.SDK_INT >= 23) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val intent = Intent(context, BootReceiver::class.java).setAction(ACTION)
        return PendingIntent.getBroadcast(context, 7, intent, flags)
    }

    fun arm(context: Context) {
        runCatching {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val at = SystemClock.elapsedRealtime() + PERIOD_MS
            if (Build.VERSION.SDK_INT >= 23) {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pending(context))
            } else {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pending(context))
            }
        }
    }

    fun cancel(context: Context) {
        runCatching {
            (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(pending(context))
        }
    }
}
