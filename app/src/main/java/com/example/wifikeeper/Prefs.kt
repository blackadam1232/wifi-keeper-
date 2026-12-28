package com.example.wifikeeper

import android.content.Context
import android.content.SharedPreferences

/** Keys for the single SharedPreferences file. Older keys keep their names so updates keep saved settings. */
object Prefs {
    const val NAME = "wk"

    const val SSID = "ssid"
    const val PASS = "pass"
    const val WPA3 = "wpa3"
    const val ENABLED = "enabled"
    const val STATUS = "status"

    const val LOCK_MODE = "lock_mode"
    const val LOCK_ALWAYS = "lock_always"
    const val PROBE_SEC = "probe_sec"
    const val USE_SUGGESTION = "use_suggestion"
    const val HEARTBEAT = "heartbeat"

    const val LOCK_HIGH_PERF = 0
    const val LOCK_LOW_LATENCY = 1
    const val LOCK_OFF = 2

    val PROBE_CHOICES = intArrayOf(5, 10, 20)
    val LOCK_LABELS = arrayOf("High performance", "Low latency", "Off")

    fun of(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun probeSeconds(p: SharedPreferences): Int {
        val v = p.getInt(PROBE_SEC, 10)
        return if (PROBE_CHOICES.contains(v)) v else 10
    }
}
