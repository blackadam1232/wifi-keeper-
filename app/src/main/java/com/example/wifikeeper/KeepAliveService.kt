package com.example.wifikeeper

import android.annotation.TargetApi
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSuggestion
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class KeepAliveService : Service() {

    private lateinit var wifi: WifiManager
    private lateinit var cm: ConnectivityManager
    private val locks = mutableListOf<WifiManager.WifiLock>()
    private var cpu: PowerManager.WakeLock? = null
    private var exec: ScheduledExecutorService? = null
    private val recovering = AtomicBoolean(false)
    @Volatile private var failures = 0
    @Volatile private var lastRecovery = 0L
    private val prefs by lazy { getSharedPreferences("wk", MODE_PRIVATE) }

    // 3) Watchdog: fires when the Wi-Fi network disappears.
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onLost(network: Network) {
            say("Wi-Fi lost, checking...")
            exec?.schedule(Runnable { if (!reachable()) recover("lost") }, 5, TimeUnit.SECONDS)
        }
        override fun onAvailable(network: Network) { failures = 0 }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        if (Build.VERSION.SDK_INT >= 26) {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(
                    NotificationChannel(CH, "Wi-Fi Keeper", NotificationManager.IMPORTANCE_LOW)
                )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(1, notif("Starting..."))
        if (exec == null) start()
        return START_STICKY
    }

    @Suppress("DEPRECATION")
    private fun start() {
        // 1) Wi-Fi locks + CPU lock so the radio never sleeps.
        locks += wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "wk:hp")
        if (Build.VERSION.SDK_INT >= 29) {
            locks += wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "wk:ll")
        }
        locks.forEach { it.setReferenceCounted(false); it.acquire() }
        cpu = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wk:cpu")
            .apply { setReferenceCounted(false); acquire() }

        cm.registerNetworkCallback(
            NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
            callback
        )

        // 2) Keep-alive: a tiny TCP connect every 5 s doubles as the health check.
        exec = Executors.newSingleThreadScheduledExecutor().also {
            it.scheduleWithFixedDelay(Runnable { tick() }, 2, 5, TimeUnit.SECONDS)
        }
    }

    private fun tick() {
        try {
            if (reachable()) {
                failures = 0
                say("Online OK  " + SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date()))
            } else {
                failures++
                if (failures >= 3) recover("no internet") else say("No internet ($failures/3)")
            }
        } catch (e: Exception) {
            // never let the scheduled task die
        }
    }

    private fun reachable(): Boolean {
        for ((host, port) in listOf("1.1.1.1" to 443, "8.8.8.8" to 53)) {
            try {
                Socket().use { it.connect(InetSocketAddress(host, port), 2500) }
                return true
            } catch (e: Exception) {
                // try next host
            }
        }
        return false
    }

    private fun waitOnline(seconds: Int): Boolean {
        repeat(seconds) {
            if (reachable()) return true
            Thread.sleep(1000)
        }
        return false
    }

    @Suppress("DEPRECATION")
    private fun recover(why: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRecovery < 30_000 || !recovering.compareAndSet(false, true)) return
        lastRecovery = now
        try {
            val ssid = prefs.getString("ssid", "") ?: ""
            val pass = prefs.getString("pass", "") ?: ""

            fun attempt(name: String, action: () -> Unit): Boolean {
                say("Recovery ($why): $name")
                try { action() } catch (e: Exception) { }
                if (waitOnline(20)) {
                    failures = 0
                    say("Recovered via $name")
                    return true
                }
                return false
            }

            // Escalating recovery: soft reconnect -> re-add network -> toggle Wi-Fi.
            if (attempt("reconnect") { wifi.reconnect() }) return
            if (Build.VERSION.SDK_INT >= 29 && ssid.isNotEmpty() &&
                attempt("re-add network") { suggest(ssid, pass) }) return
            if (attempt("toggle Wi-Fi") {
                    wifi.isWifiEnabled = false
                    Thread.sleep(2500)
                    wifi.isWifiEnabled = true
                }) return
            say("Still offline, will retry")
        } finally {
            recovering.set(false)
        }
    }

    // Android 10+: remove and re-add the suggestion so the system re-evaluates it.
    @TargetApi(29)
    private fun suggest(ssid: String, pass: String) {
        val b = WifiNetworkSuggestion.Builder().setSsid(ssid)
        if (pass.isNotEmpty()) b.setWpa2Passphrase(pass)
        val list = listOf(b.build())
        wifi.removeNetworkSuggestions(list)
        Thread.sleep(500)
        wifi.addNetworkSuggestions(list)
    }

    private fun say(text: String) {
        prefs.edit().putString("status", text).apply()
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(1, notif(text))
    }

    @Suppress("DEPRECATION")
    private fun notif(text: String): Notification {
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CH) else Notification.Builder(this)
        return b.setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Wi-Fi Keeper")
            .setContentText(text)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        exec?.shutdownNow()
        exec = null
        try { cm.unregisterNetworkCallback(callback) } catch (e: Exception) { }
        locks.forEach { if (it.isHeld) it.release() }
        locks.clear()
        cpu?.let { if (it.isHeld) it.release() }
        prefs.edit().putString("status", "Stopped").apply()
        super.onDestroy()
    }

    companion object { const val CH = "wifikeeper" }
}
